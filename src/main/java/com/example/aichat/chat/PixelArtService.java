package com.example.aichat.chat;

import com.google.gson.JsonElement;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class PixelArtService {

    private static final int MAX_SIZE = 96;
    private static final int MAX_AREA = 9216;
    private static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;
    private static final long STORE_TTL_MS = 15 * 60 * 1000L;
    private static final long SEARCH_CACHE_TTL_MS = 2 * 60 * 60 * 1000L;
    private static final int SEARCH_CACHE_MAX = 64;
    private static final long IMG_CACHE_TTL_MS = 30 * 60 * 1000L;
    private static final long IMG_CACHE_MAX_BYTES = 48L * 1024 * 1024L;
    private static final int SEARCH_POOL_SIZE = 4;
    private static final ExecutorService SEARCH_POOL = Executors.newFixedThreadPool(SEARCH_POOL_SIZE, r -> {
        Thread t = new Thread(r, "AIChat-Search");
        t.setDaemon(true);
        return t;
    });
    private static final Pattern BING_MURL = Pattern.compile("murl&quot;:&quot;(.*?)&quot;");
    private static final Pattern BING_MURL2 = Pattern.compile("murl\":\"(.*?)\"");
    private static final Map<String, StoredImage> IMAGE_STORE = new ConcurrentHashMap<>();
    private static final Map<String, StoredPlan> PLAN_STORE = new ConcurrentHashMap<>();
    private static final Map<String, SearchCacheEntry> SEARCH_CACHE = new LinkedHashMap<>(64, 0.75f, true);
    private static final Map<String, ImgCacheEntry> IMG_CACHE = new LinkedHashMap<>(32, 0.75f, true);
    private static long imgCacheBytes = 0;

    private record SearchCacheEntry(List<String> urls, long expiresAt) {
    }

    private record ImgCacheEntry(byte[] bytes, long expiresAt) {
    }

    private record StoredImage(BufferedImage img, String label, long expiresAt) {
    }

    private record StoredPlan(Result result, boolean confirmed, long expiresAt) {
    }

    private PixelArtService() {
    }

    public static class Result {
        public String error;
        public List<FillRun> runs = new ArrayList<>();
        public String summary = "";
        public String grid = "";
        public int blocks;
        public int width;
        public int height;
        public Map<String, Integer> counts = new LinkedHashMap<>();
    }

    public static class EditResult {
        public String error;
        public String imageId;
        public String label;
        public int width;
        public int height;
    }

    /** 一行内连续同色的一段：第 j 行，x 从 xStart 到 xEnd（含），都是 block。 */
    public record FillRun(int j, int xStart, int xEnd, String block) {
    }

    public static Result createPlan(String query, String imageUrl, int width, String paletteName) {
        return createPlan(query, imageUrl, null, width, paletteName);
    }

    public static Result createPlan(String query, String imageUrl, String imageId, int width, String paletteName) {
        Result r = new Result();
        String q = query == null ? "" : query.trim();
        String u = imageUrl == null ? "" : imageUrl.trim();

        BufferedImage img = null;
        String source = "";
        if (imageId != null && !imageId.isBlank()) {
            img = takeImage(imageId);
            if (img == null) {
                r.error = "图片ID无效或已过期（15 分钟），请重新 edit_image 或给图片直链";
                return r;
            }
            source = "编辑图(image_id=" + imageId + ")";
        } else if (!u.isEmpty()) {
            u = normalizeImageUrl(u);
            img = fetchImage(u);
            if (img == null) {
                r.error = "图片下载失败或格式不支持（支持 PNG/JPG/GIF/BMP），换个直链试试";
                return r;
            }
            source = u;
        } else {
            if (q.isEmpty()) {
                r.error = "需要 query（搜图关键词）或 image_url（图片直链）";
                return r;
            }
            List<String> urls = searchImageUrls(q);
            for (String cand : urls) {
                BufferedImage im = fetchImage(cand);
                if (im != null) {
                    img = im;
                    source = cand;
                    break;
                }
            }
            if (img == null) {
                r.error = "没搜到能用的图片（关键词：" + q + "），换个关键词，或直接给我图片直链";
                return r;
            }
        }

        return createPlanFromImage(img, source, width, paletteName);
    }

    /** 用已经拿到的图片生成像素画计划（生图 API 也走这里）。 */
    public static Result createPlanFromImage(BufferedImage img, String source, int width, String paletteName) {
        Result r = new Result();
        int w = width > 0 ? width : 48;
        w = Math.max(8, Math.min(MAX_SIZE, w));
        int h = Math.max(1, (int) Math.round((double) w * img.getHeight() / img.getWidth()));
        if (h > MAX_SIZE) {
            h = MAX_SIZE;
            w = Math.max(8, (int) Math.round((double) h * img.getWidth() / img.getHeight()));
        }
        if ((long) w * h > MAX_AREA) {
            double scale = Math.sqrt((double) MAX_AREA / ((long) w * h));
            w = Math.max(8, (int) Math.round(w * scale));
            h = Math.max(1, (int) Math.round(h * scale));
        }

        BufferedImage scaled = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = scaled.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(img, 0, 0, w, h, null);
        g.dispose();

        List<PaletteColor> palette = palette(paletteName);
        String[][] grid = new String[h][w];
        Map<String, Integer> counts = new LinkedHashMap<>();
        int blocks = 0;
        for (int j = 0; j < h; j++) {
            for (int i = 0; i < w; i++) {
                int argb = scaled.getRGB(i, j);
                int alpha = (argb >>> 24) & 0xff;
                String block = "minecraft:air";
                if (alpha >= 128) {
                    int rr = (argb >> 16) & 0xff;
                    int gg = (argb >> 8) & 0xff;
                    int bb = argb & 0xff;
                    int max = Math.max(rr, Math.max(gg, bb));
                    int min = Math.min(rr, Math.min(gg, bb));
                    if (max >= 205 && max - min <= 55) {
                        // 浅色低饱和（白毛/白裙高光）强制白色，别被暖光带成黄色
                        block = "minecraft:white_concrete";
                    } else if (max >= 150 && max - min <= 45) {
                        block = "minecraft:light_gray_concrete";
                    } else {
                        block = nearest(palette, rr, gg, bb);
                    }
                    blocks++;
                }
                grid[j][i] = block;
                counts.merge(block, 1, Integer::sum);
            }
        }

        r.width = w;
        r.height = h;
        r.blocks = blocks;
        r.counts = counts;
        r.summary = buildSummary(source, w, h, blocks, counts);
        r.grid = w * h <= 1024 ? buildGridText(grid) : "";
        r.runs = buildRuns(grid, w, h);
        return r;
    }

    /** 本地编辑图片：裁剪（head/upper/full/自定义百分比）+ 放大，返回新的 image_id 供 pixel_plan 使用。 */
    public static EditResult editImage(String imageId, String imageUrl, String region, int targetWidth) {
        EditResult r = new EditResult();
        BufferedImage src;
        String label;
        if (imageId != null && !imageId.isBlank()) {
            src = takeImage(imageId);
            label = "编辑后的图片";
        } else {
            String u = imageUrl == null ? "" : imageUrl.trim();
            if (u.isEmpty()) {
                r.error = "需要 image_url 或 image_id";
                return r;
            }
            u = normalizeImageUrl(u);
            src = fetchImage(u);
            label = u;
        }
        if (src == null) {
            r.error = "图片下载失败，或图片ID无效/已过期（支持 PNG/JPG/GIF/BMP）";
            return r;
        }
        int[] box = cropBox(src.getWidth(), src.getHeight(), region);
        if (box == null) {
            r.error = "region 无法解析：用 head（默认）/ upper / full，或 x,y,w,h（0~100 百分比）";
            return r;
        }
        int cw = box[2] - box[0];
        int ch = box[3] - box[1];
        if (cw <= 0 || ch <= 0) {
            r.error = "裁剪区域无效";
            return r;
        }
        BufferedImage cropped = src.getSubimage(box[0], box[1], cw, ch);
        int tw = Math.max(8, Math.min(targetWidth > 0 ? targetWidth : 512, 1024));
        int th = Math.max(1, (int) Math.round((double) tw * ch / cw));
        BufferedImage out = new BufferedImage(tw, th, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(cropped, 0, 0, tw, th, null);
        g.dispose();
        r.imageId = storeImage(out, label);
        r.label = label;
        r.width = tw;
        r.height = th;
        return r;
    }

    private static int[] cropBox(int w, int h, String region) {
        String s = region == null ? "" : region.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty() || "head".equals(s)) {
            // 默认 head：全身立绘的上中部，主要截脸部
            int x0 = (int) Math.round(w * 0.20);
            int x1 = (int) Math.round(w * 0.80);
            int y0 = (int) Math.round(h * 0.02);
            int y1 = (int) Math.round(h * 0.42);
            return new int[]{x0, y0, x1, y1};
        }
        if ("upper".equals(s)) {
            return new int[]{0, 0, w, (int) Math.round(h * 0.55)};
        }
        if ("full".equals(s)) {
            return new int[]{0, 0, w, h};
        }
        String[] parts = s.split("[\\s,，、/;；xX]+");
        if (parts.length == 4) {
            try {
                double px = Double.parseDouble(parts[0]);
                double py = Double.parseDouble(parts[1]);
                double pw = Double.parseDouble(parts[2]);
                double ph = Double.parseDouble(parts[3]);
                int x0 = Math.max(0, Math.min(w - 1, (int) Math.round(w * px / 100.0)));
                int y0 = Math.max(0, Math.min(h - 1, (int) Math.round(h * py / 100.0)));
                int x1 = Math.max(x0 + 1, Math.min(w, (int) Math.round(w * (px + pw) / 100.0)));
                int y1 = Math.max(y0 + 1, Math.min(h, (int) Math.round(h * (py + ph) / 100.0)));
                return new int[]{x0, y0, x1, y1};
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    public static String storePlan(Result r) {
        pruneStores();
        String id = UUID.randomUUID().toString().substring(0, 8);
        PLAN_STORE.put(id, new StoredPlan(r, false, System.currentTimeMillis() + STORE_TTL_MS));
        return id;
    }

    public static boolean confirmPlan(String planId) {
        pruneStores();
        StoredPlan p = PLAN_STORE.get(planId);
        if (p == null || p.expiresAt() < System.currentTimeMillis()) {
            return false;
        }
        PLAN_STORE.put(planId, new StoredPlan(p.result(), true, p.expiresAt()));
        return true;
    }

    /** 只读查看方案（不取走），供物料清单精确统计用。 */
    public static Result peekPlan(String planId) {
        pruneStores();
        if (planId == null || planId.isBlank()) {
            return null;
        }
        StoredPlan p = PLAN_STORE.get(planId);
        if (p == null || p.expiresAt() < System.currentTimeMillis()) {
            return null;
        }
        return p.result();
    }

    /** 延长方案有效期（登记物料时调用，避免玩家集材料期间方案过期）。 */
    public static boolean extendPlan(String planId, long ttlMs) {
        pruneStores();
        StoredPlan p = PLAN_STORE.get(planId);
        if (p == null || p.expiresAt() < System.currentTimeMillis()) {
            return false;
        }
        PLAN_STORE.put(planId, new StoredPlan(p.result(), p.confirmed(), System.currentTimeMillis() + ttlMs));
        return true;
    }

    /** 取方案（取走即删除）。requireConfirmed=true 时未确认会放回去并返回 null。 */
    public static Result takePlan(String planId, boolean requireConfirmed) {
        pruneStores();
        StoredPlan p = PLAN_STORE.remove(planId);
        if (p == null || p.expiresAt() < System.currentTimeMillis()) {
            return null;
        }
        if (requireConfirmed && !p.confirmed()) {
            PLAN_STORE.put(planId, p);
            return null;
        }
        return p.result();
    }

    public static String storeImage(BufferedImage img, String label) {
        pruneStores();
        String id = UUID.randomUUID().toString().substring(0, 8);
        IMAGE_STORE.put(id, new StoredImage(img, label, System.currentTimeMillis() + STORE_TTL_MS));
        return id;
    }

    public static BufferedImage takeImage(String imageId) {
        pruneStores();
        if (imageId == null || imageId.isBlank()) {
            return null;
        }
        StoredImage si = IMAGE_STORE.remove(imageId);
        if (si == null || si.expiresAt() < System.currentTimeMillis()) {
            return null;
        }
        return si.img();
    }

    private static void pruneStores() {
        long now = System.currentTimeMillis();
        IMAGE_STORE.entrySet().removeIf(e -> e.getValue().expiresAt() < now);
        PLAN_STORE.entrySet().removeIf(e -> e.getValue().expiresAt() < now);
        while (IMAGE_STORE.size() > 30) {
            String oldest = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<String, StoredImage> e : IMAGE_STORE.entrySet()) {
                if (e.getValue().expiresAt() < oldestAt) {
                    oldestAt = e.getValue().expiresAt();
                    oldest = e.getKey();
                }
            }
            if (oldest != null) {
                IMAGE_STORE.remove(oldest);
            } else {
                break;
            }
        }
        while (PLAN_STORE.size() > 30) {
            String oldest = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<String, StoredPlan> e : PLAN_STORE.entrySet()) {
                if (e.getValue().expiresAt() < oldestAt) {
                    oldestAt = e.getValue().expiresAt();
                    oldest = e.getKey();
                }
            }
            if (oldest != null) {
                PLAN_STORE.remove(oldest);
            } else {
                break;
            }
        }
    }

    /** 把百科 File 页面链接自动转成 Special:FilePath 直链，避免 AI 拿到页面地址抓瞎。 */
    static String normalizeImageUrl(String url) {
        String s = url == null ? "" : url.trim();
        s = s.replaceFirst("^https?://mzh\\.moegirl\\.org\\.cn/(?:zh-cn/|zh/)?File:",
                "https://mzh.moegirl.org.cn/Special:FilePath/");
        s = s.replaceFirst("^https?://wiki\\.biligame\\.com/([^/]+)/(?:File|文件):",
                "https://wiki.biligame.com/$1/Special:FilePath/");
        s = s.replaceFirst("^https?://(?:commons\\.wikimedia\\.org|zh\\.wikipedia\\.org|en\\.wikipedia\\.org)/wiki/File:",
                "https://commons.wikimedia.org/wiki/Special:FilePath/");
        return s;
    }

    private static String refererFor(String url) {
        String h = url == null ? "" : url.toLowerCase(Locale.ROOT);
        if (h.contains("bcebos.com") || h.contains("baike.baidu.com")) {
            return "https://baike.baidu.com/";
        }
        if (h.contains(".baidu.com")) {
            return "https://image.baidu.com/";
        }
        if (h.contains("moegirl.org.cn")) {
            return "https://mzh.moegirl.org.cn/";
        }
        if (h.contains("biligame.com")) {
            return "https://wiki.biligame.com/";
        }
        if (h.contains("qhimgs1.com")) {
            return "https://image.so.com/";
        }
        if (h.contains("hdslb.com")) {
            return "https://www.bilibili.com/";
        }
        if (h.contains("upload-bbs.miyoushe.com")) {
            return "https://www.miyoushe.com/";
        }
        if (h.contains("wikimedia.org") || h.contains("wikipedia.org")) {
            return "https://commons.wikimedia.org/";
        }
        return "https://cn.bing.com/";
    }

    private static List<FillRun> buildRuns(String[][] grid, int w, int h) {
        List<FillRun> runs = new ArrayList<>();
        for (int j = 0; j < h; j++) {
            int i = 0;
            while (i < w) {
                String block = grid[j][i];
                int start = i;
                while (i + 1 < w && grid[j][i + 1].equals(block)) {
                    i++;
                }
                if (!"minecraft:air".equals(block)) {
                    runs.add(new FillRun(j, start, i, block));
                }
                i++;
            }
        }
        return runs;
    }

    private static String buildSummary(String source, int w, int h, int blocks, Map<String, Integer> counts) {
        String colors = counts.entrySet().stream()
                .filter(e -> !"minecraft:air".equals(e.getKey()))
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .limit(8)
                .map(e -> e.getKey() + ":" + e.getValue())
                .collect(Collectors.joining(", "));
        return "图片来源：" + source
                + "\n像素尺寸：" + w + "x" + h
                + "，共 " + blocks + " 个方块"
                + (colors.isEmpty() ? "" : "\n主要颜色：" + colors);
    }

    private static String buildGridText(String[][] grid) {
        int h = grid.length;
        int w = grid[0].length;
        Map<String, Character> legend = new LinkedHashMap<>();
        char next = 'A';
        StringBuilder sb = new StringBuilder("像素图（" + w + "x" + h + "，·=空气）\n");
        for (int j = 0; j < h; j++) {
            for (int i = 0; i < w; i++) {
                String b = grid[j][i];
                if ("minecraft:air".equals(b)) {
                    sb.append('·');
                    continue;
                }
                Character c = legend.get(b);
                if (c == null) {
                    if (legend.size() >= 52) {
                        return "";
                    }
                    c = next++;
                    legend.put(b, c);
                }
                sb.append(c);
            }
            sb.append('\n');
        }
        for (Map.Entry<String, Character> e : legend.entrySet()) {
            sb.append(e.getValue()).append('=').append(e.getKey()).append(' ');
        }
        return sb.toString().trim();
    }

    private static List<String> searchImageUrls(String query) {
        String key = query == null ? "" : query.trim();
        long now = System.currentTimeMillis();
        synchronized (SEARCH_CACHE) {
            SEARCH_CACHE.entrySet().removeIf(e -> e.getValue().expiresAt() < now);
            SearchCacheEntry hit = SEARCH_CACHE.get(key);
            if (hit != null) {
                return hit.urls();
            }
        }
        List<Candidate> cands = Collections.synchronizedList(new ArrayList<>());
        Set<String> seen = ConcurrentHashMap.newKeySet();
        String enc = URLEncoder.encode(key, StandardCharsets.UTF_8);
        boolean cjk = containsCjk(key);
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        if (cjk) {
            // 中文（尤其米哈游角色）优先走萌娘百科 + 米哈游WIKI，必应容易搜到无关素材图；全部并行，等最慢的一个
            futures.add(searchAsync(cands, seen, () -> collectMediaWiki(cands, seen, "https://mzh.moegirl.org.cn/api.php", "https://mzh.moegirl.org.cn/", key)));
            futures.add(searchAsync(cands, seen, () -> collectMediaWiki(cands, seen, "https://wiki.biligame.com/bh3/api.php", "https://wiki.biligame.com/bh3/", key)));
            futures.add(searchAsync(cands, seen, () -> collectMediaWiki(cands, seen, "https://wiki.biligame.com/ys/api.php", "https://wiki.biligame.com/ys/", key)));
            futures.add(searchAsync(cands, seen, () -> collectMediaWiki(cands, seen, "https://wiki.biligame.com/sr/api.php", "https://wiki.biligame.com/sr/", key)));
            futures.add(searchAsync(cands, seen, () -> collectMediaWiki(cands, seen, "https://wiki.biligame.com/zzz/api.php", "https://wiki.biligame.com/zzz/", key)));
            futures.add(searchAsync(cands, seen, () -> collect360(cands, seen, enc, 3)));
            futures.add(searchAsync(cands, seen, () -> collectBing(cands, seen, enc, 5)));
            futures.add(searchAsync(cands, seen, () -> collectWikimedia(cands, seen, enc, 6)));
        } else {
            futures.add(searchAsync(cands, seen, () -> collectBing(cands, seen, enc, 1)));
            futures.add(searchAsync(cands, seen, () -> collectWikimedia(cands, seen, enc, 2)));
            futures.add(searchAsync(cands, seen, () -> collect360(cands, seen, enc, 3)));
            futures.add(searchAsync(cands, seen, () -> collectMediaWiki(cands, seen, "https://mzh.moegirl.org.cn/api.php", "https://mzh.moegirl.org.cn/", key)));
            futures.add(searchAsync(cands, seen, () -> collectMediaWiki(cands, seen, "https://wiki.biligame.com/bh3/api.php", "https://wiki.biligame.com/bh3/", key)));
            futures.add(searchAsync(cands, seen, () -> collectMediaWiki(cands, seen, "https://wiki.biligame.com/ys/api.php", "https://wiki.biligame.com/ys/", key)));
            futures.add(searchAsync(cands, seen, () -> collectMediaWiki(cands, seen, "https://wiki.biligame.com/sr/api.php", "https://wiki.biligame.com/sr/", key)));
            futures.add(searchAsync(cands, seen, () -> collectMediaWiki(cands, seen, "https://wiki.biligame.com/zzz/api.php", "https://wiki.biligame.com/zzz/", key)));
        }
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        List<String> out = new ArrayList<>();
        synchronized (cands) {
            cands.sort(Comparator.comparingInt(Candidate::priority));
            for (Candidate c : cands) {
                out.add(c.url());
                if (out.size() >= 24) {
                    break;
                }
            }
        }
        synchronized (SEARCH_CACHE) {
            SEARCH_CACHE.put(key, new SearchCacheEntry(out, System.currentTimeMillis() + SEARCH_CACHE_TTL_MS));
            var it = SEARCH_CACHE.entrySet().iterator();
            while (SEARCH_CACHE.size() > SEARCH_CACHE_MAX && it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        return out;
    }

    /** 单个搜图来源并行执行；一个来源失败不影响其它来源。 */
    private static CompletableFuture<Void> searchAsync(List<Candidate> cands, Set<String> seen, Runnable task) {
        return CompletableFuture.runAsync(() -> {
            try {
                task.run();
            } catch (Exception ignored) {
                // 来源不可用时静默跳过
            }
        }, SEARCH_POOL);
    }

    private record Candidate(int priority, String url) {
    }

    private static void addCandidate(List<Candidate> cands, Set<String> seen, int priority, String url) {
        if (isHttp(url) && seen.add(url)) {
            cands.add(new Candidate(priority, url));
        }
    }

    private static void collectBing(List<Candidate> cands, Set<String> seen, String enc, int priority) {
        try {
            String html = fetchText("https://cn.bing.com/images/async?q=" + enc + "&first=0&count=12&mmasync=1",
                    "https://cn.bing.com/");
            collectMurls(html, BING_MURL, cands, seen, priority);
            collectMurls(html, BING_MURL2, cands, seen, priority);
        } catch (Exception ignored) {
            // 换下一个来源
        }
    }

    /** 360 图片：返回 JSON list[].img，头像/壁纸类结果很全，无需登录。 */
    private static void collect360(List<Candidate> cands, Set<String> seen, String enc, int priority) {
        try {
            String json = fetchText("https://image.so.com/j?q=" + enc + "&src=srp&sn=0&pn=24",
                    "https://image.so.com/");
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            JsonArray list = root.has("list") ? root.getAsJsonArray("list") : new JsonArray();
            int count = 0;
            for (JsonElement e : list) {
                JsonObject o = e.getAsJsonObject();
                String u = o.has("img") && !o.get("img").isJsonNull() ? o.get("img").getAsString() : "";
                if (u.isEmpty() && o.has("thumb") && !o.get("thumb").isJsonNull()) {
                    u = o.get("thumb").getAsString();
                }
                addCandidate(cands, seen, priority, u);
                if (++count >= 20) {
                    break;
                }
            }
        } catch (Exception ignored) {
            // 来源不可用时跳过
        }
    }

    private static void collectWikimedia(List<Candidate> cands, Set<String> seen, String enc, int priority) {
        try {
            String json = fetchText(
                    "https://commons.wikimedia.org/w/api.php?action=query&generator=search&gsrsearch=" + enc
                            + "&gsrnamespace=6&gsrlimit=8&prop=imageinfo&iiprop=url%7Cmime&iiurlwidth=512&format=json&origin=*",
                    null);
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            JsonObject pages = root.getAsJsonObject("query").getAsJsonObject("pages");
            for (Map.Entry<String, JsonElement> e : pages.entrySet()) {
                JsonObject page = e.getValue().getAsJsonObject();
                if (!page.has("imageinfo")) {
                    continue;
                }
                JsonObject ii = page.getAsJsonArray("imageinfo").get(0).getAsJsonObject();
                String mime = ii.has("mime") && !ii.get("mime").isJsonNull() ? ii.get("mime").getAsString() : "";
                if (!mime.startsWith("image/")) {
                    continue;
                }
                String u = ii.has("thumburl") && !ii.get("thumburl").isJsonNull()
                        ? ii.get("thumburl").getAsString()
                        : (ii.has("url") && !ii.get("url").isJsonNull() ? ii.get("url").getAsString() : "");
                addCandidate(cands, seen, priority, u);
            }
        } catch (Exception ignored) {
            // 没有备用来源了
        }
    }

    private static boolean containsCjk(String s) {
        if (s == null) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) {
                return true;
            }
        }
        return false;
    }

    /** 通用 MediaWiki 搜图：list=search 找角色页 → prop=images 拿文件 → 缩略图直链。 */
    private static void collectMediaWiki(List<Candidate> cands, Set<String> seen, String apiBase, String referer, String query) {
        try {
            String enc = URLEncoder.encode(query, StandardCharsets.UTF_8);
            boolean moegirl = apiBase.contains("moegirl.org.cn");
            String origin = moegirl ? "&origin=*" : "";
            List<String> pages = new ArrayList<>();
            if (moegirl) {
                // 萌娘百科对匿名用户只认 generator=search，list=search 不返回结果
                String json = fetchText(apiBase + "?action=query&generator=search&gsrsearch=" + enc
                        + "&gsrnamespace=0&gsrlimit=3&prop=images&imlimit=30&format=json" + origin, referer);
                JsonObject root = JsonParser.parseString(json).getAsJsonObject();
                if (root.has("query") && root.getAsJsonObject("query").has("pages")) {
                    JsonObject pagesObj = root.getAsJsonObject("query").getAsJsonObject("pages");
                    for (Map.Entry<String, JsonElement> e : pagesObj.entrySet()) {
                        JsonObject p = e.getValue().getAsJsonObject();
                        if (p.has("title")) {
                            pages.add(p.get("title").getAsString());
                        }
                    }
                }
            } else {
                String json = fetchText(apiBase + "?action=query&list=search&srsearch=" + enc
                        + "&srnamespace=0&srlimit=3&format=json" + origin, referer);
                JsonObject root = JsonParser.parseString(json).getAsJsonObject();
                JsonArray hits = root.has("query") && root.getAsJsonObject("query").has("search")
                        ? root.getAsJsonObject("query").getAsJsonArray("search")
                        : new JsonArray();
                for (JsonElement e : hits) {
                    JsonObject o = e.getAsJsonObject();
                    if (o.has("title")) {
                        pages.add(o.get("title").getAsString());
                    }
                }
            }
            if (pages.isEmpty()) {
                // 全名搜不到时用前两个字再试（中文角色名很有效）
                if (query != null && query.length() > 2) {
                    collectMediaWiki(cands, seen, apiBase, referer, query.substring(0, 2));
                }
                return;
            }
            // 官图优先：角色页主图（prop=pageimages）通常是官方立绘，排名最高
            collectPageImages(cands, seen, apiBase, referer, pages);
            collectWikiFiles(cands, seen, apiBase, referer, pages, query);
        } catch (Exception ignored) {
            // 来源不可用时静默跳过
        }
    }

    /** 取角色页主图（官方立绘/主视觉）：MediaWiki pageimages 直接返回页面主图缩略图。 */
    private static void collectPageImages(List<Candidate> cands, Set<String> seen, String apiBase, String referer, List<String> pages) {
        if (pages == null || pages.isEmpty()) {
            return;
        }
        String origin = apiBase.contains("moegirl.org.cn") ? "&origin=*" : "";
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (String p : pages) {
            if (count >= 5) {
                break;
            }
            sb.append(URLEncoder.encode(p.replace(' ', '_'), StandardCharsets.UTF_8)).append('|');
            count++;
        }
        if (sb.length() == 0) {
            return;
        }
        String titles = sb.substring(0, sb.length() - 1);
        try {
            String json = fetchText(apiBase + "?action=query&titles=" + titles
                    + "&prop=pageimages&piprop=thumbnail%7Cname&pithumbsize=512&format=json" + origin, referer);
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            JsonObject pagesObj = root.has("query") && root.getAsJsonObject("query").has("pages")
                    ? root.getAsJsonObject("query").getAsJsonObject("pages")
                    : new JsonObject();
            for (Map.Entry<String, JsonElement> e : pagesObj.entrySet()) {
                JsonObject p = e.getValue().getAsJsonObject();
                if (p.has("thumbnail") && !p.get("thumbnail").isJsonNull()) {
                    JsonObject thumb = p.getAsJsonObject("thumbnail");
                    if (thumb.has("url")) {
                        addCandidate(cands, seen, 0, thumb.get("url").getAsString());
                    }
                }
            }
        } catch (Exception ignored) {
            // 该站点不支持 pageimages 时静默跳过，仍有 collectWikiFiles 兜底
        }
    }

    private record FileCandidate(int score, int pageIndex, int order, String title) {
    }

    private static void collectWikiFiles(List<Candidate> cands, Set<String> seen, String apiBase, String referer, List<String> pages, String query) throws IOException {
        String origin = apiBase.contains("moegirl.org.cn") ? "&origin=*" : "";
        List<FileCandidate> files = new ArrayList<>();
        int order = 0;
        for (int pi = 0; pi < pages.size(); pi++) {
            String page = pages.get(pi);
            String pageEnc = URLEncoder.encode(page.replace(' ', '_'), StandardCharsets.UTF_8);
            String json;
            try {
                json = fetchText(apiBase + "?action=query&titles=" + pageEnc + "&prop=images&imlimit=30&format=json" + origin, referer);
            } catch (Exception e) {
                continue;
            }
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            JsonObject pagesObj = root.getAsJsonObject("query").getAsJsonObject("pages");
            for (Map.Entry<String, JsonElement> e : pagesObj.entrySet()) {
                JsonObject p = e.getValue().getAsJsonObject();
                if (!p.has("images")) {
                    continue;
                }
                for (JsonElement img : p.getAsJsonArray("images")) {
                    String title = img.getAsJsonObject().get("title").getAsString();
                    String plain = stripFilePrefix(title);
                    if (isImageFile(plain)) {
                        files.add(new FileCandidate(relevanceScore(plain, query), pi, order++, title));
                    }
                }
            }
        }
        if (files.isEmpty()) {
            return;
        }
        files.sort(Comparator.comparingInt(FileCandidate::score)
                .thenComparingInt(FileCandidate::pageIndex)
                .thenComparingInt(FileCandidate::order));
        if (apiBase.contains("moegirl.org.cn")) {
            // 萌娘百科 imageinfo 需要登录，直接走 Special:FilePath 缩略图
            for (int i = 0; i < files.size() && i < 10; i++) {
            addCandidate(cands, seen, files.get(i).score(), "https://mzh.moegirl.org.cn/Special:FilePath/"
                        + encodePath(stripFilePrefix(files.get(i).title())) + "?width=512");
            }
            return;
        }
        // 其它 MediaWiki：imageinfo 拿 256px 缩略图
        List<FileCandidate> top = new ArrayList<>();
        for (int i = 0; i < files.size() && i < 20; i++) {
            top.add(files.get(i));
        }
        String ftitles = top.stream().map(FileCandidate::title).collect(Collectors.joining("|"));
        String json2 = fetchText(apiBase + "?action=query&titles=" + URLEncoder.encode(ftitles, StandardCharsets.UTF_8)
                + "&prop=imageinfo&iiprop=url%7Cmime&iiurlwidth=512&format=json" + origin, referer);
        JsonObject root2 = JsonParser.parseString(json2).getAsJsonObject();
        JsonObject pages2 = root2.getAsJsonObject("query").getAsJsonObject("pages");
        Map<String, JsonObject> byTitle = new HashMap<>();
        for (Map.Entry<String, JsonElement> e : pages2.entrySet()) {
            JsonObject page = e.getValue().getAsJsonObject();
            // 注意：pages 的键是 pageid，必须用里面的 title 字段做匹配
            if (page.has("title")) {
                byTitle.put(page.get("title").getAsString().replace('_', ' '), page);
            }
        }
        for (FileCandidate fc : top) {
            JsonObject page = byTitle.get(fc.title());
            if (page == null) {
                continue;
            }
            if (!page.has("imageinfo")) {
                continue;
            }
            JsonObject ii = page.getAsJsonArray("imageinfo").get(0).getAsJsonObject();
            String mime = ii.has("mime") && !ii.get("mime").isJsonNull() ? ii.get("mime").getAsString() : "";
            if (!isSupportedMime(mime)) {
                continue;
            }
            String u = ii.has("thumburl") && !ii.get("thumburl").isJsonNull()
                    ? ii.get("thumburl").getAsString()
                    : (ii.has("url") && !ii.get("url").isJsonNull() ? ii.get("url").getAsString() : "");
            addCandidate(cands, seen, fc.score(), u);
        }
    }

    /** 文件名相关度：角色全名 > 立绘 > 含查询前两字 > 其它；logo/图标/背景垫底。 */
    private static int relevanceScore(String fileName, String query) {
        String f = fileName.toLowerCase(Locale.ROOT);
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        int score = 3;
        if (f.contains("立绘") || f.contains("官方") || f.contains("官图") || f.contains("splash")) {
            score = 0;
        }
        if (!q.isEmpty() && f.contains(q)) {
            score = 0;
        } else if (q.length() >= 2 && f.contains(q.substring(0, 2))) {
            score = Math.min(score, 2);
        }
        if (f.contains("logo") || f.contains("icon") || f.contains("背景") || f.contains("bg")
                || f.contains("同人") || f.contains("二创") || f.contains("画集")) {
            score = Math.max(score, 4);
        }
        return score;
    }

    private static String stripFilePrefix(String title) {
        String t = title == null ? "" : title.trim();
        if (t.startsWith("File:")) {
            return t.substring(5);
        }
        if (t.startsWith("文件:")) {
            return t.substring(3);
        }
        return t;
    }

    private static boolean isImageFile(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg")
                || n.endsWith(".gif") || n.endsWith(".bmp");
    }

    private static boolean isSupportedMime(String mime) {
        return mime != null && ("image/png".equals(mime) || "image/jpeg".equals(mime)
                || "image/gif".equals(mime) || "image/bmp".equals(mime));
    }

    private static String encodePath(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20").replace("%2F", "/");
    }

    private static void collectMurls(String html, Pattern pattern, List<Candidate> cands, Set<String> seen, int priority) {
        Matcher m = pattern.matcher(html);
        while (m.find() && seen.size() < 10) {
            String u = htmlUnescape(m.group(1));
            addCandidate(cands, seen, priority, u);
        }
    }

    private static String fetchText(String url, String referer) throws IOException {
        HttpURLConnection conn = open(url, referer);
        try {
            int code = conn.getResponseCode();
            if (code / 100 != 2) {
                throw new IOException("HTTP " + code);
            }
            byte[] bytes = readAll(conn.getInputStream());
            return new String(bytes, StandardCharsets.UTF_8);
        } finally {
            conn.disconnect();
        }
    }

    public static BufferedImage fetchImage(String url) {
        if (url == null) {
            return null;
        }
        String key = url.trim();
        long now = System.currentTimeMillis();
        byte[] bytes = null;
        synchronized (IMG_CACHE) {
            ImgCacheEntry hit = IMG_CACHE.get(key);
            if (hit != null && hit.expiresAt() > now) {
                bytes = hit.bytes();
            }
        }
        if (bytes == null) {
            try {
                HttpURLConnection conn = open(key, refererFor(key));
                try {
                    int code = conn.getResponseCode();
                    if (code / 100 == 2) {
                        byte[] b = readAll(conn.getInputStream());
                        if (b.length > 0) {
                            bytes = b;
                            cacheImage(key, b);
                        }
                    }
                } finally {
                    conn.disconnect();
                }
            } catch (Exception ignored) {
                return null;
            }
        }
        if (bytes == null) {
            return null;
        }
        try {
            return ImageIO.read(new ByteArrayInputStream(bytes));
        } catch (Exception e) {
            return null;
        }
    }

    /** 图片字节缓存（30 分钟，总量上限 48MB，超过按最旧淘汰）。 */
    private static void cacheImage(String key, byte[] bytes) {
        if (bytes.length > 4 * 1024 * 1024) {
            return;
        }
        synchronized (IMG_CACHE) {
            long now = System.currentTimeMillis();
            var it = IMG_CACHE.entrySet().iterator();
            while (it.hasNext()) {
                var e = it.next();
                if (e.getValue().expiresAt() < now) {
                    imgCacheBytes -= e.getValue().bytes().length;
                    it.remove();
                }
            }
            ImgCacheEntry old = IMG_CACHE.get(key);
            if (old != null) {
                imgCacheBytes -= old.bytes().length;
            }
            IMG_CACHE.put(key, new ImgCacheEntry(bytes, now + IMG_CACHE_TTL_MS));
            imgCacheBytes += bytes.length;
            it = IMG_CACHE.entrySet().iterator();
            while ((imgCacheBytes > IMG_CACHE_MAX_BYTES || IMG_CACHE.size() > 32) && it.hasNext()) {
                var e = it.next();
                imgCacheBytes -= e.getValue().bytes().length;
                it.remove();
            }
        }
    }

    private static HttpURLConnection open(String url, String referer) throws IOException {
        URL u = new URL(url);
        String proto = u.getProtocol();
        if (!"http".equals(proto) && !"https".equals(proto)) {
            throw new IOException("只支持 http/https 链接");
        }
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(10000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36");
        conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8");
        if (referer != null && !referer.isBlank()) {
            conn.setRequestProperty("Referer", referer);
        }
        return conn;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > MAX_IMAGE_BYTES) {
                throw new IOException("图片超过 8MB，放弃");
            }
        }
        return out.toByteArray();
    }

    private static boolean isHttp(String s) {
        return s != null && (s.startsWith("http://") || s.startsWith("https://"));
    }

    private static String htmlUnescape(String s) {
        String r = s;
        r = r.replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">");
        Matcher m = Pattern.compile("&#(\\d+);").matcher(r);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, String.valueOf((char) Integer.parseInt(m.group(1))));
        }
        m.appendTail(sb);
        r = sb.toString();
        Matcher mx = Pattern.compile("&#[xX]([0-9a-fA-F]+);").matcher(r);
        StringBuilder sx = new StringBuilder();
        while (mx.find()) {
            mx.appendReplacement(sx, String.valueOf((char) Integer.parseInt(mx.group(1), 16)));
        }
        mx.appendTail(sx);
        r = sx.toString().replace("&amp;", "&");
        return r;
    }

    private record PaletteColor(String block, int r, int g, int b) {
    }

    private static List<PaletteColor> palette(String name) {
        String n = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        List<PaletteColor> list = new ArrayList<>();
        if (n.startsWith("wool")) {
            addWool(list);
        } else if (n.startsWith("terra")) {
            addTerracotta(list);
        } else if (n.startsWith("auto")) {
            addConcrete(list);
            addWool(list);
            addTerracotta(list);
        } else if (n.startsWith("concrete")) {
            addConcrete(list);
        } else {
            addConcrete(list);
            addWool(list);
            addTerracotta(list);
        }
        return list;
    }

    private static String nearest(List<PaletteColor> palette, int r, int g, int b) {
        PaletteColor best = null;
        double bestDist = Double.MAX_VALUE;
        for (PaletteColor c : palette) {
            double d = colorDist(c, r, g, b);
            if (d < bestDist) {
                bestDist = d;
                best = c;
            }
        }
        return best == null ? "minecraft:white_concrete" : best.block();
    }

    private static double colorDist(PaletteColor c, int r, int g, int b) {
        int rm = (c.r() + r) / 2;
        int dr = c.r() - r;
        int dg = c.g() - g;
        int db = c.b() - b;
        return ((512 + rm) * dr * dr) / 256.0 + 4.0 * dg * dg + ((767 - rm) * db * db) / 256.0;
    }

    private static void addConcrete(List<PaletteColor> list) {
        list.add(new PaletteColor("minecraft:white_concrete", 207, 213, 214));
        list.add(new PaletteColor("minecraft:light_gray_concrete", 125, 125, 115));
        list.add(new PaletteColor("minecraft:gray_concrete", 55, 58, 62));
        list.add(new PaletteColor("minecraft:black_concrete", 8, 10, 15));
        list.add(new PaletteColor("minecraft:brown_concrete", 96, 60, 32));
        list.add(new PaletteColor("minecraft:red_concrete", 142, 33, 33));
        list.add(new PaletteColor("minecraft:orange_concrete", 224, 97, 1));
        list.add(new PaletteColor("minecraft:yellow_concrete", 241, 175, 21));
        list.add(new PaletteColor("minecraft:lime_concrete", 128, 199, 31));
        list.add(new PaletteColor("minecraft:green_concrete", 94, 169, 24));
        list.add(new PaletteColor("minecraft:cyan_concrete", 21, 137, 145));
        list.add(new PaletteColor("minecraft:light_blue_concrete", 36, 137, 199));
        list.add(new PaletteColor("minecraft:blue_concrete", 45, 47, 143));
        list.add(new PaletteColor("minecraft:purple_concrete", 100, 32, 156));
        list.add(new PaletteColor("minecraft:magenta_concrete", 169, 48, 159));
        list.add(new PaletteColor("minecraft:pink_concrete", 214, 101, 143));
    }

    private static void addWool(List<PaletteColor> list) {
        list.add(new PaletteColor("minecraft:white_wool", 233, 236, 236));
        list.add(new PaletteColor("minecraft:light_gray_wool", 157, 157, 151));
        list.add(new PaletteColor("minecraft:gray_wool", 69, 68, 72));
        list.add(new PaletteColor("minecraft:black_wool", 22, 22, 27));
        list.add(new PaletteColor("minecraft:brown_wool", 131, 84, 50));
        list.add(new PaletteColor("minecraft:red_wool", 161, 39, 34));
        list.add(new PaletteColor("minecraft:orange_wool", 240, 118, 19));
        list.add(new PaletteColor("minecraft:yellow_wool", 249, 198, 40));
        list.add(new PaletteColor("minecraft:lime_wool", 112, 185, 25));
        list.add(new PaletteColor("minecraft:green_wool", 84, 109, 27));
        list.add(new PaletteColor("minecraft:cyan_wool", 22, 156, 156));
        list.add(new PaletteColor("minecraft:light_blue_wool", 58, 175, 217));
        list.add(new PaletteColor("minecraft:blue_wool", 53, 57, 157));
        list.add(new PaletteColor("minecraft:purple_wool", 122, 42, 173));
        list.add(new PaletteColor("minecraft:magenta_wool", 189, 68, 179));
        list.add(new PaletteColor("minecraft:pink_wool", 238, 141, 172));
    }

    private static void addTerracotta(List<PaletteColor> list) {
        list.add(new PaletteColor("minecraft:white_terracotta", 210, 178, 161));
        list.add(new PaletteColor("minecraft:light_gray_terracotta", 135, 107, 98));
        list.add(new PaletteColor("minecraft:gray_terracotta", 58, 42, 36));
        list.add(new PaletteColor("minecraft:black_terracotta", 37, 23, 16));
        list.add(new PaletteColor("minecraft:brown_terracotta", 77, 51, 36));
        list.add(new PaletteColor("minecraft:red_terracotta", 143, 61, 47));
        list.add(new PaletteColor("minecraft:orange_terracotta", 162, 84, 38));
        list.add(new PaletteColor("minecraft:yellow_terracotta", 186, 133, 35));
        list.add(new PaletteColor("minecraft:lime_terracotta", 103, 118, 53));
        list.add(new PaletteColor("minecraft:green_terracotta", 76, 83, 42));
        list.add(new PaletteColor("minecraft:cyan_terracotta", 86, 91, 92));
        list.add(new PaletteColor("minecraft:light_blue_terracotta", 113, 109, 138));
        list.add(new PaletteColor("minecraft:blue_terracotta", 74, 60, 91));
        list.add(new PaletteColor("minecraft:purple_terracotta", 118, 70, 86));
        list.add(new PaletteColor("minecraft:magenta_terracotta", 150, 88, 109));
        list.add(new PaletteColor("minecraft:pink_terracotta", 162, 78, 79));
    }
}
