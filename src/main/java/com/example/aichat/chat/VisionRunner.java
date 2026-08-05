package com.example.aichat.chat;

public interface VisionRunner {

    /**
     * 用 Qwen 多模态模型识别一张图片的内容。
     *
     * @param imageUrl 图片直链（http/https）
     * @param question 问题；为空时默认让模型描述图片主体
     * @return Qwen 的文字回答
     */
    String see(String imageUrl, String question);
}
