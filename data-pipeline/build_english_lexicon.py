#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""M13 英文词库构建：输出与 Lexicon.kt 兼容的 ERCI v1 二进制。

数据源（data-pipeline/raw-m13/）：
  google-10000-english.txt  按语料频次排列的 10,000 个常见词（顺序即排名）
  words_alpha.txt           dwyl/english-words 的纯小写英文词表（Unlicense 公共领域）

选词与打分：
  - 只收 [a-z]{2,24}，小写化并按词去重；
  - 常见词 freq = 2_000_000 - 原列表名次（保持常见词的相对顺序，且远高于补充词）；
  - 补充词 freq = 1（只用于覆盖不常见拼写；不会排到常见词前）。
落盘按 (拼写, -freq, word) 全序排序，即 Lexicon.kt 期望的 pinyin 非降序；英文词的
"pinyin" 字段就是小写拼写本身。输出确定性，重复构建字节一致。
"""
import argparse
import hashlib
import os
import re
import struct
import sys
import time

MAGIC = b"ERCI"
VERSION = 1
WORD_RE = re.compile(r"^[a-z]{2,24}$")
COMMON_BASE = 2_000_000
RARE_FREQ = 1

HERE = os.path.dirname(os.path.abspath(__file__))
RAW = os.path.join(HERE, "raw-m13")
DEFAULT_OUT = os.path.join(os.path.dirname(HERE), "app-mobile", "src", "main", "assets", "english_lexicon.bin")


def load_common(path):
    table = {}
    order = 0
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            word = line.strip().lower()
            if not word:
                continue
            order += 1
            if not WORD_RE.match(word):
                continue
            if word in table:
                continue
            table[word] = COMMON_BASE - order
    return table, order


def load_extra(path, common):
    added = 0
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            word = line.strip().lower()
            if not WORD_RE.match(word) or word in common:
                continue
            common[word] = RARE_FREQ
            added += 1
    return added


def encode(entries):
    buf = bytearray(MAGIC)
    buf += struct.pack("<HI", VERSION, len(entries))
    for spelling, word, freq in entries:
        pb = spelling.encode("ascii")
        wb = word.encode("ascii")
        if not (1 <= len(pb) <= 64) or not (1 <= len(wb) <= 255):
            raise SystemExit("英文记录越界: %r" % (word,))
        buf.append(len(pb))
        buf += pb
        buf.append(len(wb))
        buf += wb
        buf += struct.pack("<I", freq)
    return bytes(buf)


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--common", default=os.path.join(RAW, "google-10000-english.txt"))
    ap.add_argument("--extra", default=os.path.join(RAW, "words_alpha.txt"))
    ap.add_argument("--typical-only", action="store_true", help="只生成 1 万高频词（更小）")
    ap.add_argument("--out", default=DEFAULT_OUT)
    args = ap.parse_args(argv)
    t0 = time.time()
    table, total_lines = load_common(args.common)
    common_count = len(table)
    extra_count = 0
    if not args.typical_only:
        extra_count = load_extra(args.extra, table)
    entries = sorted(((w, w, f) for w, f in table.items()), key=lambda e: (e[0], -e[2], e[1]))
    blob = encode(entries)
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    tmp = args.out + ".tmp"
    with open(tmp, "wb") as fh:
        fh.write(blob)
    os.replace(tmp, args.out)
    print("[en] lines=%d common_filtered=%d extra=%d entries=%d" % (total_lines, common_count, extra_count, len(entries)))
    print("[en] out=%s bytes=%d sha256=%s elapsed=%.2fs" % (
        os.path.abspath(args.out), len(blob), hashlib.sha256(blob).hexdigest(), time.time() - t0))
    for prefix in ("comp", "hel", "wor", "th", "android", "ni", "zh"):
        hits = [w for w, _, _ in entries if w.startswith(prefix)][:8]
        # 排序后同前缀的常见词按 freq 降序并不等于字母序，这里重新按表查询展示。
        ranked = sorted(((table.get(w, RARE_FREQ), w) for w in table if w.startswith(prefix)), key=lambda x: (-x[0], x[1]))[:8]
        print("  %-8s %s" % (prefix, ", ".join(w for _, w in ranked)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
