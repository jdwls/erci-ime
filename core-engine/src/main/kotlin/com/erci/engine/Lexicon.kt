package com.erci.engine

import java.io.InputStream
import java.nio.charset.StandardCharsets

/** 一条词条。pinyin 为全小写、无声调、ü 记作 v 的拼音串。 */
data class Entry(val word: String, val pinyin: String, val freq: Int)

/**
 * 只读词典。实例不可变，加载后可安全地被多个线程共享。
 *
 * 二进制格式见 docs/m1/00-M1接口与词典格式.md：
 * magic "ERCI" + version(u16=1) + count(u32) + count 条变长记录（小端）。
 */
class Lexicon private constructor(
    private val pinyins: Array<String>,
    private val words: Array<String>,
    private val freqs: IntArray,
) {

    val size: Int get() = pinyins.size

    /**
     * 前缀查询。[prefix] 只保留 a-z（大写转小写，其余字符丢弃）；
     * 过滤后为空返回空列表。结果按 freq 降序、同频按 word 升序，同词去重，最多 [limit] 条。
     */
    fun lookup(prefix: String, limit: Int = 30): List<Entry> {
        if (limit <= 0 || pinyins.isEmpty()) return emptyList()
        val p = normalizePrefix(prefix)
        if (p.isEmpty()) return emptyList()

        // 二分找到第一个 pinyin >= p 的位置（记录按 pinyin 升序存储）。
        var lo = 0
        var hi = pinyins.size
        while (lo < hi) {
            val mid = lo + (hi - lo) / 2
            if (pinyins[mid] < p) lo = mid + 1 else hi = mid
        }
        if (lo >= pinyins.size || !pinyins[lo].startsWith(p)) return emptyList()

        // 同前缀的条目在排序数组中连续，线性扫描该区间。
        val found = ArrayList<Entry>(16)
        var i = lo
        while (i < pinyins.size && pinyins[i].startsWith(p)) {
            found.add(Entry(words[i], pinyins[i], freqs[i]))
            i++
        }

        // M33：完整拼音精确命中的整词优先于同前缀的更长词（ru → 如、入 先于 如果、如何）。
        // 两组内部仍按原词频降序、同频词升序，保持稳定且只读二分数据布局不变。
        found.sortWith(
            compareByDescending<Entry> { it.pinyin == p }.thenByDescending { it.freq }.thenBy { it.word }
        )

        val result = ArrayList<Entry>(minOf(limit, found.size))
        // 同词去重：保留排序后首次出现（freq 最高）的那条；同词记录未必相邻，必须用集合。
        val seen = HashSet<String>(found.size)
        for (e in found) {
            if (!seen.add(e.word)) continue
            result.add(e)
            if (result.size == limit) break
        }
        return result
    }

    /**
     * M41：单字母输入专用候选。只取「单字 + 拼音以该字母开头」，按词频降序、同频字升序、同字去重；
     * 不混入任何多字词。用于输入 d 时显示 的/到/大/等…，而不是把“多少/当我/等到”等高频词插进来。
     * 首字母无对应拼音时返回空列表，调用方可安全回退。
     */
    fun lookupSingleInitial(initial: Char, limit: Int = 128): List<Entry> {
        if (limit <= 0 || pinyins.isEmpty()) return emptyList()
        val letter = initial.lowercaseChar()
        if (letter !in 'a'..'z') return emptyList()
        val prefix = letter.toString()
        var lo = 0
        var hi = pinyins.size
        while (lo < hi) {
            val mid = lo + (hi - lo) / 2
            if (pinyins[mid] < prefix) lo = mid + 1 else hi = mid
        }
        val found = ArrayList<Entry>(64)
        var i = lo
        while (i < pinyins.size && pinyins[i].startsWith(prefix)) {
            // 词条 word 为 Unicode 字符串；单字指一个码点（基本汉字为一个 Char），过滤全部多字词。
            if (words[i].length == 1) found.add(Entry(words[i], pinyins[i], freqs[i]))
            i++
        }
        found.sortWith(compareByDescending<Entry> { it.freq }.thenBy { it.word })
        val result = ArrayList<Entry>(minOf(limit, found.size))
        val seen = HashSet<String>(found.size)
        for (e in found) {
            if (!seen.add(e.word)) continue
            result.add(e)
            if (result.size == limit) break
        }
        return result
    }

    /**
     * 只取拼音**完全等于** [pinyin] 的词条（整词，不是前缀补全），供联想做“整词 + 整词”切分。
     * 同样按 freq 降序、同频词升序、同词去重；无匹配或 limit ≤ 0 返回空列表。
     */
    fun exactPinyin(pinyin: String, limit: Int = 8): List<Entry> {
        if (limit <= 0 || pinyins.isEmpty()) return emptyList()
        val p = normalizePrefix(pinyin)
        if (p.isEmpty()) return emptyList()
        var lo = 0
        var hi = pinyins.size
        while (lo < hi) {
            val mid = lo + (hi - lo) / 2
            if (pinyins[mid] < p) lo = mid + 1 else hi = mid
        }
        if (lo >= pinyins.size || pinyins[lo] != p) return emptyList()
        val found = ArrayList<Entry>(8)
        var i = lo
        while (i < pinyins.size && pinyins[i] == p) {
            found.add(Entry(words[i], pinyins[i], freqs[i]))
            i++
        }
        found.sortWith(compareByDescending<Entry> { it.freq }.thenBy { it.word })
        val result = ArrayList<Entry>(minOf(limit, found.size))
        val seen = HashSet<String>(found.size)
        for (e in found) {
            if (!seen.add(e.word)) continue
            result.add(e)
            if (result.size == limit) break
        }
        return result
    }

    /**
     * 只读遍历全部词条。供 [AssociativeSuggester] 在后台一次性建索引；
     * 不复制底层数组，调用方不要保存或修改词条对象（Entry 本身不可变）。
     */
    fun forEachEntry(action: (Entry) -> Unit) {
        for (i in pinyins.indices) action(Entry(words[i], pinyins[i], freqs[i]))
    }

    private fun normalizePrefix(prefix: String): String {
        val sb = StringBuilder(prefix.length)
        for (c in prefix) {
            when (c) {
                in 'a'..'z' -> sb.append(c)
                in 'A'..'Z' -> sb.append(c.lowercaseChar())
            }
        }
        return sb.toString()
    }

    companion object {
        private val MAGIC = byteArrayOf(
            'E'.code.toByte(), 'R'.code.toByte(), 'C'.code.toByte(), 'I'.code.toByte(),
        )
        const val VERSION: Int = 1

        /** magic(4) + version(2) + count(4)。 */
        private const val HEADER_SIZE = 10

        /** 一条记录的最小字节数：pinyinLen(1)+pinyin(1)+wordLen(1)+word(1)+freq(4)。 */
        private const val MIN_RECORD_SIZE = 8

        fun load(bytes: ByteArray): Lexicon = Parser(bytes).parse()

        /** 读取并解析流内容；不关闭调用方的流。 */
        fun load(input: InputStream): Lexicon = load(input.readAllBytes())
    }

    private class Parser(private val bytes: ByteArray) {
        private var pos = 0

        fun parse(): Lexicon {
            if (bytes.size < HEADER_SIZE) {
                throw fail(0, "truncated header: ${bytes.size} bytes, need at least $HEADER_SIZE")
            }
            for (i in MAGIC.indices) {
                if (bytes[i] != MAGIC[i]) {
                    throw fail(
                        i,
                        "bad magic: expected \"ERCI\", got \"${bytes.copyOfRange(0, 4).toAscii()}\"",
                    )
                }
            }
            pos = 4
            val version = readU16("version")
            if (version != VERSION) {
                throw fail(4, "unsupported version $version (expected $VERSION)")
            }
            val countOffset = pos
            val count = readU32("count")
            val remaining = bytes.size - pos
            if (count > remaining / MIN_RECORD_SIZE) {
                throw fail(
                    countOffset,
                    "declared count=$count cannot fit in remaining $remaining bytes " +
                        "(min $MIN_RECORD_SIZE bytes per record)",
                )
            }

            val n = count.toInt()
            val pinyins = arrayOfNulls<String>(n)
            val words = arrayOfNulls<String>(n)
            val freqs = IntArray(n)
            var prevPinyin: String? = null

            for (idx in 0 until n) {
                val recordStart = pos
                val pinyin = readPinyin()
                if (prevPinyin != null && pinyin < prevPinyin) {
                    throw fail(
                        recordStart,
                        "records not sorted by pinyin: \"$pinyin\" after \"$prevPinyin\" at entry $idx",
                    )
                }
                prevPinyin = pinyin
                val word = readWord()
                val freq = readFreq()
                pinyins[idx] = pinyin
                words[idx] = word
                freqs[idx] = freq
            }

            @Suppress("UNCHECKED_CAST")
            return Lexicon(
                pinyins as Array<String>,
                words as Array<String>,
                freqs,
            )
        }

        private fun readPinyin(): String {
            val lenOffset = pos
            val len = readU8("pinyinLen")
            if (len !in 1..64) {
                throw fail(lenOffset, "pinyinLen=$len out of range 1..64")
            }
            need(len, "pinyin")
            val sb = StringBuilder(len)
            for (i in 0 until len) {
                val b = bytes[pos + i].toInt() and 0xFF
                if (b < 'a'.code || b > 'z'.code) {
                    throw fail(pos + i, "pinyin byte 0x${hex(b)} is not in a-z")
                }
                sb.append(b.toChar())
            }
            pos += len
            return sb.toString()
        }

        private fun readWord(): String {
            val lenOffset = pos
            val len = readU8("wordLen")
            if (len == 0) throw fail(lenOffset, "wordLen=0 out of range 1..255")
            need(len, "word")
            // 逐条 new decoder 在 20 万条上开销过大（模拟器实测 20s+），改用零拷贝构造 + U+FFFD 校验。
            val word = String(bytes, pos, len, StandardCharsets.UTF_8)
            if (word.isEmpty()) throw fail(pos, "word decoded to empty string")
            if (word.indexOf('\uFFFD') >= 0) throw fail(pos, "word is not valid UTF-8")
            pos += len
            return word
        }

        private fun readFreq(): Int {
            val offset = pos
            val raw = readU32("freq")
            if (raw > Int.MAX_VALUE.toLong()) {
                throw fail(offset, "freq=$raw exceeds Int range")
            }
            return raw.toInt()
        }

        private fun readU8(what: String): Int {
            need(1, what)
            return bytes[pos++].toInt() and 0xFF
        }

        private fun readU16(what: String): Int {
            need(2, what)
            val v = (bytes[pos].toInt() and 0xFF) or ((bytes[pos + 1].toInt() and 0xFF) shl 8)
            pos += 2
            return v
        }

        private fun readU32(what: String): Long {
            need(4, what)
            val v = (bytes[pos].toLong() and 0xFF) or
                ((bytes[pos + 1].toLong() and 0xFF) shl 8) or
                ((bytes[pos + 2].toLong() and 0xFF) shl 16) or
                ((bytes[pos + 3].toLong() and 0xFF) shl 24)
            pos += 4
            return v
        }

        private fun need(n: Int, what: String) {
            val left = bytes.size - pos
            if (n < 0 || left < n) {
                throw fail(pos, "truncated while reading $what: need $n byte(s), only $left left")
            }
        }

        private fun fail(offset: Int, message: String): IllegalArgumentException =
            IllegalArgumentException("lexicon.bin @$offset: $message")

        private fun hex(b: Int): String = b.toString(16).uppercase().padStart(2, '0')

        private fun ByteArray.toAscii(): String =
            map { b -> if ((b.toInt() and 0xFF) in 0x20..0x7E) (b.toInt() and 0xFF).toChar() else '.' }
                .joinToString("")
    }
}
