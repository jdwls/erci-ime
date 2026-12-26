#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""独立校验 ERCI v1 词库二进制（不复用构建脚本的写逻辑，只按运行时契约解析）。

用法：python verify_lexicon.py [path]
  - 默认校验中文扩库 lexicon.bin（M13：词长 1..10 个 CJK，11,580 单字，补入短语）；
  - path 文件名含 english_lexicon 时按英文词库校验（小写 a-z、长 2..24、拼写=pinyin）。
检查项：
  1. magic/version/count 与实际记录数一致
  2. pinyin 仅 a-z、1..64 字节；中文 word 1..255 字节且为 1..10 个 CJK；英文同法另判
  3. 记录序：pinyin 升序 → freq 降序 → word 升序
  4. 中文关键字抽查（银行= yinhang、重庆= chongqing 等）并回报缺失
"""

import os
import struct
import sys

CJK_LO, CJK_HI = 0x4E00, 0x9FFF

DEFAULT = os.path.join(
    os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
    "app-mobile", "src", "main", "assets", "lexicon.bin",
)

EXPECT = {
    "银行": "yinhang",
    "重庆": "chongqing",
    "女": "nv",
    "绿": "lv",
    "中国": "zhongguo",
    "你好": "nihao",
    "旅行": "lvxing",
    "女人": "nvren",
}


def main(argv):
    path = argv[1] if len(argv) > 1 else DEFAULT
    english = "english_lexicon" in os.path.basename(path)
    with open(path, "rb") as fh:
        data = fh.read()
    if data[:4] != b"ERCI":
        print("FAIL magic: %r" % data[:4])
        return 1
    version, count = struct.unpack_from("<HI", data, 4)
    if version != 1:
        print("FAIL version: %d" % version)
        return 1

    pos = 4 + 2 + 4  # magic + version + count
    entries = []
    problems = 0
    while pos < len(data):
        if len(entries) >= count:
            print("FAIL 尾部多出字节: %d" % (len(data) - pos))
            return 1
        plen = data[pos]
        pos += 1
        pinyin = data[pos:pos + plen].decode("ascii", "replace")
        pos += plen
        wlen = data[pos]
        pos += 1
        word = data[pos:pos + wlen].decode("utf-8")
        pos += wlen
        freq = struct.unpack_from("<I", data, pos)[0]
        pos += 4

        if not (1 <= plen <= 64) or not pinyin.isalpha() or not pinyin.islower() or not pinyin.isascii():
            print("FAIL pinyin 非法: %r" % pinyin)
            problems += 1
        if english:
            if not (2 <= len(word) <= 24) or not word.isascii() or not word.isalpha() or not word.islower() \
                    or pinyin != word or freq <= 0:
                print("FAIL english word 非法: %r pinyin=%r freq=%r" % (word, pinyin, freq))
                problems += 1
        elif not (1 <= wlen <= 255) or not (1 <= len(word) <= 10) or not all(CJK_LO <= ord(c) <= CJK_HI for c in word):
            print("FAIL word 非法（期望 1..10 个 CJK）: %r" % word)
            problems += 1
        entries.append((pinyin, word, freq))

    if len(entries) != count:
        print("FAIL count 声明 %d，实际记录 %d" % (count, len(entries)))
        return 1
    if pos != len(data):
        print("FAIL 解析未到文件尾: pos=%d len=%d" % (pos, len(data)))
        return 1

    # 排序不变量
    for i in range(1, len(entries)):
        a, b = entries[i - 1], entries[i]
        if (a[0], -a[2], a[1]) > (b[0], -b[2], b[1]):
            print("FAIL 顺序在第 %d 条: %r > %r" % (i, a, b))
            return 1

    if english:
        print("OK 英文词库结构: version=%d count=%d bytes=%d problems=%d" % (version, count, len(data), problems))
        print("OK 排序不变量（拼写升序 / freq 降序 / word 升序）")
        # 展示高频前缀的实际顺序：同前缀按 freq 降序。
        for prefix in ("comp", "hel", "wor"):
            hits = [(f, w) for p, w, f in entries if w.startswith(prefix)]
            hits.sort(key=lambda x: (-x[0], x[1]))
            print("    %-5s %s" % (prefix, "、".join(w for _, w in hits[:6])))
        return 0 if problems == 0 else 1

    by_word = {w: (p, f) for p, w, f in entries}
    print("OK 结构: version=%d count=%d bytes=%d problems=%d" % (version, count, len(data), problems))
    print("OK 排序不变量（pinyin 升序 / freq 降序 / word 升序）")
    print("抽查：")
    missing = []
    for w, expect in EXPECT.items():
        got = by_word.get(w)
        if got is None:
            missing.append(w)
            print("    %-4s 缺失（期望 %s）" % (w, expect))
        else:
            p, f = got
            mark = "OK" if p == expect else "MISMATCH"
            print("    %-4s %-10s freq=%-7d %s%s" % (w, p, f, mark, "" if p == expect else " 期望 " + expect))
    if missing:
        print("缺失词：%s" % "、".join(missing))
    return 0 if problems == 0 else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
