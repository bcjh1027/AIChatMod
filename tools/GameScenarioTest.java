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

public class GameScenarioTest {

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public static void main(String[] args) throws Exception {
        Path config = Path.of(args.length > 0 ? args[0] : "config/aichat.json");
        JsonObject cfg = JsonParser.parseString(Files.readString(config, StandardCharsets.UTF_8)).getAsJsonObject();
        String key = cfg.get("apiKey").getAsString();
        String base = "https://api.deepseek.com/responses";

        String system = cfg.get("systemPrompt").getAsString()
                + "\n\n[当前人设] " + cfg.get("persona").getAsString()
                + "\n[当前名字] " + cfg.get("botName").getAsString()
                + "\n[触发口令] @" + cfg.get("botName").getAsString();

        JsonArray input = new JsonArray();
        input.add(message("system", system));
        input.add(message("user", "玩家A：给我个无尽套（当前坐标 0 64 0，世界 minecraft:overworld）"));

        JsonObject body = body(input, false, 4096);
        body.addProperty("stream", true);
        System.out.println("=== ROUND 1 ===");
        JsonObject r1 = streamPost(base, key, body);
        System.out.println("status=" + r1.get("status").getAsString());
        System.out.println("outputTypes=" + outputTypes(r1));
        JsonArray calls = calls(r1);
        System.out.println("calls=" + calls);
        if (!calls.isEmpty()) {
            JsonArray out = r1.getAsJsonArray("output");
            JsonArray input2 = new JsonArray();
            for (JsonElement e : input) input2.add(e);
            for (JsonElement e : out) input2.add(e);
            for (JsonElement e : calls) {
                String callId = e.getAsJsonObject().get("call_id").getAsString();
                JsonObject fo = new JsonObject();
                fo.addProperty("type", "function_call_output");
                fo.addProperty("call_id", callId);
                fo.addProperty("output", "指令执行成功");
                input2.add(fo);
            }
            JsonObject body2 = body(input2, false, 4096);
            body2.addProperty("stream", true);
            System.out.println();
            System.out.println("=== ROUND 2 (full output items + function_call_output) ===");
            JsonObject r2 = streamPost(base, key, body2);
            System.out.println("status=" + r2.get("status").getAsString());
            System.out.println("outputTypes=" + outputTypes(r2));
            System.out.println("text=" + assistantText(r2));
            if (!r2.has("output")) {
                System.out.println("RAW=" + GSON.toJson(r2));
            }
        }

        System.out.println();
        System.out.println("=== STREAM EVENT DUMP ===");
        JsonArray streamInput = new JsonArray();
        streamInput.add(message("system", "你是MC服务器里的AI伙伴，简短回复。"));
        streamInput.add(message("user", "1+1等于几？回答一个数字"));
        JsonObject streamBody = body(streamInput, false, 4096);
        streamBody.addProperty("stream", true);
        dumpStream(base, key, streamBody);
    }

    private static JsonObject body(JsonArray input, boolean webSearch, int maxTokens) {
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
        fn.addProperty("description",
                "在 Minecraft 服务器执行一条指令（如给物品、传送、建造、清怪、改时间等）。"
                        + "命令会以请求玩家的权限执行，权限不足会被游戏拒绝。只在玩家明确要求做某件事时调用。");
        JsonObject params = new JsonObject();
        params.addProperty("type", "object");
        JsonObject props = new JsonObject();
        JsonObject cmd = new JsonObject();
        cmd.addProperty("type", "string");
        cmd.addProperty("description", "完整 Minecraft 1.20.1 指令");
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

    private static JsonObject post(String url, String key, JsonObject body) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(90))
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
            err.addProperty("body", truncate(eb.toString(), 500));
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

    private static void dumpStream(String url, String key, JsonObject body) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(90))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + key)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
        HttpResponse<InputStream> response = HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
        System.out.println("HTTP=" + response.statusCode());
        BufferedReader reader = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
        String line;
        int count = 0;
        while ((line = reader.readLine()) != null) {
            if (line.startsWith("event:")) {
                System.out.println("EVENT " + line);
                count++;
            } else if (line.startsWith("data:")) {
                String data = line.substring(5).trim();
                if (count < 80) {
                    System.out.println("  DATA " + truncate(data, 160));
                }
                count++;
            }
            if (count > 120) {
                break;
            }
        }
        reader.close();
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

    private static JsonArray calls(JsonObject resp) {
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

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
