package com.erci.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VoiceLexiconCorrectorTest {
    private fun entry(
        id: String,
        canonical: String,
        aliases: List<String> = emptyList(),
        weight: Int = 3,
        auto: Boolean = false,
        reading: String? = null,
        enabled: Boolean = true,
    ) = VoiceLexiconEntry(id, canonical, aliases, reading, weight = weight, autoHomophone = auto, enabled = enabled)

    @Test fun explicitAliasAndLongestMatch() {
        val c = VoiceLexiconCorrector(listOf(
            entry("a", "二词输入法", listOf("二词书入法"), weight = 4),
            entry("b", "书入法", listOf("书入法"), weight = 3),
        ))
        val r = c.correctFinal("请使用二词书入法输入")
        assertEquals("请使用二词输入法输入", r.text)
        assertEquals(1, r.changes.size)
        assertEquals("alias", r.changes.single().rule)
        assertEquals("a", r.changes.single().entryId)
    }

    @Test fun correctTextDisabledAndNonMatchesStayUntouched() {
        val c = VoiceLexiconCorrector(listOf(
            entry("a", "二词输入法", listOf("二词书入法")),
            entry("off", "邢嘉琪", listOf("邢家奇"), enabled = false),
        ))
        assertEquals("二词输入法很好", c.correctFinal("二词输入法很好").text)
        assertEquals("邢家奇", c.correctFinal("邢家奇").text)
    }

    @Test fun homophoneIsOptInPinnedAndWholeSentenceBudgeted() {
        val off = VoiceLexiconCorrector(listOf(entry("n", "邢嘉琪", weight = 5, auto = false)))
        assertEquals("邢家奇", off.correctFinal("邢家奇").text)
        val low = VoiceLexiconCorrector(listOf(entry("n", "邢嘉琪", weight = 4, auto = true)))
        assertEquals("邢家奇", low.correctFinal("邢家奇").text)
        val on = VoiceLexiconCorrector(listOf(entry("n", "邢嘉琪", weight = 5, auto = true)))
        val r = on.correctFinal("邢家奇来了")
        assertEquals("邢嘉琪来了", r.text)
        assertEquals("homophone", r.changes.single().rule)
        assertEquals("邢家奇", on.correctPreview("邢家奇").text)
    }

    @Test fun commonWordsNumbersSymbolsAreNeverHomophoneTargets() {
        val c = VoiceLexiconCorrector(listOf(entry("m", "石间", weight = 5, auto = true)))
        assertEquals("时间很重要", c.correctFinal("时间很重要").text)
        val a = VoiceLexiconCorrector(listOf(entry("x", "邢佳奇", aliases = listOf("邢家奇"), weight = 5)))
        // 显式别名是用户明确映射，即使紧邻数字也按完整别名替换；数字本身不被猜测改写。
        assertEquals("邢佳奇100元", a.correctFinal("邢家奇100元").text)
        assertEquals("邢佳奇100元", a.correctFinal("邢佳奇100元").text)
    }

    @Test fun editBudgetRejectsAllChangesInsteadOfPartialRewrite() {
        val c = VoiceLexiconCorrector(listOf(entry("n", "邢嘉琪", weight = 5, auto = true)))
        val raw = "邢家奇邢家奇邢家奇"
        val r = c.correctFinal(raw)
        assertTrue(r.blockedByEditBudget)
        assertEquals(raw, r.text)
        assertTrue(r.changes.isEmpty())
    }

    @Test fun explicitAliasWorksAtPreviewForHighWeightOnly() {
        val c = VoiceLexiconCorrector(listOf(entry("a", "邢嘉琪", listOf("邢家奇"), weight = 5)))
        assertEquals("邢嘉琪你好", c.correctPreview("邢家奇你好").text)
        val low = VoiceLexiconCorrector(listOf(entry("a", "邢嘉琪", listOf("邢家奇"), weight = 3)))
        assertEquals("邢家奇你好", low.correctPreview("邢家奇你好").text)
    }

    @Test fun generatedReadingsIncludePolyphones() {
        assertTrue(HanziReadings.of('行').containsAll(listOf("xing", "hang", "heng")))
        assertTrue(HanziReadings.of('重').containsAll(listOf("zhong", "chong")))
        assertFalse(HanziReadings.of('邢').isEmpty())
        assertEquals(listOf("xing", "jia", "qi"), HanziReadings.normalizedExplicitReading("Xing jiā qí"))
    }
}
