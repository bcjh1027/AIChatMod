package com.example.aichat.command;

import com.example.aichat.AIChatMod;
import com.example.aichat.chat.ChatManager;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

public class AIChatCommands {

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("aichat")
                .requires(source -> source.hasPermission(2))
                .then(Commands.literal("name")
                        .then(Commands.argument("name", StringArgumentType.greedyString())
                                .executes(context -> {
                                    String name = StringArgumentType.getString(context, "name");
                                    boolean ok = AIChatMod.get().getConfig().rename(name);
                                    if (ok) {
                                        context.getSource().sendSuccess(() -> Component.literal("AI 名字已改为：" + AIChatMod.get().getConfig().getBotName() + "，触发口令：" + AIChatMod.get().getConfig().getTrigger()), true);
                                        return 1;
                                    }
                                    context.getSource().sendFailure(Component.literal("改名失败：名字不能为空，且不能超过 24 个字符"));
                                    return 0;
                                })))
                .then(Commands.literal("persona")
                        .then(Commands.argument("text", StringArgumentType.greedyString())
                                .executes(context -> {
                                    String persona = StringArgumentType.getString(context, "text");
                                    boolean ok = AIChatMod.get().getConfig().setPersona(persona);
                                    if (ok) {
                                        context.getSource().sendSuccess(() -> Component.literal("人设已更新"), true);
                                        return 1;
                                    }
                                    context.getSource().sendFailure(Component.literal("人设更新失败：内容不能为空"));
                                    return 0;
                                })))
                .then(Commands.literal("reload")
                        .executes(context -> {
                            AIChatMod.get().getConfig().load();
                            context.getSource().sendSuccess(() -> Component.literal("配置已重新加载"), true);
                            return 1;
                        }))
                .then(Commands.literal("region")
                        .then(Commands.literal("clear")
                                .executes(context -> {
                                    if (context.getSource().getEntity() instanceof ServerPlayer p) {
                                        context.getSource().sendSuccess(() -> Component.literal(ChatManager.clearRegion(p)), true);
                                        return 1;
                                    }
                                    context.getSource().sendFailure(Component.literal("这个命令只能由玩家使用"));
                                    return 0;
                                }))
                        .then(Commands.literal("info")
                                .executes(context -> {
                                    if (context.getSource().getEntity() instanceof ServerPlayer p) {
                                        context.getSource().sendSuccess(() -> Component.literal(ChatManager.regionInfo(p)), true);
                                        return 1;
                                    }
                                    context.getSource().sendFailure(Component.literal("这个命令只能由玩家使用"));
                                    return 0;
                                })))
                .then(Commands.literal("marker")
                        .executes(context -> {
                            context.getSource().sendSuccess(() -> Component.literal("建造范围标记方块：" + AIChatMod.get().getConfig().regionMarkerBlock
                                    + "（放两个对角标记，然后让 AI 调用 find_region）"), true);
                            return 1;
                        })));
    }
}
