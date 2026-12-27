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
