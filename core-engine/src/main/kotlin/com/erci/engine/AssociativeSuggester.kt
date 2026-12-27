package com.erci.engine

/**
 * 离线联想兜底：只在 [Lexicon.lookup] 没有精确前缀候选时调用，不改变词库命中时的排序。
 *
 * 三层可解释策略（全部只读内置词库，无网络、无用户数据、无学习）：
 *  1. 整词拼句：把完整拼音切成“首词整拼音 + 次词前缀”，例如 wo|xiang -> 我想/我向；补全词库未收录的常用短语。
 *  2. 声母骨架：去掉韵母只留辅音，再按前缀匹配实词（如 hhh -> 哈哈哈）。用户只打声母、或连续误敲辅音时仍可出词。
 *  3. 双词组合：把骨架拆成两个实词骨架，首词取该骨架高频词、次词取补全词。hhh|j -> 哈哈哈+就，hh|hj -> 好好+回家。
 * 另外，无结果时逐步回退到最长可识别骨架前缀的补全词；最后总是保留原始输入，方便用户直接上屏字母。
 *
 * 索引在构造时一次性建立（调用方应放在词库加载后台线程）；每键查询是小型有序数组的二分 + 少量字符串比较。
 */
class AssociativeSuggester(private val lexicon: Lexicon) {

    enum class Kind { PINYIN_PHRASE, INITIAL_WORD, INITIAL_PHRASE, PREFIX_COMPLETION, RAW }

    /** [pinyin] 对骨架命中是示意拼音（实词为原拼音，组合词为两词拼音拼接），仅用于排序/调试，上屏只用 [word]。 */
    data class Suggestion(
        val word: String,
        val pinyin: String,
        val score: Long,
        val kind: Kind,
    )

    private val buckets: Map<String, List<Entry>>
    private val skeletonKeys: Array<String>

    /**
     * M30 简拼：按每个汉字的完整音节取首字母（怎么样 zen-me-yang → zmy），
     * 与旧 skeleton（保留 zh/ch/sh/n/g）并存。只收词库中真实存在的整词，按权重排序。
     */
    private val abbreviationBuckets: Map<String, List<Entry>>

    init {
        // 先收集词库自身的单字读音作为合法音节表，不引入外部拼音词典或网络依赖。
        val syllables = HashSet<String>(512)
        lexicon.forEachEntry { entry ->
            if (entry.word.length == 1 && entry.pinyin.length in 1..6) syllables.add(entry.pinyin)
        }
        val building = HashMap<String, MutableList<Entry>>(1 shl 15)
        val abbreviations = HashMap<String, MutableList<Entry>>(1 shl 15)
        lexicon.forEachEntry { entry ->
            val key = skeleton(entry.pinyin)
            if (key.isNotEmpty()) {
                val list = building.getOrPut(key) { ArrayList(BUCKET_KEEP) }
                insertTop(list, entry)
            }
            syllableInitials(entry.pinyin, entry.word.length, syllables)?.let { initials ->
                val list = abbreviations.getOrPut(initials) { ArrayList(BUCKET_KEEP) }
                insertTop(list, entry)
            }
        }
        buckets = building
        skeletonKeys = building.keys.sorted().toTypedArray()
        abbreviationBuckets = abbreviations
    }

    /**
     * 为原始缓冲生成联想建议，按优先级返回去重后的词条；[limit] ≤ 0 返回空。
     * 结果保证不为空（只要 query 含至少一个 a-z 字母）：原始输入作为最后一项 RAW。
     * 调用方仍需在安全域之外调用，本类不接触 InputConnection 或剪贴板。
     */
    fun suggest(rawQuery: String, limit: Int = 30): List<Suggestion> {
        if (limit <= 0) return emptyList()
        val query = normalizeQuery(rawQuery)
        if (query.isEmpty()) return emptyList()

        val out = LinkedHashMap<String, Suggestion>()
        fun add(suggestion: Suggestion) {
            if (out.size < limit && !out.containsKey(suggestion.word)) out[suggestion.word] = suggestion
        }

        pinyinPhraseSuggestions(query).forEach(::add)

        // 标准全拼首字母简拼优先于旧辅音骨架，例如 zmy → 怎么样。
        val abbreviated = abbreviationBuckets[query].orEmpty()
        abbreviated.forEach { entry ->
            add(Suggestion(entry.word, entry.pinyin, entry.freq.toLong(), Kind.INITIAL_WORD))
        }

        val sk = skeleton(query)
        if (sk.isNotEmpty()) {
            val direct = initialWordSuggestions(sk)
            direct.forEach(::add)
            // 有直接实词命中时不再叠加组合/删字补全，避免给正常声母输入塞入松散短语。
            if (direct.isEmpty() && abbreviated.isEmpty()) {
                initialPhraseSuggestions(sk).forEach(::add)
                prefixCompletion(sk)?.let(::add)
            }
        }
        if (out.size < limit && !out.containsKey(query)) {
            out[query] = Suggestion(query, query, 0L, Kind.RAW)
        }
        return out.values.toList()
    }

    // ------------------------------------------------------------ 整词拼音切分

    private fun pinyinPhraseSuggestions(query: String): List<Suggestion> {
        val found = ArrayList<Suggestion>()
        // 首词至少要有两个拼音字母：单个 a/e/o 几乎总是拟声/叹词，不适合作为联想短语的主语。
        for (cut in 2 until query.length) {
            val left = query.substring(0, cut)
            val right = query.substring(cut)
            val firsts = lexicon.exactPinyin(left, PHRASE_FIRST_KEEP)
            if (firsts.isEmpty()) continue
            val seconds = lexicon.lookup(right, PHRASE_SECOND_KEEP)
            if (seconds.isEmpty()) continue
            for (a in firsts) {
                for (b in seconds) {
                    if (a.word.length + b.word.length > MAX_PHRASE_CHARS) continue
                    found += Suggestion(
                        word = a.word + b.word,
                        pinyin = a.pinyin + b.pinyin,
                        score = a.freq.toLong() * b.freq.toLong(),
                        kind = Kind.PINYIN_PHRASE,
                    )
                }
            }
        }
        return found
            .sortedWith(compareByDescending<Suggestion> { it.score }.thenBy { it.word })
            .distinctBy { it.word }
            .take(PHRASE_RESULT_LIMIT)
    }

    // ------------------------------------------------------------ 声母骨架索引

    private fun initialWordSuggestions(sk: String): List<Suggestion> {
        val exact = ArrayList<Entry>()
        val completions = ArrayList<Entry>()
        var index = lowerBound(skeletonKeys, sk)
        while (index < skeletonKeys.size && skeletonKeys[index].startsWith(sk)) {
            val key = skeletonKeys[index]
            val entries = buckets[key] ?: emptyList()
            if (key.length == sk.length) exact.addAll(entries) else completions.addAll(entries)
            index++
        }
        exact.sortWith(entryOrder)
        completions.sortWith(entryOrder)
        val result = ArrayList<Suggestion>(minOf(DIRECT_LIMIT, exact.size + completions.size))
        for (entry in exact) {
            if (result.size == DIRECT_LIMIT) break
            result += Suggestion(entry.word, entry.pinyin, entry.freq.toLong(), Kind.INITIAL_WORD)
        }
        for (entry in completions) {
            if (result.size == DIRECT_LIMIT) break
            result += Suggestion(entry.word, entry.pinyin, entry.freq.toLong(), Kind.INITIAL_WORD)
        }
        return result
    }

    private fun initialPhraseSuggestions(sk: String): List<Suggestion> {
        if (sk.length < 3) return emptyList()
        val found = ArrayList<Suggestion>()
        // 首词骨架至少两位，天然排除“和/在/就”这类单字虚词当主语，减少无意义拼词。
        for (cut in 2 until sk.length) {
            val left = sk.substring(0, cut)
            val right = sk.substring(cut)
            val firstList = buckets[left] ?: continue
            val first = firstList.firstOrNull { it.word.length >= 2 } ?: continue
            val second = bestCompletion(right) ?: continue
            if (first.word.length + second.word.length > MAX_PHRASE_CHARS) continue
            found += Suggestion(
                word = first.word + second.word,
                pinyin = first.pinyin + second.pinyin,
                score = first.freq.toLong() * second.freq.toLong(),
                kind = Kind.INITIAL_PHRASE,
            )
        }
        return found
            .sortedWith(compareByDescending<Suggestion> { it.score }.thenBy { it.word })
            .distinctBy { it.word }
    }

    /** 前缀 [sk] 下频次最高的单字/实词；完全同骨架优先，其次更长的骨架补全。 */
    private fun bestCompletion(sk: String): Entry? {
        buckets[sk]?.firstOrNull()?.let { return it }
        var index = lowerBound(skeletonKeys, sk)
        var best: Entry? = null
        while (index < skeletonKeys.size && skeletonKeys[index].startsWith(sk)) {
            val top = buckets[skeletonKeys[index]]?.firstOrNull()
            if (top != null && (best == null || entryOrder.compare(top, best) < 0)) best = top
            index++
        }
        return best
    }

    /** 用户可能漏打了骨架末段：只回退一层到最长的可识别前缀，给出该骨架的头号实词。 */
    private fun prefixCompletion(sk: String): Suggestion? {
        for (len in sk.length - 1 downTo 2) {
            val prefix = sk.substring(0, len)
            val top = buckets[prefix]?.firstOrNull() ?: continue
            return Suggestion(top.word, top.pinyin, top.freq.toLong(), Kind.PREFIX_COMPLETION)
        }
        return null
    }

    private fun lowerBound(keys: Array<String>, key: String): Int {
        var lo = 0
        var hi = keys.size
        while (lo < hi) {
            val mid = lo + (hi - lo) / 2
            if (keys[mid] < key) lo = mid + 1 else hi = mid
        }
        return lo
    }

    companion object {
        /** 每个声母骨架只保留最高频的若干实词（用于首词/次词选择与直接声母候选）。 */
        private const val BUCKET_KEEP = 8
        private const val DIRECT_LIMIT = 18
        private const val PHRASE_FIRST_KEEP = 3
        private const val PHRASE_SECOND_KEEP = 8
        private const val PHRASE_RESULT_LIMIT = 16
        private const val MAX_PHRASE_CHARS = 8

        private val entryOrder: Comparator<Entry> =
            compareByDescending<Entry> { it.freq }.thenBy { it.word }

        /**
         * 将无音界拼音切回 [count] 个合法音节并取每音节首字母。
         * 例：zenmeyang,3 → zmy；zmy 输入本身不需要调用此方法。
         * 词条字数与音节数不符、或含未知音节时返回 null，不参与简拼索引。
         */
        internal fun syllableInitials(pinyin: String, count: Int, syllables: Set<String>): String? {
            if (count <= 0 || pinyin.length < count || !pinyin.all { it in 'a'..'z' }) return null
            if (count == 1) return pinyin.substring(0, 1)
            // memo[pos, remaining] 用 Int 打包，值保存已构造的后缀首字母；null 表示此路不通。
            val memo = HashMap<Int, String?>()
            fun walk(pos: Int, remaining: Int): String? {
                if (remaining == 0) return if (pos == pinyin.length) "" else null
                if (pinyin.length - pos < remaining) return null
                val state = pos * 32 + remaining
                if (memo.containsKey(state)) return memo[state]
                val firstChar = pinyin[pos].toString()
                // 最多尝试 6 个字母（zhuang/chuang/shuang）；先短后长无影响，因为只需一个合法切分。
                val maxEnd = minOf(pinyin.length - (remaining - 1), pos + 6)
                var answer: String? = null
                for (end in (pos + 1)..maxEnd) {
                    if (pinyin.substring(pos, end) !in syllables) continue
                    val suffix = walk(end, remaining - 1)
                    if (suffix != null) {
                        answer = firstChar + suffix
                        break
                    }
                }
                memo[state] = answer
                return answer
            }
            return walk(0, count)
        }

        /** 只保留 a-z 并转小写，和 [Lexicon.lookup] 的归一化口径一致。 */
        fun normalizeQuery(raw: String): String {
            val sb = StringBuilder(raw.length)
            for (c in raw) {
                when (c) {
                    in 'a'..'z' -> sb.append(c)
                    in 'A'..'Z' -> sb.append(c.lowercaseChar())
                }
            }
            return sb.toString()
        }

        /** 声母/辅音骨架：去掉韵母字母 a/e/i/o/u/v，保留其余辅音（含 zh/ch/sh 的 h、前后鼻音 n/g、w/y）。 */
        fun skeleton(pinyin: String): String {
            val sb = StringBuilder(pinyin.length)
            for (c in pinyin) {
                if (c in 'a'..'z' && c != 'a' && c != 'e' && c != 'i' && c != 'o' && c != 'u' && c != 'v') {
                    sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun insertTop(list: MutableList<Entry>, entry: Entry) {
            val existing = list.indexOfFirst { it.word == entry.word }
            if (existing >= 0) {
                if (entry.freq > list[existing].freq) list[existing] = entry else return
            } else if (list.size < BUCKET_KEEP) {
                list.add(entry)
            } else if (entryOrder.compare(entry, list.last()) < 0) {
                list.add(entry)
            } else {
                return
            }
            list.sortWith(entryOrder)
            while (list.size > BUCKET_KEEP) list.removeAt(list.size - 1)
        }
    }
}
