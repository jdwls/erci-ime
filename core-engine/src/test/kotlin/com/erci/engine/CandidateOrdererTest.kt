package com.erci.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CandidateOrdererTest {
    @Test fun `used longer prefix word can never displace exact ru characters`() {
        val static = listOf("如", "入", "汝", "如果", "如何")
        val counts = mapOf("如果" to 999, "入" to 2, "汝" to 1)
        val exact = setOf("如", "入", "汝")
        assertEquals(
            listOf("入", "汝", "如", "如果", "如何"),
            CandidateOrderer.arrange(static, exact, counts),
        )
    }

    @Test fun `single-letter mode rejects remembered multi-character words and keeps used single characters`() {
        val singles = listOf("而", "二", "嗯", "儿")
        assertEquals(emptyList<String>(), CandidateOrderer.personalForSingleLetter(listOf("二级", "而且"), singles))
        assertEquals(listOf("二", "而"), CandidateOrderer.personalForSingleLetter(listOf("二级", "二", "而", "没收录字"), singles))
        assertEquals(listOf("二", "而", "嗯", "儿"), CandidateOrderer.arrange(listOf("而", "二", "嗯", "儿"), singles.toSet(), mapOf("二" to 8, "而" to 2)))
    }

    @Test fun `personal ordering works when exact group is empty such as shorthand`() {
        val candidates = listOf("怎么样", "在没有", "怎么用")
        assertEquals(
            listOf("怎么用", "怎么样", "在没有"),
            CandidateOrderer.arrange(candidates, emptySet(), mapOf("怎么用" to 3, "怎么样" to 1)),
        )
    }

    @Test fun `duplicates removed and unused exact words keep static order`() {
        assertEquals(
            listOf("如", "入", "如果", "如何"),
            CandidateOrderer.arrange(listOf("如果", "如", "入", "如果", "如何"), setOf("如", "入"), emptyMap()),
        )
    }
}
