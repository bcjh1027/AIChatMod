# AI Chat (AIChatMod) - Forge 1.20.1 服务端聊天模组

轻量服务端模组：在聊天框输入 `@名字 内容` 触发，调用 OpenAI 兼容 API（默认 DeepSeek），AI 回复以 `[名字] xxx` 广播给全服。纯聊天 + 工具调用，名字、人设、系统提示全部可配置。

## 功能

- 自然聊天：AI 知道自己在 Minecraft 服务器里（携带玩家名、坐标、面朝、游戏模式、已装模组列表）
- 联网搜索（web_search），带实时状态提示
- 查物品 ID（lookup_item）、读方块/机器数据（read_block）、读玩家物品（read_item）、查合成配方（lookup_recipe，等价 JEI 服务端版）
- 图片转像素画：搜图/直链/生成图 → pixel_plan 出方案 → 玩家确认 confirm_plan → pixel_place 铺设（flat 平铺 / wall 竖贴）
- 看图（see_image，默认免费智谱 GLM-4.6V-Flash）、生图（默认免费 CogView-3-Flash，玩家明确要求才用付费千问）
- 建造范围标记 + 范围守卫；生存/创造分流：生存给物品需玩家确认、建造走物料清单 → 箱子收料 → 施工
- 内置建筑技能库、生电建筑知识库、角色知识库（可编辑）
- 对话改名 `[改名:xxx]`、改人设 `[人设:xxx]`、旧名字提醒
- 多玩家并行队列（每玩家串行 + 3 工作线程）、状态持久化（范围/物料/施工许可存 world/data/aichat/state.json）

## 环境要求

- Minecraft 1.20.1 + Forge 47.4.10
- 服务端安装本模组即可；联机时其他玩家**不需要**安装本模组（displayTest=NONE）

## 安装

1. 把 `build/libs/aichat-*.jar` 复制到游戏目录的 `mods/` 文件夹
2. 首次启动会自动生成 `config/aichat.json`，也可以直接复制 `config.example.json` 为 `config/aichat.json`
3. 打开 `config/aichat.json`，填入你的 API Key（`apiKey` 必填；识图/生图可选配智谱、千问）

> ⚠️ 你的 Key 只存在于本地 `config/aichat.json`，永远不会进入 git 仓库。

## 配置字段

`config/aichat.json` 支持：机器人名字、@触发词、人设、系统提示、API 地址/模型/Key、温度、记忆条数、指令黑名单、建造范围标记方块、建筑技能库、图片源指南、生电建筑知识库、角色知识库、免费/付费生图模型等，全部可改。

## 游戏内用法

- `@名字 你好` → 全服广播 `[名字] 你好呀`
- `从现在起你叫小艾` → 改名，之后用 `@小艾` 触发；旧名字仍有效，喊旧名会先提醒改名
- `从现在起你的人设是……` → 改人设
- `给我一把钻石剑` → AI 只在你明确要求时执行指令，指令以你自身的权限执行，黑名单拦截 op/ban 等
- `给我建个刷铁机` / `照着这张图画个月下的像素画` → 建造 / 像素画（生存模式走物料流程）

OP 命令：`/aichat name <名字>`、`/aichat persona <文本>`、`/aichat reload`、`/aichat region clear|info`、`/aichat marker`

## 构建

需要 JDK 17（或工程内 `jdk17` 目录）：

```bat
set JAVA_HOME=你的JDK17路径
gradlew.bat build
```

产物在 `build/libs/aichat-<版本>.jar`。

## 开源协议

MIT License，见 [LICENSE](LICENSE)。
