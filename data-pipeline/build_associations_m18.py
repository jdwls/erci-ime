#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""M18 词语联想：从 lexicon.bin 的中文词条派生 prefix→next 关联，写 associations.bin。
格式：MAGIC 'ERCA', version u16=1, recordCount u32；每条：prefixLen u8 + prefix UTF8 + nextLen u8 + next UTF8 + weight u32（小端）。
仅取 len2..10 的纯 CJK 词，按前 1..4 字切分，后缀 1..4 字；同 prefix+next 取最大词频。每 prefix 最多保留 6 条。
"""
import struct, sys
from pathlib import Path
ROOT = Path(__file__).resolve().parent.parent
SRC = ROOT / "app-mobile/src/main/assets/lexicon.bin"
OUT = ROOT / "app-mobile/src/main/assets/associations.bin"

def main():
    data = SRC.read_bytes()
    assert data[:4] == b"ERCI"
    ver, count = struct.unpack_from("<HI", data, 4)
    off = 10
    pairs = {}
    cjk_pairs = 0
    common = []
    for _ in range(count):
        plen = data[off]; off += 1
        pinyin = data[off:off+plen].decode("ascii"); off += plen
        wlen = data[off]; off += 1
        word = data[off:off+wlen].decode("utf-8"); off += wlen
        freq = struct.unpack_from("<I", data, off)[0]; off += 4
        cjk_pairs += 1
        if not (2 <= len(word) <= 10) or not all("\u4e00" <= c <= "\u9fff" for c in word):
            continue
        common.append((freq, word))
        for cut in range(1, min(4, len(word) - 1) + 1):
            prefix, nxt = word[:cut], word[cut:]
            if not (1 <= len(nxt) <= 4):
                continue
            k = (prefix, nxt)
            if freq > pairs.get(k, 0):
                pairs[k] = freq
    # 高频词（含本身是完整词的常用词）的全部前缀都允许进入关联表。
    listed_prefixes = set()
    for freq, word in sorted(common, key=lambda x: (-x[0], x[1]))[:40000]:
        for cut in range(1, min(4, len(word) - 1) + 1):
            listed_prefixes.add(word[:cut])
    grouped = {}
    for (prefix, nxt), weight in pairs.items():
        grouped.setdefault(prefix, []).append((nxt, weight))
    selected = []
    # 控制运行时内存：保留最强关联最常用的至多 40,000 个前缀 + 高频多字词本身允许当前缀的词，
    # 避免“今天/我们/谢谢”这类由低频长词派生的常用词被冷门词挤出。
    keep = {p for p, _ in sorted(grouped.items(), key=lambda kv: (-max(w for _, w in kv[1]), kv[0]))[:40000]}
    for p in listed_prefixes:
        if p in grouped:
            keep.add(p)
    for prefix in sorted(keep):
        arr = grouped[prefix]
        # 权重优先；同权重长的后缀优先（更像完整词），再按字典序稳定。
        arr.sort(key=lambda x: (-x[1], -len(x[0]), x[0]))
        for nxt, weight in arr[:8]:
            selected.append((prefix, nxt, weight))
    selected.sort(key=lambda x: (x[0], -x[2], -len(x[1]), x[1]))
    buf = bytearray(b"ERCA") + struct.pack("<HI", 1, len(selected))
    for prefix, nxt, weight in selected:
        pb, nb = prefix.encode("utf-8"), nxt.encode("utf-8")
        buf.append(len(pb)); buf += pb
        buf.append(len(nb)); buf += nb
        buf += struct.pack("<I", weight)
    OUT.write_bytes(bytes(buf))
    print(f"lexicon={count} cjk_records={cjk_pairs} prefixes={len(grouped)} records={len(selected)} bytes={len(buf)}")
    for q in ("今天", "手机", "中国", "我们", "人工", "智能", "输入", "方法", "谢谢", "没有"):
        print(q, "->", [n for p, n, w in selected if p == q][:6])
if __name__ == "__main__":
    main()
