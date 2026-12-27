package com.erci.ime.memory

import android.content.Context

/**
 * 用户选词记忆（M18，M30/M32 增强）：只学主动点选的中文词，私有存储、可清空。
 *
 * v2 把“累计次数”和“拼音别名”分开：次数每个词只加一次，别名可以同时包含实际输入串、
 * 词库对应的完整拼音以及单字首字母。这样用 wo 选过“我”，以后只打 w 也能召回并置顶；
 * 用 zmy 选过“怎么样”，以后打 zen、zmy 都能优先，而不会因多个别名虚增使用次数。
 * v1 的 `pinyin<TAB>word=次数` 仅在首次升级时迁移，旧记忆不丢。最多1500词，不上传不写日志。
 */
class UserWordStore(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS_V2, Context.MODE_PRIVATE)
    private val legacy = app.getSharedPreferences(PREFS_V1, Context.MODE_PRIVATE)

    init {
        migrateLegacyOnce()
    }

    @Synchronized
    fun learn(pinyin: String, word: String, canonicalPinyin: String? = null) {
        if (!validWord(word)) return
        val typed = normalizePinyin(pinyin) ?: return
        val canonical = canonicalPinyin?.let(::normalizePinyin)
        val counts = readCounts().toMutableMap()
        val aliases: MutableMap<String, MutableSet<String>> = readAliases()
            .associateTo(HashMap()) { (a, w) -> w to mutableSetOf(a) }
        counts[word] = ((counts[word] ?: 0) + 1).coerceAtMost(Int.MAX_VALUE - 1)
        val set = aliases.getOrPut(word) { HashSet() }
        set.add(typed)
        if (canonical != null) {
            set.add(canonical)
            // 单字首字母简写（w → 我、z → 在）；不等同于多字词的音节首字母，后者来自实际简拼选词别名。
            if (word.length == 1) set.add(canonical.substring(0, 1))
        }
        val kept = counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(MAX_WORDS).map { it.key }.toSet()
        // 重写时保留 schema 标志，避免下次启动把旧 v1 别名再次迁移并虚增次数。
        val editor = prefs.edit().clear().putBoolean(SCHEMA_KEY, true)
        for ((w, n) in counts) if (w in kept) {
            editor.putInt(COUNT_PREFIX + w, n)
            for (a in aliases[w].orEmpty()) editor.putBoolean(ALIAS_PREFIX + a + "\t" + w, true)
        }
        editor.apply()
    }

    /** 当前前缀能命中的已用词（按实际次数降序）；包含完整拼音前缀和简拼别名。 */
    @Synchronized
    fun suggest(prefix: String, limit: Int = MAX_LEARNED): List<String> {
        val p = normalizePinyin(prefix) ?: return emptyList()
        if (limit <= 0) return emptyList()
        val counts = readCounts()
        val words = LinkedHashSet<String>()
        for ((alias, word) in readAliases()) {
            if (alias.startsWith(p) && counts.containsKey(word)) words.add(word)
        }
        return words.sortedWith(compareByDescending<String> { counts[it] ?: 0 }.thenBy { it }).take(limit)
    }

    /** 把当前候选里用过的词移到最前：次数降序，未用过的候选保持原相对次序。 */
    @Synchronized
    fun prioritize(candidates: List<String>): List<String> {
        if (candidates.size < 2) return candidates
        val counts = readCounts()
        if (counts.isEmpty()) return candidates
        return candidates.sortedWith(compareByDescending<String> { counts[it] ?: 0 })
    }

    /** 联想栏点选的续写词没有当前拼音别名，但同样计入个人词频与记忆页，候选出现时可置顶。 */
    @Synchronized
    fun learnAssociation(word: String) {
        if (!validWord(word)) return
        val counts = readCounts().toMutableMap()
        counts[word] = ((counts[word] ?: 0) + 1).coerceAtMost(Int.MAX_VALUE - 1)
        val kept = counts.entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).take(MAX_WORDS).map { it.key }.toSet()
        val oldAliases = readAliases().filter { it.second in kept }
        val editor = prefs.edit().clear().putBoolean(SCHEMA_KEY, true)
        for ((w, n) in counts) if (w in kept) editor.putInt(COUNT_PREFIX + w, n)
        for ((a, w) in oldAliases) editor.putBoolean(ALIAS_PREFIX + a + "\t" + w, true)
        editor.apply()
    }

    data class WordUsage(val word: String, val count: Int)

    /** M38 本地记忆页：按真实选择次数降序列出已学高频词，可显示次数但不暴露拼音输入隐私。 */
    @Synchronized
    fun rankedWords(limit: Int = 100): List<WordUsage> =
        readCounts().entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(limit.coerceAtLeast(0)).map { WordUsage(it.key, it.value) }

    /** 只读次数快照，供分层排序在精确整词组内部做个人优先，绝不允许跨组插队。 */
    @Synchronized fun usageCounts(): Map<String, Int> = readCounts()

    @Synchronized fun size(): Int = readCounts().size

    @Synchronized fun clear() {
        prefs.edit().clear().putBoolean(SCHEMA_KEY, true).apply()
        legacy.edit().clear().apply()
    }

    private fun readCounts(): Map<String, Int> = prefs.all.mapNotNull { (k, v) ->
        if (!k.startsWith(COUNT_PREFIX)) return@mapNotNull null
        val n = (v as? Int)?.takeIf { it > 0 } ?: return@mapNotNull null
        k.substring(COUNT_PREFIX.length) to n
    }.toMap()

    private fun readAliases(): List<Pair<String, String>> = prefs.all.mapNotNull { (k, v) ->
        if (v != true || !k.startsWith(ALIAS_PREFIX)) return@mapNotNull null
        val data = k.substring(ALIAS_PREFIX.length)
        val tab = data.indexOf('\t')
        if (tab <= 0 || tab == data.lastIndex) return@mapNotNull null
        data.substring(0, tab) to data.substring(tab + 1)
    }

    private fun migrateLegacyOnce() {
        if (prefs.getBoolean(SCHEMA_KEY, false)) return
        val counts = HashMap<String, Int>()
        val aliases = HashMap<String, MutableSet<String>>()
        for ((k, v) in legacy.all) {
            val n = (v as? Int)?.takeIf { it > 0 } ?: continue
            val tab = k.indexOf('\t')
            if (tab <= 0 || tab == k.lastIndex) continue
            val p = normalizePinyin(k.substring(0, tab)) ?: continue
            val word = k.substring(tab + 1)
            if (!validWord(word)) continue
            counts[word] = ((counts[word] ?: 0) + n).coerceAtMost(Int.MAX_VALUE - 1)
            aliases.getOrPut(word) { HashSet() }.add(p)
            if (word.length == 1) aliases[word]!!.add(p.substring(0, 1))
        }
        val editor = prefs.edit().putBoolean(SCHEMA_KEY, true)
        for ((word, n) in counts) {
            editor.putInt(COUNT_PREFIX + word, n)
            for (a in aliases[word].orEmpty()) editor.putBoolean(ALIAS_PREFIX + a + "\t" + word, true)
        }
        editor.apply()
    }

    private fun normalizePinyin(raw: String): String? {
        val s = raw.lowercase()
        return s.takeIf { it.length in 1..48 && it.all { c -> c in 'a'..'z' } }
    }

    private fun validWord(word: String): Boolean =
        word.length in 1..16 && word.all { it == '\u3007' || it in '\u3400'..'\u9FFF' || it in '\uF900'..'\uFAFF' }

    companion object {
        private const val PREFS_V1 = "erci_user_words_v1"
        private const val PREFS_V2 = "erci_user_words_v2"
        private const val SCHEMA_KEY = "schema_v2"
        private const val COUNT_PREFIX = "c\t"
        private const val ALIAS_PREFIX = "a\t"
        private const val MAX_WORDS = 1500
        const val MAX_LEARNED = 12
    }
}
