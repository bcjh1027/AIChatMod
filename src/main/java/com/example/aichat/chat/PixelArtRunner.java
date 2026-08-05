package com.example.aichat.chat;

public interface PixelArtRunner {

    /**
     * 联网搜图（或直接用图片直链）→ 转成像素网格 → 铺进 Minecraft。
     *
     * @param query       搜图关键词；与 imageUrl 至少给一个
     * @param imageUrl    图片直链；给了就不搜图
     * @param x y z       起点坐标（flat=地面角落；wall=墙面左下角）
     * @param orientation flat=平着铺（x/z 平面）；wall=竖着铺（x/y 平面，朝 +z 看）
     * @param width       像素宽（8~96，默认 48，高按原图比例；人物立绘推荐 48~64，要高清 64~96）
     * @param palette     concrete/wool/terracotta/auto（默认 auto，颜色最准）
     * @return 供 DeepSeek 阅读的结果文本
     */
    String run(String query, String imageUrl, int x, int y, int z, String orientation, int width, String palette);

    /** 第一步：只生成像素方案（不铺方块），返回 planId。 */
    default String plan(String query, String imageUrl, String imageId, int width, String palette) {
        return "像素画方案工具不可用";
    }

    /** 玩家确认后标记方案为已确认。 */
    default String confirm(String planId) {
        return "方案确认工具不可用";
    }

    /** 第二步：把已确认的方案铺进世界。 */
    default String place(String planId, int x, int y, int z, String orientation) {
        return "像素画铺设工具不可用";
    }

    /** 本地编辑图片（裁剪/放大），返回新的 image_id 供 pixel_plan 使用。 */
    default String edit(String imageId, String imageUrl, String region, int targetWidth) {
        return "图片编辑工具不可用";
    }
}
