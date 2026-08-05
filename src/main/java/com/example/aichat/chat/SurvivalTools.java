package com.example.aichat.chat;

import java.util.List;
import java.util.Map;

/** 生存模式/范围控制相关工具：划范围、物料清单、箱子收料、给物品确认。 */
public interface SurvivalTools {

    record MaterialItem(String item, int count) {
    }

    record MaterialReq(List<MaterialItem> items, String planId, List<String> commands, int x, int y, int z) {
    }

    /** 扫描玩家附近用标记方块放的角标，锁定建造范围。 */
    String findRegion();

    /** 登记生存建造需要的物料清单（可带箱子坐标）。 */
    String materialPlan(MaterialReq req);

    /** 在指定位置生成一个空箱子（模组直接放置），玩家往里面放材料。 */
    String createMaterialChest(int x, int y, int z);

    /** 核对箱子里放了哪些物料、还缺什么。 */
    String checkMaterials(int x, int y, int z);

    /**
     * 物料齐了就从箱子里拿走，之后才允许在生存模式施工。
     *
     * @param substitutions 替代关系：需要的物品ID → 玩家提供的替代物品ID（如 green_terracotta → melon），可为空
     */
    String takeMaterials(int x, int y, int z, Map<String, String> substitutions);

    /** 玩家明确同意后，允许执行一次给物品指令。 */
    String confirmGive();
}
