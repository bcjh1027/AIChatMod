import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

public class LookupLoopTest {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public static void main(String[] args) throws Exception {
        Path config = Path.of(args.length > 0 ? args[0] : "config/aichat.json");
        JsonObject cfg = JsonParser.parseString(Files.readString(config, StandardCharsets.UTF_8)).getAsJsonObject();
        String key = cfg.get("apiKey").getAsString();
        String base = "https://api.deepseek.com/responses";

        JsonArray input = new JsonArray();
        input.add(message("system",
                "你是MC服务器里的AI伙伴。玩家会要求你给物品。你可以用 lookup_item 查物品 ID，用 execute_command 执行指令。给物品前先查准确 ID，不要瞎猜。"));
        input.add(message("user", "给我一条无尽裤子（护腿）"));

        for (int round = 1; round <= 4; round++) {
            JsonObject body = body(input);
            System.out.println("=== ROUND " + round + " ===");
            JsonObject resp = streamPost(base, key, body);
            System.out.println("status=" + resp.get("status").getAsString());
            JsonArray calls = calls(resp);
            System.out.println("calls=" + calls);
            if (calls.isEmpty()) {
                System.out.println("text=" + assistantText(resp));
                break;
            }
            JsonArray out = resp.getAsJsonArray("output");
            JsonArray input2 = new JsonArray();
            for (JsonElement e : input) input2.add(e);
            for (JsonElement e : out) input2.add(e);
            for (JsonElement e : calls) {
                JsonObject call = e.getAsJsonObject();
                String callId = call.get("call_id").getAsString();
                String name = call.has("name") ? call.get("name").getAsString() : "execute_command";
                JsonObject fo = new JsonObject();
                fo.addProperty("type", "function_call_output");
                fo.addProperty("call_id", callId);
                if ("lookup_item".equals(name)) {
                    fo.addProperty("output", "找到 2 个匹配物品：\navaritia:infinity_pants\nminecraft:leather_leggings");
                } else {
                    fo.addProperty("output", "指令执行成功：" + call.get("arguments").getAsString());
                }
                input2.add(fo);
            }
            input = input2;
        }
    }

    private static JsonObject body(JsonArray input) {
        JsonObject body = new JsonObject();
        body.addProperty("model", "deepseek-v4-flash");
        body.add("input", input);
        JsonArray tools = new JsonArray();
        JsonObject fn = new JsonObject();
        fn.addProperty("type", "function");
        fn.addProperty("name", "execute_command");
        fn.addProperty("description",
                "在 Minecraft 服务器执行一条指令。命令会以请求玩家的权限执行。如果不知道物品 ID，先调用 lookup_item 搜索。");
        JsonObject params = new JsonObject();
        params.addProperty("type", "object");
        JsonObject props = new JsonObject();
        JsonObject cmd = new JsonObject();
        cmd.addProperty("type", "string");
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

        JsonObject lk = new JsonObject();
        lk.addProperty("type", "function");
        lk.addProperty("name", "lookup_item");
        lk.addProperty("description",
                "在服务器物品注册表里按关键词搜索 Minecraft 物品 ID。玩家要你给物品、或指令因物品不存在而失败时，先调用这个工具找到准确 ID。");
        JsonObject lkParams = new JsonObject();
        lkParams.addProperty("type", "object");
        JsonObject lkProps = new JsonObject();
        JsonObject keyword = new JsonObject();
        keyword.addProperty("type", "string");
        lkProps.add("keyword", keyword);
        lkParams.add("properties", lkProps);
        JsonArray lkRequired = new JsonArray();
        lkRequired.add("keyword");
        lkParams.add("required", lkRequired);
        lk.add("parameters", lkParams);
        lk.addProperty("strict", false);
        tools.add(lk);

        body.add("tools", tools);
        body.addProperty("tool_choice", "auto");
        body.addProperty("max_output_tokens", 4096);
        body.addProperty("stream", true);
        return body;
    }

    private static JsonObject streamPost(String url, String key, JsonObject body) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(90))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
        HttpResponse<InputStream> response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() / 100 != 2) {
            BufferedReader er = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
            StringBuilder eb = new StringBuilder();
            String l;
            while ((l = er.readLine()) != null) eb.append(l).append('\n');
            er.close();
            JsonObject err = new JsonObject();
            err.addProperty("status", "HTTP " + response.statusCode());
            err.addProperty("body", eb.toString());
            return err;
        }
        BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
        JsonObject finalResponse = null;
        String line;
        while ((line = reader.readLine()) != null) {
            if (!line.startsWith("data:")) continue;
            String data = line.substring(5).trim();
            if (data.isEmpty() || "[DONE]".equals(data)) continue;
            JsonObject evt = JsonParser.parseString(data).getAsJsonObject();
            if (evt.has("type") && evt.get("type").getAsString().equals("response.completed")) {
                finalResponse = evt.getAsJsonObject("response");
            }
        }
        reader.close();
        if (finalResponse == null) {
            JsonObject err = new JsonObject();
            err.addProperty("status", "STREAM_ENDED_WITHOUT_COMPLETED");
            return err;
        }
        return finalResponse;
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

    private static JsonArray calls(JsonObject resp) {
        JsonArray out = new JsonArray();
        if (!resp.has("output")) return out;
        for (JsonElement e : resp.getAsJsonArray("output")) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("type") && o.get("type").getAsString().equals("function_call")
                    && o.has("status") && o.get("status").getAsString().equals("completed")) {
                out.add(o);
            }
        }
        return out;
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
                    if (co.has("type") && co.get("type").getAsString().equals("output_text") && co.has("text")) {
                        return co.get("text").getAsString();
                    }
                }
            }
        }
        return "";
    }
}
