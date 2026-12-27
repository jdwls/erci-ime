package com.erci.ime.memory

import android.content.Context

/**
 * 用户选词记忆（M18，M30 增强）：只学用户主动点选的中文词及其实际输入串，私有存储、可清空。
 *
 * 旧版只收 >=2 字母、>=2 汉字，并把记忆候选单独拼在静态候选前；单字、单字母简写、整句输入下选过的词
 * 不会稳定置顶。M30 保留 v1 键格式 `pinyin<TAB>word=次数`（旧数据直接可用），并：
 *  - 支持 1 字词、1 字母简写和单字首字母（如 z → 在、zmy → 怎么样）；
 *  - 保存的是实际输入串别名，不伪造整段文本或拼音边界；
 *  - [prioritize] 按所有输入别名累计的选词次数，把当前候选中用过的词稳定移到最前。
 * 不记录未上屏草稿、整句、英文、密码或安全域；最多 1500 条。
 */
class UserWordStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("erci_user_words_v1", Context.MODE_PRIVATE)

    @Synchronized
    fun learn(pinyin: String, word: String) {
        if (pinyin.length !in 1..48 || word.length !in 1..16) return
        if (!pinyin.all { it in 'a'..'z' } || !word.all(::isHan)) return
        val map = read().toMutableMap()
        val k = "$pinyin\t$word"
        map[k] = ((map[k] ?: 0) + 1).coerceAtMost(Int.MAX_VALUE - 1)
        val trimmed = map.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).take(MAX_WORDS)
        prefs.edit().clear().apply { for ((key, count) in trimmed) putInt(key, count) }.apply()
    }

    /** 同一输入串下用过的词，次数高者优先；用于学习别名不在静态候选中的兜底。 */
    @Synchronized
    fun suggest(pinyin: String, limit: Int = MAX_LEARNED): List<String> {
        if (pinyin.isEmpty() || limit <= 0) return emptyList()
        return read().entries.filter { it.key.startsWith("$pinyin\t") }
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key.substringAfter('\t') }.distinct().take(limit)
    }

    /**
     * 将当前候选里用过的词移到最前：次数降序；未用过的词保持原相对次序。
     * 统计跨越输入别名累计，所以曾用全拼选过“怎么样”，后来打 zmy 它仍优先。
     */
    @Synchronized
    fun prioritize(candidates: List<String>): List<String> {
        if (candidates.size < 2) return candidates
        val totals = HashMap<String, Int>()
        for ((key, count) in read()) {
            val word = key.substringAfter('\t', "")
            if (word.isNotEmpty()) totals[word] = (totals[word] ?: 0).coerceAtMost(Int.MAX_VALUE - count) + count
        }
        if (totals.isEmpty()) return candidates
        return candidates.sortedWith(compareByDescending<String> { totals[it] ?: 0 })
    }

    @Synchronized fun size(): Int = read().size

    @Synchronized fun clear() { prefs.edit().clear().apply() }

    private fun read(): Map<String, Int> = prefs.all.mapNotNull { (k, v) -> (v as? Int)?.takeIf { it > 0 }?.let { k to it } }.toMap()

    companion object {
        private const val MAX_WORDS = 1500
        const val MAX_LEARNED = 8
        private fun isHan(c: Char): Boolean = c == '\u3007' || c in '\u3400'..'\u9FFF' || c in '\uF900'..'\uFAFF'
    }
}
