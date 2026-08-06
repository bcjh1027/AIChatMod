package com.example.aichat.chat;

import com.example.aichat.config.ModConfig;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.ServerChatEvent;
import net.minecraftforge.event.CommandEvent;
import net.minecraftforge.event.server.ServerStartingEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

public class ChatListener {

    private final ChatManager manager;

    public ChatListener(ModConfig config) {
        this.manager = new ChatManager(config);
    }

    @SubscribeEvent
    public void onServerStarting(ServerStartingEvent event) {
        ChatManager.loadState(event.getServer());
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent event) {
        ChatManager.saveState(event.getServer());
    }

    /** 任何指令被执行都记录到指令日志（含玩家手动敲的 /clear 等），供 AI 用 read_log 排查。 */
    @SubscribeEvent
    public void onCommand(CommandEvent event) {
        ChatManager.logCommand(event);
    }

    @SubscribeEvent
    public void onServerChat(ServerChatEvent event) {
        ServerPlayer player = event.getPlayer();
        if (player == null || player.level().isClientSide) {
            return;
        }
        String raw = event.getRawText();
        if (raw == null || raw.isEmpty()) {
            return;
        }
        ChatManager.TriggerMatch match = manager.match(raw);
        if (match == null) {
            return;
        }
        // 不取消事件：玩家自己的消息正常显示在聊天里，AI 回复随后广播
        String content = raw.substring(match.trigger().length()).trim();
        manager.handle(player, content, match.oldName());
    }
}
