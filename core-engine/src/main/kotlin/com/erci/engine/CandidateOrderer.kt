package com.erci.engine

/**
 * M34 最终候选排序：先分“拼音完全相等”和“更长前缀/联想”两组，永不跨组插队。
 * 每组内部才应用个人使用次数，次数相同保持静态词库顺序（Kotlin sortedWith 稳定）。
 * exactWords 为空（简拼、纠错、联想无精确前缀）时退化为对全部候选应用个人优先。
 */
object CandidateOrderer {
    fun arrange(
        candidates: List<String>,
        exactWords: Set<String>,
        usageCounts: Map<String, Int>,
    ): List<String> {
        val unique = candidates.distinct()
        if (unique.isEmpty()) return emptyList()
        fun personalOrder(words: List<String>): List<String> =
            if (usageCounts.isEmpty()) words else words.sortedWith(compareByDescending<String> { usageCounts[it] ?: 0 })
        val exact = unique.filter { it in exactWords }
        val extensions = unique.filter { it !in exactWords }
        return personalOrder(exact) + personalOrder(extensions)
    }
}
