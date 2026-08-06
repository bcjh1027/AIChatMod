package com.example.aichat.chat;

import com.example.aichat.AIChatMod;
import com.example.aichat.config.ModConfig;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.awt.image.BufferedImage;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.event.CommandEvent;
import net.minecraftforge.fml.loading.FMLPaths;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class ChatManager {

    private static final Pattern RENAME = Pattern.compile("\\[改名:([^\\]]+)\\]");
    private static final Pattern PERSONA = Pattern.compile("\\[人设:([^\\]]+)\\]");
    private static final Pattern CMD = Pattern.compile("\\[(?:CMD|指令|命令)\\s*:\\s*([^\\]]+)\\]");
    private static final Pattern FILL_P = Pattern.compile("fill\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)");
    private static final Pattern SETBLOCK_P = Pattern.compile("setblock\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)");
    private static final Pattern CLONE_P = Pattern.compile("clone\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)");
    private static final Pattern FILL_MAT = Pattern.compile("fill\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)\\s+([A-Za-z0-9_:]+)");
    private static final Pattern SETBLOCK_MAT = Pattern.compile("setblock\\s+(-?\\d+)\\s+(-?\\d+)\\s+(-?\\d+)\\s+([A-Za-z0-9_:]+)");
    private static final Pattern SUB_FILL = Pattern.compile("^(fill\\s+(-?\\d+\\s+){6})([A-Za-z0-9_:]+)");
    private static final Pattern SUB_SETBLOCK = Pattern.compile("^(setblock\\s+(-?\\d+\\s+){3})([A-Za-z0-9_:]+)");
    private static final Map<String, String[]> ITEM_ALIASES = buildAliases();

    private static final long REGION_TTL_MS = 7L * 24 * 3600 * 1000L;
    private static final long GIVE_TTL_MS = 10 * 60 * 1000L;
    private static final long MATERIAL_TTL_MS = 7L * 24 * 3600 * 1000L;
    private static final long BUILD_TTL_MS = 7L * 24 * 3600 * 1000L;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Object STATE_LOCK = new Object();

    private record RegionBox(int x1, int y1, int z1, int x2, int y2, int z2, String world, long expiresAt) {
        boolean contains(int x, int y, int z) {
            return x >= x1 && x <= x2 && y >= y1 && y <= y2 && z >= z1 && z <= z2;
        }
    }

    private record MaterialReqStore(List<SurvivalTools.MaterialItem> items, List<String> commands, long expiresAt) {
    }

    private record ChestStore(List<BlockPos> positions, long createdAt) {
    }

    private record BuildApproval(Set<String> allowedCommands, Map<String, String> substitutions, long expiresAt) {
    }

    private static final Map<UUID, RegionBox> REGIONS = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> APPROVED_GIVE = new ConcurrentHashMap<>();
    private static final Map<UUID, MaterialReqStore> MATERIAL_REQS = new ConcurrentHashMap<>();
    private static final Map<UUID, ChestStore> MATERIAL_CHESTS = new ConcurrentHashMap<>();
    private static final Map<UUID, BuildApproval> BUILD_APPROVED = new ConcurrentHashMap<>();

    private final ModConfig config;
    private static final int WORKER_THREADS = 3;
    private final ExecutorService executor = Executors.newFixedThreadPool(WORKER_THREADS, r -> {
        Thread t = new Thread(r, "AIChat-Worker");
        t.setDaemon(true);
        return t;
    });
    private final Map<UUID, Long> lastCall = new ConcurrentHashMap<>();
    private final Map<UUID, Deque<Runnable>> playerQueues = new ConcurrentHashMap<>();
    private final Set<UUID> runningPlayers = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Deque<ChatMessage>> memories = new ConcurrentHashMap<>();

    public ChatManager(ModConfig config) {
        this.config = config;
    }

    public record TriggerMatch(String trigger, boolean oldName) {
    }

    public String getTrigger() {
        return config.getTrigger();
    }

    public TriggerMatch match(String raw) {
        String trigger = config.getTrigger();
        if (raw.startsWith(trigger)) {
            return new TriggerMatch(trigger, false);
        }
        for (String alias : config.getAliases()) {
            String aliasTrigger = "@" + alias;
            if (raw.startsWith(aliasTrigger)) {
                return new TriggerMatch(aliasTrigger, true);
            }
        }
        return null;
    }

    public void handle(ServerPlayer player, String content, boolean viaOldName) {
        cleanupExpired();
        MinecraftServer server = player.getServer();
        if (server == null || !server.isRunning()) {
            return;
        }
        if (config.apiKey == null || config.apiKey.isBlank()) {
            player.sendSystemMessage(Component.literal("（" + config.getBotName() + "：还没给我配置 API Key，请打开 config/aichat.json 把 apiKey 填上再来找我玩~）"));
            return;
        }

        long now = System.currentTimeMillis();
        Long last = lastCall.get(player.getUUID());
        if (last != null && (now - last) < (long) (config.minIntervalSeconds * 1000)) {
            player.sendSystemMessage(Component.literal("（" + config.getBotName() + "还在想上一条……稍等一下）"));
            return;
        }
        lastCall.put(player.getUUID(), now);

        String playerName = player.getGameProfile().getName();
        String userText = content.isEmpty() ? "（只喊了我的名字，没有说别的话）" : content;
        String userMsg = playerName + "：" + userText;
        if (viaOldName) {
            userMsg = "【系统提醒】玩家用你的旧名字喊你，请先简短提醒他你已经改名为「" + config.getBotName() + "」，然后再回答他的问题。\n" + userMsg;
        }
        var pos = player.blockPosition();
        String dim = player.level().dimension().location().toString();
        String facing = switch (player.getDirection()) {
            case SOUTH -> "南";
            case WEST -> "西";
            case NORTH -> "北";
            default -> "东";
        };
        String modeName = switch (player.gameMode.getGameModeForPlayer()) {
            case CREATIVE -> "创造";
            case SURVIVAL -> "生存";
            case ADVENTURE -> "冒险";
            default -> "旁观";
        };
        userMsg = userMsg + "（当前坐标 " + pos.getX() + " " + pos.getY() + " " + pos.getZ()
                + "，面朝 " + facing + "，游戏模式 " + modeName + "，世界 " + dim + "）";

        String mods = ModList.get().getMods().stream()
                .map(m -> m.getModId())
                .filter(id -> !id.equals("minecraft") && !id.equals("forge") && !id.equals("aichat"))
                .sorted()
                .collect(Collectors.joining(", "));
        String system = config.systemPrompt
                + "\n\n[当前人设] " + config.persona
                + "\n[当前名字] " + config.getBotName()
                + "\n[触发口令] " + config.getTrigger()
                + (mods.isEmpty() ? "" : "\n[已安装模组] " + mods)
                + (config.buildingSkills == null || config.buildingSkills.isBlank()
                    ? "" : "\n\n" + config.buildingSkills)
                + (config.imageSources == null || config.imageSources.isBlank()
                    ? "" : "\n\n" + config.imageSources)
                + (config.techSkills == null || config.techSkills.isBlank()
                    ? "" : "\n\n" + config.techSkills)
                + (config.characterKnowledge == null || config.characterKnowledge.isBlank()
                    ? "" : "\n\n" + config.characterKnowledge)
                + ((config.visionApiKey == null || config.visionApiKey.isBlank())
                    ? "" : "\n\n【看图】你可以调用 see_image 用免费视觉模型（默认智谱 GLM-4.6V-Flash）识别图片内容；"
                           + "拿不准搜到的图/玩家给的图对不对时，先看一眼再决定。")
                + ((config.qwenApiKey == null || config.qwenApiKey.isBlank())
                    && (config.visionApiKey == null || config.visionApiKey.isBlank())
                    ? "" : "\n\n【生图】你可以调用 generate_image 生成图片：默认用免费智谱 CogView-3-Flash（不花钱），免费失败不会自动改用付费模型；只有玩家明确说“用千问/用付费的”时，才带 use_paid=true 调千问 qwen-image-2.0（每张约 0.2 元）。生成后自动转成像素画铺进世界。")
                + "\n\n【日志查询】你可以调用 read_log 工具读取指令日志（记录所有玩家/AI 执行过的指令，含 /clear，谁在什么时候敲了什么一目了然）或游戏日志尾部，用于排查“谁干了什么”；玩家问谁清了背包/删了东西时先查它。";
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(new ChatMessage("system", system));
        Deque<ChatMessage> memory = memories.computeIfAbsent(player.getUUID(), k -> new ArrayDeque<>());
        synchronized (memory) {
            messages.addAll(memory);
            memory.addLast(new ChatMessage("user", playerName + "：" + userText));
            trimMemory(memory);
        }
        messages.add(new ChatMessage("user", userMsg));

        boolean alreadyActive;
        synchronized (playerQueues) {
            Deque<Runnable> q = playerQueues.computeIfAbsent(player.getUUID(), k -> new ArrayDeque<>());
            alreadyActive = !q.isEmpty() || runningPlayers.contains(player.getUUID());
            q.addLast(() -> {
            try {
                sendStatus(player, "正在思考……");
                String reply;
                if (config.useResponsesApi) {
                    reply = DeepSeekClient.chatResponses(config, messages, cmd -> runCommandForAi(player, cmd),
                            keyword -> runLookup(player, keyword),
                            (x1, y1, z1, x2, y2, z2, mode, world) -> runReadArea(player, x1, y1, z1, x2, y2, z2, mode, world),
                            new PixelArtRunner() {
                                @Override
                                public String run(String query, String imageUrl, int x, int y, int z, String orientation, int width, String palette) {
                                    return runPixelArt(player, query, imageUrl, x, y, z, orientation, width, palette);
                                }

                                @Override
                                public String plan(String query, String imageUrl, String imageId, int width, String palette) {
                                    return runPixelPlan(player, query, imageUrl, imageId, width, palette);
                                }

                                @Override
                                public String confirm(String planId) {
                                    return runPixelConfirm(player, planId);
                                }

                                @Override
                                public String place(String planId, int x, int y, int z, String orientation) {
                                    return runPixelPlace(player, planId, x, y, z, orientation);
                                }

                                @Override
                                public String edit(String imageId, String imageUrl, String region, int targetWidth) {
                                    return runImageEdit(player, imageId, imageUrl, region, targetWidth);
                                }
                            },
                            (imageUrl, question) -> runSeeImage(player, imageUrl, question),
                            (prompt, size, usePaid, x, y, z, orientation, width, palette) ->
                                    runGenerateImage(player, prompt, size, usePaid, x, y, z, orientation, width, palette),
                            new SurvivalTools() {
                                @Override
                                public String findRegion() {
                                    return runFindRegion(player);
                                }

                                @Override
                                public String materialPlan(SurvivalTools.MaterialReq req) {
                                    return runMaterialPlan(player, req);
                                }

                                @Override
                                public String createMaterialChest(int x, int y, int z) {
                                    return runCreateMaterialChest(player, x, y, z);
                                }

                                @Override
                                public String checkMaterials(int x, int y, int z) {
                                    return runCheckMaterials(player, x, y, z);
                                }

                                @Override
                                public String takeMaterials(int x, int y, int z, Map<String, String> substitutions) {
                                    return runTakeMaterials(player, x, y, z, substitutions);
                                }

                                @Override
                                public String confirmGive() {
                                    return runConfirmGive(player);
                                }
                            },
                            new InspectTools() {
                                @Override
                                public String readBlock(int x, int y, int z, String world) {
                                    return runReadBlock(player, x, y, z, world);
                                }

                                @Override
                                public String readItem(String target) {
                                    return runReadItem(player, target);
                                }

                                @Override
                                public String lookupRecipe(String item) {
                                    return runLookupRecipe(player, item);
                                }

                                @Override
                                public String readLog(String source, String pattern, int lines) {
                                    return runReadLog(player, source, pattern, lines);
                                }
                            },
                            new ChatProgress() {
                                @Override
                                public void onSearchStart() {
                                    sendStatus(player, "正在上网搜索……");
                                }

                                @Override
                                public void onCommandStart(String command) {
                                    sendStatus(player, "正在执行指令：" + trimDisplay(command));
                                }

                                @Override
                                public void onCommandsDone(int count) {
                                    sendStatus(player, "已执行完 " + count + " 个工具操作，正在组织回复……");
                                }

                                @Override
                                public void onAreaReadStart() {
                                    sendStatus(player, "正在查看方块……");
                                }

                                @Override
                                public void onPixelArtStart() {
                                    sendStatus(player, "正在生成像素方案……");
                                }

                                @Override
                                public void onSeeImageStart() {
                                    sendStatus(player, "正在用免费视觉模型看图……");
                                }

                                @Override
                                public void onImageGenStart() {
                                    sendStatus(player, "正在生图……");
                                }
                            });
                } else {
                    reply = DeepSeekClient.chat(config, messages);
                }
                final String finalReply = reply;
                server.execute(() -> processReply(player, finalReply));
            } catch (Exception e) {
                AIChatMod.LOGGER.error("AI chat API call failed", e);
                String detail = e.getMessage();
                if (detail != null && detail.length() > 120) {
                    detail = detail.substring(0, 120) + "...";
                }
                String finalDetail = detail;
                server.execute(() -> player.sendSystemMessage(Component.literal(
                        "（" + config.getBotName() + "：刚才出了点问题"
                                + ((finalDetail == null || finalDetail.isBlank()) ? "" : "：" + finalDetail)
                                + "）").withStyle(ChatFormatting.RED)));
            }
            });
            if (runningPlayers.add(player.getUUID())) {
                executor.submit(() -> drainQueue(player.getUUID()));
            }
        }
        if (alreadyActive) {
            player.sendSystemMessage(Component.literal("（" + config.getBotName() + "正在忙上一条，这条我记下了，马上就来～）")
                    .withStyle(ChatFormatting.GRAY));
        }
    }

    /** 每个玩家一个串行队列；不同玩家可并行处理（最多 WORKER_THREADS 条），避免一个人长任务堵死全服。 */
    private void drainQueue(UUID playerId) {
        while (true) {
            Runnable task;
            synchronized (playerQueues) {
                Deque<Runnable> q = playerQueues.get(playerId);
                if (q == null || q.isEmpty()) {
                    playerQueues.remove(playerId);
                    runningPlayers.remove(playerId);
                    return;
                }
                task = q.pollFirst();
            }
            try {
                task.run();
            } catch (Throwable t) {
                AIChatMod.LOGGER.error("AI 玩家任务异常", t);
            }
        }
    }

    /** 持久化文件：world/data/aichat/state.json（范围/物料/箱子/施工许可重启不丢）。 */
    private static Path statePath(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("data").resolve("aichat").resolve("state.json");
    }

    public static void loadState(MinecraftServer server) {
        if (server == null) {
            return;
        }
        synchronized (STATE_LOCK) {
            try {
                Path p = statePath(server);
                if (!Files.exists(p)) {
                    return;
                }
                String text = Files.readString(p, StandardCharsets.UTF_8);
                JsonObject root = JsonParser.parseString(text).getAsJsonObject();
                long now = System.currentTimeMillis();
                REGIONS.clear();
                MATERIAL_REQS.clear();
                MATERIAL_CHESTS.clear();
                BUILD_APPROVED.clear();
                if (root.has("regions")) {
                    for (JsonElement e : root.getAsJsonArray("regions")) {
                        JsonObject o = e.getAsJsonObject();
                        long exp = o.get("expiresAt").getAsLong();
                        if (exp <= now) {
                            continue;
                        }
                        try {
                            REGIONS.put(UUID.fromString(o.get("player").getAsString()),
                                    new RegionBox(o.get("x1").getAsInt(), o.get("y1").getAsInt(), o.get("z1").getAsInt(),
                                            o.get("x2").getAsInt(), o.get("y2").getAsInt(), o.get("z2").getAsInt(),
                                            o.get("world").getAsString(), exp));
                        } catch (Exception ignored) {
                        }
                    }
                }
                if (root.has("materialReqs")) {
                    for (JsonElement e : root.getAsJsonArray("materialReqs")) {
                        JsonObject o = e.getAsJsonObject();
                        long exp = o.get("expiresAt").getAsLong();
                        if (exp <= now) {
                            continue;
                        }
                        try {
                            UUID id = UUID.fromString(o.get("player").getAsString());
                            List<SurvivalTools.MaterialItem> items = new ArrayList<>();
                            for (JsonElement ie : o.getAsJsonArray("items")) {
                                JsonObject io = ie.getAsJsonObject();
                                items.add(new SurvivalTools.MaterialItem(io.get("item").getAsString(), io.get("count").getAsInt()));
                            }
                            List<String> commands = new ArrayList<>();
                            if (o.has("commands")) {
                                for (JsonElement ce : o.getAsJsonArray("commands")) {
                                    commands.add(ce.getAsString());
                                }
                            }
                            MATERIAL_REQS.put(id, new MaterialReqStore(items, commands, exp));
                        } catch (Exception ignored) {
                        }
                    }
                }
                if (root.has("materialChests")) {
                    for (JsonElement e : root.getAsJsonArray("materialChests")) {
                        JsonObject o = e.getAsJsonObject();
                        try {
                            UUID id = UUID.fromString(o.get("player").getAsString());
                            List<BlockPos> positions = new ArrayList<>();
                            for (JsonElement pe : o.getAsJsonArray("positions")) {
                                JsonArray arr = pe.getAsJsonArray();
                                positions.add(new BlockPos(arr.get(0).getAsInt(), arr.get(1).getAsInt(), arr.get(2).getAsInt()));
                            }
                            MATERIAL_CHESTS.put(id, new ChestStore(positions, o.get("createdAt").getAsLong()));
                        } catch (Exception ignored) {
                        }
                    }
                }
                if (root.has("buildApprovals")) {
                    for (JsonElement e : root.getAsJsonArray("buildApprovals")) {
                        JsonObject o = e.getAsJsonObject();
                        long exp = o.get("expiresAt").getAsLong();
                        if (exp <= now) {
                            continue;
                        }
                        try {
                            UUID id = UUID.fromString(o.get("player").getAsString());
                            Set<String> allowed = new LinkedHashSet<>();
                            if (o.has("allowedCommands")) {
                                for (JsonElement ce : o.getAsJsonArray("allowedCommands")) {
                                    allowed.add(ce.getAsString());
                                }
                            }
                            Map<String, String> subs = new HashMap<>();
                            if (o.has("substitutions")) {
                                JsonObject so = o.getAsJsonObject("substitutions");
                                for (Map.Entry<String, JsonElement> en : so.entrySet()) {
                                    subs.put(en.getKey(), en.getValue().getAsString());
                                }
                            }
                            BUILD_APPROVED.put(id, new BuildApproval(allowed, subs, exp));
                        } catch (Exception ignored) {
                        }
                    }
                }
                AIChatMod.LOGGER.info("已恢复 aichat 持久化状态：范围 {}、物料 {}、箱子 {}、施工许可 {}",
                        REGIONS.size(), MATERIAL_REQS.size(), MATERIAL_CHESTS.size(), BUILD_APPROVED.size());
            } catch (Exception e) {
                AIChatMod.LOGGER.error("加载 aichat 持久化状态失败", e);
            }
        }
    }

    public static void saveState(MinecraftServer server) {
        if (server == null) {
            return;
        }
        synchronized (STATE_LOCK) {
            try {
                JsonObject root = new JsonObject();
                JsonArray regions = new JsonArray();
                for (Map.Entry<UUID, RegionBox> en : REGIONS.entrySet()) {
                    JsonObject o = new JsonObject();
                    o.addProperty("player", en.getKey().toString());
                    RegionBox b = en.getValue();
                    o.addProperty("x1", b.x1());
                    o.addProperty("y1", b.y1());
                    o.addProperty("z1", b.z1());
                    o.addProperty("x2", b.x2());
                    o.addProperty("y2", b.y2());
                    o.addProperty("z2", b.z2());
                    o.addProperty("world", b.world());
                    o.addProperty("expiresAt", b.expiresAt());
                    regions.add(o);
                }
                root.add("regions", regions);
                JsonArray reqs = new JsonArray();
                for (Map.Entry<UUID, MaterialReqStore> en : MATERIAL_REQS.entrySet()) {
                    JsonObject o = new JsonObject();
                    o.addProperty("player", en.getKey().toString());
                    JsonArray items = new JsonArray();
                    for (SurvivalTools.MaterialItem mi : en.getValue().items()) {
                        JsonObject io = new JsonObject();
                        io.addProperty("item", mi.item());
                        io.addProperty("count", mi.count());
                        items.add(io);
                    }
                    o.add("items", items);
                    JsonArray commands = new JsonArray();
                    for (String c : en.getValue().commands()) {
                        commands.add(c);
                    }
                    o.add("commands", commands);
                    o.addProperty("expiresAt", en.getValue().expiresAt());
                    reqs.add(o);
                }
                root.add("materialReqs", reqs);
                JsonArray chests = new JsonArray();
                for (Map.Entry<UUID, ChestStore> en : MATERIAL_CHESTS.entrySet()) {
                    JsonObject o = new JsonObject();
                    o.addProperty("player", en.getKey().toString());
                    JsonArray positions = new JsonArray();
                    for (BlockPos p : en.getValue().positions()) {
                        JsonArray arr = new JsonArray();
                        arr.add(p.getX());
                        arr.add(p.getY());
                        arr.add(p.getZ());
                        positions.add(arr);
                    }
                    o.add("positions", positions);
                    o.addProperty("createdAt", en.getValue().createdAt());
                    chests.add(o);
                }
                root.add("materialChests", chests);
                JsonArray apps = new JsonArray();
                for (Map.Entry<UUID, BuildApproval> en : BUILD_APPROVED.entrySet()) {
                    JsonObject o = new JsonObject();
                    o.addProperty("player", en.getKey().toString());
                    JsonArray allowed = new JsonArray();
                    for (String c : en.getValue().allowedCommands()) {
                        allowed.add(c);
                    }
                    o.add("allowedCommands", allowed);
                    JsonObject subs = new JsonObject();
                    for (Map.Entry<String, String> se : en.getValue().substitutions().entrySet()) {
                        subs.addProperty(se.getKey(), se.getValue());
                    }
                    o.add("substitutions", subs);
                    o.addProperty("expiresAt", en.getValue().expiresAt());
                    apps.add(o);
                }
                root.add("buildApprovals", apps);
                Path p = statePath(server);
                Files.createDirectories(p.getParent());
                Files.writeString(p, GSON.toJson(root), StandardCharsets.UTF_8);
            } catch (Exception e) {
                AIChatMod.LOGGER.error("保存 aichat 持久化状态失败", e);
            }
        }
    }

    /** 指令日志路径：world/data/aichat/commands.log（记录所有玩家/AI 执行的指令，含 /clear）。 */
    private static Path commandLogPath(MinecraftServer server) {
        return statePath(server).getParent().resolve("commands.log");
    }

    /** Forge CommandEvent：任何指令被执行都会到这里（玩家手动敲的和 AI 执行的都算）。 */
    public static void logCommand(CommandEvent event) {
        try {
            var parse = event.getParseResults();
            CommandSourceStack source = parse.getContext().getSource();
            MinecraftServer server = source.getServer();
            if (server == null) {
                return;
            }
            String executor;
            if (source.getEntity() instanceof ServerPlayer p) {
                executor = p.getGameProfile().getName();
            } else {
                executor = source.getTextName();
            }
            String input = parse.getReader().getString();
            if (input == null || input.isBlank()) {
                return;
            }
            appendCommandLog(server, executor, input);
        } catch (Exception ignored) {
            // 记录失败不影响游戏
        }
    }

    private static void appendCommandLog(MinecraftServer server, String executor, String command) {
        synchronized (STATE_LOCK) {
            try {
                Path p = commandLogPath(server);
                Files.createDirectories(p.getParent());
                if (Files.exists(p) && Files.size(p) > 2 * 1024 * 1024) {
                    Files.move(p, p.getParent().resolve("commands.old.log"), StandardCopyOption.REPLACE_EXISTING);
                }
                String line = "[" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                        + "] " + executor + " > " + command + System.lineSeparator();
                Files.writeString(p, line, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (Exception e) {
                AIChatMod.LOGGER.error("写入指令日志失败", e);
            }
        }
    }

    /** 供 DeepSeek 的 read_log 工具调用：读指令日志（默认）或游戏日志尾部，按关键词过滤。 */
    private String runReadLog(ServerPlayer player, String source, String pattern, int lines) {
        MinecraftServer server = player == null ? null : player.getServer();
        if (server == null) {
            return "服务器不可用，无法读取日志";
        }
        int n = Math.max(1, Math.min(lines <= 0 ? 50 : lines, 200));
        String src = (source == null || source.isBlank()) ? "commands" : source.trim().toLowerCase(Locale.ROOT);
        Path p = "game".equals(src)
                ? FMLPaths.GAMEDIR.get().resolve("logs").resolve("latest.log")
                : commandLogPath(server);
        if (!Files.exists(p)) {
            return "日志文件不存在：" + p;
        }
        try {
            byte[] bytes = Files.readAllBytes(p);
            String text = decodeLog(bytes);
            String[] ls = text.split("\\r?\\n");
            String pat = pattern == null ? "" : pattern.trim().toLowerCase(Locale.ROOT);
            List<String> out = new ArrayList<>();
            for (int i = Math.max(0, ls.length - 500); i < ls.length; i++) {
                if (pat.isEmpty() || ls[i].toLowerCase(Locale.ROOT).contains(pat)) {
                    out.add(ls[i]);
                }
            }
            int from = Math.max(0, out.size() - n);
            StringBuilder sb = new StringBuilder();
            for (int i = from; i < out.size(); i++) {
                sb.append(out.get(i)).append('\n');
                if (sb.length() > 6000) {
                    sb.append("……（结果过长已截断）");
                    break;
                }
            }
            return sb.length() == 0 ? "没有匹配的日志内容" : sb.toString();
        } catch (Exception e) {
            return "读取日志失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** 游戏日志可能是 GBK 或 UTF-8：优先按 UTF-8 解，出现乱码再退回 GBK。 */
    private static String decodeLog(byte[] bytes) {
        String utf8 = new String(bytes, StandardCharsets.UTF_8);
        if (!utf8.contains("\uFFFD")) {
            return utf8;
        }
        return new String(bytes, Charset.forName("GBK"));
    }

    private void sendStatus(ServerPlayer player, String text) {
        MinecraftServer server = player.getServer();
        if (server == null || !server.isRunning()) {
            return;
        }
        server.execute(() -> {
            if (!player.isRemoved()) {
                player.sendSystemMessage(Component.literal("（" + config.getBotName() + " " + text + "）")
                        .withStyle(ChatFormatting.GRAY));
            }
        });
    }

    private static String trimDisplay(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= 60 ? s : s.substring(0, 60) + "…";
    }

    /** 供 DeepSeek 工具循环调用：在服务器主线程执行指令并返回结果文本。 */
    private String runCommandForAi(ServerPlayer player, String command) {
        MinecraftServer server = player.getServer();
        if (server == null || !server.isRunning()) {
            return "服务器不可用，指令未执行";
        }
        Thread serverThread = server.getRunningThread();
        if (Thread.currentThread() == serverThread) {
            return executeCommandWithResult(player, command);
        }
        CompletableFuture<String> future = new CompletableFuture<>();
        server.execute(() -> future.complete(executeCommandWithResult(player, command)));
        try {
            return future.get(15, TimeUnit.SECONDS);
        } catch (Exception e) {
            future.cancel(true);
            return "指令执行超时";
        }
    }

    /** 供 DeepSeek 的 lookup_item 工具调用：在服务器主线程查物品注册表。 */
    private String runLookup(ServerPlayer player, String keyword) {
        MinecraftServer server = player.getServer();
        if (server == null || !server.isRunning()) {
            return "服务器不可用，无法查询物品";
        }
        Thread serverThread = server.getRunningThread();
        if (Thread.currentThread() == serverThread) {
            return lookupItems(keyword);
        }
        CompletableFuture<String> future = new CompletableFuture<>();
        server.execute(() -> future.complete(lookupItems(keyword)));
        try {
            return future.get(15, TimeUnit.SECONDS);
        } catch (Exception e) {
            future.cancel(true);
            return "物品查询超时";
        }
    }

    private static String lookupItems(String keyword) {
        String k = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);
        if (k.isEmpty()) {
            return "关键词为空，请提供要查找的物品名称";
        }
        List<String> terms = expandTerms(k);
        List<String> matches = new ArrayList<>();
        for (ResourceLocation id : BuiltInRegistries.ITEM.keySet()) {
            String full = id.toString();
            String path = id.getPath();
            boolean hit = false;
            for (String t : terms) {
                if (t.length() >= 2 && (full.contains(t) || path.contains(t))) {
                    hit = true;
                    break;
                }
            }
            if (hit) {
                matches.add(full);
                if (matches.size() >= 40) {
                    break;
                }
            }
        }
        if (matches.isEmpty()) {
            return "没有找到匹配的物品，换个关键词试试，比如英文名（pants / sword / infinity）";
        }
        return "找到 " + matches.size() + " 个匹配物品：\n" + String.join("\n", matches);
    }

    /** 供 DeepSeek 的 read_area 工具调用：在服务器主线程读取区域方块。 */
    private String runReadArea(ServerPlayer player, int x1, int y1, int z1, int x2, int y2, int z2, String mode, String world) {
        MinecraftServer server = player.getServer();
        if (server == null || !server.isRunning()) {
            return "服务器不可用，无法读取区域";
        }
        Thread serverThread = server.getRunningThread();
        if (Thread.currentThread() == serverThread) {
            return readArea(player, x1, y1, z1, x2, y2, z2, mode, world);
        }
        CompletableFuture<String> future = new CompletableFuture<>();
        server.execute(() -> future.complete(readArea(player, x1, y1, z1, x2, y2, z2, mode, world)));
        try {
            return future.get(15, TimeUnit.SECONDS);
        } catch (Exception e) {
            future.cancel(true);
            return "读取区域超时";
        }
    }

    private static String readArea(ServerPlayer player, int x1, int y1, int z1, int x2, int y2, int z2, String mode, String world) {
        MinecraftServer server = player.getServer();
        if (server == null || !server.isRunning()) {
            return "服务器不可用，无法读取区域";
        }
        ServerLevel level = player.serverLevel();
        if (world != null && !world.isBlank()) {
            ResourceLocation dimId = ResourceLocation.tryParse(world.trim());
            if (dimId == null) {
                return "世界 ID 格式不对：" + world + "，正确示例：minecraft:overworld";
            }
            ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, dimId);
            ServerLevel target = server.getLevel(key);
            if (target == null) {
                return "找不到世界 " + world + "，可用：minecraft:overworld / minecraft:the_nether / minecraft:the_end";
            }
            level = target;
        }

        int ax = Math.min(x1, x2);
        int bx = Math.max(x1, x2);
        int ay = Math.min(y1, y2);
        int by = Math.max(y1, y2);
        int az = Math.min(z1, z2);
        int bz = Math.max(z1, z2);
        long volume = (long) (bx - ax + 1) * (by - ay + 1) * (bz - az + 1);
        if (volume > 8000) {
            return "区域太大（" + volume + " 个方块），一次最多 8000 个（如 20x20x20），请缩小范围";
        }
        int minY = level.getMinBuildHeight();
        int maxY = level.getMaxBuildHeight() - 1;
        if (ay < minY) {
            ay = minY;
        }
        if (by > maxY) {
            by = maxY;
        }
        if (ay > by) {
            return "Y 坐标超出了这个世界的高度范围（" + minY + "~" + maxY + "）";
        }

        for (int cx = ax >> 4; cx <= bx >> 4; cx++) {
            for (int cz = az >> 4; cz <= bz >> 4; cz++) {
                if (!level.getChunkSource().hasChunk(cx, cz)) {
                    return "区域包含未加载的区块，请靠近一点（或先传送过去）再读取";
                }
            }
        }

        String m = (mode == null || mode.isBlank()) ? "list" : mode.trim().toLowerCase(Locale.ROOT);
        return "map".equals(m) ? readAreaMap(level, ax, ay, az, bx, by, bz) : readAreaList(level, ax, ay, az, bx, by, bz);
    }

    private static String readAreaList(ServerLevel level, int ax, int ay, int az, int bx, int by, int bz) {
        List<String> lines = new ArrayList<>();
        int count = 0;
        boolean truncated = false;
        outer:
        for (int y = ay; y <= by; y++) {
            for (int z = az; z <= bz; z++) {
                for (int x = ax; x <= bx; x++) {
                    String id = blockId(level, x, y, z);
                    if (!isAir(id)) {
                        lines.add(x + "," + y + "," + z + " " + id);
                        count++;
                        if (count >= 400) {
                            truncated = true;
                            break outer;
                        }
                    }
                }
            }
        }
        long volume = (long) (bx - ax + 1) * (by - ay + 1) * (bz - az + 1);
        String header = "区域 " + ax + "," + ay + "," + az + " ~ " + bx + "," + by + "," + bz
                + "，共 " + volume + " 格，非空气方块 " + count + (truncated ? "+（已截断）" : "") + " 个";
        if (count == 0) {
            return header + "，全是空气";
        }
        return header + "\n" + String.join("\n", lines);
    }

    private static String readAreaMap(ServerLevel level, int ax, int ay, int az, int bx, int by, int bz) {
        if (ay != by) {
            return "map 模式只能读单层（y1 必须等于 y2），当前 y 范围是 " + ay + "~" + by
                    + "；要看 3D 请用 list 模式";
        }
        Map<String, Character> legend = new LinkedHashMap<>();
        char next = 'A';
        List<String> rows = new ArrayList<>();
        boolean any = false;
        for (int z = az; z <= bz; z++) {
            StringBuilder row = new StringBuilder("z=" + z + " ");
            for (int x = ax; x <= bx; x++) {
                String id = blockId(level, x, ay, z);
                if (isAir(id)) {
                    row.append('·');
                } else {
                    Character c = legend.get(id);
                    if (c == null) {
                        if (legend.size() >= 52) {
                            return "这层方块种类太多（超过 52 种），请缩小范围或用 list 模式";
                        }
                        c = next++;
                        legend.put(id, c);
                    }
                    row.append(c);
                    any = true;
                }
            }
            rows.add(row.toString());
        }
        if (!any) {
            return "该层 y=" + ay + "（x=" + ax + ".." + bx + "，z=" + az + ".." + bz + "）全是空气";
        }
        StringBuilder out = new StringBuilder("俯视图 x=" + ax + ".." + bx + "，z=" + az + ".." + bz + "，y=" + ay + "，·=空气\n");
        for (Map.Entry<String, Character> e : legend.entrySet()) {
            out.append(e.getValue()).append('=').append(e.getKey()).append(' ');
        }
        out.append('\n');
        for (String row : rows) {
            out.append(row).append('\n');
        }
        return out.toString().trim();
    }

    private static String blockId(ServerLevel level, int x, int y, int z) {
        return BuiltInRegistries.BLOCK.getKey(level.getBlockState(new BlockPos(x, y, z)).getBlock()).toString();
    }

    private static boolean isAir(String id) {
        return "minecraft:air".equals(id) || "minecraft:cave_air".equals(id) || "minecraft:void_air".equals(id);
    }

    /** 旧版直接铺设入口（新流程请走 pixel_plan → confirm_plan → pixel_place）。 */
    private String runPixelArt(ServerPlayer player, String query, String imageUrl, int x, int y, int z, String orientation, int width, String palette) {
        sendStatus(player, "正在搜图转换像素……");
        PixelArtService.Result plan;
        try {
            plan = PixelArtService.createPlan(query, imageUrl, width, palette);
        } catch (Exception e) {
            AIChatMod.LOGGER.error("pixel_art 生成计划失败", e);
            return "像素画生成失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
        if (plan.error != null) {
            return plan.error;
        }
        return runPlacement(player, plan, x, y, z, orientation);
    }

    /** 供 DeepSeek 的 pixel_plan 工具调用：只生成方案，不铺任何方块。 */
    private String runPixelPlan(ServerPlayer player, String query, String imageUrl, String imageId, int width, String palette) {
        sendStatus(player, "正在搜图生成像素方案……");
        PixelArtService.Result plan;
        try {
            plan = PixelArtService.createPlan(query, imageUrl, imageId, width, palette);
        } catch (Exception e) {
            AIChatMod.LOGGER.error("pixel_plan 生成计划失败", e);
            return "像素方案生成失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
        if (plan.error != null) {
            return plan.error;
        }
        String planId = PixelArtService.storePlan(plan);
        return "像素方案已生成：\n"
                + "planId=" + planId + "\n"
                + plan.summary + "\n"
                + "接下来：如果还没验证图片，先调用 see_image 看这张图内容对不对；"
                + "然后把方案（图源/尺寸/planId）告诉玩家，等玩家明确说“画/确认/可以”后，"
                + "调用 confirm_plan（plan_id=" + planId + "），最后再调用 pixel_place 铺。";
    }

    /** 供 DeepSeek 的 confirm_plan 工具调用：玩家确认后标记方案。 */
    private String runPixelConfirm(ServerPlayer player, String planId) {
        if (planId == null || planId.isBlank()) {
            return "confirm_plan 需要 plan_id（pixel_plan 返回的ID）";
        }
        if (!PixelArtService.confirmPlan(planId)) {
            return "方案不存在或已过期，请重新 pixel_plan";
        }
        return "方案 " + planId + " 已确认。现在可以调用 pixel_place 把它铺进世界。";
    }

    /** 供 DeepSeek 的 pixel_place 工具调用：把已确认的方案铺进世界。 */
    private String runPixelPlace(ServerPlayer player, String planId, int x, int y, int z, String orientation) {
        PixelArtService.Result plan = PixelArtService.takePlan(planId, true);
        if (plan == null) {
            return "方案不存在、未确认或已过期：先 pixel_plan 生成方案，玩家确认后 confirm_plan，再 pixel_place。";
        }
        return runPlacement(player, plan, x, y, z, orientation);
    }

    /** 供 DeepSeek 的 edit_image 工具调用：本地裁剪/放大图片，返回新 image_id。 */
    private String runImageEdit(ServerPlayer player, String imageId, String imageUrl, String region, int targetWidth) {
        sendStatus(player, "正在编辑图片（本地裁剪/放大）……");
        PixelArtService.EditResult r = PixelArtService.editImage(imageId, imageUrl, region, targetWidth);
        if (r.error != null) {
            return "图片编辑失败：" + r.error;
        }
        return "图片编辑完成（本地裁剪/放大）：\n"
                + "image_id=" + r.imageId + "\n"
                + "尺寸 " + r.width + "x" + r.height + "，来源：" + r.label + "\n"
                + "接下来：把 image_id 传给 pixel_plan 生成像素方案（width 用大一点，比如 64~96）。";
    }

    /** 供 DeepSeek 的 find_region 工具调用：扫描标记方块，锁定建造范围。 */
    private String runFindRegion(ServerPlayer player) {
        sendStatus(player, "正在扫描范围标记……");
        return serverExecute(player, () -> scanRegion(player));
    }

    private String scanRegion(ServerPlayer player) {
        ResourceLocation markerId = ResourceLocation.tryParse(config.regionMarkerBlock);
        if (markerId == null) {
            return "配置的标记方块无效：" + config.regionMarkerBlock;
        }
        Block marker = BuiltInRegistries.BLOCK.get(markerId);
        if (marker == null || marker == Blocks.AIR) {
            return "标记方块不存在：" + config.regionMarkerBlock + "，请在 config/aichat.json 里改 regionMarkerBlock";
        }
        BlockPos p = player.blockPosition();
        int r = Math.max(8, Math.min(64, config.regionSearchRadius));
        ServerLevel level = (ServerLevel) player.level();
        int y0 = Math.max(level.getMinBuildHeight(), p.getY() - 16);
        int y1 = Math.min(level.getMaxBuildHeight() - 1, p.getY() + 48);
        List<BlockPos> marks = new ArrayList<>();
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                for (int y = y0; y <= y1 && marks.size() < 256; y++) {
                    BlockPos pos = new BlockPos(p.getX() + dx, y, p.getZ() + dz);
                    if (level.getBlockState(pos).is(marker)) {
                        marks.add(pos);
                    }
                }
            }
        }
        if (marks.isEmpty()) {
            return "没找到标记方块「" + config.regionMarkerBlock + "」。请用这个方块放两个对角标记（一个在左下角、一个在右上角），然后让我重新找范围。";
        }
        int x1 = Integer.MAX_VALUE, yMin = Integer.MAX_VALUE, z1 = Integer.MAX_VALUE;
        int x2 = Integer.MIN_VALUE, yMax = Integer.MIN_VALUE, z2 = Integer.MIN_VALUE;
        for (BlockPos m : marks) {
            x1 = Math.min(x1, m.getX());
            yMin = Math.min(yMin, m.getY());
            z1 = Math.min(z1, m.getZ());
            x2 = Math.max(x2, m.getX());
            yMax = Math.max(yMax, m.getY());
            z2 = Math.max(z2, m.getZ());
        }
        RegionBox box = new RegionBox(x1, yMin, z1, x2, yMax, z2,
                level.dimension().location().toString(), System.currentTimeMillis() + REGION_TTL_MS);
        REGIONS.put(player.getUUID(), box);
        saveState(player.getServer());
        long blocks = (long) (x2 - x1 + 1) * (yMax - yMin + 1) * (z2 - z1 + 1);
        return "找到 " + marks.size() + " 个标记方块，建造范围已锁定（2 小时内有效）：\n"
                + "范围 " + x1 + "," + yMin + "," + z1 + " ~ " + x2 + "," + yMax + "," + z2
                + "，共 " + (x2 - x1 + 1) + "x" + (yMax - yMin + 1) + "x" + (z2 - z1 + 1) + " = " + blocks + " 格\n"
                + "之后的 fill/setblock/pixel_place 只能在这个范围内；想换范围就重新放标记再调用 find_region，或用 /aichat region clear 清除。";
    }

    /** 供 DeepSeek 的 material_plan 工具调用：登记生存建造物料清单。 */
    private String runMaterialPlan(ServerPlayer player, SurvivalTools.MaterialReq req) {
        if (req == null) {
            return "material_plan 参数无效";
        }
        List<SurvivalTools.MaterialItem> items = new ArrayList<>();
        List<String> commands = new ArrayList<>();
        String source;
        if (req.planId() != null && !req.planId().isBlank()) {
            PixelArtService.Result plan = PixelArtService.peekPlan(req.planId());
            if (plan == null) {
                return "plan_id 不存在或已过期（15 分钟）：请先重新 pixel_plan 再登记物料";
            }
            PixelArtService.extendPlan(req.planId(), MATERIAL_TTL_MS);
            for (Map.Entry<String, Integer> e : plan.counts.entrySet()) {
                if (!"minecraft:air".equals(e.getKey()) && e.getValue() != null && e.getValue() > 0) {
                    items.add(new SurvivalTools.MaterialItem(e.getKey(), e.getValue()));
                }
            }
            source = "像素方案 " + req.planId() + "（精确统计）";
        } else if (req.commands() != null && !req.commands().isEmpty()) {
            commands = req.commands().stream().map(ChatManager::normCmd).collect(Collectors.toList());
            Map<String, Long> counts = new LinkedHashMap<>();
            for (String cmd : req.commands()) {
                countCommand(cmd, counts);
            }
            for (Map.Entry<String, Long> e : counts.entrySet()) {
                items.add(new SurvivalTools.MaterialItem(e.getKey(), e.getValue().intValue()));
            }
            source = "建筑指令计划（精确统计）";
        } else if (req.items() != null && !req.items().isEmpty()) {
            items = req.items();
            source = "AI 直接提供的清单（不是精确统计，尽量用 plan_id 或 commands）";
        } else {
            return "material_plan 需要 plan_id（像素画）或 commands（建筑指令列表）或 items 清单，三选一";
        }
        if (items.isEmpty()) {
            return "按 " + source + " 没算出任何材料，检查一下 plan_id/commands 是否有效";
        }
        MATERIAL_REQS.put(player.getUUID(), new MaterialReqStore(items, commands, System.currentTimeMillis() + MATERIAL_TTL_MS));
        saveState(player.getServer());
        StringBuilder sb = new StringBuilder("物料清单已登记（精确数量，还没有扣任何物品）：\n");
        long total = 0;
        for (SurvivalTools.MaterialItem mi : items) {
            sb.append("- ").append(mi.count()).append(" x ").append(mi.item()).append('\n');
            total += mi.count();
        }
        sb.append("共 ").append(total).append(" 个（来源：" ).append(source).append("）。\n");
        if (req.x() != 0 || req.y() != 0 || req.z() != 0) {
            sb.append("箱子参考位置 ").append(req.x()).append(',').append(req.y()).append(',').append(req.z())
                    .append("：我会扫描标记范围内（或该位置附近）的所有箱子。\n");
        } else {
            sb.append("请玩家把材料放进箱子（可以放多个箱子），然后告诉我一个箱子位置；放好后我会 check_materials 核对。\n");
        }
        sb.append("材料齐了之后：check_materials 核对 → take_materials 收料 → 然后才能开始施工（7 天内有效）。");
        return sb.toString();
    }

    /** 供 DeepSeek 的 create_material_chest 工具调用：生成空箱子给玩家放材料。 */
    private String runCreateMaterialChest(ServerPlayer player, int x, int y, int z) {
        return serverExecute(player, () -> placeMaterialChest(player, x, y, z));
    }

    private String placeMaterialChest(ServerPlayer player, int x, int y, int z) {
        ServerLevel level = (ServerLevel) player.level();
        BlockPos pos = new BlockPos(x, y, z);
        long now = System.currentTimeMillis();
        RegionBox box = REGIONS.get(player.getUUID());
        if (box != null && box.expiresAt() > now
                && box.world().equals(level.dimension().location().toString())
                && !box.contains(x, y, z)) {
            return "箱子位置在建造范围外（范围 " + box.x1 + "," + box.y1 + "," + box.z1
                    + " ~ " + box.x2 + "," + box.y2 + "," + box.z2 + "），请放在范围内";
        }
        level.setBlock(pos, Blocks.CHEST.defaultBlockState(), 3);
        ChestStore store = MATERIAL_CHESTS.get(player.getUUID());
        if (store == null) {
            store = new ChestStore(new ArrayList<>(), now);
            MATERIAL_CHESTS.put(player.getUUID(), store);
        }
        if (!store.positions().contains(pos)) {
            store.positions().add(pos);
        }
        saveState(player.getServer());
        return "已在 " + x + "," + y + "," + z + " 生成一个空箱子，请玩家把材料放进去；放好后说一声，我会 check_materials 核对。";
    }

    private String runCheckMaterials(ServerPlayer player, int x, int y, int z) {
        return serverExecute(player, () -> chestMaterials(player, x, y, z, false, Map.of()));
    }

    private String runTakeMaterials(ServerPlayer player, int x, int y, int z, Map<String, String> substitutions) {
        return serverExecute(player, () -> chestMaterials(player, x, y, z, true, substitutions));
    }

    private String chestMaterials(ServerPlayer player, int x, int y, int z, boolean take, Map<String, String> substitutions) {
        ServerLevel level = (ServerLevel) player.level();
        List<ChestBlockEntity> chests = new ArrayList<>();
        if (x == 0 && y == 0 && z == 0) {
            ChestStore store = MATERIAL_CHESTS.get(player.getUUID());
            if (store != null) {
                for (BlockPos p : store.positions()) {
                    BlockEntity be = level.getBlockEntity(p);
                    if (be instanceof ChestBlockEntity c) {
                        chests.add(c);
                    }
                }
            }
        } else {
            chests = findChests(player, level, x, y, z);
        }
        if (chests.isEmpty()) {
            return "没找到箱子：先用 create_material_chest 生成一个箱子，或告诉我箱子坐标";
        }
        MaterialReqStore req = MATERIAL_REQS.get(player.getUUID());
        if (req == null || req.expiresAt() < System.currentTimeMillis()) {
            return "还没有登记物料清单：先调用 material_plan";
        }
        Map<String, String> subs = substitutions == null ? Map.of() : substitutions;
        Map<String, Integer> present = new HashMap<>();
        for (ChestBlockEntity chest : chests) {
            Container inv = chest;
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack st = inv.getItem(i);
                if (!st.isEmpty()) {
                    String id = BuiltInRegistries.ITEM.getKey(st.getItem()).toString();
                    present.merge(id, st.getCount(), Integer::sum);
                }
            }
        }
        List<String> missing = new ArrayList<>();
        for (SurvivalTools.MaterialItem mi : req.items()) {
            String need = subs.getOrDefault(mi.item(), mi.item());
            int have = present.entrySet().stream()
                    .filter(e -> normItem(e.getKey()).equals(normItem(need)))
                    .mapToInt(Map.Entry::getValue)
                    .sum();
            if (have < mi.count()) {
                missing.add(mi.item() + (need.equals(mi.item()) ? "" : "（用 " + need + " 替代）")
                        + "：还缺 " + (mi.count() - have));
            }
        }
        if (!missing.isEmpty()) {
            StringBuilder found = new StringBuilder();
            present.entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .limit(12)
                    .forEach(e -> found.append("- ").append(e.getKey()).append(" x ").append(e.getValue()).append('\n'));
            return "在 " + chests.size() + " 个箱子里还缺：\n" + String.join("\n", missing)
                    + (found.length() == 0 ? "" : "\n箱子里现有（可以商量替代）：\n" + found)
                    + "\n（放好后再叫我核对）";
        }
        if (!take) {
            return "物料齐了！在 " + chests.size() + " 个箱子里核对到全部材料：\n" + listMaterial(req.items())
                    + "\n调用 take_materials 从箱子收料后就能开始施工。";
        }
        for (ChestBlockEntity chest : chests) {
            Container inv = chest;
            for (SurvivalTools.MaterialItem mi : req.items()) {
                int remain = mi.count();
                String need = subs.getOrDefault(mi.item(), mi.item());
                for (int i = 0; i < inv.getContainerSize() && remain > 0; i++) {
                    ItemStack st = inv.getItem(i);
                    if (!st.isEmpty() && normItem(BuiltInRegistries.ITEM.getKey(st.getItem()).toString()).equals(normItem(need))) {
                        int n = Math.min(remain, st.getCount());
                        inv.removeItem(i, n);
                        remain -= n;
                    }
                }
            }
            inv.setChanged();
        }
        MATERIAL_REQS.remove(player.getUUID());
        MATERIAL_CHESTS.remove(player.getUUID());
        Set<String> allowed = req.commands().isEmpty() ? null : new LinkedHashSet<>(req.commands());
        BUILD_APPROVED.put(player.getUUID(), new BuildApproval(allowed, subs, System.currentTimeMillis() + BUILD_TTL_MS));
        saveState(player.getServer());
        return "已从 " + chests.size() + " 个箱子收走全部材料（" + listMaterial(req.items())
                + "），可以开始建造了（7 天内有效"
                + (allowed == null ? "，像素画按确认的方案铺" : "，只能执行清单里的 " + req.commands().size() + " 条指令")
                + (subs.isEmpty() ? "" : "，替代关系：" + subs.entrySet().stream()
                        .map(e -> normItem(e.getKey()) + "→" + normItem(e.getValue()))
                        .collect(Collectors.joining("，")) + "，施工时会自动换成替代品方块") + "）。";
    }

    /** 找箱子：有生效的建造范围就扫整个范围，否则扫指定位置周围 16 格。 */
    private List<ChestBlockEntity> findChests(ServerPlayer player, ServerLevel level, int x, int y, int z) {
        List<ChestBlockEntity> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        int x1, y1, z1, x2, y2, z2;
        RegionBox box = REGIONS.get(player.getUUID());
        if (box != null && box.expiresAt() > now
                && box.world().equals(level.dimension().location().toString())) {
            x1 = box.x1();
            y1 = box.y1();
            z1 = box.z1();
            x2 = box.x2();
            y2 = box.y2();
            z2 = box.z2();
        } else {
            int r = 16;
            x1 = x - r;
            y1 = Math.max(level.getMinBuildHeight(), y - r);
            z1 = z - r;
            x2 = x + r;
            y2 = Math.min(level.getMaxBuildHeight() - 1, y + r);
            z2 = z + r;
        }
        // 按区块遍历，只检查每个区块里已有的方块实体，避免大范围逐格 getBlockEntity
        for (int cx = x1 >> 4; cx <= x2 >> 4; cx++) {
            for (int cz = z1 >> 4; cz <= z2 >> 4; cz++) {
                ChunkAccess chunk = level.getChunk(cx, cz, ChunkStatus.FULL, false);
                if (!(chunk instanceof LevelChunk lc)) {
                    continue;
                }
                for (Map.Entry<BlockPos, BlockEntity> e : lc.getBlockEntities().entrySet()) {
                    BlockPos p = e.getKey();
                    if (p.getX() >= x1 && p.getX() <= x2
                            && p.getY() >= y1 && p.getY() <= y2
                            && p.getZ() >= z1 && p.getZ() <= z2
                            && e.getValue() instanceof ChestBlockEntity chest) {
                        out.add(chest);
                    }
                }
            }
        }
        return out;
    }

    private String listMaterial(List<SurvivalTools.MaterialItem> items) {
        return items.stream()
                .map(mi -> mi.count() + " x " + mi.item())
                .collect(Collectors.joining("，"));
    }

    private static String normItem(String s) {
        String r = s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
        if (r.startsWith("minecraft:")) {
            r = r.substring(10);
        }
        return r;
    }

    /** 标准化指令（去斜杠、压空格、小写），用于和已批准的施工计划比对。 */
    private static String normCmd(String s) {
        String r = s == null ? "" : s.trim();
        if (r.startsWith("/")) {
            r = r.substring(1);
        }
        return r.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }

    /** 从 fill/setblock 指令精确统计每种方块数量。 */
    private static void countCommand(String c, Map<String, Long> counts) {
        Matcher mf = FILL_MAT.matcher(c);
        if (mf.find()) {
            long v = (long) (Integer.parseInt(mf.group(4)) - Integer.parseInt(mf.group(1)) + 1)
                    * (Integer.parseInt(mf.group(5)) - Integer.parseInt(mf.group(2)) + 1)
                    * (Integer.parseInt(mf.group(6)) - Integer.parseInt(mf.group(3)) + 1);
            counts.merge(mf.group(7), v, Long::sum);
            return;
        }
        Matcher ms = SETBLOCK_MAT.matcher(c);
        if (ms.find()) {
            counts.merge(ms.group(4), 1L, Long::sum);
        }
    }

    /** 把指令里的方块替换成玩家提供的替代品（如绿色陶瓦 → 西瓜）。 */
    private static String applySubstitutions(String c, String first, Map<String, String> subs) {
        Pattern p = "fill".equals(first) ? SUB_FILL : SUB_SETBLOCK;
        Matcher m = p.matcher(c);
        if (!m.find()) {
            return c;
        }
        String token = m.group(3);
        String rep = null;
        for (Map.Entry<String, String> e : subs.entrySet()) {
            if (normItem(e.getKey()).equals(normItem(token))) {
                rep = e.getValue();
                break;
            }
        }
        if (rep == null) {
            return c;
        }
        return c.substring(0, m.start(3)) + rep + c.substring(m.end(3));
    }

    /** 供 DeepSeek 的 confirm_survival_give 工具调用：玩家确认后放行一次 give/item/loot。 */
    private String runConfirmGive(ServerPlayer player) {
        APPROVED_GIVE.put(player.getUUID(), System.currentTimeMillis() + GIVE_TTL_MS);
        return "已确认给物品（10 分钟内有效，只放行一次）。现在可以执行 give/item/loot 指令了。";
    }

    /** 供 DeepSeek 的 read_block 工具调用：读方块实体 NBT（容器/机器内部数据）。 */
    private String runReadBlock(ServerPlayer player, int x, int y, int z, String world) {
        return serverExecute(player, () -> readBlockData(player, x, y, z, world));
    }

    private String readBlockData(ServerPlayer player, int x, int y, int z, String world) {
        MinecraftServer server = player.getServer();
        if (server == null) {
            return "服务器不可用";
        }
        ServerLevel level;
        if (world == null || world.isBlank()) {
            level = (ServerLevel) player.level();
        } else {
            ResourceLocation dimId = ResourceLocation.tryParse(world);
            if (dimId == null) {
                return "世界 ID 无效：" + world;
            }
            level = server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
            if (level == null) {
                return "世界不存在：" + world;
            }
        }
        BlockPos pos = new BlockPos(x, y, z);
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) {
            return "(" + x + "," + y + "," + z + ") 是普通方块（"
                    + BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()) + "），没有内部数据";
        }
        try {
            CompoundTag tag = be.saveWithFullMetadata();
            return "方块实体：" + BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType())
                    + "（" + BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).getBlock()) + "）\n"
                    + "NBT：" + truncateText(tag.toString(), 6000);
        } catch (Exception e) {
            return "读取 NBT 失败：" + e.getMessage();
        }
    }

    /** 供 DeepSeek 的 read_item 工具调用：读玩家身上物品（精妙背包等内容在 NBT 里）。 */
    private String runReadItem(ServerPlayer player, String target) {
        return serverExecute(player, () -> readItemData(player, target));
    }

    private String readItemData(ServerPlayer player, String target) {
        ItemStack stack = resolveSlot(player, target);
        if (stack == null) {
            return "无法解析目标：" + target + "（用 mainhand/offhand/0~35/armor.0~3）";
        }
        if (stack.isEmpty()) {
            return "位置 " + target + " 是空的";
        }
        String nbt = stack.getTag() == null ? "（无额外 NBT）" : stack.getTag().toString();
        return "物品：" + BuiltInRegistries.ITEM.getKey(stack.getItem()) + " x" + stack.getCount()
                + "\nNBT：" + truncateText(nbt, 6000);
    }

    private static ItemStack resolveSlot(ServerPlayer player, String target) {
        String t = target == null ? "" : target.trim().toLowerCase(Locale.ROOT);
        if (t.equals("mainhand") || t.equals("hand") || t.equals("主手")) {
            return player.getMainHandItem();
        }
        if (t.equals("offhand") || t.equals("副手")) {
            return player.getOffhandItem();
        }
        if (t.startsWith("armor.")) {
            try {
                int i = Integer.parseInt(t.substring(6));
                if (i >= 0 && i < player.getInventory().armor.size()) {
                    return player.getInventory().armor.get(i);
                }
            } catch (NumberFormatException ignored) {
                // fallthrough
            }
            return null;
        }
        if (t.matches("\\d+")) {
            try {
                int i = Integer.parseInt(t);
                if (i >= 0 && i < player.getInventory().getContainerSize()) {
                    return player.getInventory().getItem(i);
                }
            } catch (NumberFormatException ignored) {
                // fallthrough
            }
            return null;
        }
        return null;
    }

    /** 供 DeepSeek 的 lookup_recipe 工具调用：扫服务端配方库（等价 JEI 配方/用途）。 */
    private String runLookupRecipe(ServerPlayer player, String item) {
        return serverExecute(player, () -> lookupRecipeData(player, item));
    }

    private String lookupRecipeData(ServerPlayer player, String item) {
        MinecraftServer server = player.getServer();
        if (server == null) {
            return "服务器不可用";
        }
        if (item == null || item.isBlank()) {
            return "lookup_recipe 需要 item（物品ID）";
        }
        String target = normItem(item);
        RecipeManager rm = server.getRecipeManager();
        RegistryAccess regs = server.registryAccess();
        List<String> makes = new ArrayList<>();
        List<String> uses = new ArrayList<>();
        int scanned = 0;
        for (ResourceLocation id : rm.getRecipeIds().toList()) {
            Optional<? extends Recipe<?>> opt = rm.byKey(id);
            if (opt.isEmpty()) {
                continue;
            }
            Recipe<?> r = opt.get();
            scanned++;
            try {
                ItemStack result = r.getResultItem(regs);
                if (normItem(BuiltInRegistries.ITEM.getKey(result.getItem()).toString()).equals(target)) {
                    makes.add(describeRecipe(r, regs));
                }
                boolean used = false;
                for (Ingredient ing : r.getIngredients()) {
                    for (ItemStack st : ing.getItems()) {
                        if (normItem(BuiltInRegistries.ITEM.getKey(st.getItem()).toString()).equals(target)) {
                            used = true;
                            break;
                        }
                    }
                    if (used) {
                        break;
                    }
                }
                if (used) {
                    uses.add(describeRecipe(r, regs));
                }
            } catch (Exception ignored) {
                // 跳过解析失败的配方
            }
            if (scanned >= 20000 || (makes.size() >= 10 && uses.size() >= 10)) {
                break;
            }
        }
        StringBuilder sb = new StringBuilder("物品 " + item + "：\n");
        sb.append("【能合成它】\n");
        if (makes.isEmpty()) {
            sb.append("没找到（可能只能通过非合成途径获得，或配方类型特殊）\n");
        } else {
            sb.append(String.join("\n", makes.subList(0, Math.min(10, makes.size())))).append('\n');
        }
        sb.append("【它作为材料的用途】\n");
        if (uses.isEmpty()) {
            sb.append("没找到\n");
        } else {
            sb.append(String.join("\n", uses.subList(0, Math.min(10, uses.size())))).append('\n');
        }
        sb.append("（扫描 ").append(scanned).append(" 条配方）");
        return sb.toString();
    }

    private static String describeRecipe(Recipe<?> r, RegistryAccess regs) {
        StringBuilder sb = new StringBuilder("[");
        sb.append(BuiltInRegistries.RECIPE_TYPE.getKey(r.getType())).append("] ");
        boolean first = true;
        for (Ingredient ing : r.getIngredients()) {
            ItemStack[] items = ing.getItems();
            if (items.length == 0) {
                continue;
            }
            ItemStack st = items[0];
            if (!first) {
                sb.append(" + ");
            }
            sb.append(BuiltInRegistries.ITEM.getKey(st.getItem()).getPath()).append(" x").append(st.getCount());
            first = false;
        }
        ItemStack res = r.getResultItem(regs);
        sb.append(" → ").append(res.getCount()).append("x ").append(BuiltInRegistries.ITEM.getKey(res.getItem()));
        return sb.toString();
    }

    private static String truncateText(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…（截断）";
    }

    /** 在服务器主线程执行的小任务（找范围/查箱子）。 */
    private String serverExecute(ServerPlayer player, java.util.function.Supplier<String> task) {
        MinecraftServer server = player.getServer();
        if (server == null || !server.isRunning()) {
            return "服务器不可用";
        }
        if (Thread.currentThread() == server.getRunningThread()) {
            return task.get();
        }
        CompletableFuture<String> future = new CompletableFuture<>();
        server.execute(() -> future.complete(task.get()));
        try {
            return future.get(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            future.cancel(true);
            return "操作超时";
        }
    }

    /** /aichat region clear：清除当前玩家的建造范围。 */
    public static String clearRegion(ServerPlayer player) {
        REGIONS.remove(player.getUUID());
        saveState(player.getServer());
        return "已清除建造范围标记";
    }

    /** /aichat region info：查看当前玩家的建造范围。 */
    public static String regionInfo(ServerPlayer player) {
        RegionBox b = REGIONS.get(player.getUUID());
        if (b == null || b.expiresAt() < System.currentTimeMillis()) {
            return "还没有划定建造范围：用「" + AIChatMod.get().getConfig().regionMarkerBlock
                    + "」放两个对角标记，然后让 AI 调用 find_region";
        }
        return "当前建造范围：" + b.x1 + "," + b.y1 + "," + b.z1 + " ~ " + b.x2 + "," + b.y2 + "," + b.z2;
    }

    /** 供 DeepSeek 的 see_image 工具调用：用免费视觉模型识别图片；没配视觉模型时回退 Qwen。 */
    private String runSeeImage(ServerPlayer player, String imageUrl, String question) {
        sendStatus(player, "正在用免费视觉模型看图……");
        String base = config.visionBaseUrl;
        String key = config.visionApiKey;
        String model = config.visionModel;
        if (key == null || key.isBlank()) {
            base = config.qwenBaseUrl;
            key = config.qwenApiKey;
            model = config.qwenVisionModel;
        }
        if (key == null || key.isBlank()) {
            return "没有配置看图模型：请在 config/aichat.json 里填 visionApiKey（免费智谱 GLM-4.6V-Flash）或 qwenApiKey";
        }
        try {
            String answer = QwenService.seeImage(base, key, model, imageUrl, question);
            return "识图结果：\n" + answer;
        } catch (Exception e) {
            AIChatMod.LOGGER.error("see_image 失败", e);
            return "识图失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** 供 DeepSeek 的 generate_image 工具调用：默认免费生图（智谱 CogView），玩家明确要求才用付费 Qwen → 转像素 → 铺方块。 */
    private String runGenerateImage(ServerPlayer player, String prompt, String size, boolean usePaid, int x, int y, int z, String orientation, int width, String palette) {
        String freeKey = (config.freeImageApiKey == null || config.freeImageApiKey.isBlank())
                ? config.visionApiKey : config.freeImageApiKey;
        String freeBase = (config.freeImageBaseUrl == null || config.freeImageBaseUrl.isBlank())
                ? config.visionBaseUrl : config.freeImageBaseUrl;
        String freeModel = (config.freeImageModel == null || config.freeImageModel.isBlank())
                ? "cogview-3-flash" : config.freeImageModel.trim();
        boolean hasFree = freeKey != null && !freeKey.isBlank();
        boolean hasQwen = config.qwenApiKey != null && !config.qwenApiKey.isBlank();
        if (!hasFree && !hasQwen) {
            return "没有可用的生图模型：请配置 visionApiKey（免费智谱 CogView-3-Flash）或 qwenApiKey（千问）";
        }
        if (usePaid && !hasQwen) {
            return "玩家要求用千问付费生图，但 qwenApiKey 未配置";
        }
        String effSize = (size == null || size.isBlank()) ? config.qwenImageSize : size.trim();
        BufferedImage img = null;
        String usedProvider = null;
        String lastError = null;
        if (usePaid) {
            sendStatus(player, "按玩家要求使用 Qwen（每张约 0.2 元）……");
            try {
                img = QwenService.generateImage(config.qwenBaseUrl, config.qwenApiKey, config.qwenImageModel, prompt, effSize);
                usedProvider = config.qwenImageModel;
            } catch (Exception e) {
                AIChatMod.LOGGER.error("generate_image(Qwen) 失败", e);
                lastError = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            if (img == null) {
                return "千问生图失败：" + lastError;
            }
        } else if (hasFree) {
            sendStatus(player, "正在用免费模型生图（CogView-3-Flash）……");
            try {
                img = QwenService.generateImage(freeBase, freeKey, freeModel, prompt, effSize.replace('*', 'x'));
                usedProvider = "CogView-3-Flash（免费）";
            } catch (Exception e) {
                AIChatMod.LOGGER.warn("CogView 免费生图失败", e);
                lastError = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            if (img == null) {
                return "免费生图失败（CogView：" + lastError + "）。不会自动改用付费的千问；如果玩家愿意花钱，请让玩家明确说“用千问/用付费生图”，再用 use_paid=true 重试。";
            }
        } else {
            sendStatus(player, "正在用 Qwen 生图（每张约 0.2 元）……");
            try {
                img = QwenService.generateImage(config.qwenBaseUrl, config.qwenApiKey, config.qwenImageModel, prompt, effSize);
                usedProvider = config.qwenImageModel;
            } catch (Exception e) {
                AIChatMod.LOGGER.error("generate_image(Qwen) 失败", e);
                lastError = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            if (img == null) {
                return "千问生图失败：" + lastError;
            }
        }
        sendStatus(player, "正在转换像素……");
        PixelArtService.Result plan = PixelArtService.createPlanFromImage(img, usedProvider + " 生成图：" + prompt, width, palette);
        if (plan.error != null) {
            return plan.error;
        }
        return runPlacement(player, plan, x, y, z, orientation);
    }

    /** 在服务器主线程把像素计划铺进世界（供 pixel_art / generate_image 共用）。 */
    private String runPlacement(ServerPlayer player, PixelArtService.Result plan, int x, int y, int z, String orientation) {
        sendStatus(player, "正在铺 " + plan.blocks + " 个方块……");
        MinecraftServer server = player.getServer();
        if (server == null || !server.isRunning()) {
            return "服务器不可用，无法铺方块";
        }
        Thread serverThread = server.getRunningThread();
        if (Thread.currentThread() == serverThread) {
            return placePixelPlan(player, plan, x, y, z, orientation);
        }
        CompletableFuture<String> future = new CompletableFuture<>();
        server.execute(() -> future.complete(placePixelPlan(player, plan, x, y, z, orientation)));
        try {
            return future.get(120, TimeUnit.SECONDS);
        } catch (Exception e) {
            future.cancel(true);
            return "铺方块超时（可能已完成一部分）";
        }
    }

    private String placePixelPlan(ServerPlayer player, PixelArtService.Result plan, int x, int y, int z, String orientation) {
        String orient = (orientation == null || orientation.isBlank()) ? "flat" : orientation.trim().toLowerCase(Locale.ROOT);
        boolean wall = "wall".equals(orient);
        int ok = 0;
        int fail = 0;
        List<String> errors = new ArrayList<>();
        for (PixelArtService.FillRun run : plan.runs) {
            String cmd = wall
                    ? "/fill " + (x + run.xStart()) + " " + (y + plan.height - 1 - run.j()) + " " + z + " "
                            + (x + run.xEnd()) + " " + (y + plan.height - 1 - run.j()) + " " + z + " " + run.block()
                    : "/fill " + (x + run.xStart()) + " " + y + " " + (z + run.j()) + " "
                            + (x + run.xEnd()) + " " + y + " " + (z + run.j()) + " " + run.block();
            String result = runCommandQuiet(player, cmd);
            if (result != null && result.startsWith("指令执行失败")) {
                fail++;
                if (errors.size() < 3) {
                    errors.add(result.length() > 120 ? result.substring(0, 120) : result);
                }
            } else {
                ok++;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append(plan.summary).append('\n');
        sb.append("位置 ").append(x).append(',').append(y).append(',').append(z)
                .append("，朝向 ").append(wall ? "wall（竖着）" : "flat（平着）").append('\n');
        sb.append("fill 指令成功 ").append(ok).append(" 条，失败 ").append(fail).append(" 条");
        if (!errors.isEmpty()) {
            sb.append("\n失败示例：").append(String.join(" | ", errors));
        }
        if (!plan.grid.isBlank()) {
            sb.append('\n').append(plan.grid);
        }
        return sb.toString();
    }

    private static List<String> expandTerms(String k) {
        LinkedHashSet<String> terms = new LinkedHashSet<>();
        terms.add(k);
        for (Map.Entry<String, String[]> e : ITEM_ALIASES.entrySet()) {
            if (k.contains(e.getKey())) {
                for (String v : e.getValue()) {
                    terms.add(v);
                }
            }
        }
        for (String part : k.split("[\\s,，、/;；]+")) {
            if (!part.isBlank()) {
                terms.add(part);
            }
        }
        return new ArrayList<>(terms);
    }

    private static Map<String, String[]> buildAliases() {
        Map<String, String[]> map = new HashMap<>();
        map.put("护腿", new String[]{"leggings", "pants"});
        map.put("裤", new String[]{"leggings", "pants"});
        map.put("腿", new String[]{"leggings", "pants"});
        map.put("鞋", new String[]{"boots"});
        map.put("靴", new String[]{"boots"});
        map.put("头盔", new String[]{"helmet"});
        map.put("盔", new String[]{"helmet"});
        map.put("胸甲", new String[]{"chestplate"});
        map.put("胸", new String[]{"chestplate"});
        map.put("剑", new String[]{"sword"});
        map.put("镐", new String[]{"pickaxe"});
        map.put("斧", new String[]{"axe"});
        map.put("铲", new String[]{"shovel"});
        map.put("锹", new String[]{"shovel"});
        map.put("锄", new String[]{"hoe"});
        map.put("弓", new String[]{"bow"});
        map.put("箭", new String[]{"arrow"});
        map.put("钻石", new String[]{"diamond"});
        map.put("铁", new String[]{"iron"});
        map.put("金", new String[]{"gold"});
        map.put("绿宝石", new String[]{"emerald"});
        map.put("无尽", new String[]{"infinity"});
        map.put("幸运", new String[]{"lucky"});
        map.put("女仆", new String[]{"touhou_little_maid"});
        map.put("方块", new String[]{"block"});
        map.put("箱子", new String[]{"chest"});
        map.put("末影", new String[]{"ender"});
        map.put("下界", new String[]{"nether"});
        map.put("地狱", new String[]{"nether"});
        map.put("药水", new String[]{"potion"});
        map.put("附魔", new String[]{"enchanted"});
        map.put("石头", new String[]{"stone"});
        map.put("木头", new String[]{"log", "plank"});
        map.put("床", new String[]{"bed"});
        map.put("门", new String[]{"door"});
        map.put("楼梯", new String[]{"stair"});
        map.put("栅栏", new String[]{"fence"});
        map.put("玻璃", new String[]{"glass"});
        map.put("羊毛", new String[]{"wool"});
        return map;
    }

    private void processReply(ServerPlayer player, String reply) {
        MinecraftServer server = player.getServer();
        if (server == null || !server.isRunning() || player.isRemoved()) {
            return;
        }

        String newName = extractFirst(RENAME, reply);
        String newPersona = extractFirst(PERSONA, reply);
        List<String> commands = extractAll(CMD, reply);

        String cleaned = reply
                .replaceAll("\\[改名:[^\\]]*\\]", "")
                .replaceAll("\\[人设:[^\\]]*\\]", "")
                .replaceAll("\\[CMD:[^\\]]*\\]", "")
                .trim();
        if (cleaned.isEmpty()) {
            cleaned = "嗯？有什么需要帮忙的吗？";
        }

        String botName = config.getBotName();
        server.getPlayerList().broadcastSystemMessage(Component.literal("[" + botName + "] " + cleaned), false);

        Deque<ChatMessage> playerMemory = memories.computeIfAbsent(player.getUUID(), k -> new ArrayDeque<>());
        synchronized (playerMemory) {
            playerMemory.addLast(new ChatMessage("assistant", cleaned));
            trimMemory(playerMemory);
        }

        if (newName != null) {
            config.rename(newName);
            server.getPlayerList().broadcastSystemMessage(
                    Component.literal("（改名成功：以后叫我 " + config.getBotName() + "，用 " + config.getTrigger() + " 找我）").withStyle(ChatFormatting.GRAY),
                    false);
        }
        if (newPersona != null) {
            config.setPersona(newPersona);
            player.sendSystemMessage(Component.literal("（人设已更新~）").withStyle(ChatFormatting.GRAY));
        }
        for (String cmd : commands) {
            executeCommand(player, cmd);
        }
    }

    private void executeCommand(ServerPlayer player, String command) {
        executeCommandWithResult(player, command);
    }

    private String executeCommandWithResult(ServerPlayer player, String command) {
        return executeCommandInternal(player, command, true);
    }

    /** 执行指令但不在玩家聊天框逐条转发输出（像素画铺方块用，避免刷屏）。 */
    private String runCommandQuiet(ServerPlayer player, String command) {
        return executeCommandInternal(player, command, false);
    }

    private String executeCommandInternal(ServerPlayer player, String command, boolean notify) {
        String c = command == null ? "" : command.trim();
        if (c.startsWith("/")) {
            c = c.substring(1);
        }
        if (c.isEmpty()) {
            return "指令为空";
        }
        String first = c.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        // 兼容 minecraft:op / minecraft:ban 这种带命名空间前缀的写法，避免绕过黑名单
        String bare = first.contains(":") ? first.substring(first.indexOf(':') + 1) : first;
        if (config.commandBlacklist.contains(bare)) {
            if (notify) {
                player.sendSystemMessage(Component.literal("（" + config.getBotName() + "：指令 /" + first + " 被安全黑名单拦下了）").withStyle(ChatFormatting.RED));
            }
            return "被安全黑名单拦截：" + bare;
        }
        long now = System.currentTimeMillis();
        boolean creative = player.gameMode.getGameModeForPlayer() == GameType.CREATIVE;
        // 生存/冒险：给物品必须先经过玩家明确确认（confirm_survival_give），且只放行一次
        if (!creative && (bare.equals("give") || bare.equals("item") || bare.equals("loot"))) {
            Long ok = APPROVED_GIVE.get(player.getUUID());
            if (ok == null || ok < now) {
                return "生存模式下给物品需要玩家明确确认：请先问玩家是否确认要这些物品，玩家同意后调用 confirm_survival_give，再重新执行该指令。";
            }
            APPROVED_GIVE.remove(player.getUUID());
        }
        // 生存/冒险：改方块/建造必须先走物料流程（material_plan → 箱子 → take_materials）
        if (!creative && (bare.equals("fill") || bare.equals("setblock") || bare.equals("clone") || bare.equals("place"))) {
            BuildApproval ok = BUILD_APPROVED.get(player.getUUID());
            if (ok == null || ok.expiresAt() < now) {
                return "生存模式下建造/改方块需要先走物料流程：material_plan 列清单 → 玩家把材料放进箱子 → check_materials → take_materials 收料后才能施工。";
            }
            if (ok.allowedCommands() != null && !ok.allowedCommands().contains(normCmd(c))) {
                return "这条指令不在已批准的物料施工计划里：请把要执行的指令先全部列进 material_plan 的 commands，重新收料后再执行。";
            }
            if (ok.substitutions() != null && !ok.substitutions().isEmpty()
                    && (bare.equals("fill") || bare.equals("setblock"))) {
                c = applySubstitutions(c, bare, ok.substitutions());
            }
        }
        // 划了建造范围时，fill/setblock/clone 的坐标必须在范围内
        RegionBox box = REGIONS.get(player.getUUID());
        if (box != null && box.expiresAt() > now
                && box.world().equals(player.level().dimension().location().toString())) {
            String guard = regionGuard(c, bare, box);
            if (guard != null) {
                return guard;
            }
        }
        try {
            // 以“请求者自己的权限”执行：没 OP 的话，指令会被游戏自己拒绝
            MinecraftServer server = player.getServer();
            if (server != null) {
                CapturingOutput output = new CapturingOutput();
                CommandSourceStack source = player.createCommandSourceStack().withSource(output);
                int result = server.getCommands().performPrefixedCommand(source, "/" + c);
                String log = output.getLog().trim();
                if (!log.isEmpty() && notify) {
                    for (String line : log.split("\\R")) {
                        if (!line.isBlank()) {
                            player.sendSystemMessage(Component.literal(line).withStyle(ChatFormatting.GRAY));
                        }
                    }
                }
                // 成败细节全部交给 DeepSeek 自然回复，这里不再发固定句子
                return log.isEmpty()
                        ? (result == 0 ? "指令执行失败：/" + c : "指令执行成功：/" + c)
                        : (result == 0 ? "指令执行失败：/" + c + "\n" + log : "指令执行成功：/" + c + "\n" + log);
            }
            return "服务器不可用";
        } catch (Exception e) {
            AIChatMod.LOGGER.error("Failed to execute command: /{}", c, e);
            return "指令执行出错：" + e.getMessage();
        }
    }

    private static String regionGuard(String c, String first, RegionBox box) {
        int[] nums = null;
        if ("fill".equals(first)) {
            nums = ints(FILL_P, c, 6);
        } else if ("setblock".equals(first)) {
            nums = ints(SETBLOCK_P, c, 3);
        } else if ("clone".equals(first)) {
            nums = ints(CLONE_P, c, 9);
        }
        if (nums == null) {
            return null;
        }
        for (int i = 0; i < nums.length; i += 3) {
            if (!box.contains(nums[i], nums[i + 1], nums[i + 2])) {
                return "指令坐标超出划定的建造范围（" + box.x1 + "," + box.y1 + "," + box.z1
                        + " ~ " + box.x2 + "," + box.y2 + "," + box.z2 + "），不能执行，请在这个范围内施工。";
            }
        }
        // clone 的目标区域会延伸到 (x3+dx, y3+dy, z3+dz)，对角两点都在范围内才算整块都在
        if ("clone".equals(first) && nums.length >= 9) {
            int dx = nums[3] - nums[0];
            int dy = nums[4] - nums[1];
            int dz = nums[5] - nums[2];
            if (!box.contains(nums[6] + dx, nums[7] + dy, nums[8] + dz)) {
                return "clone 的目标区域超出了划定的建造范围（" + box.x1 + "," + box.y1 + "," + box.z1
                        + " ~ " + box.x2 + "," + box.y2 + "," + box.z2 + "），不能执行，请在这个范围内施工。";
            }
        }
        return null;
    }

    private static int[] ints(Pattern p, String c, int n) {
        Matcher m = p.matcher(c);
        if (!m.find()) {
            return null;
        }
        int[] out = new int[n];
        for (int i = 0; i < n; i++) {
            out[i] = Integer.parseInt(m.group(i + 1));
        }
        return out;
    }

    private static final class CapturingOutput implements CommandSource {
        private final StringBuilder log = new StringBuilder();

        @Override
        public void sendSystemMessage(Component component) {
            append(component.getString());
        }

        @Override
        public boolean acceptsSuccess() {
            return true;
        }

        @Override
        public boolean acceptsFailure() {
            return true;
        }

        @Override
        public boolean shouldInformAdmins() {
            return false;
        }

        private void append(String s) {
            if (s != null && !s.isBlank()) {
                log.append(s).append('\n');
            }
        }

        String getLog() {
            return log.toString();
        }
    }

    private void trimMemory(Deque<ChatMessage> memory) {
        int max = Math.max(2, config.memoryMessages * 2);
        while (memory.size() > max) {
            memory.removeFirst();
        }
    }

    /** 清理所有过期的范围/给物品确认/物料清单/施工许可，防止长期运行堆积。 */
    private static void cleanupExpired() {
        long now = System.currentTimeMillis();
        REGIONS.entrySet().removeIf(e -> e.getValue().expiresAt() < now);
        APPROVED_GIVE.entrySet().removeIf(e -> e.getValue() < now);
        MATERIAL_REQS.entrySet().removeIf(e -> e.getValue().expiresAt() < now);
        BUILD_APPROVED.entrySet().removeIf(e -> e.getValue().expiresAt() < now);
        MATERIAL_CHESTS.entrySet().removeIf(e -> e.getValue().createdAt() + MATERIAL_TTL_MS < now);
    }

    private static String extractFirst(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        return m.find() ? m.group(1).trim() : null;
    }

    private static List<String> extractAll(Pattern pattern, String text) {
        List<String> out = new ArrayList<>();
        Matcher m = pattern.matcher(text);
        while (m.find()) {
            out.add(m.group(1).trim());
        }
        return out;
    }
}
