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

    @Test fun `fuzzy toggles control rules and disabled rules cannot slip back through generic typo paths`() {
        val onlyZL = setOf("z_zh")
        assertTrue("zhongguo" in PinyinTypoCorrector.corrections("zongguo", onlyZL).map { it.query })
        assertFalse("zhongguo" in PinyinTypoCorrector.corrections("zongguo", emptySet()).map { it.query })
        assertTrue("chifan" in PinyinTypoCorrector.corrections("cifan", setOf("c_ch")).map { it.query })
        assertFalse("chifan" in PinyinTypoCorrector.corrections("cifan", emptySet()).map { it.query })
        assertTrue("shijian" in PinyinTypoCorrector.corrections("sijian", setOf("s_sh")).map { it.query })
        assertFalse("shijian" in PinyinTypoCorrector.corrections("sijian", emptySet()).map { it.query })
        assertTrue("hufa" in PinyinTypoCorrector.corrections("fufa", setOf("h_f")).map { it.query })
        assertFalse("hufa" in PinyinTypoCorrector.corrections("fufa", emptySet()).map { it.query })
        assertTrue("nailao" in PinyinTypoCorrector.corrections("lailao", setOf("n_l")).map { it.query })
        assertFalse("nailao" in PinyinTypoCorrector.corrections("lailao", emptySet()).map { it.query })
        assertTrue("renmin" in PinyinTypoCorrector.corrections("lenmin", setOf("r_l")).map { it.query })
        assertTrue("zhang" in PinyinTypoCorrector.corrections("zhan", setOf("an_ang")).map { it.query })
        assertFalse("zhang" in PinyinTypoCorrector.corrections("zhan", emptySet()).map { it.query })
        assertTrue("cheng" in PinyinTypoCorrector.corrections("chen", setOf("en_eng")).map { it.query })
        assertFalse("cheng" in PinyinTypoCorrector.corrections("chen", emptySet()).map { it.query })
        assertTrue("ping" in PinyinTypoCorrector.corrections("pin", setOf("in_ing")).map { it.query })
        assertFalse("ping" in PinyinTypoCorrector.corrections("pin", emptySet()).map { it.query })
        assertTrue(AssociativeSuggester.normalizeQuery("zongguo").isNotEmpty())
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
