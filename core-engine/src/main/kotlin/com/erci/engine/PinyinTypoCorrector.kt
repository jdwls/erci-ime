package com.erci.engine

/**
 * M31/M36 离线拼音纠错候选生成器。只产生“可能想打的拼写”，是否真有词条由只读 Lexicon 探测决定。
 * 分层代价越低越可信；调用方只采用首个有命中的代价层。
 *
 * 模糊拼音（声母/韵母成对开关）由 [enabledFuzzy] 控制，默认全开；关闭的成对规则不仅不主动生成，
 * 还会阻止“漏键/邻键”等通用纠错碰巧拼出同一模糊结果，确保开关有真实效果。
 */
object PinyinTypoCorrector {
    enum class Kind { PHONETIC, TRANSPOSE, NEIGHBOR, MISSING_KEY, EXTRA_KEY }
    enum class FuzzyGroup { INITIAL, FINAL }
    data class FuzzyRule(val id: String, val display: String, val group: FuzzyGroup, val first: String, val second: String)

    data class Correction(val query: String, val cost: Double, val kind: Kind)

    /** 顺序与设置页一致：声母6项、韵母3项。 */
    val FUZZY_RULES: List<FuzzyRule> = listOf(
        FuzzyRule("z_zh", "z=zh", FuzzyGroup.INITIAL, "zh", "z"),
        FuzzyRule("c_ch", "c=ch", FuzzyGroup.INITIAL, "ch", "c"),
        FuzzyRule("s_sh", "s=sh", FuzzyGroup.INITIAL, "sh", "s"),
        FuzzyRule("h_f", "h=f", FuzzyGroup.INITIAL, "h", "f"),
        FuzzyRule("n_l", "n=l", FuzzyGroup.INITIAL, "n", "l"),
        FuzzyRule("r_l", "r=l", FuzzyGroup.INITIAL, "r", "l"),
        FuzzyRule("an_ang", "an=ang", FuzzyGroup.FINAL, "ang", "an"),
        FuzzyRule("en_eng", "en=eng", FuzzyGroup.FINAL, "eng", "en"),
        FuzzyRule("in_ing", "in=ing", FuzzyGroup.FINAL, "ing", "in"),
    )
    val ALL_FUZZY_IDS: Set<String> = FUZZY_RULES.map { it.id }.toSet()

    private const val MAX_INPUT = 24

    // 不属于界面可切换模糊音的输入顺序/韵母混淆，保持为拼写失误纠正。
    private val ORDER_RULES = listOf(
        Triple("iang", "ian", 0.58), Triple("ian", "iang", 0.62),
        Triple("uang", "uan", 0.58), Triple("uan", "uang", 0.62),
        Triple("ou", "uo", 0.58), Triple("uo", "ou", 0.62),
        Triple("ei", "ie", 0.66), Triple("ie", "ei", 0.66),
    )

    private val NEIGHBORS: Map<Char, String> = mapOf(
        'q' to "wa", 'w' to "qeas", 'e' to "wrd", 'r' to "etf", 't' to "ryg", 'y' to "tuh",
        'u' to "yij", 'i' to "uok", 'o' to "ipl", 'p' to "ol",
        'a' to "qsz", 's' to "awdx", 'd' to "serfc", 'f' to "drtgv", 'g' to "ftyhb",
        'h' to "gyujn", 'j' to "huki", 'k' to "joli", 'l' to "kop",
        'z' to "asx", 'x' to "zsdc", 'c' to "xdfv", 'v' to "cfgb", 'b' to "vghn",
        'n' to "bhjm", 'm' to "njk",
    )

    private fun occurrences(input: String, from: String, to: String): List<String> {
        val result = ArrayList<String>()
        var at = input.indexOf(from)
        while (at >= 0) {
            result.add(input.substring(0, at) + to + input.substring(at + from.length))
            at = input.indexOf(from, at + 1)
        }
        return result
    }

    private fun fuzzyVariants(input: String, rule: FuzzyRule): List<String> =
        occurrences(input, rule.first, rule.second) + occurrences(input, rule.second, rule.first)

    /** 原始输入 -> 按代价升序的候选；调用方缓存并限长。 */
    fun corrections(input: String, enabledFuzzy: Set<String> = ALL_FUZZY_IDS): List<Correction> {
        val s = input.lowercase()
        if (s.length !in 3..MAX_INPUT || !s.all { it in 'a'..'z' }) return emptyList()
        val best = HashMap<String, Correction>()
        // 关闭的模糊混淆即使能被通用漏键/邻键凑出来，也必须视作被用户禁用。
        val blocked = HashSet<String>()
        for (rule in FUZZY_RULES) if (rule.id !in enabledFuzzy) blocked.addAll(fuzzyVariants(s, rule))
        fun offer(q: String, cost: Double, kind: Kind) {
            if (q == s || q in blocked || q.length !in 2..MAX_INPUT || !q.all { it in 'a'..'z' }) return
            val old = best[q]
            if (old == null || cost < old.cost) best[q] = Correction(q, cost, kind)
        }
        // 1) 已启用的成对模糊拼音；每次只改一处。
        for (rule in FUZZY_RULES) if (rule.id in enabledFuzzy) {
            for (q in fuzzyVariants(s, rule)) offer(q, 0.50, Kind.PHONETIC)
        }
        for ((from, to, cost) in ORDER_RULES) for (q in occurrences(s, from, to)) offer(q, cost, Kind.PHONETIC)
        // 2) 相邻两键颠倒。
        for (i in 0 until s.length - 1) {
            if (s[i] == s[i + 1]) continue
            offer(s.substring(0, i) + s[i + 1] + s[i] + s.substring(i + 2), 0.80, Kind.TRANSPOSE)
        }
        // 3) 错打成 QWERTY 邻键。
        for (i in s.indices) for (ch in NEIGHBORS[s[i]].orEmpty()) {
            offer(s.substring(0, i) + ch + s.substring(i + 1), 0.90, Kind.NEIGHBOR)
        }
        // 4) 漏按一键：补入一个字母；插入重复已有字母无意义，跳过。
        for (i in 0..s.length) for (ch in 'a'..'z') {
            if ((i > 0 && s[i - 1] == ch) || (i < s.length && s[i] == ch)) continue
            offer(s.substring(0, i) + ch + s.substring(i), 1.00, Kind.MISSING_KEY)
        }
        // 5) 多按一键：代价略高，避免把较长目标词让给泛泛短词。
        for (i in s.indices) offer(s.removeRange(i, i + 1), 1.15, Kind.EXTRA_KEY)
        return best.values.sortedWith(compareBy<Correction> { it.cost }.thenBy { it.query })
    }
}
