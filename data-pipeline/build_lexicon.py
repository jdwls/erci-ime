#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成 M1 词典 app-mobile/src/main/assets/lexicon.bin。

格式见 docs/m1/00-M1接口与词典格式.md 第 3 节（小端）：
    magic "ERCI" | version u16=1 | count u32
    重复 count 次：u8 pinyinLen + pinyin + u8 wordLen + word + u32 freq

数据源（均已提前下载到 data-pipeline/raw/，本脚本运行期不联网）：
    dict.txt           jieba 词频，行格式 "词 频次 词性"（MIT）
    phrase_pinyin.txt  phrase-pinyin-data，行格式 "词: yīn háng"（带声调、空格分音节，MIT）
    pinyin_data.txt    pinyin-data 单字表，行格式 "U+4E00: yī  # 字"（多读音逗号分隔，MIT）

用法：
    python build_lexicon.py [--limit 200000] [--single-cap 8000] [--out PATH]

确定性：选词排序键 (-freq, word)，落盘排序键 (pinyin, -freq, word)，
两者都是全序（词不重复），重复运行字节一致。
"""

import argparse
import hashlib
import os
import struct
import sys
import time
import unicodedata

MAGIC = b"ERCI"
VERSION = 1

HERE = os.path.dirname(os.path.abspath(__file__))
RAW_DIR = os.path.join(HERE, "raw")
DEFAULT_OUT = os.path.join(
    os.path.dirname(HERE), "app-mobile", "src", "main", "assets", "lexicon.bin"
)

CJK_LO, CJK_HI = 0x4E00, 0x9FFF
MAX_WORD_LEN = 4
MAX_PINYIN_BYTES = 64
MAX_WORD_BYTES = 255


def is_cjk(ch: str) -> bool:
    return CJK_LO <= ord(ch) <= CJK_HI


def norm_syllable(tok: str):
    """把一个带声调的音节转成无声调 a-z 串（ü/ǖǘǚǜ → v）。

    返回 None 表示含有无法映射到 a-z 的基字母（跳过含该音节的词）。
    多音字数据里偶见 ê / ń / ňg 之类，基字母仍是 Latin，正常映射。
    """
    tok = tok.strip().lower()
    if not tok:
        return None
    out = []
    for ch in tok:
        if ch == "ü":
            out.append("v")
            continue
        dec = unicodedata.normalize("NFD", ch)
        if not dec:
            return None
        base, marks = dec[0], dec[1:]
        if base == "u" and "\u0308" in marks:  # ü 的分解形式（含 ǖǘǚǜ）
            out.append("v")
            continue
        if "a" <= base <= "z":
            out.append(base)
            continue
        return None
    return "".join(out)


def load_phrase(path: str):
    """phrase-pinyin-data: "词: yī dīng bù shí" → {词: pinyin（无空格无声调）}。

    个别行在拼音后带 "#..." 行内注释（如「地藏」），先截断注释。
    同词重复出现时保留首次，并计数回报。
    """
    table = {}
    dups = 0
    bad = 0
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line or line.startswith("#"):
                continue
            if ":" not in line:
                bad += 1
                continue
            key, val = line.split(":", 1)
            key = key.strip()
            val = val.split("#", 1)[0].strip()
            syls = val.split()
            if not key or not syls:
                bad += 1
                continue
            norm = [norm_syllable(s) for s in syls]
            if any(s is None for s in norm):
                bad += 1
                continue
            if len(norm) != len(key):
                bad += 1
                continue
            joined = "".join(norm)
            if len(joined) > MAX_PINYIN_BYTES:
                bad += 1
                continue
            if key in table:
                dups += 1
                continue
            table[key] = joined
    return table, dups, bad


def load_single(path: str):
    """pinyin-data 单字表: "U+4E00: yī  # 字" → {字: 首读音拼音}。

    多读音行（如 "U+5973: nǚ,nǜ,rǔ"）取第一个读音，这是该表约定俗成的首读音。
    """
    table = {}
    bad = 0
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line or line.startswith("#"):
                continue
            if ":" not in line:
                bad += 1
                continue
            code, val = line.split(":", 1)
            code = code.strip()
            if not code.startswith("U+"):
                continue
            try:
                ch = chr(int(code[2:], 16))
            except ValueError:
                bad += 1
                continue
            val = val.split("#", 1)[0].strip()
            if not val:
                bad += 1
                continue
            first = val.split(",")[0].strip()
            norm = norm_syllable(first)
            if norm is None:
                bad += 1
                continue
            table.setdefault(ch, norm)
    return table, bad


def load_freq(path: str):
    """"词 频次 词性" → {词: 频次}，仅保留 1-4 个 CJK 统一表意文字的词。"""
    table = {}
    skipped_charset = 0
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            parts = line.split()
            if len(parts) < 2:
                continue
            word, freq_s = parts[0], parts[1]
            if not (1 <= len(word) <= MAX_WORD_LEN):
                skipped_charset += 1
                continue
            if not all(is_cjk(c) for c in word):
                skipped_charset += 1
                continue
            try:
                freq = int(freq_s)
            except ValueError:
                continue
            if freq <= 0:
                continue
            if word not in table or table[word] < freq:
                table[word] = freq
    return table, skipped_charset


def build_pinyin(word, phrase, single):
    """优先用词组表（多音字正确），缺词时逐字回退单字表首读音。"""
    p = phrase.get(word)
    if p is not None:
        return p
    parts = []
    for ch in word:
        s = single.get(ch)
        if s is None:
            return None
        parts.append(s)
    p = "".join(parts)
    return p if len(p) <= MAX_PINYIN_BYTES else None


def encode(entries):
    """entries: [(pinyin, word, freq)]，已按 (pinyin, -freq, word) 排序。"""
    buf = bytearray()
    buf += MAGIC
    buf += struct.pack("<H", VERSION)
    buf += struct.pack("<I", len(entries))
    for pinyin, word, freq in entries:
        pb = pinyin.encode("ascii")
        wb = word.encode("utf-8")
        if not (1 <= len(pb) <= MAX_PINYIN_BYTES):
            raise SystemExit("pinyin 长度越界: %r" % (pinyin,))
        if not (1 <= len(wb) <= MAX_WORD_BYTES):
            raise SystemExit("word 长度越界: %r" % (word,))
        buf.append(len(pb))
        buf += pb
        buf.append(len(wb))
        buf += wb
        buf += struct.pack("<I", freq)
    return bytes(buf)


def prefix_lookup(entries, prefix, limit=5):
    """简单校验用：线性扫描（生成脚本不依赖引擎的二分实现）。"""
    hits = [e for e in entries if e[0].startswith(prefix)]
    hits.sort(key=lambda e: (-e[2], e[1]))
    return hits[:limit]


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--limit", type=int, default=200000)
    ap.add_argument("--single-cap", type=int, default=8000)
    ap.add_argument("--raw-dir", default=RAW_DIR)
    ap.add_argument("--out", default=DEFAULT_OUT)
    args = ap.parse_args(argv)

    t0 = time.time()
    dict_path = os.path.join(args.raw_dir, "dict.txt")
    phrase_path = os.path.join(args.raw_dir, "phrase_pinyin.txt")
    single_path = os.path.join(args.raw_dir, "pinyin_data.txt")
    for p in (dict_path, phrase_path, single_path):
        if not os.path.isfile(p):
            raise SystemExit("缺少数据源，先下载到 data-pipeline/raw/：%s" % p)

    freq_tab, skipped = load_freq(dict_path)
    phrase, phrase_dups, phrase_bad = load_phrase(phrase_path)
    single, single_bad = load_single(single_path)
    print("[load] dict 词条 %d（过滤掉非 1-4 汉字 %d）" % (len(freq_tab), skipped))
    print("[load] phrase 词组 %d（重复 %d，坏行 %d）" % (len(phrase), phrase_dups, phrase_bad))
    print("[load] 单字表 %d（坏行 %d）" % (len(single), single_bad))

    # 选词：频次降序，同频按词升序（全序，保证确定性）；单字词有配额上限。
    ordered = sorted(freq_tab.items(), key=lambda kv: (-kv[1], kv[0]))
    selected = []
    singles = 0
    missing_pinyin = 0
    from_phrase = 0
    from_fallback = 0
    for word, freq in ordered:
        if len(selected) >= args.limit:
            break
        if len(word) == 1:
            if singles >= args.single_cap:
                continue
            singles += 1
        p = build_pinyin(word, phrase, single)
        if p is None:
            missing_pinyin += 1
            continue
        if word in phrase:
            from_phrase += 1
        else:
            from_fallback += 1
        selected.append((p, word, freq))

    entries = sorted(selected, key=lambda e: (e[0], -e[2], e[1]))
    blob = encode(entries)

    out_dir = os.path.dirname(os.path.abspath(args.out))
    os.makedirs(out_dir, exist_ok=True)
    tmp = args.out + ".tmp"
    with open(tmp, "wb") as fh:
        fh.write(blob)
    os.replace(tmp, args.out)

    elapsed = time.time() - t0
    sha = hashlib.sha256(blob).hexdigest()
    by_len = {}
    for _, w, _ in entries:
        by_len[len(w)] = by_len.get(len(w), 0) + 1

    print()
    print("[out] %s" % os.path.abspath(args.out))
    print("[out] 条目数 %d，字节 %d（%.2f MB），sha256 %s" % (len(entries), len(blob), len(blob) / 1048576.0, sha))
    print("[out] 字数分布 %s，单字 %d，缺拼音跳过 %d" % (dict(sorted(by_len.items())), singles, missing_pinyin))
    print("[out] 拼音来源：词组表 %d，逐字回退 %d" % (from_phrase, from_fallback))
    print("[out] 耗时 %.2fs" % elapsed)
    print()
    print("[sample] 前 20 条：")
    for p, w, f in entries[:20]:
        print("    %-12s %-6s %d" % (p, w, f))
    print()
    print("[check] 前缀抽查：")
    for pref in ("nihao", "zhongguo", "nv", "lv"):
        hits = prefix_lookup(entries, pref, 5)
        if not hits:
            print("    %-10s <空>" % pref)
            continue
        detail = "、".join("%s(%s,%d)" % (w, p, f) for p, w, f in hits)
        print("    %-10s %s" % (pref, detail))
    return 0


if __name__ == "__main__":
    sys.exit(main())
