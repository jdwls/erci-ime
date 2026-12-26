package com.erci.ime.memory

import android.content.Context

/** M18 用户词记忆：只学用户主动点选/提交的中文词及其拼音前缀，私有存储、可清空；不记录整句内容。 */
class UserWordStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("erci_user_words_v1", Context.MODE_PRIVATE)

    @Synchronized
    fun learn(pinyin: String, word: String) {
        if (pinyin.length !in 2..48 || word.length !in 2..12) return
        if (!pinyin.all { it in 'a'..'z' } || !word.all { it in '\u4e00'..'\u9fff' }) return
        val map = read().toMutableMap()
        val k = "$pinyin\t$word"
        map[k] = (map[k] ?: 0) + 1
        val trimmed = map.entries.sortedByDescending { it.value }.take(MAX_WORDS)
        prefs.edit().clear().apply { for ((key, count) in trimmed) putInt(key, count) }.apply()
    }

    @Synchronized
    fun suggest(pinyin: String, limit: Int = 3): List<String> {
        if (pinyin.isEmpty()) return emptyList()
        return read().entries.filter { it.key.startsWith("$pinyin\t") }
            .sortedByDescending { it.value }.map { it.key.substringAfter('\t') }.distinct().take(limit)
    }

    @Synchronized fun size(): Int = read().size

    @Synchronized fun clear() { prefs.edit().clear().apply() }

    private fun read(): Map<String, Int> = prefs.all.mapNotNull { (k, v) -> (v as? Int)?.let { k to it } }.toMap()

    companion object { private const val MAX_WORDS = 1500 }
}
