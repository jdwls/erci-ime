#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""M13 中文扩库构建（复用 M1 的 MIT 原始数据与 ERCI v1 格式）。

相对 M1 的 20 万条、词长 1..4、单字上限 8000：
  - 纳入 jieba dict 中全部 1..10 字 CJK 词条（可用词组拼音/单字首读生成拼音且拼音 <=64 字节）；
  - 单字配额提高到 12,000（覆盖全部可映射的 11,580 个单字）；
  - 补入 phrase-pinyin-data 中有词级拼音、但 jieba 没有的 3,595 个词组，频率记 1（排在高频词之后）；
  - 仍跳过非 CJK、无拼音或拼音 >64 字节（Lexicon.kt 的既有限制，不改运行时格式）。
"""
import argparse
import hashlib
import os
import struct
import sys
import time
import unicodedata

from build_lexicon import MAGIC, VERSION, norm_syllable

HERE = os.path.dirname(os.path.abspath(__file__))
RAW = os.path.join(HERE, "raw")
DEFAULT_OUT = os.path.join(os.path.dirname(HERE), "app-mobile", "src", "main", "assets", "lexicon.bin")
MAX_PINYIN_BYTES = 64
MAX_WORD_BYTES = 255
MAX_WORD_LEN = 10


def is_cjk(word):
    return all("\u4e00" <= ch <= "\u9fff" for ch in word)


def load_single(path):
    table = {}
    bad = 0
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line or line.startswith("#") or ":" not in line:
                continue
            code, val = line.split(":", 1)
            code = code.strip()
            if not code.startswith("U+"):
                continue
            val = val.split("#", 1)[0].strip()
            if not val:
                continue
            try:
                ch = chr(int(code[2:], 16))
            except ValueError:
                bad += 1
                continue
            first = val.split(",")[0].strip()
            # 与 M1 相同：去声调、ü→v，保留 a-z 基字母。
            out = []
            ok = True
            for c in first.lower():
                if c == "ü":
                    out.append("v")
                    continue
                dec = unicodedata.normalize("NFD", c)
                base, marks = dec[0], dec[1:]
                if base == "u" and "\u0308" in marks:
                    out.append("v")
                elif "a" <= base <= "z":
                    out.append(base)
                else:
                    ok = False
                    break
            if ok and out:
                table.setdefault(ch, "".join(out))
            else:
                bad += 1
    return table, bad


def load_phrase_map(path):
    table = {}
    bad = 0
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line or line.startswith("#") or ":" not in line:
                bad += 1
                continue
            key, val = line.split(":", 1)
            key = key.strip()
            val = val.split("#", 1)[0].strip()
            syls = val.split()
            if not key or not syls or not is_cjk(key) or len(key) > MAX_WORD_LEN:
                bad += 1
                continue
            norm = [norm_syllable(s) for s in syls]
            if any(s is None for s in norm) or len(norm) != len(key):
                bad += 1
                continue
            joined = "".join(norm)
            if len(joined) > MAX_PINYIN_BYTES:
                bad += 1
                continue
            table.setdefault(key, joined)
    return table, bad


def build_pinyin(word, phrase, single):
    p = phrase.get(word)
    if p is not None and len(p) <= MAX_PINYIN_BYTES:
        return p
    parts = []
    for ch in word:
        s = single.get(ch)
        if s is None:
            return None
        parts.append(s)
    p = "".join(parts)
    return p if p and len(p) <= MAX_PINYIN_BYTES else None


def encode(entries):
    buf = bytearray(MAGIC) + struct.pack("<HI", VERSION, len(entries))
    for pinyin, word, freq in entries:
        pb, wb = pinyin.encode("ascii"), word.encode("utf-8")
        if not (1 <= len(pb) <= MAX_PINYIN_BYTES) or not (1 <= len(wb) <= MAX_WORD_BYTES):
            raise SystemExit("记录长度越界: %r %r" % (pinyin, word))
        buf.append(len(pb)); buf += pb
        buf.append(len(wb)); buf += wb
        buf += struct.pack("<I", freq)
    return bytes(buf)


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--raw-dir", default=RAW)
    ap.add_argument("--out", default=DEFAULT_OUT)
    ap.add_argument("--single-cap", type=int, default=12000)
    ap.add_argument("--max-word-len", type=int, default=MAX_WORD_LEN)
    ap.add_argument("--skip-extra-phrases", action="store_true")
    args = ap.parse_args(argv)
    t0 = time.time()
    raw = args.raw_dir
    phrase, p_bad = load_phrase_map(os.path.join(raw, "phrase_pinyin.txt"))
    single, s_bad = load_single(os.path.join(raw, "pinyin_data.txt"))
    print("[load] phrase=%d (bad %d), single=%d (bad %d)" % (len(phrase), p_bad, len(single), s_bad))

    freq_table = {}
    skipped_len = skipped_other = 0
    for line in open(os.path.join(raw, "dict.txt"), encoding="utf-8"):
        parts = line.split()
        if len(parts) < 2:
            continue
        word = parts[0]
        try:
            freq = int(parts[1])
        except ValueError:
            continue
        if freq <= 0:
            continue
        if not (1 <= len(word) <= args.max_word_len) or not is_cjk(word):
            skipped_len += 1
            continue
        if word not in freq_table or freq_table[word] < freq:
            freq_table[word] = freq
    print("[load] dict CJK usable=%d skipped=%d" % (len(freq_table), skipped_len))

    ordered = sorted(freq_table.items(), key=lambda kv: (-kv[1], kv[0]))
    selected, singles, missing, long_pinyin = [], 0, 0, 0
    for word, freq in ordered:
        if len(word) == 1:
            if singles >= args.single_cap:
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
    extra = 0
    if not args.skip_extra_phrases:
        for word, p in phrase.items():
            if word in freq_table or len(word) < 2:
                continue
            # 补入词级拼音正确的短语；频率 1，永不挤占 jieba 高频词。
            selected.append((p, word, 1))
            extra += 1

    entries = sorted(selected, key=lambda e: (e[0], -e[2], e[1]))
    # 同拼音+同词去重（理论上不会发生，保持防御）。
    dedup = []
    seen = set()
    for p, w, f in entries:
        k = (p, w)
        if k in seen:
            continue
        seen.add(k); dedup.append((p, w, f))
    entries = dedup
    blob = encode(entries)
    os.makedirs(os.path.dirname(os.path.abspath(args.out)), exist_ok=True)
    tmp = args.out + ".tmp"
    with open(tmp, "wb") as fh:
        fh.write(blob)
    os.replace(tmp, args.out)
    by_len = {}
    for _, w, _ in entries:
        by_len[len(w)] = by_len.get(len(w), 0) + 1
    print("[out] entries=%d bytes=%d (%.2f MB) sha256=%s elapsed=%.2fs" % (
        len(entries), len(blob), len(blob) / 1048576.0, hashlib.sha256(blob).hexdigest(), time.time() - t0))
    print("[out] singles=%d extra_phrases=%d missing_pinyin=%d long_pinyin=%d by_len=%s" % (
        singles, extra, missing, long_pinyin, dict(sorted(by_len.items()))))
    for prefix in ("nihao", "zhongguo", "yisi", "renmin", "xuexi", "wo", "shi"):
        hits = [(w, f) for p, w, f in entries if p.startswith(prefix)]
        hits.sort(key=lambda x: (-x[1], x[0]))
        print("  %-9s %s" % (prefix, "、".join(w for w, _ in hits[:8])))
    return 0


if __name__ == "__main__":
    sys.exit(main())
