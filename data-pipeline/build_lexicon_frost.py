#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""M26：把白霜拼音（rime-frost）转换成二词输入法 ERCI v1 中文词库。

上游：https://github.com/gaboolic/rime-frost  （GPL-3.0-or-later，见 licenses/GPL-3.0.txt）
固定快照与逐文件 SHA-256 见 frost-upstream.json；本脚本本身不联网，不修改上游数据。

映射规则（不改变 Android 字典运行时）：
  * Rime 每行 ``词<TAB>音节 音节 ...<TAB>权重`` → ``去空格音节串 / 词 / 无符号权重``；
  * 只收中文汉字（基本区、扩展 A/B–G、兼容区与“〇”）；符号/字母/数字混排留给英文或符号模块；
  * 同 (拼音, 词) 多条取最大权重；同词不同读音均保留，让多音词可用任一读音召回到同一词；
  * 权重按上游数值直接比较；若出现小数则用统一十倍缩放保留序，写入前检查 uint32 范围；
  * ERCI v1 记录按拼音 ASCII 升序、权重降序、词 UTF-16 code unit 升序排列。

移动端随包词库取白霜主方案中最核心、可独立工作的四张表：官方 8105 常用字表、base 基础词库、
ext 扩展词库、others 杂项词库，保留其原始字频/词频。官方方案另外启用的超大细胞词库（合计约
44 MB 原始文本，含 20 MB 的 composite）及大字表不随 APK 分发，避免安装包和首次加载内存膨胀；
官方 corrections 是四列纠错提示而不是可查询的发音词表，也不并入。原始表可按固定快照单独下载。
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import struct
import sys
import time
from collections import Counter, defaultdict
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_RAW = ROOT / "data-pipeline" / "raw-frost"
DEFAULT_OUT = ROOT / "app-mobile" / "src" / "main" / "assets" / "lexicon.bin"
MAGIC = b"ERCI"
VERSION = 1
MAX_PINYIN_BYTES = 64
MAX_WORD_BYTES = 255
MAX_FREQ = 0xFFFFFFFF

# 与上游 rime_frost.dict.yaml 的 import_tables 对应（corrections 单独排除）。
CORE_TABLES = (
    "cn_dicts/8105.dict.yaml",
    "cn_dicts/base.dict.yaml",
    "cn_dicts/ext.dict.yaml",
    "cn_dicts/others.dict.yaml",
)
SAMPLE_PREFIXES = (
    "nihao", "zhongguo", "shuang", "pinyin", "ciyu", "ruanjian", "yinhang",
    "chongqing", "xian", "fangan", "jiejue", "zaijian", "women", "zhege",
    "shanghai", "tongguo", "rengong", "zhineng", "shouji", "shuru", "lianxiang",
)


def is_cjk_char(ch: str) -> bool:
    """汉字（含扩展区与〇）；不含标点、假名、谚文、拉丁字母或 emoji。"""
    cp = ord(ch)
    return cp == 0x3007 or 0x3400 <= cp <= 0x4DBF or 0x4E00 <= cp <= 0x9FFF or 0xF900 <= cp <= 0xFAFF or 0x20000 <= cp <= 0x323AF


def utf16_sort_key(word: str) -> bytes:
    return word.encode("utf-16-be", "surrogatepass")


def parse_table(path: Path):
    """读取白霜 .dict.yaml 的 ... 之后的三列数据；返回 (entries, stats)。"""
    stats = Counter()
    rows = []
    with path.open("r", encoding="utf-8-sig", newline=None) as fh:
        in_body = False
        for no, raw in enumerate(fh, 1):
            line = raw.rstrip("\r\n")
            if not in_body:
                if line.strip() == "...":
                    in_body = True
                continue
            if not line.strip() or line.startswith("#"):
                continue
            parts = line.split("\t")
            if len(parts) != 3:
                stats["skip_columns"] += 1
                continue
            word, code, weight = parts[0].strip(), parts[1].strip(), parts[2].strip()
            stats["rows"] += 1
            if not word or not all(is_cjk_char(c) for c in word):
                stats["skip_non_cjk"] += 1
                continue
            syllables = code.split()
            if not syllables or any(not re.fullmatch(r"[a-z]+", s) for s in syllables):
                stats["skip_code"] += 1
                continue
            pinyin = "".join(syllables)
            wb = word.encode("utf-8")
            if not (1 <= len(pinyin) <= MAX_PINYIN_BYTES and 1 <= len(wb) <= MAX_WORD_BYTES):
                stats["skip_length"] += 1
                continue
            try:
                d = Decimal(weight)
            except InvalidOperation:
                stats["skip_weight"] += 1
                continue
            if not d.is_finite() or d < 0:
                stats["skip_weight"] += 1
                continue
            rows.append((pinyin, word, d))
    if not in_body:
        raise ValueError(f"{path}: missing dictionary front-matter terminator '...'")
    return rows, stats


def encode(entries):
    buf = bytearray(MAGIC) + struct.pack("<HI", VERSION, len(entries))
    for pinyin, word, freq in entries:
        pb, wb = pinyin.encode("ascii"), word.encode("utf-8")
        if not (1 <= len(pb) <= MAX_PINYIN_BYTES) or not (1 <= len(wb) <= MAX_WORD_BYTES) or not (0 <= freq <= MAX_FREQ):
            raise ValueError(f"记录越界: {pinyin!r} {word!r} {freq}")
        buf.append(len(pb)); buf += pb
        buf.append(len(wb)); buf += wb
        buf += struct.pack("<I", freq)
    return bytes(buf)


def verify_bytes(data: bytes):
    """独立解析生成的 ERCI v1，核对头部、排序、范围。"""
    if data[:4] != MAGIC:
        raise ValueError("bad magic")
    ver, count = struct.unpack_from("<HI", data, 4)
    if ver != VERSION:
        raise ValueError("bad version")
    off = 10
    prev = ""
    for idx in range(count):
        plen = data[off]; off += 1
        py = data[off:off + plen].decode("ascii"); off += plen
        wlen = data[off]; off += 1
        word = data[off:off + wlen].decode("utf-8"); off += wlen
        freq = struct.unpack_from("<I", data, off)[0]; off += 4
        if not (prev <= py) or not (1 <= plen <= 64) or not (1 <= wlen <= 255):
            raise ValueError(f"bad record {idx}")
        prev = py
    if off != len(data):
        raise ValueError(f"trailing bytes {len(data) - off}")
    return count


def build(raw_dir: Path):
    tables = CORE_TABLES
    rows = []
    raw_rows = 0
    per_table = {}
    max_places = 0
    for rel in tables:
        path = raw_dir / rel
        if not path.is_file():
            raise FileNotFoundError(f"缺少上游词表 {path}，请先阅读 data-pipeline/README.md 下载固定快照")
        entries, stats = parse_table(path)
        raw_rows += stats["rows"]
        rows.extend((rel, p, w, d) for p, w, d in entries)
        decimals = max((max(0, -d.as_tuple().exponent) for _, _, d in entries), default=0)
        max_places = max(max_places, decimals)
        per_table[rel] = dict(stats, sha256=hashlib.sha256(path.read_bytes()).hexdigest(), bytes=path.stat().st_size)

    # Rime 权重通常是整数；若某些词表带小数，统一放大以保留相对序。截到 6 位避免无意义的尾差。
    scale_places = min(max_places, 6)
    scale = Decimal(10) ** scale_places
    best = {}
    for rel, p, w, d in rows:
        f = int((d * scale).to_integral_value(rounding=ROUND_HALF_UP))
        if f > MAX_FREQ:
            raise ValueError(f"权重超过 uint32: {rel} {w} {d}")
        key = (p, w)
        if f > best.get(key, -1):
            best[key] = f
    entries = [(p, w, f) for (p, w), f in best.items()]
    entries.sort(key=lambda e: (e[0], -e[2], utf16_sort_key(e[1])))
    return entries, per_table, dict(scale_places=scale_places, raw_rows=raw_rows, accepted_rows=len(rows), skipped_rows=raw_rows - len(rows))


def main(argv=None):
    ap = argparse.ArgumentParser(description="白霜拼音 → ERCI v1 中文词典")
    ap.add_argument("--raw-dir", default=str(DEFAULT_RAW))
    ap.add_argument("--out", default=str(DEFAULT_OUT))
    ap.add_argument("--report", help="可选：将机器可读构建报告写到该 JSON 路径")
    args = ap.parse_args(argv)
    t0 = time.monotonic()
    entries, per_table, build_stats = build(Path(args.raw_dir))
    blob = encode(entries)
    count = verify_bytes(blob)
    assert count == len(entries)
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    tmp = out.with_suffix(out.suffix + ".tmp")
    tmp.write_bytes(blob)
    os.replace(tmp, out)
    by_len = Counter(len(w) for _, w, _ in entries)
    by_weight = Counter("zero" if f == 0 else ("1" if f == 1 else ("2..9" if f < 10 else ">=10")) for _, _, f in entries)
    multi = defaultdict(set)
    for p, w, _ in entries:
        multi[w].add(p)
    top = {}
    for prefix in SAMPLE_PREFIXES:
        hits = sorted(((w, f, p) for p, w, f in entries if p.startswith(prefix)), key=lambda x: (-x[1], utf16_sort_key(x[0])))[:8]
        top[prefix] = [w for w, _, _ in hits]
    digest = hashlib.sha256(blob).hexdigest()
    try:
        output_label = out.resolve().relative_to(ROOT).as_posix()
    except ValueError:
        output_label = out.name
    summary = dict(schema="ERCI-v1", profile="bundled-core", output=output_label, entries=count, unique_words=len(multi),
                   multi_pronunciation_words=sum(1 for s in multi.values() if len(s) > 1), bytes=len(blob),
                   sha256=digest, elapsed_sec=round(time.monotonic() - t0, 2), by_word_length=dict(sorted(by_len.items())),
                   weight_buckets=dict(by_weight), **build_stats, per_table=per_table, sample_prefixes=top)
    print(f"[frost] profile=bundled-core tables={len(per_table)} raw_rows={build_stats['raw_rows']} accepted_rows={build_stats['accepted_rows']} skipped_rows={build_stats['skipped_rows']} entries={count} words={len(multi)} multi_pron={summary['multi_pronunciation_words']} scale=10^{build_stats['scale_places']}")
    print(f"[out] bytes={len(blob)} ({len(blob)/1048576:.2f} MiB) sha256={digest} elapsed={summary['elapsed_sec']}s")
    print("[length] " + " ".join(f"{k}字={v}" for k, v in sorted(by_len.items())))
    print("[weight] " + str(dict(by_weight)))
    for prefix in ("nihao", "zhongguo", "shuang", "pinyin", "ciyu", "ruanjian", "yinhang", "chongqing", "xian", "fangan", "jiejue", "women", "zhege", "shouji", "lianxiang"):
        print(f"  {prefix:<10} {' | '.join(top[prefix])}")
    if args.report:
        rp = Path(args.report)
        rp.parent.mkdir(parents=True, exist_ok=True)
        rp.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
