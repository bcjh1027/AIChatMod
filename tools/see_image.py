#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""看图助手：调用免费视觉模型（默认智谱 GLM-4.6V-Flash）识别本地图片或图片直链。

用法：
  python tools/see_image.py <图片路径或直链> [问题] [--model 模型名]

读取 config/aichat.json 里的 visionApiKey（未配时回退 qwenApiKey）。
"""
import argparse
import base64
import json
import mimetypes
import os
import urllib.request

DEFAULT_CONFIG = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "config", "aichat.json")


def load_config(path):
    with open(path, "r", encoding="utf-8") as f:
        return json.load(f)


def data_url(path):
    mime = mimetypes.guess_type(path)[0] or "image/png"
    with open(path, "rb") as f:
        b64 = base64.b64encode(f.read()).decode("ascii")
    return "data:%s;base64,%s" % (mime, b64)


def ask(cfg, image, question, model_override=None):
    base = cfg.get("visionBaseUrl") or "https://open.bigmodel.cn/api/paas/v4"
    key = cfg.get("visionApiKey") or ""
    model = model_override or cfg.get("visionModel") or "glm-4v-flash"
    if not key:
        base = cfg.get("qwenBaseUrl") or base
        key = cfg.get("qwenApiKey") or ""
        model = cfg.get("qwenVisionModel") or model
    if not key:
        return "未配置看图模型：请在 config/aichat.json 填 visionApiKey（免费智谱 GLM-4.6V-Flash）"
    url = image if image.startswith("http://") or image.startswith("https://") else data_url(image)
    payload = {
        "model": model,
        "messages": [{
            "role": "user",
            "content": [
                {"type": "image_url", "image_url": {"url": url}},
                {"type": "text", "text": question or
                 "这张图里是什么？请简短描述主体、人物特征（发色/瞳色/服装颜色）、画面内容。"},
            ],
        }],
        "temperature": 0.3,
    }
    req = urllib.request.Request(
        base.rstrip("/") + "/chat/completions",
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json", "Authorization": "Bearer " + key},
    )
    with urllib.request.urlopen(req, timeout=60) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    content = data["choices"][0]["message"]["content"]
    if isinstance(content, list):
        return "".join(part.get("text", "") for part in content if isinstance(part, dict))
    return str(content)


def main():
    ap = argparse.ArgumentParser(description="调用免费视觉模型看图")
    ap.add_argument("image", help="图片路径或 http(s) 直链")
    ap.add_argument("question", nargs="?", default="", help="要问的问题")
    ap.add_argument("--config", default=os.environ.get("AICHAT_CONFIG", DEFAULT_CONFIG))
    ap.add_argument("--model", default=None)
    args = ap.parse_args()
    cfg = load_config(args.config)
    print(ask(cfg, args.image, args.question, args.model))


if __name__ == "__main__":
    main()
