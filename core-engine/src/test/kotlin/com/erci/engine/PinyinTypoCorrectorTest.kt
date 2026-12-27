package com.erci.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PinyinTypoCorrectorTest {
    private fun kinds(input: String, target: String): List<PinyinTypoCorrector.Kind> =
        PinyinTypoCorrector.corrections(input).filter { it.query == target }.map { it.kind }

    @Test fun `missing key restores common word spellings`() {
        assertTrue("nihao" in PinyinTypoCorrector.corrections("nhao").map { it.query })
        assertEquals(listOf(PinyinTypoCorrector.Kind.MISSING_KEY), kinds("nhao", "nihao"))
    }

    @Test fun `fuzzy retroflex initials recover plain zhongguo`() {
        assertEquals(listOf(PinyinTypoCorrector.Kind.PHONETIC), kinds("zongguo", "zhongguo"))
        assertTrue("zhongguo" in PinyinTypoCorrector.corrections("zhonggou").map { it.query })
    }

    @Test fun `transposition and keyboard neighbor produce intended spellings with their costs`() {
        assertEquals(listOf(PinyinTypoCorrector.Kind.TRANSPOSE), kinds("nihoa", "nihao"))
        assertEquals(listOf(PinyinTypoCorrector.Kind.NEIGHBOR), kinds("nihap", "nihao"))
        assertTrue(PinyinTypoCorrector.corrections("nihoa").first { it.query == "nihao" }.cost <
            PinyinTypoCorrector.corrections("nihaoa").first { it.query == "nihao" }.cost)
    }

    @Test fun `extra key deletion is lower priority than more plausible missing key and noise is bounded`() {
        assertTrue("nihao" in PinyinTypoCorrector.corrections("nihaoa").map { it.query })
        assertTrue(PinyinTypoCorrector.corrections("nihao").none { it.query == "nihao" })
        assertTrue(PinyinTypoCorrector.corrections("ab").isEmpty())
        assertTrue(PinyinTypoCorrector.corrections("123a").isEmpty())
        val list = PinyinTypoCorrector.corrections("nihaoma")
        assertEquals(list.size, list.map { it.query }.toSet().size, "去重后每个纠正拼写只保留最低代价")
        assertEquals(list.sortedBy { it.cost }.map { it.query }, list.map { it.query })
        assertFalse(list.any { it.query.length > 24 })
    }
}
