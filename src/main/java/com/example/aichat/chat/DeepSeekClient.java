package com.example.aichat.chat;

import com.example.aichat.AIChatMod;
import com.example.aichat.config.ModConfig;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class DeepSeekClient {

    private static final int MAX_TOOL_ROUNDS = 24;
    private static final int MAX_OUTPUT_CAP = 16384;

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private DeepSeekClient() {
    }

    /** 旧版 Chat Completions 接口，仅当配置里关闭 Responses API 时使用。 */
    public static String chat(ModConfig config, List<ChatMessage> messages) throws IOException, InterruptedException {
        JsonObject payload = new JsonObject();
        payload.addProperty("model", config.model);
        JsonArray array = new JsonArray();
        for (ChatMessage m : messages) {
            JsonObject o = new JsonObject();
            o.addProperty("role", m.role());
            o.addProperty("content", m.content());
            array.add(o);
        }
        payload.add("messages", array);
        payload.addProperty("temperature", config.temperature);
        payload.addProperty("max_tokens", config.maxTokens);
        payload.addProperty("stream", false);

        JsonObject root = sendJson(config.apiUrl, payload, config);
        String content = root.getAsJsonArray("choices")
                .get(0).getAsJsonObject()
                .getAsJsonObject("message")
                .get("content")
                .getAsString();
        return content.trim();
    }

    /**
     * Responses API（流式）：自然聊天 + web_search 联网 + execute_command 工具。
     * 模型请求工具时循环回传完整输出（含 reasoning）和工具结果，直到拿到最终文字回复。
     */
    public static String chatResponses(ModConfig config, List<ChatMessage> messages, CommandRunner runner,
                                       ItemLookup lookup, AreaReader areaReader, PixelArtRunner pixelArt,
                                       VisionRunner vision, ImageGenRunner imageGen, SurvivalTools survival,
                                       InspectTools inspect,
                                       ChatProgress progress) throws IOException, InterruptedException {
        JsonObject payload = new JsonObject();
        payload.addProperty("model", config.model);
        JsonArray input = new JsonArray();
        for (ChatMessage m : messages) {
            input.add(toInputItem(m));
        }
        payload.add("input", input);
        payload.add("tools", buildTools(config));
        payload.addProperty("tool_choice", "auto");
        payload.addProperty("max_output_tokens", Math.max(100, config.maxTokens));
        payload.addProperty("stream", true);

        String url = (config.responsesUrl == null || config.responsesUrl.isBlank())
                ? "https://api.deepseek.com/responses"
                : config.responsesUrl.trim();

        for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
            StringBuilder streamText = new StringBuilder();
            JsonObject root;
            int retries = 0;
            while (true) {
                try {
                    root = sendStreaming(url, payload, config, progress, streamText);
                    break;
                } catch (IOException e) {
                    String msg = e.getMessage() == null ? "" : e.getMessage();
                    boolean transientError = msg.contains("API HTTP 429")
                            || msg.contains("API HTTP 500")
                            || msg.contains("API HTTP 502")
                            || msg.contains("API HTTP 503")
                            || msg.contains("API HTTP 504");
                    if (!transientError || retries >= 2) {
                        throw e;
                    }
                    retries++;
                    streamText.setLength(0);
                    Thread.sleep(2000L * retries);
                }
            }
            if (root.has("error") && !root.get("error").isJsonNull()) {
                throw new IOException("API error: " + truncate(root.get("error").toString(), 300));
            }
            JsonArray output = root.has("output") ? root.getAsJsonArray("output") : new JsonArray();
            JsonArray calls = new JsonArray();
            boolean truncatedCall = false;
            for (JsonElement item : output) {
                JsonObject o = item.getAsJsonObject();
                if (!o.has("type")) {
                    continue;
                }
                if ("function_call".equals(o.get("type").getAsString())) {
                    String callStatus = o.has("status") ? o.get("status").getAsString() : "completed";
                    if ("completed".equals(callStatus)) {
                        calls.add(o);
                    } else {
                        truncatedCall = true;
                    }
                }
            }

            if (truncatedCall) {
                int cap = payload.get("max_output_tokens").getAsInt();
                if (cap < MAX_OUTPUT_CAP) {
                    payload.addProperty("max_output_tokens", Math.min(cap * 2, MAX_OUTPUT_CAP));
                    continue;
                }
                throw new IOException("模型回复被截断了（思考太长），请再试一次");
            }

            if (!calls.isEmpty()) {
                if (runner == null) {
                    throw new IOException("模型请求执行指令，但没有可用的指令执行器");
                }
                JsonArray in = payload.getAsJsonArray("input");
                // DeepSeek 要求把上一轮完整输出（含 reasoning）一起回传，否则报错
                for (JsonElement item : output) {
                    in.add(item);
                }
                for (JsonElement item : calls) {
                    JsonObject call = item.getAsJsonObject();
                    String callId = call.has("call_id") ? call.get("call_id").getAsString() : "";
                    String arguments = call.has("arguments") && !call.get("arguments").isJsonNull()
                            ? (call.get("arguments").isJsonPrimitive()
                                ? call.get("arguments").getAsString()
                                : call.get("arguments").toString())
                            : "";
                    String result;
                    String toolName = call.has("name") ? call.get("name").getAsString() : "execute_command";
                    AIChatMod.LOGGER.info("AI 工具调用 {}：{}", toolName, truncate(arguments, 240));
                    if ("lookup_item".equals(toolName)) {
                        String keyword = parseKeyword(arguments);
                        try {
                            result = lookup == null
                                    ? "没有可用的物品查询工具"
                                    : lookup.lookup(keyword);
                        } catch (Exception e) {
                            result = "物品查询出错：" + e.getMessage();
                        }
                    } else if ("read_area".equals(toolName)) {
                        try {
                            AreaArgs a = parseAreaArgs(arguments);
                            if (progress != null) {
                                progress.onAreaReadStart();
                            }
                            result = areaReader == null
                                    ? "没有可用的区域读取工具"
                                    : areaReader.read(a.x1(), a.y1(), a.z1(), a.x2(), a.y2(), a.z2(), a.mode(), a.world());
                        } catch (Exception e) {
                            result = "read_area 参数错误：需要六个整数坐标 x1,y1,z1,x2,y2,z2（长方体两个对角点，含边界）。"
                                    + "mode 可选 list（默认，列出非空气方块）或 map（单层俯视图，要求 y1==y2）。"
                                    + "world 可选，如 minecraft:overworld，不填则读请求者当前世界。"
                                    + "示例：{\"x1\":100,\"y1\":64,\"z1\":200,\"x2\":110,\"y2\":70,\"z2\":210,\"mode\":\"list\"}";
                        }
                    } else if ("find_region".equals(toolName)) {
                        try {
                            result = survival == null
                                    ? "没有可用的范围工具"
                                    : survival.findRegion();
                        } catch (Exception e) {
                            result = "find_region 出错：" + e.getMessage();
                        }
                    } else if ("material_plan".equals(toolName)) {
                        try {
                            SurvivalTools.MaterialReq req = parseMaterialReq(arguments);
                            result = survival == null
                                    ? "没有可用的物料工具"
                                    : survival.materialPlan(req);
                        } catch (Exception e) {
                            result = "material_plan 参数错误：需要 items 数组（每项 {item: 物品ID, count: 数量}），"
                                    + "chest_x/chest_y/chest_z 可选。示例：{\"items\":[{\"item\":\"minecraft:stone\",\"count\":128}],\"chest_x\":100,\"chest_y\":64,\"chest_z\":200}";
                        }
                    } else if ("create_material_chest".equals(toolName)) {
                        try {
                            int[] xyz = parseXyz(arguments);
                            result = survival == null
                                    ? "没有可用的物料工具"
                                    : survival.createMaterialChest(xyz[0], xyz[1], xyz[2]);
                        } catch (Exception e) {
                            result = "create_material_chest 参数错误：需要箱子坐标 x,y,z。示例：{\"x\":100,\"y\":64,\"z\":200}";
                        }
                    } else if ("check_materials".equals(toolName)) {
                        try {
                            int[] xyz = parseOptionalXyz(arguments);
                            int x = xyz == null ? 0 : xyz[0];
                            int y = xyz == null ? 0 : xyz[1];
                            int z = xyz == null ? 0 : xyz[2];
                            result = survival == null
                                    ? "没有可用的物料工具"
                                    : survival.checkMaterials(x, y, z);
                        } catch (Exception e) {
                            result = "check_materials 参数错误：x,y,z 可选（省略就用 create_material_chest 生成的箱子）。示例：{\"x\":100,\"y\":64,\"z\":200}";
                        }
                    } else if ("take_materials".equals(toolName)) {
                        try {
                            int[] xyz = parseOptionalXyz(arguments);
                            int x = xyz == null ? 0 : xyz[0];
                            int y = xyz == null ? 0 : xyz[1];
                            int z = xyz == null ? 0 : xyz[2];
                            Map<String, String> subs = parseSubstitutions(arguments);
                            result = survival == null
                                    ? "没有可用的物料工具"
                                    : survival.takeMaterials(x, y, z, subs);
                        } catch (Exception e) {
                            result = "take_materials 参数错误：x,y,z 可选（省略就用生成的箱子）；substitutions 可选（替代关系对象）。"
                                    + "示例：{\"x\":100,\"y\":64,\"z\":200,\"substitutions\":{\"minecraft:green_terracotta\":\"minecraft:melon\"}}";
                        }
                    } else if ("confirm_survival_give".equals(toolName)) {
                        try {
                            result = survival == null
                                    ? "没有可用的确认工具"
                                    : survival.confirmGive();
                        } catch (Exception e) {
                            result = "confirm_survival_give 出错：" + e.getMessage();
                        }
                    } else if ("read_block".equals(toolName)) {
                        try {
                            int[] xyz = parseXyz(arguments);
                            String world = str(JsonParser.parseString(arguments).getAsJsonObject(), "world");
                            result = inspect == null
                                    ? "没有可用的读取工具"
                                    : inspect.readBlock(xyz[0], xyz[1], xyz[2], world);
                        } catch (Exception e) {
                            result = "read_block 参数错误：需要 x,y,z（方块坐标），world 可选。示例：{\"x\":100,\"y\":64,\"z\":200}";
                        }
                    } else if ("read_item".equals(toolName)) {
                        try {
                            String target = parseRequiredString(arguments, "target");
                            result = inspect == null
                                    ? "没有可用的读取工具"
                                    : inspect.readItem(target);
                        } catch (Exception e) {
                            result = "read_item 参数错误：需要 target（mainhand/offhand/0~35/armor.0~3）。示例：{\"target\":\"mainhand\"}";
                        }
                    } else if ("lookup_recipe".equals(toolName)) {
                        try {
                            String recipeItem = parseRequiredString(arguments, "item");
                            result = inspect == null
                                    ? "没有可用的配方工具"
                                    : inspect.lookupRecipe(recipeItem);
                        } catch (Exception e) {
                            result = "lookup_recipe 参数错误：需要 item（物品ID）。示例：{\"item\":\"minecraft:stone\"}";
                        }
                    } else if ("read_log".equals(toolName)) {
                        try {
                            JsonObject la = JsonParser.parseString(arguments).getAsJsonObject();
                            String source = str(la, "source");
                            String pattern = str(la, "pattern");
                            int lines = la.has("lines") && !la.get("lines").isJsonNull() ? la.get("lines").getAsInt() : 50;
                            result = inspect == null
                                    ? "没有可用的读取工具"
                                    : inspect.readLog(source, pattern, lines);
                        } catch (Exception e) {
                            result = "read_log 参数错误：source 可选 commands/game（默认 commands）；pattern 可选过滤关键词；lines 可选行数（默认 50，最大 200）。示例：{\"pattern\":\"clear\",\"lines\":100}";
                        }
                    } else if ("pixel_plan".equals(toolName)) {
                        try {
                            PlanArgs p = parsePlanArgs(arguments);
                            if (progress != null) {
                                progress.onPixelArtStart();
                            }
                            result = pixelArt == null
                                    ? "没有可用的像素画工具"
                                    : pixelArt.plan(p.query(), p.imageUrl(), p.imageId(), p.width(), p.palette());
                        } catch (Exception e) {
                            result = "pixel_plan 参数错误：query（搜图关键词）、image_url（图片直链）、image_id（编辑图ID）至少给一个；"
                                    + "width 可选 8~96（默认 48）；palette 可选 concrete/wool/terracotta/auto（默认 auto）。"
                                    + "示例：{\"query\":\"月下誓约·予爱以心 头像\",\"width\":64,\"palette\":\"auto\"}";
                        }
                    } else if ("confirm_plan".equals(toolName)) {
                        try {
                            String planId = parseRequiredString(arguments, "plan_id");
                            result = pixelArt == null
                                    ? "没有可用的像素画工具"
                                    : pixelArt.confirm(planId);
                        } catch (Exception e) {
                            result = "confirm_plan 参数错误：需要 plan_id（pixel_plan 返回的ID）。示例：{\"plan_id\":\"abc12345\"}";
                        }
                    } else if ("pixel_place".equals(toolName)) {
                        try {
                            PlaceArgs pl = parsePlaceArgs(arguments);
                            result = pixelArt == null
                                    ? "没有可用的像素画工具"
                                    : pixelArt.place(pl.planId(), pl.x(), pl.y(), pl.z(), pl.orientation());
                        } catch (Exception e) {
                            result = "pixel_place 参数错误：需要 plan_id（pixel_plan 返回的ID）和 x,y,z（起点坐标，整数）；"
                                    + "orientation 可选 flat（默认）/wall。"
                                    + "示例：{\"plan_id\":\"abc12345\",\"x\":100,\"y\":64,\"z\":200,\"orientation\":\"flat\"}";
                        }
                    } else if ("edit_image".equals(toolName)) {
                        try {
                            EditArgs ed = parseEditArgs(arguments);
                            result = pixelArt == null
                                    ? "没有可用的图片编辑工具"
                                    : pixelArt.edit(ed.imageId(), ed.imageUrl(), ed.region(), ed.targetWidth());
                        } catch (Exception e) {
                            result = "edit_image 参数错误：需要 image_url 或 image_id；"
                                    + "region 可选 head（默认）/upper/full 或 x,y,w,h（0~100 百分比）；target_width 可选（默认 512）。"
                                    + "示例：{\"image_url\":\"https://example.com/a.png\",\"region\":\"head\",\"target_width\":512}";
                        }
                    } else if ("pixel_art".equals(toolName)) {
                        result = "pixel_art 已改为两步流程：先 pixel_plan 生成方案（不铺方块）→ 玩家确认后 confirm_plan → 再 pixel_place 铺。请改用新工具，不要先铺再删。";
                    } else if ("see_image".equals(toolName)) {
                        try {
                            SeeArgs s = parseSeeArgs(arguments);
                            if (progress != null) {
                                progress.onSeeImageStart();
                            }
                            result = vision == null
                                    ? "没有可用的识图工具（Qwen 未配置）"
                                    : vision.see(s.imageUrl(), s.question());
                        } catch (Exception e) {
                            result = "see_image 参数错误：需要 image_url（图片直链），question 可选。"
                                    + "示例：{\"image_url\":\"https://example.com/a.png\",\"question\":\"这张图是不是月下誓约·予爱以心？\"}";
                        }
                    } else if ("generate_image".equals(toolName)) {
                        try {
                            GenArgs g = parseGenArgs(arguments);
                            if (progress != null) {
                                progress.onImageGenStart();
                            }
                            result = imageGen == null
                                    ? "没有可用的生图工具（未配置智谱或千问 API Key）"
                                    : imageGen.run(g.prompt(), g.size(), g.usePaid(), g.x(), g.y(), g.z(), g.orientation(), g.width(), g.palette());
                        } catch (Exception e) {
                            result = "generate_image 参数错误：需要 prompt（生图提示词）和 x,y,z（起点坐标）；"
                                    + "orientation 可选 flat/wall；width 可选 8~96；palette 可选 concrete/wool/terracotta/auto；size 可选如 1024*1024；"
                                    + "use_paid 可选 true（仅当玩家明确要求用付费千问时）。"
                                    + "示例：{\"prompt\":\"月下誓约·予爱以心，二次元立绘，白色背景\",\"x\":100,\"y\":64,\"z\":200,\"orientation\":\"wall\"}";
                        }
                    } else {
                        String command = parseCommand(arguments);
                        if (progress != null && command != null && !command.isBlank()) {
                            progress.onCommandStart(command);
                        }
                        try {
                            result = runner.run(command);
                        } catch (Exception e) {
                            result = "执行指令时出错：" + e.getMessage();
                        }
                    }
                    // 上一轮完整输出里已包含 function_call 项，这里只需补 function_call_output
                    JsonObject outputItem = new JsonObject();
                    outputItem.addProperty("type", "function_call_output");
                    outputItem.addProperty("call_id", callId);
                    outputItem.addProperty("output", result);
                    in.add(outputItem);
                }
                if (progress != null) {
                    progress.onCommandsDone(calls.size());
                }
                continue;
            }

            String text = streamText.toString().trim();
            if (text.isEmpty()) {
                text = extractAssistantText(output);
            }
            boolean done = !root.has("status") || "completed".equals(root.get("status").getAsString());
            if (done && !text.isBlank()) {
                return text;
            }
            if (root.has("status") && !"completed".equals(root.get("status").getAsString())) {
                String reason = root.has("incomplete_details") && root.get("incomplete_details").isJsonObject()
                        && root.getAsJsonObject("incomplete_details").has("reason")
                        ? root.getAsJsonObject("incomplete_details").get("reason").getAsString()
                        : root.get("status").getAsString();
                if ("max_output_tokens".equals(reason)) {
                    int cap = payload.get("max_output_tokens").getAsInt();
                    if (cap < MAX_OUTPUT_CAP) {
                        payload.addProperty("max_output_tokens", Math.min(cap * 2, MAX_OUTPUT_CAP));
                        continue;
                    }
                }
                throw new IOException("模型回复未完成（" + reason + "），请再试一次");
            }
            return (text == null || text.isBlank()) ? "（模型没有给出文字回复）" : text;
        }
        throw new IOException("工具调用轮次超过 " + MAX_TOOL_ROUNDS + " 次，已停止");
    }

    private static JsonObject sendStreaming(String url, JsonObject payload, ModConfig config,
                                            ChatProgress progress, StringBuilder streamText)
            throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(Math.max(10, config.timeoutSeconds)))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + config.apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                .build();
        HttpResponse<InputStream> response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() / 100 != 2) {
            String body = readFully(response.body());
            throw new IOException("API HTTP " + response.statusCode() + ": " + truncate(apiErrorMessage(body), 300));
        }

        JsonObject finalResponse = null;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty() || !line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) {
                    continue;
                }
                JsonObject event;
                try {
                    event = JsonParser.parseString(data).getAsJsonObject();
                } catch (Exception e) {
                    continue;
                }
                if (!event.has("type")) {
                    continue;
                }
                String type = event.get("type").getAsString();
                if ("response.output_item.added".equals(type) && progress != null && event.has("item")) {
                    JsonObject item = event.getAsJsonObject("item");
                    if (item.has("type") && "web_search_call".equals(item.get("type").getAsString())) {
                        progress.onSearchStart();
                    }
                } else if ("response.output_text.delta".equals(type) && event.has("delta")) {
                    streamText.append(event.get("delta").getAsString());
                } else if (("response.completed".equals(type)
                        || "response.incomplete".equals(type)
                        || "response.failed".equals(type)) && event.has("response")) {
                    finalResponse = event.getAsJsonObject("response");
                }
            }
        }
        if (finalResponse == null) {
            throw new IOException("API 流式响应未正常结束");
        }
        return finalResponse;
    }

    private static JsonObject sendJson(String url, JsonObject payload, ModConfig config)
            throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(Math.max(10, config.timeoutSeconds)))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + config.apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
                .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IOException("API HTTP " + response.statusCode() + ": " + truncate(apiErrorMessage(response.body()), 300));
        }
        JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
        if (root.has("error") && !root.get("error").isJsonNull()) {
            throw new IOException("API error: " + truncate(root.get("error").toString(), 300));
        }
        return root;
    }

    private static JsonObject toInputItem(ChatMessage m) {
        JsonObject item = new JsonObject();
        item.addProperty("type", "message");
        item.addProperty("role", m.role());
        JsonArray content = new JsonArray();
        JsonObject c = new JsonObject();
        c.addProperty("type", "input_text");
        c.addProperty("text", m.content());
        content.add(c);
        item.add("content", content);
        return item;
    }

    private static JsonArray buildTools(ModConfig config) {
        JsonArray tools = new JsonArray();
        if (config.enableWebSearch) {
            JsonObject ws = new JsonObject();
            ws.addProperty("type", "web_search");
            tools.add(ws);
        }
        JsonObject fn = new JsonObject();
        fn.addProperty("type", "function");
        fn.addProperty("name", "execute_command");
        fn.addProperty("description",
                "在 Minecraft 服务器执行一条指令（如给物品、传送、建造、清怪、改时间等）。"
                        + "命令会以请求玩家的权限执行，权限不足会被游戏拒绝。只在玩家明确要求做某件事时调用。"
                        + "如果不知道物品 ID，先调用 lookup_item 搜索，不要瞎猜。");
        JsonObject params = new JsonObject();
        params.addProperty("type", "object");
        JsonObject props = new JsonObject();
        JsonObject cmd = new JsonObject();
        cmd.addProperty("type", "string");
        cmd.addProperty("description", "完整 Minecraft 1.20.1 指令，例如 /give @p diamond 64 或 /tp @p 0 100 0");
        props.add("command", cmd);
        JsonObject reason = new JsonObject();
        reason.addProperty("type", "string");
        reason.addProperty("description", "为什么执行这条指令（可选）");
        props.add("reason", reason);
        params.add("properties", props);
        JsonArray required = new JsonArray();
        required.add("command");
        params.add("required", required);
        fn.add("parameters", params);
        fn.addProperty("strict", false);
        tools.add(fn);

        JsonObject lk = new JsonObject();
        lk.addProperty("type", "function");
        lk.addProperty("name", "lookup_item");
        lk.addProperty("description",
                "在服务器物品注册表里按关键词搜索 Minecraft 物品 ID。"
                        + "玩家要你给物品、或指令因物品不存在而失败时，先调用这个工具找到准确 ID，再执行指令。"
                        + "关键词支持中文和英文，例如「裤子」「无尽」「diamond sword」。返回匹配的完整物品 ID 列表。");
        JsonObject lkParams = new JsonObject();
        lkParams.addProperty("type", "object");
        JsonObject lkProps = new JsonObject();
        JsonObject keyword = new JsonObject();
        keyword.addProperty("type", "string");
        keyword.addProperty("description", "搜索关键词，如 pants / 裤子 / infinity / 钻石剑");
        lkProps.add("keyword", keyword);
        lkParams.add("properties", lkProps);
        JsonArray lkRequired = new JsonArray();
        lkRequired.add("keyword");
        lkParams.add("required", lkRequired);
        lk.add("parameters", lkParams);
        lk.addProperty("strict", false);
        tools.add(lk);

        JsonObject fr = new JsonObject();
        fr.addProperty("type", "function");
        fr.addProperty("name", "find_region");
        fr.addProperty("description",
                "扫描玩家附近由「标记方块」（默认金块，config 的 regionMarkerBlock）放的两个对角标记，锁定建造范围。"
                        + "玩家划了范围时要先调用它；之后 fill/setblock/pixel_place 只能在这个范围内，超范围会被拒绝。"
                        + "返回范围的六个坐标和大小；如果没找到标记会提示怎么放。");
        JsonObject frParams = new JsonObject();
        frParams.addProperty("type", "object");
        JsonObject frProps = new JsonObject();
        frParams.add("properties", frProps);
        JsonArray frRequired = new JsonArray();
        frParams.add("required", frRequired);
        fr.add("parameters", frParams);
        fr.addProperty("strict", false);
        tools.add(fr);

        JsonObject mp = new JsonObject();
        mp.addProperty("type", "function");
        mp.addProperty("name", "material_plan");
        mp.addProperty("description",
                "生存模式建造前：登记需要的物料清单（物品ID+数量），玩家把材料放进箱子后再施工。"
                        + "数量必须精确：像素画传 pixel_plan 的 plan_id（按方案统计每种颜色方块数）；"
                        + "普通建筑把要执行的 fill/setblock 指令全部列进 commands（模组逐条算准确数量），不要自己估数字。"
                        + "调用本工具登记，把清单告诉玩家，"
                        + "玩家放好材料后告诉你箱子坐标，再 check_materials 核对、take_materials 收料。");
        JsonObject mpParams = new JsonObject();
        mpParams.addProperty("type", "object");
        JsonObject mpProps = new JsonObject();
        JsonObject mpItems = new JsonObject();
        mpItems.addProperty("type", "array");
        JsonObject mpItemSchema = new JsonObject();
        mpItemSchema.addProperty("type", "object");
        JsonObject mpItemProps = new JsonObject();
        JsonObject mpItemId = new JsonObject();
        mpItemId.addProperty("type", "string");
        mpItemId.addProperty("description", "物品ID，如 minecraft:stone / minecraft:oak_planks");
        mpItemProps.add("item", mpItemId);
        JsonObject mpItemCount = new JsonObject();
        mpItemCount.addProperty("type", "integer");
        mpItemCount.addProperty("description", "数量（个方块/物品）");
        mpItemProps.add("count", mpItemCount);
        mpItemSchema.add("properties", mpItemProps);
        JsonArray mpItemRequired = new JsonArray();
        mpItemRequired.add("item");
        mpItemRequired.add("count");
        mpItemSchema.add("required", mpItemRequired);
        mpItems.add("items", mpItemSchema);
        mpItems.addProperty("description", "物料清单，每项 {item: 物品ID, count: 数量}");
        mpProps.add("items", mpItems);
        JsonObject mpPlanId = new JsonObject();
        mpPlanId.addProperty("type", "string");
        mpPlanId.addProperty("description", "pixel_plan 返回的 plan_id（像素画用）：模组按方案里的颜色统计精确数量，填了就不用自己估 items");
        mpProps.add("plan_id", mpPlanId);
        JsonObject mpCommands = new JsonObject();
        mpCommands.addProperty("type", "array");
        JsonObject mpCmdSchema = new JsonObject();
        mpCmdSchema.addProperty("type", "string");
        mpCmdSchema.addProperty("description", "完整 Minecraft 指令，如 /fill 100 64 200 110 70 210 minecraft:stone");
        mpCommands.add("items", mpCmdSchema);
        mpCommands.addProperty("description", "普通建筑要执行的 fill/setblock 指令列表：模组逐条精确计算方块数量，填了就不用自己估 items");
        mpProps.add("commands", mpCommands);
        JsonObject mpCoord = new JsonObject();
        mpCoord.addProperty("type", "integer");
        mpCoord.addProperty("description", "玩家放的箱子坐标（可选，没放就先不填）");
        mpProps.add("chest_x", mpCoord);
        mpProps.add("chest_y", mpCoord);
        mpProps.add("chest_z", mpCoord);
        mpParams.add("properties", mpProps);
        JsonArray mpRequired = new JsonArray();
        mpRequired.add("items");
        mpParams.add("required", mpRequired);
        mp.add("parameters", mpParams);
        mp.addProperty("strict", false);
        tools.add(mp);

        JsonObject cmc = new JsonObject();
        cmc.addProperty("type", "function");
        cmc.addProperty("name", "create_material_chest");
        cmc.addProperty("description",
                "在指定位置生成一个空箱子（模组直接放置，不需要权限），方便玩家放生存建造材料。"
                        + "优先放在建造范围边缘/旁边，生成后把坐标告诉玩家；可以生成多个箱子。"
                        + "玩家放好材料后，check_materials/take_materials 不传坐标也会自动找到这些箱子。");
        JsonObject cmcParams = new JsonObject();
        cmcParams.addProperty("type", "object");
        JsonObject cmcProps = new JsonObject();
        JsonObject cmcCoord = new JsonObject();
        cmcCoord.addProperty("type", "integer");
        cmcCoord.addProperty("description", "箱子坐标");
        cmcProps.add("x", cmcCoord);
        cmcProps.add("y", cmcCoord);
        cmcProps.add("z", cmcCoord);
        cmcParams.add("properties", cmcProps);
        JsonArray cmcRequired = new JsonArray();
        cmcRequired.add("x");
        cmcRequired.add("y");
        cmcRequired.add("z");
        cmcParams.add("required", cmcRequired);
        cmc.add("parameters", cmcParams);
        cmc.addProperty("strict", false);
        tools.add(cmc);

        JsonObject cm = new JsonObject();
        cm.addProperty("type", "function");
        cm.addProperty("name", "check_materials");
        cm.addProperty("description",
                "核对物料：优先核对 create_material_chest 生成的箱子（x,y,z 可省略，省略就用生成的箱子）；"
                        + "否则读取标记范围内（或指定坐标附近 16 格）所有箱子的内容，对照 material_plan 登记的精确清单，"
                        + "返回已放/缺少的物品和数量。玩家说“放好了”之后再调用。");
        JsonObject cmParams = new JsonObject();
        cmParams.addProperty("type", "object");
        JsonObject cmProps = new JsonObject();
        JsonObject cmCoord = new JsonObject();
        cmCoord.addProperty("type", "integer");
        cmCoord.addProperty("description", "箱子坐标");
        cmProps.add("x", cmCoord);
        cmProps.add("y", cmCoord);
        cmProps.add("z", cmCoord);
        cmParams.add("properties", cmProps);
        JsonArray cmRequired = new JsonArray();
        cmParams.add("required", cmRequired);
        cm.add("parameters", cmParams);
        cm.addProperty("strict", false);
        tools.add(cm);

        JsonObject tm = new JsonObject();
        tm.addProperty("type", "function");
        tm.addProperty("name", "take_materials");
        tm.addProperty("description",
                "物料齐了之后拿走所需材料（按 material_plan 精确清单）：优先用 create_material_chest 生成的箱子（x,y,z 可省略），"
                        + "否则从标记范围内（或指定坐标附近 16 格）的所有箱子里拿。拿走后才允许在生存模式施工。"
                        + "材料不够会返回缺什么，不会扣东西。"
                        + "材料替代规则：玩家主动说“用蓝色/用西瓜”时直接照做；"
                        + "如果是你自己发现缺材料、想主动用替代品（比如箱子里只有西瓜），必须先问玩家“我用X代替可以吗？”，"
                        + "等玩家明确同意后再在 substitutions 传 {需要的物品ID: 替代物品ID}，"
                        + "比如 {\"minecraft:green_terracotta\":\"minecraft:light_blue_terracotta\"} 或 {\"minecraft:green_terracotta\":\"minecraft:melon\"}；"
                        + "模组按替代品收料，施工时自动换成替代品方块。");
        JsonObject tmParams = new JsonObject();
        tmParams.addProperty("type", "object");
        JsonObject tmProps = new JsonObject();
        JsonObject tmCoord = new JsonObject();
        tmCoord.addProperty("type", "integer");
        tmCoord.addProperty("description", "箱子坐标");
        tmProps.add("x", tmCoord);
        tmProps.add("y", tmCoord);
        tmProps.add("z", tmCoord);
        JsonObject tmSubs = new JsonObject();
        tmSubs.addProperty("type", "object");
        JsonObject tmSubsProps = new JsonObject();
        tmSubsProps.addProperty("type", "string");
        tmSubsProps.addProperty("description", "替代物品ID，如 minecraft:melon");
        tmSubs.add("additionalProperties", tmSubsProps);
        tmSubs.addProperty("description", "替代关系：需要的物品ID → 替代物品ID（可选）");
        tmProps.add("substitutions", tmSubs);
        tmParams.add("properties", tmProps);
        JsonArray tmRequired = new JsonArray();
        tmParams.add("required", tmRequired);
        tm.add("parameters", tmParams);
        tm.addProperty("strict", false);
        tools.add(tm);

        JsonObject cg = new JsonObject();
        cg.addProperty("type", "function");
        cg.addProperty("name", "confirm_survival_give");
        cg.addProperty("description",
                "生存/冒险模式下，玩家明确同意你给物品之后调用：允许接下来执行一次 give/item/loot 指令。"
                        + "没有玩家明确同意前不要调用；创造模式不需要。");
        JsonObject cgParams = new JsonObject();
        cgParams.addProperty("type", "object");
        JsonObject cgProps = new JsonObject();
        JsonObject cgItem = new JsonObject();
        cgItem.addProperty("type", "string");
        cgItem.addProperty("description", "要给的物品/套装描述（仅记录用，可选）");
        cgProps.add("item", cgItem);
        cgParams.add("properties", cgProps);
        JsonArray cgRequired = new JsonArray();
        cgParams.add("required", cgRequired);
        cg.add("parameters", cgParams);
        cg.addProperty("strict", false);
        tools.add(cg);

        JsonObject rb = new JsonObject();
        rb.addProperty("type", "function");
        rb.addProperty("name", "read_block");
        rb.addProperty("description",
                "读取一个方块（容器/机器/方块实体）的内部数据：箱子内容、机器能量/进度、NBT 等。"
                        + "看模组机器状态、检查箱子里有什么、确认某个方块是不是特殊方块时用。");
        JsonObject rbParams = new JsonObject();
        rbParams.addProperty("type", "object");
        JsonObject rbProps = new JsonObject();
        JsonObject rbCoord = new JsonObject();
        rbCoord.addProperty("type", "integer");
        rbCoord.addProperty("description", "方块坐标");
        rbProps.add("x", rbCoord);
        rbProps.add("y", rbCoord);
        rbProps.add("z", rbCoord);
        JsonObject rbWorld = new JsonObject();
        rbWorld.addProperty("type", "string");
        rbWorld.addProperty("description", "维度 ID，如 minecraft:overworld；不填用请求者当前世界");
        rbProps.add("world", rbWorld);
        rbParams.add("properties", rbProps);
        JsonArray rbRequired = new JsonArray();
        rbRequired.add("x");
        rbRequired.add("y");
        rbRequired.add("z");
        rbParams.add("required", rbRequired);
        rb.add("parameters", rbParams);
        rb.addProperty("strict", false);
        tools.add(rb);

        JsonObject ri = new JsonObject();
        ri.addProperty("type", "function");
        ri.addProperty("name", "read_item");
        ri.addProperty("description",
                "读取玩家身上某个物品的完整数据（ID、数量、NBT）。精妙背包这类“物品型容器”的内容都在物品 NBT 里，"
                        + "用这个工具就能看到背包里装了什么。target 用 mainhand（主手）/offhand（副手）/0~35（背包格）/armor.0~3（盔甲）。");
        JsonObject riParams = new JsonObject();
        riParams.addProperty("type", "object");
        JsonObject riProps = new JsonObject();
        JsonObject riTarget = new JsonObject();
        riTarget.addProperty("type", "string");
        riTarget.addProperty("description", "mainhand / offhand / 0~35 / armor.0~3");
        riProps.add("target", riTarget);
        riParams.add("properties", riProps);
        JsonArray riRequired = new JsonArray();
        riRequired.add("target");
        riParams.add("required", riRequired);
        ri.add("parameters", riParams);
        ri.addProperty("strict", false);
        tools.add(ri);

        JsonObject lr = new JsonObject();
        lr.addProperty("type", "function");
        lr.addProperty("name", "lookup_recipe");
        lr.addProperty("description",
                "查询任意物品的合成配方和用途（扫服务端配方库，等价于 JEI 的配方/用途页面）。"
                        + "玩家问“这个怎么做/有什么用/能不能合成”时用；item 填物品ID（可先用 lookup_item 查准确 ID）。");
        JsonObject lrParams = new JsonObject();
        lrParams.addProperty("type", "object");
        JsonObject rl = new JsonObject();
        rl.addProperty("type", "function");
        rl.addProperty("name", "read_log");
        rl.addProperty("description",
                "读取服务器日志用于排查问题：commands=指令日志（记录所有玩家/AI 执行过的指令，含 /clear，谁在什么时候敲了什么一目了然）；game=游戏日志尾部。"
                + "玩家问“谁干了什么/背包被谁清了/指令谁执行的”时先查 commands；pattern 可选按关键词过滤，lines 可选返回行数。");
        JsonObject rlParams = new JsonObject();
        rlParams.addProperty("type", "object");
        JsonObject rlProps = new JsonObject();
        JsonObject rlSource = new JsonObject();
        rlSource.addProperty("type", "string");
        JsonArray rlSrcEnum = new JsonArray();
        rlSrcEnum.add("commands");
        rlSrcEnum.add("game");
        rlSource.add("enum", rlSrcEnum);
        rlSource.addProperty("description", "commands（默认，指令日志）/ game（游戏日志尾部）");
        rlProps.add("source", rlSource);
        JsonObject rlPattern = new JsonObject();
        rlPattern.addProperty("type", "string");
        rlPattern.addProperty("description", "过滤关键词，如 clear / 玩家名；不填返回最近的行");
        rlProps.add("pattern", rlPattern);
        JsonObject rlLines = new JsonObject();
        rlLines.addProperty("type", "integer");
        rlLines.addProperty("description", "返回行数（默认 50，最大 200）");
        rlProps.add("lines", rlLines);
        rlParams.add("properties", rlProps);
        JsonArray rlRequired = new JsonArray();
        rlParams.add("required", rlRequired);
        rl.add("parameters", rlParams);
        rl.addProperty("strict", false);
        tools.add(rl);
        JsonObject lrProps = new JsonObject();
        JsonObject lrItem = new JsonObject();
        lrItem.addProperty("type", "string");
        lrItem.addProperty("description", "物品ID，如 minecraft:stone / avaritia:infinity_pants");
        lrProps.add("item", lrItem);
        lrParams.add("properties", lrProps);
        JsonArray lrRequired = new JsonArray();
        lrRequired.add("item");
        lrParams.add("required", lrRequired);
        lr.add("parameters", lrParams);
        lr.addProperty("strict", false);
        tools.add(lr);

        JsonObject px = new JsonObject();
        px.addProperty("type", "function");
        px.addProperty("name", "pixel_plan");
        px.addProperty("description",
                "像素画第一步【只生成方案，不铺任何方块】：联网搜图（或用图片直链/edit_image 返回的 image_id）→ 转成像素网格方案。"
                        + "玩家要像素画时必须先走这一步定稿：生成后用 see_image 验证图片内容，把方案（图源/尺寸/planId）告诉玩家，"
                        + "等玩家明确说“画/确认/可以”后调用 confirm_plan，最后才用 pixel_place 真正铺方块。不要先铺再删。"
                        + "宽高最多 96x96（默认 auto 色板：混凝土+羊毛+陶瓦，颜色更准）；人物立绘建议 width 48~64，"
                        + "玩家说像素低/不清晰/要高清单时用 64~96；搜头像/大头照时 query 加「头像」「大头」「特写」。");
        JsonObject pxParams = new JsonObject();
        pxParams.addProperty("type", "object");
        JsonObject pxProps = new JsonObject();
        JsonObject pxQuery = new JsonObject();
        pxQuery.addProperty("type", "string");
        pxQuery.addProperty("description", "搜图关键词，如「皮卡丘」「Minecraft Creeper face」；与 image_url 至少给一个");
        pxProps.add("query", pxQuery);
        JsonObject pxUrl = new JsonObject();
        pxUrl.addProperty("type", "string");
        pxUrl.addProperty("description", "图片直链（http/https）；给了就不搜图");
        pxProps.add("image_url", pxUrl);
        JsonObject pxImgId = new JsonObject();
        pxImgId.addProperty("type", "string");
        pxImgId.addProperty("description", "edit_image 返回的图片ID（优先于 image_url/query 使用）");
        pxProps.add("image_id", pxImgId);
        JsonObject pxWidth = new JsonObject();
        pxWidth.addProperty("type", "integer");
        pxWidth.addProperty("description", "像素宽（8~96，默认 48；人物立绘推荐 48~64，要高清/玩家嫌糊用 64~96；高按原图比例）");
        pxProps.add("width", pxWidth);
        JsonObject pxPalette = new JsonObject();
        pxPalette.addProperty("type", "string");
        JsonArray palEnum = new JsonArray();
        palEnum.add("concrete");
        palEnum.add("wool");
        palEnum.add("terracotta");
        palEnum.add("auto");
        pxPalette.add("enum", palEnum);
        pxPalette.addProperty("description", "颜色方块：auto（默认，最准）/concrete/wool/terracotta");
        pxProps.add("palette", pxPalette);
        pxParams.add("properties", pxProps);
        JsonArray pxRequired = new JsonArray();
        pxParams.add("required", pxRequired);
        px.add("parameters", pxParams);
        px.addProperty("strict", false);
        tools.add(px);

        JsonObject cf = new JsonObject();
        cf.addProperty("type", "function");
        cf.addProperty("name", "confirm_plan");
        cf.addProperty("description",
                "像素画第二步：玩家已经看过 pixel_plan 的方案并明确说“画/确认/可以”之后，用它把方案标记为已确认。"
                        + "没有玩家明确确认前不要调用。");
        JsonObject cfParams = new JsonObject();
        cfParams.addProperty("type", "object");
        JsonObject cfProps = new JsonObject();
        JsonObject cfId = new JsonObject();
        cfId.addProperty("type", "string");
        cfId.addProperty("description", "pixel_plan 返回的 plan_id");
        cfProps.add("plan_id", cfId);
        cfParams.add("properties", cfProps);
        JsonArray cfRequired = new JsonArray();
        cfRequired.add("plan_id");
        cfParams.add("required", cfRequired);
        cf.add("parameters", cfParams);
        cf.addProperty("strict", false);
        tools.add(cf);

        JsonObject pl = new JsonObject();
        pl.addProperty("type", "function");
        pl.addProperty("name", "pixel_place");
        pl.addProperty("description",
                "像素画最后一步：把已经 confirm_plan 确认过的方案铺进世界（flat=平着铺地面 x/z 平面，wall=竖着铺墙面 x/y 平面）。"
                        + "只铺已确认的方案；未确认的方案会被拒绝。按请求者权限执行，没权限会被游戏拒绝。");
        JsonObject plParams = new JsonObject();
        plParams.addProperty("type", "object");
        JsonObject plProps = new JsonObject();
        JsonObject plId = new JsonObject();
        plId.addProperty("type", "string");
        plId.addProperty("description", "pixel_plan 返回的 plan_id");
        plProps.add("plan_id", plId);
        JsonObject plCoord = new JsonObject();
        plCoord.addProperty("type", "integer");
        plCoord.addProperty("description", "起点坐标：flat=地面角落；wall=墙面左下角");
        plProps.add("x", plCoord);
        plProps.add("y", plCoord);
        plProps.add("z", plCoord);
        JsonObject plOrient = new JsonObject();
        plOrient.addProperty("type", "string");
        JsonArray plOrientEnum = new JsonArray();
        plOrientEnum.add("flat");
        plOrientEnum.add("wall");
        plOrient.add("enum", plOrientEnum);
        plOrient.addProperty("description", "flat=平着画（默认）；wall=竖着画");
        plProps.add("orientation", plOrient);
        plParams.add("properties", plProps);
        JsonArray plRequired = new JsonArray();
        plRequired.add("plan_id");
        plRequired.add("x");
        plRequired.add("y");
        plRequired.add("z");
        plParams.add("required", plRequired);
        pl.add("parameters", plParams);
        pl.addProperty("strict", false);
        tools.add(pl);

        JsonObject ed = new JsonObject();
        ed.addProperty("type", "function");
        ed.addProperty("name", "edit_image");
        ed.addProperty("description",
                "本地编辑图片（裁剪/放大，不需要额外模型）：给图片直链或上一张 image_id，region=head（默认，裁头部特写）/upper（上半身）/full（原图）"
                        + "或自定义 x,y,w,h（0~100 百分比），target_width 默认 512。返回新的 image_id，供 pixel_plan 使用。"
                        + "搜不到高清头像/特写时，用它对全身立绘裁头部再画。");
        JsonObject edParams = new JsonObject();
        edParams.addProperty("type", "object");
        JsonObject edProps = new JsonObject();
        JsonObject edUrl = new JsonObject();
        edUrl.addProperty("type", "string");
        edUrl.addProperty("description", "图片直链（http/https）；与 image_id 至少给一个");
        edProps.add("image_url", edUrl);
        JsonObject edId = new JsonObject();
        edId.addProperty("type", "string");
        edId.addProperty("description", "上一张 edit_image 返回的 image_id；给了就不下载图片");
        edProps.add("image_id", edId);
        JsonObject edRegion = new JsonObject();
        edRegion.addProperty("type", "string");
        edRegion.addProperty("description", "head（默认，裁头部）/ upper / full / x,y,w,h（百分比）");
        edProps.add("region", edRegion);
        JsonObject edWidth = new JsonObject();
        edWidth.addProperty("type", "integer");
        edWidth.addProperty("description", "编辑后目标宽度（默认 512，最大 1024）");
        edProps.add("target_width", edWidth);
        edParams.add("properties", edProps);
        JsonArray edRequired = new JsonArray();
        edParams.add("required", edRequired);
        ed.add("parameters", edParams);
        ed.addProperty("strict", false);
        tools.add(ed);

        boolean hasVision = (config.visionApiKey != null && !config.visionApiKey.isBlank())
                || (config.qwenApiKey != null && !config.qwenApiKey.isBlank());
        boolean hasQwen = config.qwenApiKey != null && !config.qwenApiKey.isBlank();
        boolean hasImageGen = hasQwen
                || (config.visionApiKey != null && !config.visionApiKey.isBlank());
        if (hasVision) {
            JsonObject vs = new JsonObject();
            vs.addProperty("type", "function");
            vs.addProperty("name", "see_image");
            vs.addProperty("description",
                    "用免费视觉模型（默认智谱 GLM-4.6V-Flash，可配置）识别一张图片（通过直链）。"
                            + "拿不准搜到的图/玩家给的图内容对不对时，先调用它看一眼再决定画不画；"
                            + "也可以让玩家发图片直链来识别角色、检查画得对不对。"
                            + "同一张图最多验证一次（结果会缓存 15 分钟）；429 繁忙时不要立刻重试同一张图，可以稍等或先按图源判断。");
            JsonObject vsParams = new JsonObject();
            vsParams.addProperty("type", "object");
            JsonObject vsProps = new JsonObject();
            JsonObject vsUrl = new JsonObject();
            vsUrl.addProperty("type", "string");
            vsUrl.addProperty("description", "图片直链（http/https）");
            vsProps.add("image_url", vsUrl);
            JsonObject vsQ = new JsonObject();
            vsQ.addProperty("type", "string");
            vsQ.addProperty("description", "要问的问题，如「这张图是不是月下誓约·予爱以心？」；不填则让模型描述图片");
            vsProps.add("question", vsQ);
            vsParams.add("properties", vsProps);
            JsonArray vsRequired = new JsonArray();
            vsRequired.add("image_url");
            vsParams.add("required", vsRequired);
            vs.add("parameters", vsParams);
            vs.addProperty("strict", false);
            tools.add(vs);
        }

        if (hasImageGen) {
            JsonObject ig = new JsonObject();
            ig.addProperty("type", "function");
            ig.addProperty("name", "generate_image");
            ig.addProperty("description",
                    "生成图片：默认用免费智谱 CogView-3-Flash（不花钱）；免费失败不会自动花钱，只有玩家明确要求用千问/付费生图时才带 use_paid=true 调用千问（qwen-image-2.0，每张约 0.2 元）。"
                            + "根据提示词生成一张图，然后自动转成 Minecraft 像素画并铺好方块。"
                            + "搜不到合适的图、玩家要的角色没有现成图、或玩家明确要你“画一个/生成一个”时用；"
                            + "提示词写清楚角色名、特征、姿势、衣服颜色、背景和风格（二次元立绘/pixel art 等）。");
            JsonObject igParams = new JsonObject();
            igParams.addProperty("type", "object");
            JsonObject igProps = new JsonObject();
            JsonObject igPrompt = new JsonObject();
            igPrompt.addProperty("type", "string");
            igPrompt.addProperty("description", "生图提示词，越具体越好");
            igProps.add("prompt", igPrompt);
            JsonObject igCoord = new JsonObject();
            igCoord.addProperty("type", "integer");
            igCoord.addProperty("description", "起点坐标：flat=地面角落；wall=墙面左下角");
            igProps.add("x", igCoord);
            igProps.add("y", igCoord);
            igProps.add("z", igCoord);
            JsonObject igOrient = new JsonObject();
            igOrient.addProperty("type", "string");
            JsonArray igOrientEnum = new JsonArray();
            igOrientEnum.add("flat");
            igOrientEnum.add("wall");
            igOrient.add("enum", igOrientEnum);
            igOrient.addProperty("description", "flat=平着画（默认）；wall=竖着画");
            igProps.add("orientation", igOrient);
            JsonObject igWidth = new JsonObject();
            igWidth.addProperty("type", "integer");
            igWidth.addProperty("description", "像素宽（8~96，默认 48）");
            igProps.add("width", igWidth);
            JsonObject igPalette = new JsonObject();
            igPalette.addProperty("type", "string");
            JsonArray igPalEnum = new JsonArray();
            igPalEnum.add("concrete");
            igPalEnum.add("wool");
            igPalEnum.add("terracotta");
            igPalEnum.add("auto");
            igPalette.add("enum", igPalEnum);
            igPalette.addProperty("description", "颜色方块：concrete（默认）/wool/terracotta/auto");
            igProps.add("palette", igPalette);
            JsonObject igSize = new JsonObject();
            igSize.addProperty("type", "string");
            igSize.addProperty("description", "生图尺寸，如 1024*1024；不填用配置默认");
            igProps.add("size", igSize);
            JsonObject igPaid = new JsonObject();
            igPaid.addProperty("type", "boolean");
            igPaid.addProperty("description", "玩家明确要求用千问/付费生图时才填 true；默认 false 用免费 CogView，免费失败也不会自动花钱");
            igProps.add("use_paid", igPaid);
            igParams.add("properties", igProps);
            JsonArray igRequired = new JsonArray();
            igRequired.add("prompt");
            igRequired.add("x");
            igRequired.add("y");
            igRequired.add("z");
            igParams.add("required", igRequired);
            ig.add("parameters", igParams);
            ig.addProperty("strict", false);
            tools.add(ig);
        }

        JsonObject ar = new JsonObject();
        ar.addProperty("type", "function");
        ar.addProperty("name", "read_area");
        ar.addProperty("description",
                "读取 Minecraft 服务器世界里某个长方体区域内的方块，返回方块列表或单层俯视图。"
                        + "用来查看地形、确认建造位置、检查已有建筑。建造前不确定周围情况时先调用它看一眼。"
                        + "mode=list 返回非空气方块坐标和 ID；mode=map 返回单层俯视图（要求 y1==y2）。"
                        + "一次最多读取 8000 个方块（如 20x20x20），区域太大或未加载会提示缩小/靠近。");
        JsonObject arParams = new JsonObject();
        arParams.addProperty("type", "object");
        JsonObject arProps = new JsonObject();
        JsonObject coord = new JsonObject();
        coord.addProperty("type", "integer");
        coord.addProperty("description", "方块坐标（含边界），六个值组成长方体两个对角点");
        arProps.add("x1", coord);
        arProps.add("y1", coord);
        arProps.add("z1", coord);
        arProps.add("x2", coord);
        arProps.add("y2", coord);
        arProps.add("z2", coord);
        JsonObject mode = new JsonObject();
        mode.addProperty("type", "string");
        JsonArray modeEnum = new JsonArray();
        modeEnum.add("list");
        modeEnum.add("map");
        mode.add("enum", modeEnum);
        mode.addProperty("description", "list=列出非空气方块（默认）；map=单层俯视图（要求 y1==y2）");
        arProps.add("mode", mode);
        JsonObject world = new JsonObject();
        world.addProperty("type", "string");
        world.addProperty("description", "维度 ID，如 minecraft:overworld / minecraft:the_nether；不填则读请求者当前世界");
        arProps.add("world", world);
        arParams.add("properties", arProps);
        JsonArray arRequired = new JsonArray();
        arRequired.add("x1");
        arRequired.add("y1");
        arRequired.add("z1");
        arRequired.add("x2");
        arRequired.add("y2");
        arRequired.add("z2");
        arParams.add("required", arRequired);
        ar.add("parameters", arParams);
        ar.addProperty("strict", false);
        tools.add(ar);
        return tools;
    }

    private record AreaArgs(int x1, int y1, int z1, int x2, int y2, int z2, String mode, String world) {
    }

    private record SeeArgs(String imageUrl, String question) {
    }

    private record GenArgs(String prompt, String size, boolean usePaid, int x, int y, int z, String orientation, int width, String palette) {
    }

    private record PlanArgs(String query, String imageUrl, String imageId, int width, String palette) {
    }

    private record PlaceArgs(String planId, int x, int y, int z, String orientation) {
    }

    private record EditArgs(String imageId, String imageUrl, String region, int targetWidth) {
    }

    private static AreaArgs parseAreaArgs(String arguments) {
        JsonObject args = JsonParser.parseString(arguments).getAsJsonObject();
        int x1 = args.get("x1").getAsInt();
        int y1 = args.get("y1").getAsInt();
        int z1 = args.get("z1").getAsInt();
        int x2 = args.get("x2").getAsInt();
        int y2 = args.get("y2").getAsInt();
        int z2 = args.get("z2").getAsInt();
        String mode = args.has("mode") && !args.get("mode").isJsonNull()
                ? args.get("mode").getAsString().trim().toLowerCase()
                : "list";
        String world = args.has("world") && !args.get("world").isJsonNull()
                ? args.get("world").getAsString().trim()
                : null;
        return new AreaArgs(x1, y1, z1, x2, y2, z2, mode, world);
    }

    private static SeeArgs parseSeeArgs(String arguments) {
        JsonObject args = JsonParser.parseString(arguments).getAsJsonObject();
        String imageUrl = args.get("image_url").getAsString().trim();
        String question = args.has("question") && !args.get("question").isJsonNull()
                ? args.get("question").getAsString().trim()
                : "";
        return new SeeArgs(imageUrl, question);
    }

    private static GenArgs parseGenArgs(String arguments) {
        JsonObject args = JsonParser.parseString(arguments).getAsJsonObject();
        String prompt = args.get("prompt").getAsString().trim();
        String size = args.has("size") && !args.get("size").isJsonNull()
                ? args.get("size").getAsString().trim()
                : "";
        int x = args.get("x").getAsInt();
        int y = args.get("y").getAsInt();
        int z = args.get("z").getAsInt();
        String orientation = args.has("orientation") && !args.get("orientation").isJsonNull()
                ? args.get("orientation").getAsString().trim().toLowerCase()
                : "flat";
        int width = args.has("width") && !args.get("width").isJsonNull()
                ? args.get("width").getAsInt()
                : 0;
        String palette = args.has("palette") && !args.get("palette").isJsonNull()
                ? args.get("palette").getAsString().trim().toLowerCase()
                : "";
        boolean usePaid = args.has("use_paid") && !args.get("use_paid").isJsonNull()
                && args.get("use_paid").getAsBoolean();
        return new GenArgs(prompt, size, usePaid, x, y, z, orientation, width, palette);
    }

    private static PlanArgs parsePlanArgs(String arguments) {
        JsonObject args = JsonParser.parseString(arguments).getAsJsonObject();
        return new PlanArgs(
                str(args, "query"),
                str(args, "image_url"),
                str(args, "image_id"),
                args.has("width") && !args.get("width").isJsonNull() ? args.get("width").getAsInt() : 0,
                args.has("palette") && !args.get("palette").isJsonNull()
                        ? args.get("palette").getAsString().trim().toLowerCase()
                        : "");
    }

    private static PlaceArgs parsePlaceArgs(String arguments) {
        JsonObject args = JsonParser.parseString(arguments).getAsJsonObject();
        return new PlaceArgs(
                args.get("plan_id").getAsString().trim(),
                args.get("x").getAsInt(),
                args.get("y").getAsInt(),
                args.get("z").getAsInt(),
                args.has("orientation") && !args.get("orientation").isJsonNull()
                        ? args.get("orientation").getAsString().trim().toLowerCase()
                        : "flat");
    }

    private static EditArgs parseEditArgs(String arguments) {
        JsonObject args = JsonParser.parseString(arguments).getAsJsonObject();
        return new EditArgs(
                str(args, "image_id"),
                str(args, "image_url"),
                str(args, "region"),
                args.has("target_width") && !args.get("target_width").isJsonNull()
                        ? args.get("target_width").getAsInt()
                        : 0);
    }

    private static SurvivalTools.MaterialReq parseMaterialReq(String arguments) {
        JsonObject args = JsonParser.parseString(arguments).getAsJsonObject();
        List<SurvivalTools.MaterialItem> items = new ArrayList<>();
        if (args.has("items") && args.get("items").isJsonArray()) {
            for (JsonElement e : args.getAsJsonArray("items")) {
                JsonObject o = e.getAsJsonObject();
                String item = str(o, "item");
                int count = o.has("count") && !o.get("count").isJsonNull() ? o.get("count").getAsInt() : 0;
                if (!item.isEmpty() && count > 0) {
                    items.add(new SurvivalTools.MaterialItem(item, count));
                }
            }
        }
        String planId = str(args, "plan_id");
        List<String> commands = new ArrayList<>();
        if (args.has("commands") && args.get("commands").isJsonArray()) {
            for (JsonElement e : args.getAsJsonArray("commands")) {
                if (e.isJsonPrimitive()) {
                    String s = e.getAsString().trim();
                    if (!s.isEmpty()) {
                        commands.add(s);
                    }
                }
            }
        }
        int x = args.has("chest_x") && !args.get("chest_x").isJsonNull() ? args.get("chest_x").getAsInt() : 0;
        int y = args.has("chest_y") && !args.get("chest_y").isJsonNull() ? args.get("chest_y").getAsInt() : 0;
        int z = args.has("chest_z") && !args.get("chest_z").isJsonNull() ? args.get("chest_z").getAsInt() : 0;
        return new SurvivalTools.MaterialReq(items, planId, commands, x, y, z);
    }

    private static int[] parseXyz(String arguments) {
        JsonObject args = JsonParser.parseString(arguments).getAsJsonObject();
        return new int[]{args.get("x").getAsInt(), args.get("y").getAsInt(), args.get("z").getAsInt()};
    }

    private static int[] parseOptionalXyz(String arguments) {
        JsonObject args = JsonParser.parseString(arguments).getAsJsonObject();
        if (!args.has("x") || !args.has("y") || !args.has("z")
                || args.get("x").isJsonNull() || args.get("y").isJsonNull() || args.get("z").isJsonNull()) {
            return null;
        }
        return new int[]{args.get("x").getAsInt(), args.get("y").getAsInt(), args.get("z").getAsInt()};
    }

    private static Map<String, String> parseSubstitutions(String arguments) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        JsonObject args = JsonParser.parseString(arguments).getAsJsonObject();
        if (args.has("substitutions") && args.get("substitutions").isJsonObject()) {
            JsonObject subs = args.getAsJsonObject("substitutions");
            for (Map.Entry<String, JsonElement> e : subs.entrySet()) {
                if (e.getValue().isJsonPrimitive()) {
                    String v = e.getValue().getAsString().trim();
                    if (!v.isEmpty()) {
                        out.put(e.getKey().trim(), v);
                    }
                }
            }
        }
        return out;
    }

    private static String parseRequiredString(String arguments, String key) {
        JsonObject args = JsonParser.parseString(arguments).getAsJsonObject();
        if (!args.has(key) || args.get(key).isJsonNull()) {
            throw new IllegalArgumentException("缺少 " + key);
        }
        return args.get(key).getAsString().trim();
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString().trim() : "";
    }

    private static String extractAssistantText(JsonArray output) {
        for (JsonElement e : output) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("type") && "message".equals(o.get("type").getAsString())
                    && o.has("role") && "assistant".equals(o.get("role").getAsString())
                    && o.has("content")) {
                for (JsonElement c : o.getAsJsonArray("content")) {
                    JsonObject co = c.getAsJsonObject();
                    if (co.has("type")
                            && (co.get("type").getAsString().equals("output_text")
                            || co.get("type").getAsString().equals("text"))
                            && co.has("text")) {
                        return co.get("text").getAsString();
                    }
                }
            }
        }
        return "";
    }

    private static String parseCommand(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return "";
        }
        try {
            JsonObject args = JsonParser.parseString(arguments).getAsJsonObject();
            if (args.has("command") && !args.get("command").isJsonNull()) {
                return args.get("command").getAsString();
            }
        } catch (Exception ignored) {
            // 参数不是合法 JSON 时，直接把原文当指令
        }
        return arguments.trim();
    }

    private static String parseKeyword(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return "";
        }
        try {
            JsonObject args = JsonParser.parseString(arguments).getAsJsonObject();
            if (args.has("keyword") && !args.get("keyword").isJsonNull()) {
                return args.get("keyword").getAsString();
            }
        } catch (Exception ignored) {
            // 参数不是合法 JSON 时，直接把原文当关键词
        }
        return arguments.trim();
    }

    private static String readFully(InputStream in) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line).append('\n');
            }
            return sb.toString();
        }
    }

    private static String apiErrorMessage(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            if (root.has("error") && root.get("error").isJsonObject()) {
                JsonObject err = root.getAsJsonObject("error");
                if (err.has("message") && !err.get("message").isJsonNull()) {
                    return err.get("message").getAsString();
                }
            }
        } catch (Exception ignored) {
            // 不是 JSON 就直接返回原文
        }
        return body;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
