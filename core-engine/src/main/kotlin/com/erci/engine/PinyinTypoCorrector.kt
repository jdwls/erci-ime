package com.erci.engine

/**
 * M31 离线拼音纠错候选生成器。只产生“可能想打的拼写”，是否真有词条由只读 Lexicon 探测决定。
 * 分层代价越低越可信；调用方只采用首个有命中的代价层，避免为了凑词采用更远的错误猜测。
 * 纯 JVM、无 Android 依赖，便于回归。
 */
object PinyinTypoCorrector {
    enum class Kind { PHONETIC, TRANSPOSE, NEIGHBOR, MISSING_KEY, EXTRA_KEY }

    data class Correction(val query: String, val cost: Double, val kind: Kind)

    private const val EPS = 1e-6
    private const val MAX_INPUT = 24

    // 拼音输入常见模糊/顺序混淆；每次只改一处，保留其余键位便于定位。
    private val PHONETIC_RULES = listOf(
        Triple("zh", "z", 0.50), Triple("z", "zh", 0.55),
        Triple("ch", "c", 0.50), Triple("c", "ch", 0.55),
        Triple("sh", "s", 0.50), Triple("s", "sh", 0.55),
        Triple("iang", "ian", 0.58), Triple("ian", "iang", 0.62),
        Triple("uang", "uan", 0.58), Triple("uan", "uang", 0.62),
        Triple("ang", "an", 0.60), Triple("an", "ang", 0.64),
        Triple("eng", "en", 0.60), Triple("en", "eng", 0.64),
        Triple("ing", "in", 0.60), Triple("in", "ing", 0.64),
        Triple("ou", "uo", 0.58), Triple("uo", "ou", 0.62),
        Triple("ei", "ie", 0.66), Triple("ie", "ei", 0.66),
        Triple("n", "l", 0.72), Triple("l", "n", 0.76),
    )

    private val NEIGHBORS: Map<Char, String> = mapOf(
        'q' to "wa", 'w' to "qeas", 'e' to "wrd", 'r' to "etf", 't' to "ryg", 'y' to "tuh",
        'u' to "yij", 'i' to "uok", 'o' to "ipl", 'p' to "ol",
        'a' to "qsz", 's' to "awdx", 'd' to "serfc", 'f' to "drtgv", 'g' to "ftyhb",
        'h' to "gyujn", 'j' to "huki", 'k' to "joli", 'l' to "kop",
        'z' to "asx", 'x' to "zsdc", 'c' to "xdfv", 'v' to "cfgb", 'b' to "vghn",
        'n' to "bhjm", 'm' to "njk",
    )

    /** 缓存原始输入 -> 按代价升序的候选；调用方自身仍应限制缓存条数。 */
    fun corrections(input: String): List<Correction> {
        val s = input.lowercase()
        if (s.length !in 3..MAX_INPUT || !s.all { it in 'a'..'z' }) return emptyList()
        val best = HashMap<String, Correction>()
        fun offer(q: String, cost: Double, kind: Kind) {
            if (q == s || q.length !in 2..MAX_INPUT || !q.all { it in 'a'..'z' }) return
            val old = best[q]
            if (old == null || cost < old.cost) best[q] = Correction(q, cost, kind)
        }
        // 1) 模糊音/韵母顺序：每次仅替换一个出现位置。
        for ((from, to, cost) in PHONETIC_RULES) {
            var at = s.indexOf(from)
            while (at >= 0) {
                offer(s.substring(0, at) + to + s.substring(at + from.length), cost, Kind.PHONETIC)
                at = s.indexOf(from, at + 1)
            }
        }
        // 2) 相邻两键颠倒。
        for (i in 0 until s.length - 1) {
            if (s[i] == s[i + 1]) continue
            offer(s.substring(0, i) + s[i + 1] + s[i] + s.substring(i + 2), 0.80, Kind.TRANSPOSE)
        }
        // 3) 错打成 QWERTY 邻键。
        for (i in s.indices) {
            for (ch in NEIGHBORS[s[i]].orEmpty()) {
                offer(s.substring(0, i) + ch + s.substring(i + 1), 0.90, Kind.NEIGHBOR)
            }
        }
        // 4) 漏按一键：补入一个字母；插入重复已有字母无意义，跳过。
        for (i in 0..s.length) {
            for (ch in 'a'..'z') {
                if ((i > 0 && s[i - 1] == ch) || (i < s.length && s[i] == ch)) continue
                offer(s.substring(0, i) + ch + s.substring(i), 1.00, Kind.MISSING_KEY)
            }
        }
        // 5) 多按一键：删除一个字母；代价略高于漏键，避免把较长目标词让给泛泛短词。
        for (i in s.indices) offer(s.removeRange(i, i + 1), 1.15, Kind.EXTRA_KEY)
        return best.values.sortedWith(compareBy<Correction> { it.cost }.thenBy { it.query })
    }

    /** 给定代价过滤器，供调用方复用同一容差。 */
    fun sameTier(a: Double, b: Double): Boolean = kotlin.math.abs(a - b) <= EPS
}
