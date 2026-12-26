#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成手写模板汉字表：按 jieba dict 单字词频取前 N 个简体常用汉字。

用法：python data-pipeline/build_handwriting_chars.py [N]
默认 N=3000，写入 app-mobile/src/main/assets/handwriting_chars.txt（每行 50 字，UTF-8）。
原因：M13 初版只取前 1000 字；用户写到第 1001 名以后（如“餐/翻/键/输/语/音”等常用字）
没有模板，只能给出错误候选或“没有识别到字”。这不是识别模型变化，而是把可用覆盖从
约 92% 日常用字提升到 3000 常用字；模板仍在运行时由系统字体渲染，离线、无新依赖。
"""
import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DICT = ROOT / "data-pipeline" / "raw" / "dict.txt"
OUT = ROOT / "app-mobile" / "src" / "main" / "assets" / "handwriting_chars.txt"


def is_cjk(ch: str) -> bool:
    return "\u4e00" <= ch <= "\u9fff"


def main() -> int:
    n = int(sys.argv[1]) if len(sys.argv) > 1 else 3000
    counts = {}
    order = []
    for line in DICT.read_text(encoding="utf-8").splitlines():
        parts = line.split()
        if len(parts) < 2:
            continue
        word, freq = parts[0], parts[1]
        if len(word) != 1 or not is_cjk(word) or not freq.isdigit():
            continue
        if word not in counts:
            order.append(word)
            counts[word] = 0
        counts[word] = max(counts[word], int(freq))
    # 稳定排序：先词频降序，同频保持 dict 原出现顺序，保证重复构建字节一致。
    ranked = sorted(order, key=lambda w: -counts[w])[:n]
    text = "\n".join("".join(ranked[i:i + 50]) for i in range(0, len(ranked), 50)) + "\n"
    OUT.write_text(text, encoding="utf-8", newline="\n")
    print("words=%d unique=%d bytes=%d first=%s last=%s" % (
        len(ranked), len(set(ranked)), OUT.stat().st_size, ranked[0], ranked[-1]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
