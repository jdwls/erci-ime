package com.erci.engine

/**
 * M34 最终候选排序：先分“拼音完全相等”和“更长前缀/联想”两组，永不跨组插队。
 * 每组内部才应用个人使用次数，次数相同保持静态词库顺序（Kotlin sortedWith 稳定）。
 * exactWords 为空（简拼、纠错、联想无精确前缀）时退化为对全部候选应用个人优先。
 */
object CandidateOrderer {
    /** 单字母模式：个人记忆只可调整已有单字的顺序，多字旧词和不在单字表中的词一律不得注入。 */
    fun personalForSingleLetter(recalled: List<String>, staticSingles: List<String>): List<String> {
        val allowed = staticSingles.filter { it.length == 1 }.toSet()
        return recalled.filter { it.length == 1 && it in allowed }
    }

    fun arrange(
        candidates: List<String>,
        exactWords: Set<String>,
        usageCounts: Map<String, Int>,
        previousWords: List<String> = emptyList(),
        contextScorer: ContextLanguageScorer? = null,
        staticScores: Map<String, Double> = emptyMap(),
        personalPairs: Map<String, Int> = emptyMap(),
        personalPinyin: Map<String, Int> = emptyMap(),
    ): List<String> {
        val unique = candidates.distinct()
        if (unique.isEmpty()) return emptyList()
        val hasPairContext = previousWords.isNotEmpty() && personalPairs.isNotEmpty()
        val hasPinyinContext = personalPinyin.isNotEmpty()
        fun personalScore(word: String): Double {
            val global = if (usageCounts.isEmpty()) 0.0 else GLOBAL_USAGE_WEIGHT * kotlin.math.ln(1.0 + (usageCounts[word] ?: 0))
            val pair = if (hasPairContext) PAIR_WEIGHT * kotlin.math.ln(1.0 + (personalPairs[word] ?: 0)) else 0.0
            val typed = if (hasPinyinContext) PINYIN_PREFERENCE_WEIGHT * kotlin.math.ln(1.0 + (personalPinyin[word] ?: 0)) else 0.0
            return global + pair + typed
        }
        fun personalOrder(words: List<String>): List<String> {
            if (usageCounts.isEmpty() && !hasPairContext && !hasPinyinContext) return words
            return words.withIndex().sortedWith(
                compareByDescending<IndexedValue<String>> { personalScore(it.value) }.thenBy { it.index },
            ).map { it.value }
        }
        // v0.1.69：上下文模型只能在既有组内重排，不能跨精确整词/更长前缀的防劫持边界。
        // 保留静态/个人原有次序为轻量先验，避免两候选条件概率都很低时被完全洗牌。
        fun contextualOrder(words: List<String>): List<String> {
            if (contextScorer == null || previousWords.isEmpty() || words.size < 2 || !contextScorer.hasContext(previousWords)) return words
            // 模型未覆盖的候选（例如训练分词与Frost词条边界不同）固定保留原槽位；只对有静态词频且有模型分数的
            // 候选在自己的槽位间重排。这样不会因OOV被伪造低概率，也仍能让已登录的同音竞争词利用上下文。
            val result = words.toMutableList()
            val indices = ArrayList<Int>()
            val scored = ArrayList<Pair<Int, Double>>()
            for (index in words.indices) {
                val word = words[index]
                val lp = contextScorer.scoreNext(word, previousWords) ?: continue
                val freq = staticScores[word] ?: continue
                if (!lp.isFinite() || !freq.isFinite() || freq <= 0.0) continue
                indices += index
                scored += index to (kotlin.math.ln(freq) + personalScore(word) + CONTEXT_WEIGHT * lp)
            }
            if (scored.size < 2) return words
            val ordered = scored.sortedWith(compareByDescending<Pair<Int, Double>> { it.second }.thenBy { it.first })
            for (slot in indices.indices) result[indices[slot]] = words[ordered[slot].first]
            return result
        }
        val exact = unique.filter { it in exactWords }
        val extensions = unique.filter { it !in exactWords }
        return contextualOrder(personalOrder(exact)) + contextualOrder(personalOrder(extensions))
    }

    // 通用词频来自现有Frost词库，是通用词频先验；上下文只按权重调整，不允许单个稀疏Wiki搭配无条件翻盘。
    // 个人计数为对数增益；高使用次数可保护用户习惯，但不会让罕见候选无限压过整句语言概率。
    private const val CONTEXT_WEIGHT = 0.60
    private const val GLOBAL_USAGE_WEIGHT = 0.35
    private const val PAIR_WEIGHT = 0.50
    private const val PINYIN_PREFERENCE_WEIGHT = 0.25
}
