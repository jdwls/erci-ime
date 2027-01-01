package com.erci.engine

data class ContextRescoreChange(val index: Int, val from: String, val to: String, val gain: Double)

data class ContextRescoreResult(
    val rawWords: List<String>,
    val words: List<String>,
    val changes: List<ContextRescoreChange>,
)

/**
 * v0.1.69 语音终句的外部n-gram安全重打分。
 * 限制非常保守：
 *  - 只处理本来就是模型已登录单汉字的词位，不生成新词、不填补漏识别；
 *  - 只考虑与原文有相同合法无声调读音的单字（同音候选）；
 *  - 用整句/上下文n-gram分差判断，只有超过显著阈值才改；最多2处；
 *  - 不触碰数字、英文、标点、多字词、未知姓名和原始词表外内容。
 * 不拥有声学分数，因此是确定性文本校正而非真正N-best融合；效果需实测，多数字错误不会被它修正。
 */
class ContextTextRescorer(
    private val model: ContextNgramModel,
    private val maxChanges: Int = 2,
    private val minGainNats: Double = 1.2,
) {
    fun rescore(rawWords: List<String>): ContextRescoreResult {
        if (rawWords.isEmpty() || maxChanges <= 0) return ContextRescoreResult(rawWords, rawWords, emptyList())
        val current = rawWords.toMutableList()
        val changes = ArrayList<ContextRescoreChange>()
        var baseline = model.sentenceLogProbability(current)
        if (!baseline.isFinite()) return ContextRescoreResult(rawWords, rawWords, emptyList())
        repeat(maxChanges) {
            var bestIndex = -1
            var bestReplacement: String? = null
            var bestScore = baseline
            for (i in current.indices) {
                val observed = current[i]
                if (observed.length != 1 || model.idOf(observed) < 0) continue
                // 没有已登录的真实前文时绝不按通用词频改孤字（否则任何一字的常见同音词都可能被推上来）。
                if (i == 0 || !model.hasContext(current.take(i))) continue
                for (candidate in model.homophoneCharacters(observed)) {
                    if (model.idOf(candidate) < 0) continue
                    val old = current[i]
                    current[i] = candidate
                    val score = model.sentenceLogProbability(current)
                    current[i] = old
                    if (score.isFinite() && score > bestScore) { bestScore = score; bestIndex = i; bestReplacement = candidate }
                }
            }
            if (bestIndex < 0 || bestReplacement == null) return@repeat
            val gain = bestScore - baseline
            if (gain < minGainNats || !gain.isFinite()) return@repeat
            val from = current[bestIndex]
            current[bestIndex] = bestReplacement
            changes += ContextRescoreChange(bestIndex, from, bestReplacement, gain)
            baseline = bestScore
        }
        return if (changes.isEmpty()) ContextRescoreResult(rawWords, rawWords, changes) else ContextRescoreResult(rawWords, current.toList(), changes)
    }

    companion object {
        /** 以原始分差做稳定诊断，不记录正文。 */
        fun summarize(result: ContextRescoreResult): String {
            val maxGain = result.changes.maxOfOrNull { it.gain } ?: 0.0
            return "changes=${result.changes.size} maxGainNats=${if (result.changes.isEmpty()) 0 else "%.3f".format(java.util.Locale.US, maxGain)}"
        }
    }
}
