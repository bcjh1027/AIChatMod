package com.example.aichat.chat;

public interface AreaReader {

    /**
     * 读取服务器世界里某个长方体区域内的方块。
     *
     * @param x1 y1 z1 区域第一个角坐标（含边界）
     * @param x2 y2 z2 区域对角坐标（含边界）
     * @param mode      list=列出非空气方块；map=单层俯视图（要求 y1==y2）
     * @param world     维度 ID，如 minecraft:overworld；为空则读请求者当前世界
     * @return 供 DeepSeek 阅读的文本描述
     */
    String read(int x1, int y1, int z1, int x2, int y2, int z2, String mode, String world);
}
