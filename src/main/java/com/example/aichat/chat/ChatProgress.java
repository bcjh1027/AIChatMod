package com.example.aichat.chat;

public interface ChatProgress {

    /** 模型开始上网搜索（流式响应里出现 web_search_call 时触发）。 */
    void onSearchStart();

    /** 模型请求执行一条指令（执行前触发）。 */
    void onCommandStart(String command);

    /** 本轮所有指令执行完毕（进入组织回复阶段时触发）。 */
    void onCommandsDone(int count);

    /** 模型请求读取区域方块（读取前触发）。 */
    default void onAreaReadStart() {
    }

    /** 模型请求生成像素画（搜图/铺方块前触发）。 */
    default void onPixelArtStart() {
    }

    /** 模型请求用视觉模型识图（看图前触发）。 */
    default void onSeeImageStart() {
    }

    /** 模型请求用 Qwen 生图（生成前触发）。 */
    default void onImageGenStart() {
    }
}
