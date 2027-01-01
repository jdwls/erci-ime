package com.erci.engine

/** 只读离线读音查询；同一汉字多音字返回全部合法无声调读音。 */
object HanziReadings {
    private const val BASIC_COUNT = 0x9fff - 0x3400 + 1
    private val entries: List<String> by lazy { HanziReadingsData.CHUNKS.joinToString("").split(';') }
    private val cache = HashMap<Char, List<String>>()

    fun of(char: Char): List<String> {
        synchronized(cache) { cache[char]?.let { return it } }
        val code = char.code
        val index = when (code) {
            in 0x3400..0x9fff -> code - 0x3400
            in 0xf900..0xfaff -> BASIC_COUNT + (code - 0xf900)
            else -> -1
        }
        val raw = if (index in entries.indices) entries[index] else ""
        val result = if (raw.isEmpty()) emptyList() else raw.split(',').filter { it.isNotEmpty() }.distinct()
        synchronized(cache) { cache[char] = result }
        return result
    }

    fun normalizedExplicitReading(text: String?): List<String> {
        // 先把带调元音拆成基字母+组合标记，再只保留ASCII基字母，xíng→xing、lü→lv。
        val normalized = java.text.Normalizer.normalize(text.orEmpty().lowercase().replace('ü', 'v'), java.text.Normalizer.Form.NFD)
        return normalized.split(Regex("[\\s,/]+")).map { token -> token.filter { it in 'a'..'z' } }.filter { it.isNotEmpty() }
    }
}
