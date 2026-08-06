package com.example.aichat.chat;

/** 读世界/物品数据、查配方（相当于服务端版的 JEI 数据）。 */
public interface InspectTools {

    /** 读取一个方块实体（容器/机器）的内部数据（NBT：内容、能量、进度等）。 */
    String readBlock(int x, int y, int z, String world);

    /** 读取玩家身上某个物品（主手/副手/背包格/盔甲）的 ID、数量、NBT（精妙背包内容就在 NBT 里）。 */
    String readItem(String target);

    /** 查询任意物品的合成配方和用途（扫服务端配方库，等价于 JEI 的配方/用途）。 */
    String lookupRecipe(String item);

    /** 读取指令日志（记录所有玩家/AI 执行的指令）或游戏日志尾部；pattern 可选过滤关键词，lines 可选行数。 */
    String readLog(String source, String pattern, int lines);
}
