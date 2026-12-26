#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""M17 中文词库二次扩充：在 M13 词库基础上并入清华大学 THUOCL 领域词表。

来源：https://github.com/thunlp/THUOCL （README 明确对大学/研究所/企业/个人免费开放，
可用于研究与商业；引用见 raw-m17/THUOCL_README.md）。只读 raw-m13 与 raw-m17，不联网。
处理：仅收 2..10 个 CJK 汉字、拼音可生成且 <=64 字节、词典中尚不存在的词；多分类重复取最大频次。
THUOCL 的 DF 值开方并夹到 [2,400]，让新领域词排在高频基础词之后、低优先补充词之前。
原有 M13 标题、单字、短语与排序规则不变；仍输出 ERCI v1。
"""
from __future__ import annotations

import math
import os
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "data-pipeline"))
from build_lexicon_m13 import (  # noqa: E402
    DEFAULT_OUT, MAX_PINYIN_BYTES, MAX_WORD_LEN, build_pinyin, encode, is_cjk,
    load_phrase_map, load_single,
)

RAW = ROOT / "data-pipeline" / "raw"
RAW_EXTRA = ROOT / "data-pipeline" / "raw-m17"
OUT = ROOT / "app-mobile" / "src" / "main" / "assets" / "lexicon.bin"
NAMES = ["IT", "caijing", "chengyu", "diming", "lishimingren", "poem", "medical", "food", "law", "car", "animal"]


def main() -> int:
    phrase, p_bad = load_phrase_map(str(RAW / "phrase_pinyin.txt"))
    single, s_bad = load_single(str(RAW / "pinyin_data.txt"))
    print("[load] phrase=%d (bad %d), single=%d (bad %d)" % (len(phrase), p_bad, len(single), s_bad))

    freq_table = {}
    for line in (RAW / "dict.txt").read_text(encoding="utf-8").splitlines():
        parts = line.split()
        if len(parts) < 2:
            continue
        word, raw_freq = parts[0], parts[1]
        try:
            freq = int(raw_freq)
        except ValueError:
            continue
        if freq <= 0 or not (1 <= len(word) <= MAX_WORD_LEN) or not is_cjk(word):
            continue
        if freq_table.get(word, 0) < freq:
            freq_table[word] = freq

    selected = []
    singles = missing = long_pinyin = 0
    for word, freq in sorted(freq_table.items(), key=lambda kv: (-kv[1], kv[0])):
        if len(word) == 1:
            if singles >= 12000:
                continue
            singles += 1
        p = build_pinyin(word, phrase, single)
        if p is None:
            missing += 1
            continue
        if len(p) > MAX_PINYIN_BYTES:
            long_pinyin += 1
            continue
        selected.append((p, word, freq))
    for word, p in phrase.items():
        if word not in freq_table and len(word) >= 2:
            selected.append((p, word, 1))
    base_count = len(selected)

    known = {w for _, w, _ in selected}
    extra_freq = {}
    per_source = {}
    for name in NAMES:
        path = RAW_EXTRA / f"THUOCL_{name}.txt"
        count = 0
        for line in path.read_text(encoding="utf-8", errors="ignore").splitlines():
            parts = line.split()
            if len(parts) < 2:
                continue
            word, raw_df = parts[0], parts[1]
            if not (2 <= len(word) <= MAX_WORD_LEN) or not is_cjk(word) or word in known:
                continue
            try:
                df = max(0, int(float(raw_df)))
            except ValueError:
                df = 0
            freq = min(400, max(2, int(math.isqrt(df))))
            if extra_freq.get(word, 0) < freq:
                extra_freq[word] = freq
            count += 1
        per_source[name] = count

    added = missing_added = long_added = 0
    for word, freq in extra_freq.items():
        p = build_pinyin(word, phrase, single)
        if p is None:
            missing_added += 1
            continue
        if len(p) > MAX_PINYIN_BYTES:
            long_added += 1
            continue
        selected.append((p, word, freq))
        known.add(word)
        added += 1

    entries = sorted(selected, key=lambda e: (e[0], -e[2], e[1]))
    dedup, seen = [], set()
    for p, w, f in entries:
        if (p, w) in seen:
            continue
        seen.add((p, w))
        dedup.append((p, w, f))
    entries = dedup
    blob = encode(entries)
    tmp = OUT.with_suffix(".bin.tmp")
    tmp.write_bytes(blob)
    os.replace(tmp, OUT)
    by_len = {}
    for _, w, _ in entries:
        by_len[len(w)] = by_len.get(len(w), 0) + 1
    import hashlib
    print("[out] entries=%d (base=%d added=%d) bytes=%d sha256=%s" % (
        len(entries), base_count, added, len(blob), hashlib.sha256(blob).hexdigest()))
    print("[out] singles=%d missing=%d long_pinyin=%d added_missing=%d added_long=%d by_len=%s" % (
        singles, missing, long_pinyin, missing_added, long_added, dict(sorted(by_len.items()))))
    print("[src] raw available lines=" + str(per_source))
    for prefix in ("chengyu", "shuju", "yisheng", "falv", "didi", "shouji", "yuyin", "shuru"):
        hits = sorted([(w, f) for p, w, f in entries if p.startswith(prefix)], key=lambda x: (-x[1], x[0]))
        print("  %-8s %s" % (prefix, "、".join(w for w, _ in hits[:8])))
    # 新词样例：验证确实来自 THUOCL 而非旧库。
    samples = []
    for name in ("chengyu", "IT", "medical", "law"):
        for line in (RAW_EXTRA / f"THUOCL_{name}.txt").read_text(encoding="utf-8").splitlines():
            w = line.split()[0] if line.split() else ""
            if w in extra_freq and len(samples) < 12 and (p := build_pinyin(w, phrase, single)):
                samples.append((w, p, entries_freq(entries, p, w)))
    print("[samples] " + " | ".join(f"{w}:{p}:{f}" for w, p, f in samples))
    return 0


def entries_freq(entries, p, w):
    # entries 已排序，仅用于构建日志的少量样例；直接查找即可。
    for pp, ww, ff in entries:
        if pp == p and ww == w:
            return ff
    return 0


if __name__ == "__main__":
    sys.exit(main())
