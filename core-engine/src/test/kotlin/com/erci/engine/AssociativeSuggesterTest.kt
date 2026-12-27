package com.erci.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

private fun m7WriteLe(out: ByteArrayOutputStream, value: Int, width: Int) {
    for (i in 0 until width) out.write((value shr (8 * i)) and 0xFF)
}

private fun m7Lexicon(entries: List<Entry>): Lexicon {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0x45, 0x52, 0x43, 0x49))
    m7WriteLe(out, 1, 2)
    m7WriteLe(out, entries.size, 4)
    for (e in entries) {
        val py = e.pinyin.toByteArray(Charsets.US_ASCII)
        val word = e.word.toByteArray(Charsets.UTF_8)
        out.write(py.size)
        out.write(py)
        out.write(word.size)
        out.write(word)
        m7WriteLe(out, e.freq, 4)
    }
    return Lexicon.load(out.toByteArray())
}

/** 与 M1 mini.bin 风格一致的小词表（拼音升序），覆盖截图里 hhhj 的真实频次关系。 */
private val m7Fixture: List<Entry> = listOf(
    Entry("哈哈", "haha", 1864),
    Entry("哈哈哈", "hahaha", 221),
    Entry("好好", "haohao", 2640),
    Entry("和", "he", 555815),
    Entry("黑乎乎", "heihuhu", 85),
    Entry("画家", "huajia", 1920),
    Entry("绘画", "huihua", 1884),
    Entry("回家", "huijia", 3197),
    Entry("家", "jia", 41022),
    Entry("就", "jiu", 273122),
    Entry("我", "wo", 328841),
    Entry("向", "xiang", 75979),
    Entry("想", "xiang", 61904),
    Entry("中国", "zhongguo", 10000),
).sortedBy { it.pinyin }

class AssociativeSuggesterTest {

    @Test
    fun `lexicon exactPinyin returns only whole pinyin and respects limit`() {
        val lex = m7Lexicon(m7Fixture)
        assertEquals(listOf("向", "想"), lex.exactPinyin("xiang").map { it.word })
        assertEquals(listOf("向"), lex.exactPinyin("xiang", 1).map { it.word })
        assertEquals(listOf("我"), lex.exactPinyin("wo").map { it.word })
        assertEquals(listOf("我"), lex.exactPinyin("WO!").map { it.word })
        assertTrue(lex.exactPinyin("ha").isEmpty(), "ha 是前缀，不是整词")
        assertTrue(lex.exactPinyin("xiang", 0).isEmpty())
        assertTrue(lex.exactPinyin("", 5).isEmpty())
    }

    @Test
    fun `forEachEntry visits all records without changing order or contents`() {
        val lex = m7Lexicon(m7Fixture)
        val seen = ArrayList<Entry>()
        lex.forEachEntry { seen += it }
        assertEquals(m7Fixture.size, seen.size)
        assertEquals(m7Fixture, seen)
    }

    @Test
    fun `skeleton drops vowels and keeps consonants`() {
        assertEquals("hhhj", AssociativeSuggester.skeleton("hhhj"))
        assertEquals("hhhj", AssociativeSuggester.skeleton("haohaohuijia"))
        assertEquals("wxng", AssociativeSuggester.skeleton("woxiang"))
        assertEquals("zh", AssociativeSuggester.skeleton("zhi"))
        assertEquals("", AssociativeSuggester.skeleton("aoeiu"))
        assertEquals("hhhj", AssociativeSuggester.normalizeQuery("HhhJ!"))
    }

    @Test
    fun `screenshot query hhhj yields phrase composition then prefix completion then raw`() {
        val suggester = AssociativeSuggester(m7Lexicon(m7Fixture))
        val result = suggester.suggest("hhhj")
        assertEquals(listOf("哈哈哈就", "好好回家", "哈哈哈", "hhhj"), result.map { it.word })
        assertEquals(
            listOf(
                AssociativeSuggester.Kind.INITIAL_PHRASE,
                AssociativeSuggester.Kind.INITIAL_PHRASE,
                AssociativeSuggester.Kind.PREFIX_COMPLETION,
                AssociativeSuggester.Kind.RAW,
            ),
            result.map { it.kind },
        )
        assertEquals(221L * 273122L, result[0].score)
        assertEquals(2640L * 3197L, result[1].score)
    }

    @Test
    fun `direct skeleton match beats phrase composition and still ends with raw`() {
        val suggester = AssociativeSuggester(m7Lexicon(m7Fixture))
        val result = suggester.suggest("hhh")
        assertEquals("哈哈哈", result.first().word)
        assertEquals(AssociativeSuggester.Kind.INITIAL_WORD, result.first().kind)
        assertEquals("黑乎乎", result[1].word)
        assertEquals("hhh", result.last().word)
        assertEquals(AssociativeSuggester.Kind.RAW, result.last().kind)
        assertTrue(result.none { it.kind == AssociativeSuggester.Kind.INITIAL_PHRASE })
    }

    @Test
    fun `whole pinyin split composes common missing phrases and preserves raw`() {
        val suggester = AssociativeSuggester(m7Lexicon(m7Fixture))
        val result = suggester.suggest("woxiang")
        val words = result.map { it.word }
        assertEquals("我向", words.first(), "freq 乘积：向 75979 > 想 61904")
        assertTrue("我想" in words)
        assertEquals("woxiang", words.last())
        assertEquals(AssociativeSuggester.Kind.RAW, result.last().kind)
        assertEquals(328841L * 75979L, result.first().score)
        assertEquals(AssociativeSuggester.Kind.PINYIN_PHRASE, result.first().kind)
    }

    @Test
    fun `deep vowels do not produce a phrase from partial consonant skeleton`() {
        val suggester = AssociativeSuggester(m7Lexicon(m7Fixture))
        // 只有声母骨架，没有足够的两词切分时仍保留原样输入。
        assertEquals(listOf("zzzz"), suggester.suggest("zzzz").map { it.word })
        assertEquals(AssociativeSuggester.Kind.RAW, suggester.suggest("zzzz").single().kind)
    }

    @Test
    fun `normalization and limits are safe at API boundaries`() {
        val suggester = AssociativeSuggester(m7Lexicon(m7Fixture))
        assertEquals(suggester.suggest("hhhj").map { it.word }, suggester.suggest(" HhhJ ").map { it.word })
        assertEquals(listOf("哈哈哈就"), suggester.suggest("hhhj", 1).map { it.word })
        assertEquals(listOf("哈哈哈就", "好好回家"), suggester.suggest("hhhj", 2).map { it.word })
        assertTrue(suggester.suggest("hhhj", 0).isEmpty())
        assertTrue(suggester.suggest("hhhj", -3).isEmpty())
        assertTrue(suggester.suggest("").isEmpty())
        assertTrue(suggester.suggest("123 !").isEmpty())
        // 截断后仍保持优先级：第一项始终是最高分，RAW 只在剩余预算内出现。
        assertFalse(suggester.suggest("hhhj", 1).any { it.kind == AssociativeSuggester.Kind.RAW })
    }

    @Test
    fun `syllable initials map zmy to zenmeyang and rank real common words`() {
        val syllables = setOf("zen", "me", "yang", "zai", "mei", "you", "zui", "zhi", "hao")
        assertEquals("zmy", AssociativeSuggester.syllableInitials("zenmeyang", 3, syllables))
        assertEquals("zmy", AssociativeSuggester.syllableInitials("zaimeiyou", 3, syllables))
        assertEquals(null, AssociativeSuggester.syllableInitials("zenmeyang", 2, syllables))
        val lex = m7Lexicon((m7Fixture + listOf(
            Entry("怎", "zen", 1), Entry("么", "me", 1), Entry("样", "yang", 1),
            Entry("在", "zai", 1), Entry("没", "mei", 1), Entry("有", "you", 1), Entry("用", "yong", 1),
            Entry("怎么样", "zenmeyang", 9000),
            Entry("怎么用", "zenmeyong", 700),
            Entry("在没有", "zaimeiyou", 500),
        )).sortedBy { it.pinyin })
        val result = AssociativeSuggester(lex).suggest("zmy")
        assertEquals("怎么样", result.first().word)
        assertEquals(AssociativeSuggester.Kind.INITIAL_WORD, result.first().kind)
        assertTrue(result.any { it.word == "怎么用" })
        assertTrue(result.any { it.word == "在没有" })
        assertEquals("zmy", result.last().word)
    }

    @Test
    fun `single initial returns common characters and retains raw fallback`() {
        val lex = m7Lexicon((m7Fixture + listOf(
            Entry("在", "zai", 200000),
            Entry("做", "zuo", 150000),
            Entry("中", "zhong", 190000),
        )).sortedBy { it.pinyin })
        val result = AssociativeSuggester(lex).suggest("z")
        assertEquals("在", result.first().word)
        assertTrue(result.map { it.word }.containsAll(listOf("在", "中", "做")))
        assertEquals("z", result.last().word)
    }

    @Test
    fun `suggestions are unique and offline-only from the injected lexicon`() {
        val suggester = AssociativeSuggester(m7Lexicon(m7Fixture))
        val words = suggester.suggest("woxiang", 30).map { it.word }
        assertEquals(words.size, words.toSet().size)
        assertTrue(words.all { it.isNotBlank() })
        // 小词表里没有动词短语时，不凭空生成词表之外的中文内容，只附原始输入。
        val constrained = suggester.suggest("nihao")
        assertTrue(constrained.none { it.kind != AssociativeSuggester.Kind.RAW })
        assertEquals(listOf("nihao"), constrained.map { it.word })
        assertFalse(constrained.isEmpty())
    }
}
