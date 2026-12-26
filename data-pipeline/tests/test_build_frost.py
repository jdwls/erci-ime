#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""白霜转换器的离线单测：不访问网络，不依赖 PyYAML。"""
import struct
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from build_lexicon_frost import CORE_TABLES, build, encode, is_cjk_char, parse_table, verify_bytes


class FrostConverterTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.raw = Path(self.tmp.name)
        for rel in CORE_TABLES:
            p = self.raw / rel
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text("---\nname: fixture\nsort: by_weight\n...\n", encoding="utf-8")
        (self.raw / CORE_TABLES[0]).write_text("---\n...\n好\thao\t500\n", encoding="utf-8")
        (self.raw / CORE_TABLES[1]).write_text(
            "---\n...\n# comment\n你好\tni hao\t100\n你好\tni hao\t80\n银行\tyin hang\t50\n"
            "银行\tyin xing\t40\n㨃人\tdui ren\t2\n漢字\than zi\t3\nA股\tA gu\t100\n〇\tling\t0\n",
            encoding="utf-8",
        )
        (self.raw / CORE_TABLES[2]).write_text("---\n...\n测试\tce shi\t1.5\n", encoding="utf-8")
        (self.raw / CORE_TABLES[3]).write_text("---\n...\n银行\tyin hang\t70\n邪恶\txie e\t4\n", encoding="utf-8")

    def tearDown(self):
        self.tmp.cleanup()

    def test_cjk_ranges_and_non_cjk(self):
        self.assertTrue(all(is_cjk_char(c) for c in "好〇㨃𪨊"))
        self.assertFalse(any(is_cjk_char(c) for c in "A，😀あ"))

    def test_parsing_and_bundled_mapping(self):
        entries, tables, stats = build(self.raw)
        self.assertEqual((stats["raw_rows"], stats["accepted_rows"], stats["skipped_rows"]), (12, 11, 1))
        self.assertEqual(stats["scale_places"], 1)  # 1.5 统一放大十倍
        self.assertEqual(tables[CORE_TABLES[0]]["rows"], 1)
        # 同 (拼音,词) 取最大权重；词表重叠合并；同词多音都保留。
        table = {(p, w): f for p, w, f in entries}
        self.assertEqual(table[("nihao", "你好")], 1000)
        self.assertEqual(table[("yinhang", "银行")], 700)
        self.assertEqual(table[("yinxing", "银行")], 400)
        self.assertEqual(table[("ceshi", "测试")], 15)
        self.assertEqual(table[("ling", "〇")], 0)
        self.assertNotIn("A股", {w for _, w, _ in entries})
        self.assertEqual(len(entries), 9)
        # 拼音升序；同拼音权重降序。
        self.assertEqual([e[0] for e in entries], sorted(e[0] for e in entries))
        self.assertLess(entries.index(("ceshi", "测试", 15)), entries.index(("duiren", "㨃人", 20)))

    def test_encoding_verifies_and_round_trips(self):
        entries, _, _ = build(self.raw)
        blob = encode(entries)
        self.assertEqual(verify_bytes(blob), len(entries))
        self.assertEqual(struct.unpack_from("<HI", blob, 4), (1, len(entries)))
        # 篡改尾部会触发 verify 的长度/UTF8/数量检查之一。
        with self.assertRaises(ValueError):
            verify_bytes(blob + b"\0")

    def test_bad_front_matter_or_columns(self):
        p = self.raw / "bad.dict.yaml"
        p.write_text("no front matter\n好\thao\t1\n", encoding="utf-8")
        with self.assertRaises(ValueError):
            parse_table(p)


if __name__ == "__main__":
    unittest.main(verbosity=2)
