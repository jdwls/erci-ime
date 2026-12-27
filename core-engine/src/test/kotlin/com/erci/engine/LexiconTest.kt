package com.erci.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

private val MAGIC = byteArrayOf(0x45, 0x52, 0x43, 0x49) // "ERCI"

private fun writeLe(out: ByteArrayOutputStream, value: Int, width: Int) {
    for (i in 0 until width) out.write((value shr (8 * i)) and 0xFF)
}

private fun build(
    entries: List<Entry>,
    magic: ByteArray = MAGIC,
    version: Int = 1,
    count: Int = entries.size,
): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(magic)
    writeLe(out, version, 2)
    writeLe(out, count, 4)
    for (e in entries) {
        val pinyin = e.pinyin.toByteArray(Charsets.US_ASCII)
        val word = e.word.toByteArray(Charsets.UTF_8)
        out.write(pinyin.size)
        out.write(pinyin)
        out.write(word.size)
        out.write(word)
        writeLe(out, e.freq, 4)
    }
    return out.toByteArray()
}

class LexiconTest {

    @Test
    fun `empty lexicon loads and returns no candidates`() {
        val lex = Lexicon.load(build(emptyList()))
        assertEquals(0, lex.size)
        assertTrue(lex.lookup("ni").isEmpty())
        assertTrue(lex.lookup("").isEmpty())
        assertTrue(lex.lookup("a", 0).isEmpty())
    }

    @Test
    fun `single entry is found by exact and shorter prefix`() {
        val lex = Lexicon.load(build(listOf(Entry("你", "ni", 100))))
        assertEquals(1, lex.size)
        assertEquals(listOf(Entry("你", "ni", 100)), lex.lookup("ni"))
        assertEquals(listOf(Entry("你", "ni", 100)), lex.lookup("n"))
        assertTrue(lex.lookup("niho").isEmpty())
        assertTrue(lex.lookup("x").isEmpty())
    }

    @Test
    fun `same prefix sorts by freq desc then word asc`() {
        val lex = Lexicon.load(
            build(
                listOf(
                    Entry("拟", "ni", 50),
                    Entry("你", "ni", 100),
                    Entry("尼", "ni", 50),
                ),
            ),
        )
        // 100 的“你”在前；同为 50 时按 word 升序：尼(U+5FCC) < 拟(U+62EC)。
        assertEquals(listOf("你", "尼", "拟"), lex.lookup("ni").map { it.word })
        assertEquals(listOf(50 to "尼", 50 to "拟"), lex.lookup("ni", 3).drop(1).map { it.freq to it.word })
    }

    @Test
    fun `limit truncates and non-positive limit returns empty`() {
        val lex = Lexicon.load(
            build((1..5).map { Entry("词$it", "ni", it) }),
        )
        assertEquals(5, lex.lookup("ni", 5).size)
        assertEquals(listOf("词5", "词4"), lex.lookup("ni", 2).map { it.word })
        assertTrue(lex.lookup("ni", 0).isEmpty())
        assertTrue(lex.lookup("ni", -1).isEmpty())
    }

    @Test
    fun `default limit is 30`() {
        val lex = Lexicon.load(build((1..40).map { Entry("词$it", "aa", it) }))
        assertEquals(30, lex.lookup("aa").size)
        assertEquals(40, lex.lookup("aa", 100).size)
        assertEquals("词40", lex.lookup("aa").first().word)
    }

    @Test
    fun `prefix keeps only a-z and lowercases`() {
        val lex = Lexicon.load(
            build(
                listOf(
                    Entry("你", "ni", 90),
                    Entry("你好", "nihao", 30),
                    Entry("女", "nv", 10),
                ),
            ),
        )
        assertEquals(lex.lookup("nihao"), lex.lookup("Ni3Hao!"))
        assertEquals(lex.lookup("ni"), lex.lookup("N I"))
        assertEquals(lex.lookup("n"), lex.lookup("N!"))
        assertTrue(lex.lookup("123").isEmpty())
        assertTrue(lex.lookup("").isEmpty())
        assertTrue(lex.lookup("  ").isEmpty())
    }

    @Test
    fun `duplicate word is deduped keeping most frequent`() {
        val lex = Lexicon.load(
            build(
                listOf(
                    Entry("中国", "zhongguo", 10),
                    Entry("中国", "zhongguo", 90),
                    Entry("中文", "zhongguo", 20),
                ),
            ),
        )
        val result = lex.lookup("zhongguo")
        assertEquals(2, result.size)
        assertEquals("中国", result[0].word)
        assertEquals(90, result[0].freq)
        assertEquals("中文", result[1].word)
    }

    @Test
    fun `utf8 words decode correctly`() {
        val lex = Lexicon.load(
            build(
                listOf(
                    Entry("女", "nv", 5),
                    Entry("中国人", "zhongguoren", 42),
                ),
            ),
        )
        assertEquals("中国人", lex.lookup("zhongguoren").single().word)
        assertEquals("女", lex.lookup("nv").single().word)
    }

    @Test
    fun `bad magic throws with offset`() {
        val bytes = build(listOf(Entry("你", "ni", 1)))
        bytes[0] = 'X'.code.toByte()
        val ex = assertThrows<IllegalArgumentException> { Lexicon.load(bytes) }
        assertTrue(ex.message!!.contains("magic"), ex.message)
        assertTrue(ex.message!!.contains("@0"), ex.message)
        assertTrue(ex.message!!.contains("lexicon.bin"), ex.message)
    }

    @Test
    fun `unsupported version throws`() {
        val bytes = build(listOf(Entry("你", "ni", 1)), version = 2)
        val ex = assertThrows<IllegalArgumentException> { Lexicon.load(bytes) }
        assertTrue(ex.message!!.contains("version"), ex.message)
        assertTrue(ex.message!!.contains("@4"), ex.message)
    }

    @Test
    fun `truncated header throws`() {
        val ex = assertThrows<IllegalArgumentException> {
            Lexicon.load(byteArrayOf(0x45, 0x52, 0x43))
        }
        assertTrue(ex.message!!.contains("truncated header"), ex.message)
    }

    @Test
    fun `truncated record throws`() {
        val full = build(listOf(Entry("你好", "nihao", 7)))
        val cut = full.copyOf(full.size - 3)
        val ex = assertThrows<IllegalArgumentException> { Lexicon.load(cut) }
        assertTrue(ex.message!!.contains("truncated while reading freq"), ex.message)
        assertTrue(ex.message!!.contains("@23"), ex.message)
    }

    @Test
    fun `declared count too large throws`() {
        val bytes = build(emptyList(), count = 1_000_000)
        val ex = assertThrows<IllegalArgumentException> { Lexicon.load(bytes) }
        assertTrue(ex.message!!.contains("declared count"), ex.message)
    }

    @Test
    fun `pinyin outside a-z throws`() {
        val bytes = build(listOf(Entry("你", "ni", 1)))
        bytes[12] = '3'.code.toByte() // pinyin 第二个字节
        val ex = assertThrows<IllegalArgumentException> { Lexicon.load(bytes) }
        assertTrue(ex.message!!.contains("not in a-z"), ex.message)
        assertTrue(ex.message!!.contains("0x33"), ex.message)
    }

    @Test
    fun `invalid utf8 word throws`() {
        val bytes = build(listOf(Entry("你", "ni", 1)))
        bytes[14] = 0xC3.toByte() // 0xC3 0x28 不是合法 UTF-8 连续序列
        bytes[15] = 0x28
        val ex = assertThrows<IllegalArgumentException> { Lexicon.load(bytes) }
        assertTrue(ex.message!!.contains("UTF-8"), ex.message)
    }

    @Test
    fun `records out of pinyin order throw`() {
        val bytes = build(
            listOf(
                Entry("中国", "zhongguo", 10),
                Entry("爱", "ai", 5),
            ),
        )
        val ex = assertThrows<IllegalArgumentException> { Lexicon.load(bytes) }
        assertTrue(ex.message!!.contains("not sorted"), ex.message)
    }

    @Test
    fun `stream loading matches byte loading`() {
        val bytes = build(
            listOf(
                Entry("你", "ni", 90),
                Entry("你好", "nihao", 30),
                Entry("女", "nv", 10),
            ),
        )
        val fromBytes = Lexicon.load(bytes)
        val fromStream = ByteArrayInputStream(bytes).use { Lexicon.load(it) }
        assertEquals(fromBytes.size, fromStream.size)
        assertEquals(fromBytes.lookup("ni"), fromStream.lookup("ni"))
        assertEquals(fromBytes.lookup("n", 2), fromStream.lookup("n", 2))
    }

    @Test
    fun `single-letter initial returns only frequency-ranked single characters`() {
        val lex = Lexicon.load(build(listOf(
            Entry("的", "de", 1000), Entry("到", "dao", 900), Entry("等", "deng", 800),
            Entry("多少", "duoshao", 100000), Entry("当我", "dangwo", 90000),
            Entry("得", "de", 700), Entry("大", "da", 600),
        ).sortedBy { it.pinyin }))
        assertEquals(listOf("的", "到", "等", "得", "大"), lex.lookupSingleInitial('d').map { it.word })
        assertEquals(listOf("的", "到"), lex.lookupSingleInitial('D', 2).map { it.word })
        assertTrue(lex.lookupSingleInitial('z').isEmpty())
        assertTrue(lex.lookupSingleInitial('1').isEmpty())
        assertTrue(lex.lookupSingleInitial('d', 0).isEmpty())
    }

    @Test
    fun `exact full pinyin ranks before longer prefix words`() {
        val lex = Lexicon.load(
            build(
                listOf(
                    // lex builder 要求记录按 pinyin 升序；故意让更长词的 freq 远高于精确单字。
                    Entry("入", "ru", 90),
                    Entry("如", "ru", 100),
                    Entry("如果", "ruguo", 999_999),
                    Entry("如何", "ruhe", 500_000),
                    Entry("长词", "ruru", 800_000),
                )
            )
        )
        assertEquals(listOf("如", "入", "如果", "长词", "如何"), lex.lookup("ru").map { it.word })
        assertEquals(listOf("如", "入", "如果"), lex.lookup("RU", 3).map { it.word })
    }

    @Test
    fun `mini fixture parses and answers expected queries`() {
        val lex = javaClass.getResourceAsStream("/mini.bin")
            ?: error("test resource /mini.bin is missing; run tools/make_mini_lexicon.py")
        val loaded = lex.use { Lexicon.load(it) }
        assertTrue(loaded.size >= 40, "fixture should hold at least 40 entries, got ${loaded.size}")

        assertEquals("你好", loaded.lookup("nihao").first().word)
        assertTrue(loaded.lookup("zhongguo").any { it.word == "中国" })
        assertTrue(loaded.lookup("nv").any { it.word == "女" })
        assertTrue(loaded.lookup("lv").any { it.word == "绿" })
        assertTrue(loaded.lookup("zhong").any { it.word == "中" })

        // M33：精确整词先于更长前缀词；每组内部 freq 降序、同频 word 升序；且不超过默认 30 条。
        val ni = loaded.lookup("ni")
        val exactNi = ni.filter { it.pinyin == "ni" }
        val longerNi = ni.filter { it.pinyin != "ni" }
        assertTrue(exactNi.isNotEmpty())
        assertTrue(ni.take(exactNi.size) == exactNi, "精确 ni 候选必须全部排在更长前缀之前")
        assertEquals(exactNi.sortedWith(compareByDescending<Entry> { it.freq }.thenBy { it.word }), exactNi)
        assertEquals(longerNi.sortedWith(compareByDescending<Entry> { it.freq }.thenBy { it.word }), longerNi)
        assertTrue(ni.size <= 30)

        // 大写/非法字符前缀等价于过滤后的前缀。
        assertEquals(loaded.lookup("n"), loaded.lookup("N!"))
        assertEquals(loaded.lookup("zhongguo"), loaded.lookup("Zhong3Guo!"))
    }
}
