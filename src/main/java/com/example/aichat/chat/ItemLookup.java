package com.example.aichat.chat;

public interface ItemLookup {

    /** 按关键词搜索服务器物品注册表，返回匹配的物品 ID 列表文本。 */
    String lookup(String keyword);
}
