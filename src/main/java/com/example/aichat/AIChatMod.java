package com.example.aichat;

import com.example.aichat.chat.ChatListener;
import com.example.aichat.command.AIChatCommands;
import com.example.aichat.config.ModConfig;
import com.mojang.logging.LogUtils;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;

@Mod(AIChatMod.MODID)
public class AIChatMod {

    public static final String MODID = "aichat";
    public static final Logger LOGGER = LogUtils.getLogger();

    private static AIChatMod instance;

    private final ModConfig config = new ModConfig();

    public AIChatMod() {
        instance = this;
        config.load();
        MinecraftForge.EVENT_BUS.register(new ChatListener(config));
        MinecraftForge.EVENT_BUS.register(AIChatCommands.class);
        LOGGER.info("AI Chat mod loaded. Bot: {}, trigger: {}", config.getBotName(), config.getTrigger());
    }

    public static AIChatMod get() {
        return instance;
    }

    public ModConfig getConfig() {
        return config;
    }
}
