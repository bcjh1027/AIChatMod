package com.example.aichat.chat;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

public class QwenService {

    private static final Map<String, CachedVision> VISION_CACHE = new LinkedHashMap<>(128, 0.75f, true);
    private static final long VISION_CACHE_TTL_MS = 15 * 60 * 1000L;
    private static final long VISION_MIN_INTERVAL_MS = 10 * 1000L;
    private static final Object VISION_LOCK = new Object();
    private static volatile long lastVisionCall = 0L;

    private record CachedVision(String answer, long expiresAt) {
    }

    private QwenService() {
    }

    /** Qwen 识图：把图片直链发给多模态模型，返回文字描述/回答。 */
    public static String seeImage(String baseUrl, String apiKey, String model, String imageUrl, String question)
            throws IOException, InterruptedException {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IOException("Qwen API Key 未配置");
        }
        String urlEncoded = encodeNonAscii(imageUrl);
        String q = question == null || question.isBlank() ? "描述图片" : question.trim();
        // 同一张图 15 分钟内只调一次模型：问题措辞不同（如“是不是刻律德拉”vs“刻律德菈”）也能命中缓存，
        // 避免日志里那种同一张图 3 分钟内被识图两次的浪费
        String cacheKey = model + "|" + urlEncoded;
        synchronized (VISION_LOCK) {
            CachedVision cv = VISION_CACHE.get(cacheKey);
            if (cv != null && cv.expiresAt() > System.currentTimeMillis()) {
                return "(缓存识图结果) " + cv.answer();
            }
            // 免费模型限流很严：两次识图之间至少隔 10 秒，避免连续 429
            long wait = lastVisionCall + VISION_MIN_INTERVAL_MS - System.currentTimeMillis();
            if (wait > 0) {
                Thread.sleep(wait);
            }
            lastVisionCall = System.currentTimeMillis();
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("model", model);
        JsonArray messages = new JsonArray();
        JsonObject user = new JsonObject();
        user.addProperty("role", "user");
        JsonArray content = new JsonArray();
        JsonObject img = new JsonObject();
        img.addProperty("type", "image_url");
        JsonObject iu = new JsonObject();
        iu.addProperty("url", urlEncoded);
        img.add("image_url", iu);
        content.add(img);
        JsonObject txt = new JsonObject();
        txt.addProperty("type", "text");
        txt.addProperty("text", (question == null || question.isBlank())
                ? "这张图里是什么？请简短描述主体、人物特征、衣服颜色和画面内容。"
                : question);
        content.add(txt);
        user.add("content", content);
        messages.add(user);
        payload.add("messages", messages);
        payload.addProperty("temperature", 0.3);

        String body = postJson(endpoint(baseUrl, "/chat/completions"), apiKey, payload.toString(), 60);
        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
        if (root.has("error") && !root.get("error").isJsonNull()) {
            throw new IOException("Qwen 识图 API 错误：" + truncate(root.get("error").toString(), 300));
        }
        JsonArray choices = root.has("choices") ? root.getAsJsonArray("choices") : new JsonArray();
        if (choices.isEmpty()) {
            throw new IOException("Qwen 识图没有返回内容");
        }
        JsonElement contentEl = choices.get(0).getAsJsonObject()
                .getAsJsonObject("message")
                .get("content");
        if (contentEl == null || contentEl.isJsonNull()) {
            throw new IOException("Qwen 识图返回内容为空");
        }
        String answer;
        if (contentEl.isJsonPrimitive()) {
            answer = contentEl.getAsString().trim();
        } else if (contentEl.isJsonArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonElement e : contentEl.getAsJsonArray()) {
                JsonObject o = e.getAsJsonObject();
                if (o.has("text") && !o.get("text").isJsonNull()) {
                    sb.append(o.get("text").getAsString());
                }
            }
            String s = sb.toString().trim();
            if (!s.isEmpty()) {
                answer = s;
            } else {
                throw new IOException("Qwen 识图返回格式不认识：" + truncate(contentEl.toString(), 200));
            }
        } else {
            throw new IOException("Qwen 识图返回格式不认识：" + truncate(contentEl.toString(), 200));
        }
        synchronized (VISION_LOCK) {
            VISION_CACHE.put(cacheKey, new CachedVision(answer, System.currentTimeMillis() + VISION_CACHE_TTL_MS));
            if (VISION_CACHE.size() > 100) {
                var it = VISION_CACHE.entrySet().iterator();
                while (VISION_CACHE.size() > 80 && it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
        }
        return answer;
    }

    /** Qwen 生图：文生图，返回 BufferedImage（走 b64_json 或 url）。 */
    public static BufferedImage generateImage(String baseUrl, String apiKey, String model, String prompt, String size)
            throws IOException, InterruptedException {
        if (apiKey == null || apiKey.isBlank()) {
            throw new IOException("Qwen API Key 未配置");
        }
        JsonObject payload = new JsonObject();
        payload.addProperty("model", model);
        payload.addProperty("prompt", prompt);
        if (size != null && !size.isBlank()) {
            payload.addProperty("size", size.trim());
        }
        payload.addProperty("n", 1);

        String body = postJson(endpoint(baseUrl, "/images/generations"), apiKey, payload.toString(), 120);
        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
        if (root.has("error") && !root.get("error").isJsonNull()) {
            throw new IOException("生图 API 错误：" + truncate(root.get("error").toString(), 300));
        }
        JsonArray data = root.has("data") ? root.getAsJsonArray("data") : new JsonArray();
        if (data.isEmpty()) {
            throw new IOException("生图没有返回图片");
        }
        JsonObject item = data.get(0).getAsJsonObject();
        if (item.has("b64_json") && !item.get("b64_json").isJsonNull()) {
            byte[] bytes = Base64.getDecoder().decode(item.get("b64_json").getAsString());
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
            if (img == null) {
                throw new IOException("生图返回的图片无法解码");
            }
            return img;
        }
        if (item.has("url") && !item.get("url").isJsonNull()) {
            BufferedImage img = PixelArtService.fetchImage(item.get("url").getAsString());
            if (img == null) {
                throw new IOException("生图返回的图片 URL 下载失败");
            }
            return img;
        }
        throw new IOException("生图返回格式不认识：" + truncate(item.toString(), 200));
    }

    private static String postJson(String url, String apiKey, String json, int timeoutSeconds)
            throws IOException, InterruptedException {
        int attempts = 4;
        for (int i = 1; i <= attempts; i++) {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 == 2) {
                return response.body();
            }
            // 免费模型限流（429）/服务器繁忙（5xx）时重试，最多 4 次（3s/6s/9s 退避）
            if ((response.statusCode() == 429 || response.statusCode() >= 500) && i < attempts) {
                Thread.sleep(3000L * i);
                continue;
            }
            throw new IOException("HTTP " + response.statusCode() + ": " + truncate(apiError(response.body()), 300));
        }
        throw new IOException("HTTP 请求失败");
    }

    /** 把 URL 里的非 ASCII 字符（如中文文件名）编码成 %XX，避免视觉接口解析失败。 */
    private static String encodeNonAscii(String url) {
        if (url == null) {
            return "";
        }
        boolean need = false;
        for (int i = 0; i < url.length(); i++) {
            if (url.charAt(i) >= 0x80) {
                need = true;
                break;
            }
        }
        if (!need) {
            return url;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c < 0x80) {
                sb.append(c);
            } else {
                byte[] b = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                for (byte x : b) {
                    sb.append('%')
                            .append(Character.toUpperCase(Character.forDigit((x >> 4) & 0xF, 16)))
                            .append(Character.toUpperCase(Character.forDigit(x & 0xF, 16)));
                }
            }
        }
        return sb.toString();
    }

    private static String endpoint(String baseUrl, String path) {
        String b = baseUrl == null ? "" : baseUrl.trim();
        if (b.isEmpty()) {
            return "https://dashscope.aliyuncs.com/compatible-mode/v1" + path;
        }
        if (b.endsWith("/")) {
            b = b.substring(0, b.length() - 1);
        }
        if (b.endsWith(path)) {
            return b;
        }
        if (b.endsWith("/chat/completions") && "/images/generations".equals(path)) {
            return b.substring(0, b.length() - "/chat/completions".length()) + path;
        }
        return b + path;
    }

    private static String apiError(String body) {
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
            // 不是 JSON 就返回原文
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
