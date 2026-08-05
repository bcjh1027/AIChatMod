import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

public class ResponseApiTest {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public static void main(String[] args) throws Exception {
        Path config = Path.of(args.length > 0 ? args[0] : "config/aichat.json");
        JsonObject cfg = JsonParser.parseString(Files.readString(config, StandardCharsets.UTF_8)).getAsJsonObject();
        String key = cfg.get("apiKey").getAsString();

        String base = "https://api.deepseek.com/responses";

        System.out.println("=== TEST A: plain chat with web_search + function tools ===");
        JsonArray inputA = new JsonArray();
        inputA.add(message("system", "你是MC服务器里的AI伙伴，简短回复。"));
        inputA.add(message("user", "你好，简单说一句话就行"));
        JsonObject respA = post(base, key, buildBody(inputA, true, 300));
        System.out.println("status=" + respA.get("status").getAsString());
        System.out.println("outputTypes=" + outputTypes(respA));
        System.out.println("text=" + assistantText(respA));
        System.out.println("hasWebSearchCall=" + hasType(respA, "web_search_call"));

        System.out.println();
        System.out.println("=== TEST B: function call ===");
        JsonArray inputB = new JsonArray();
        inputB.add(message("system", "你是MC服务器里的AI伙伴。玩家会请你帮忙，你可以调用execute_command工具执行Minecraft指令。"));
        inputB.add(message("user", "给我一把钻石剑，坐标 100 64 100"));
        JsonObject respB = post(base, key, buildBody(inputB, false, 300));
        System.out.println("status=" + respB.get("status").getAsString());
        System.out.println("outputTypes=" + outputTypes(respB));
        System.out.println("text=" + assistantText(respB));
        JsonArray callsB = functionCalls(respB);
        System.out.println("functionCalls=" + callsB);
        if (callsB.isEmpty()) {
            System.out.println("RAW=" + GSON.toJson(respB));
            return;
        }

        JsonObject call = callsB.get(0).getAsJsonObject();
        String callId = call.get("call_id").getAsString();
        System.out.println("callId=" + callId);
        System.out.println("arguments=" + call.get("arguments"));

        // Variant 1: original input + function_call + function_call_output
        JsonArray inputB2 = new JsonArray();
        for (JsonElement e : inputB) inputB2.add(e);
        inputB2.add(call);
        inputB2.add(functionCallOutput(callId, "执行成功"));
        System.out.println();
        System.out.println("=== TEST B2: append function_call + function_call_output ===");
        JsonObject respB2 = post(base, key, buildBody(inputB2, false, 300));
        System.out.println("status=" + respB2.get("status").getAsString());
        System.out.println("outputTypes=" + outputTypes(respB2));
        System.out.println("text=" + assistantText(respB2));
        if (!respB2.has("output")) {
            System.out.println("RAW=" + GSON.toJson(respB2));
        }

        // Variant 2: only function_call_output (no function_call item)
        JsonArray inputB3 = new JsonArray();
        for (JsonElement e : inputB) inputB3.add(e);
        inputB3.add(functionCallOutput(callId, "执行成功"));
        System.out.println();
        System.out.println("=== TEST B3: append only function_call_output ===");
        JsonObject respB3 = post(base, key, buildBody(inputB3, false, 300));
        System.out.println("status=" + respB3.get("status").getAsString());
        System.out.println("outputTypes=" + outputTypes(respB3));
        System.out.println("text=" + assistantText(respB3));
        if (!respB3.has("output")) {
            System.out.println("RAW=" + GSON.toJson(respB3));
        }

        System.out.println();
        System.out.println("=== TEST C: forced web search ===");
        JsonArray inputC = new JsonArray();
        inputC.add(message("system", "你是MC服务器里的AI伙伴，玩家问你问题时可以上网搜索最新信息。"));
        inputC.add(message("user", "帮我搜索一下 Minecraft 1.21 的最新版本号，一句话告诉我"));
        JsonObject bodyC = buildBody(inputC, true, 2000);
        JsonArray wsTools = new JsonArray();
        JsonObject ws = new JsonObject();
        ws.addProperty("type", "web_search");
        wsTools.add(ws);
        bodyC.add("tools", wsTools);
        JsonObject wsChoice = new JsonObject();
        wsChoice.addProperty("type", "web_search");
        bodyC.add("tool_choice", wsChoice);
        JsonObject respC = post(base, key, bodyC);
        System.out.println("status=" + respC.get("status").getAsString());
        System.out.println("outputTypes=" + outputTypes(respC));
        System.out.println("text=" + assistantText(respC));
        if (!respC.has("output")) {
            System.out.println("RAW=" + GSON.toJson(respC));
        } else {
            System.out.println("incompleteDetails=" + (respC.has("incomplete_details") ? respC.get("incomplete_details") : "none"));
            JsonArray webCalls = webSearchCalls(respC);
            System.out.println("webSearchCalls=" + webCalls);
            if (!webCalls.isEmpty()) {
                System.out.println();
                System.out.println("=== TEST D: resubmit with web_search_call item ===");
                JsonArray inputD = new JsonArray();
                for (JsonElement e : inputC) inputD.add(e);
                for (JsonElement e : webCalls) inputD.add(e);
                JsonObject bodyD = buildBody(inputD, true, 2000);
                bodyD.add("tool_choice", wsChoice);
                JsonObject respD = post(base, key, bodyD);
                System.out.println("status=" + respD.get("status").getAsString());
                System.out.println("outputTypes=" + outputTypes(respD));
                System.out.println("text=" + assistantText(respD));
                System.out.println("incompleteDetails=" + (respD.has("incomplete_details") ? respD.get("incomplete_details") : "none"));
        if (!respD.has("output")) {
            System.out.println("RAW=" + GSON.toJson(respD));
        }

        System.out.println();
        System.out.println("=== TEST E: exact mod payload (from config) ===");
        String system = cfg.get("systemPrompt").getAsString()
                + "\n\n[当前人设] " + cfg.get("persona").getAsString()
                + "\n[当前名字] " + cfg.get("botName").getAsString()
                + "\n[触发口令] @" + cfg.get("botName").getAsString();
        JsonArray inputE = new JsonArray();
        inputE.add(message("system", system));
        inputE.add(message("user", "玩家A：回顾下聊天记录（当前坐标 0 64 0，世界 minecraft:overworld）"));
        JsonObject bodyE = new JsonObject();
        bodyE.addProperty("model", cfg.get("model").getAsString());
        bodyE.add("input", inputE);
        JsonArray toolsE = new JsonArray();
        JsonObject wsE = new JsonObject();
        wsE.addProperty("type", "web_search");
        toolsE.add(wsE);
        JsonObject fnE = new JsonObject();
        fnE.addProperty("type", "function");
        fnE.addProperty("name", "execute_command");
        fnE.addProperty("description",
                "在 Minecraft 服务器执行一条指令（如给物品、传送、建造、清怪、改时间等）。"
                        + "命令会以请求玩家的权限执行，权限不足会被游戏拒绝。只在玩家明确要求做某件事时调用。");
        JsonObject paramsE = new JsonObject();
        paramsE.addProperty("type", "object");
        JsonObject propsE = new JsonObject();
        JsonObject cmdE = new JsonObject();
        cmdE.addProperty("type", "string");
        cmdE.addProperty("description", "完整 Minecraft 1.20.1 指令，例如 /give @p diamond 64 或 /tp @p 0 100 0");
        propsE.add("command", cmdE);
        JsonObject reasonE = new JsonObject();
        reasonE.addProperty("type", "string");
        reasonE.addProperty("description", "为什么执行这条指令（可选）");
        propsE.add("reason", reasonE);
        paramsE.add("properties", propsE);
        JsonArray requiredE = new JsonArray();
        requiredE.add("command");
        paramsE.add("required", requiredE);
        fnE.add("parameters", paramsE);
        fnE.addProperty("strict", false);
        toolsE.add(fnE);
        bodyE.add("tools", toolsE);
        bodyE.addProperty("tool_choice", "auto");
        bodyE.addProperty("max_output_tokens", 4096);
        bodyE.addProperty("stream", false);
        HttpResponse<String> rawE = rawPost(base, key, bodyE);
        System.out.println("HTTP=" + rawE.statusCode());
        System.out.println("BODY=" + truncate(rawE.body(), 1200));
    }

        }
    }

    private static HttpResponse<String> rawPost(String url, String key, JsonObject body)
            throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static JsonObject message(String role, String text) {
        JsonObject item = new JsonObject();
        item.addProperty("type", "message");
        item.addProperty("role", role);
        JsonArray content = new JsonArray();
        JsonObject c = new JsonObject();
        c.addProperty("type", "input_text");
        c.addProperty("text", text);
        content.add(c);
        item.add("content", content);
        return item;
    }

    private static JsonObject functionCallOutput(String callId, String output) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "function_call_output");
        o.addProperty("call_id", callId);
        o.addProperty("output", output);
        return o;
    }

    private static JsonObject buildBody(JsonArray input, boolean webSearch, int maxTokens) {
        JsonObject body = new JsonObject();
        body.addProperty("model", "deepseek-v4-flash");
        body.add("input", input);
        JsonArray tools = new JsonArray();
        if (webSearch) {
            JsonObject ws = new JsonObject();
            ws.addProperty("type", "web_search");
            tools.add(ws);
        }
        JsonObject fn = new JsonObject();
        fn.addProperty("type", "function");
        fn.addProperty("name", "execute_command");
        fn.addProperty("description", "在Minecraft服务器执行一条指令，以请求者权限执行。");
        JsonObject params = new JsonObject();
        params.addProperty("type", "object");
        JsonObject props = new JsonObject();
        JsonObject cmd = new JsonObject();
        cmd.addProperty("type", "string");
        cmd.addProperty("description", "完整Minecraft指令，如 /give @p diamond 64");
        props.add("command", cmd);
        JsonObject reason = new JsonObject();
        reason.addProperty("type", "string");
        props.add("reason", reason);
        params.add("properties", props);
        JsonArray required = new JsonArray();
        required.add("command");
        params.add("required", required);
        fn.add("parameters", params);
        fn.addProperty("strict", false);
        tools.add(fn);
        body.add("tools", tools);
        body.addProperty("tool_choice", "auto");
        body.addProperty("max_output_tokens", maxTokens);
        body.addProperty("stream", false);
        return body;
    }

    private static JsonObject post(String url, String key, JsonObject body) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(60))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
        if (response.statusCode() / 100 != 2) {
            JsonObject err = new JsonObject();
            err.addProperty("status", "HTTP " + response.statusCode());
            err.add("body", root);
            return err;
        }
        return root;
    }

    private static String outputTypes(JsonObject resp) {
        if (!resp.has("output")) return "";
        StringBuilder sb = new StringBuilder();
        for (JsonElement e : resp.getAsJsonArray("output")) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("type")) sb.append(o.get("type").getAsString()).append(",");
        }
        return sb.toString();
    }

    private static boolean hasType(JsonObject resp, String type) {
        if (!resp.has("output")) return false;
        for (JsonElement e : resp.getAsJsonArray("output")) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("type") && o.get("type").getAsString().equals(type)) return true;
        }
        return false;
    }

    private static String assistantText(JsonObject resp) {
        if (!resp.has("output")) return "";
        for (JsonElement e : resp.getAsJsonArray("output")) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("type") && o.get("type").getAsString().equals("message")
                    && o.has("role") && o.get("role").getAsString().equals("assistant")
                    && o.has("content")) {
                for (JsonElement c : o.getAsJsonArray("content")) {
                    JsonObject co = c.getAsJsonObject();
                    if (co.has("type") && (co.get("type").getAsString().equals("output_text")
                            || co.get("type").getAsString().equals("text"))
                            && co.has("text")) {
                        return co.get("text").getAsString();
                    }
                }
            }
        }
        return "";
    }

    private static JsonArray functionCalls(JsonObject resp) {
        JsonArray out = new JsonArray();
        if (!resp.has("output")) return out;
        for (JsonElement e : resp.getAsJsonArray("output")) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("type") && o.get("type").getAsString().equals("function_call")) {
                out.add(o);
            }
        }
        return out;
    }

    private static JsonArray webSearchCalls(JsonObject resp) {
        JsonArray out = new JsonArray();
        if (!resp.has("output")) return out;
        for (JsonElement e : resp.getAsJsonArray("output")) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("type") && o.get("type").getAsString().equals("web_search_call")) {
                out.add(o);
            }
        }
        return out;
    }
}
