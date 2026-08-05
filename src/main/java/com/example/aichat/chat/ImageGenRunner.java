package com.example.aichat.chat;

public interface ImageGenRunner {

    /**
     * 生图 → 转像素网格 → 铺进 Minecraft（默认免费 CogView，玩家明确要求才用付费 Qwen）。
     *
     * @param prompt      生图提示词（角色、姿势、风格、背景等，越具体越好）
     * @param size        图片尺寸，如 1024*1024；空则用配置默认
     * @param usePaid     true=玩家明确要求用付费千问；false=只用免费 CogView，失败不自动花钱
     * @param x y z       起点坐标（flat=地面角落；wall=墙面左下角）
     * @param orientation flat=平着铺；wall=竖着贴墙
     * @param width       像素宽（8~96，默认 48）
     * @param palette     concrete/wool/terracotta/auto
     * @return 供 DeepSeek 阅读的结果文本
     */
    String run(String prompt, String size, boolean usePaid, int x, int y, int z, String orientation, int width, String palette);
}
