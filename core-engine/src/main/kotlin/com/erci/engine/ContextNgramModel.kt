package com.erci.engine

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Locale
import kotlin.math.ln

/**
 * 只读 mmap 中文词 n-gram（ERCI-NG1）。不是生成式模型，只对有词表ID的候选序列算插值对数概率。
 * 文件由 data-pipeline/build_context_ngram.py 确定性生成；硬上限80,000,000字节，实际以头部fileBytes为准。
 * 查询只用固定偏移读取整数，正常输入路径不解析整个文件；构造时建一次词表字符串→ID映射供后台线程发布后只读。
 */
class ContextNgramModel private constructor(
    private val data: ByteBuffer,
    val fileBytes: Long,
    val vocabularySize: Int,
    val totalTokens: Long,
    private val unigramOffset: Int,
    private val followOffset: Int,
    private val bigramOffset: Int,
    private val bigramCount: Int,
    private val trigramOffset: Int,
    private val trigramCount: Int,
    private val vocabulary: Map<String, Int>,
) : ContextLanguageScorer, Closeable {

    private val unigramCounts = LongArray(vocabularySize) { data.getInt(unigramOffset + it * 4).toLong() and 0xFFFF_FFFFL }
    private val followCounts = LongArray(vocabularySize) { data.getInt(followOffset + it * 4).toLong() and 0xFFFF_FFFFL }
    private val unseenLogProbability: Double = ln(maxOf(0.25, totalTokens * 1e-9) / totalTokens.coerceAtLeast(1L))

    /** 只把模型词表里的单汉字按无声调读音建反向索引；未知/多音字保守按HanziReadings的全部合法读音。 */
    private val singleHanByReading: Map<String, List<String>> = buildMap<String, MutableList<String>> {
        for (word in vocabulary.keys) {
            if (word.length == 1 && (word[0] in '\u3400'..'\u9fff' || word[0] in '\uf900'..'\ufaff')) {
                for (reading in HanziReadings.of(word[0])) getOrPut(reading) { ArrayList() }.add(word)
            }
        }
    }.mapValues { (_, words) -> words.distinct().sorted() }

    /** 返回模型中可评分、与observed共享一个合法无声调读音的其它单汉字；只作候选，不表示一定会替换。 */
    fun homophoneCharacters(observed: String): List<String> {
        if (observed.length != 1) return emptyList()
        val result = LinkedHashSet<String>()
        for (reading in HanziReadings.of(observed[0])) singleHanByReading[reading]?.let { result.addAll(it) }
        result.remove(observed)
        return result.toList()
    }

    fun idOf(word: String): Int = vocabulary[word] ?: -1
    fun unigramCount(word: String): Long = vocabulary[word]?.let { unigramCounts[it] } ?: 0L

    override fun hasContext(previous: List<String>): Boolean {
        if (previous.isEmpty() || totalTokens <= 0) return false
        val prev1 = vocabulary[previous.last()] ?: return false
        return followCounts[prev1] > 0
    }

    override fun scoreNext(word: String, previous: List<String>): Double? {
        if (totalTokens <= 0) return null
        // 候选不在模型词表时返回缺失而不是极小概率：保证排序器不因训练分词与候选词边界不同而惩罚普通词。
        val id = vocabulary[word] ?: return null
        val prev1 = previous.lastOrNull()?.let { vocabulary[it] }
        if (prev1 == null) return unigramLog(id)
        val prev2 = if (previous.size >= 2) vocabulary[previous[previous.size - 2]] else null
        return conditionalLog(id, prev1, prev2)
    }

    /** 给完整词序列打对数概率和；history是句前上下文，不写入模型/日志。未知词使用极小回退质量。 */
    fun sentenceLogProbability(words: List<String>, history: List<String> = emptyList()): Double {
        if (totalTokens <= 0) return Double.NaN
        var sum = 0.0
        val context = ArrayDeque<String>(2)
        history.takeLast(2).forEach { context.addLast(it) }
        for (word in words) {
            val id = vocabulary[word]
            val prev1 = context.lastOrNull()?.let { vocabulary[it] }
            val prev2 = if (context.size >= 2) vocabulary[context.first()] else null
            sum += if (id == null) unseenLogProbability else if (prev1 == null) unigramLog(id) else conditionalLog(id, prev1, prev2)
            if (context.size == 2) context.removeFirst()
            context.addLast(word)
        }
        return sum
    }

    private fun unigramLog(id: Int): Double {
        val count = unigramCounts[id]
        if (count <= 0L) return unseenLogProbability
        return ln(count.toDouble() / totalTokens.toDouble())
    }

    private fun conditionalLog(id: Int, prev1: Int, prev2: Int?): Double {
        val p1 = unigramCounts[id].takeIf { it > 0 }?.let { it.toDouble() / totalTokens.toDouble() } ?: 0.0
        val follow = followCounts[prev1]
        val p2 = if (follow > 0) bigramCount((prev1 shl 16) or id).toDouble() / follow.toDouble() else 0.0
        if (prev2 != null) {
            val contextCount = bigramCount((prev2 shl 16) or prev1)
            if (contextCount > 0) {
                val count3 = trigramCount((prev2.toLong() shl 32) or (prev1.toLong() shl 16) or id.toLong())
                if (count3 > 0) {
                    val p3 = count3.toDouble() / contextCount.toDouble()
                    return ln(0.60 * p3 + 0.25 * p2 + 0.15 * p1)
                }
            }
        }
        if (p2 > 0.0) return ln(0.75 * p2 + 0.25 * p1)
        if (p1 > 0.0) return ln(p1)
        return unseenLogProbability
    }

    private fun bigramCount(key: Int): Long {
        var lo = 0
        var hi = bigramCount
        val wanted = key.toLong() and 0xFFFF_FFFFL
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val got = data.getInt(bigramOffset + mid * 8).toLong() and 0xFFFF_FFFFL
            if (got < wanted) lo = mid + 1 else hi = mid
        }
        if (lo >= bigramCount) return 0
        val offset = bigramOffset + lo * 8
        return if ((data.getInt(offset).toLong() and 0xFFFF_FFFFL) == wanted) data.getInt(offset + 4).toLong() and 0xFFFF_FFFFL else 0
    }

    private fun trigramCount(key: Long): Long {
        var lo = 0
        var hi = trigramCount
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val got = data.getLong(trigramOffset + mid * 10)
            if (got < key) lo = mid + 1 else hi = mid
        }
        if (lo >= trigramCount) return 0
        val offset = trigramOffset + lo * 10
        return if (data.getLong(offset) == key) data.getShort(offset + 8).toLong() and 0xFFFFL else 0
    }

    override fun close() = Unit // MappedByteBuffer stays valid for the lifetime of this read-only model.

    companion object {
        const val HARD_LIMIT_BYTES: Long = 80_000_000L
        private const val HEADER_BYTES = 128
        private val MAGIC = byteArrayOf('E'.code.toByte(), 'R'.code.toByte(), 'C'.code.toByte(), 'I'.code.toByte(), '-'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), '1'.code.toByte())

        /** 从应用files只读映射；文件缺失/校验失败抛IllegalArgumentException，由调用方禁用上下文功能。 */
        fun open(path: Path): ContextNgramModel {
            val channel = FileChannel.open(path, StandardOpenOption.READ)
            try {
                val actual = channel.size()
                require(actual >= HEADER_BYTES) { "context_model_truncated" }
                require(actual <= HARD_LIMIT_BYTES) { "context_model_over_budget:$actual" }
                val mapped = channel.map(FileChannel.MapMode.READ_ONLY, 0, actual).order(ByteOrder.LITTLE_ENDIAN)
                return parse(mapped, actual)
            } finally {
                channel.close()
            }
        }

        internal fun fromBytesForTest(bytes: ByteArray): ContextNgramModel {
            require(bytes.size >= HEADER_BYTES && bytes.size <= HARD_LIMIT_BYTES)
            return parse(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), bytes.size.toLong())
        }

        private fun parse(buf: ByteBuffer, actual: Long): ContextNgramModel {
            val magic = ByteArray(8); buf.get(0, magic)
            require(magic.contentEquals(MAGIC)) { "context_model_bad_magic" }
            val version = buf.getInt(8); val headerBytes = buf.getInt(12); val vocab = buf.getInt(16); val flags = buf.getInt(20)
            require(version == 1 && headerBytes == HEADER_BYTES && flags == 0) { "context_model_header" }
            require(vocab in 1..65535) { "context_model_vocab_count" }
            val totalTokens = buf.getLong(24)
            val vocabOffset = buf.getInt(32); val vocabBytes = buf.getInt(36)
            val uniOffset = buf.getInt(40); val followOffset = buf.getInt(44)
            val bgOffset = buf.getInt(48); val bgCount = buf.getInt(52)
            val triOffset = buf.getInt(56); val triCount = buf.getInt(60)
            val declaredBytes = buf.getLong(64)
            require(totalTokens > 0 && declaredBytes == actual) { "context_model_size" }
            require(vocabOffset == HEADER_BYTES && uniOffset >= vocabOffset && followOffset == uniOffset + vocab * 4 &&
                bgOffset == followOffset + vocab * 4 && bgCount >= 0 && triCount >= 0 && triOffset >= bgOffset) { "context_model_layout" }
            require(bgOffset.toLong() + bgCount.toLong() * 8 == triOffset.toLong() && triOffset.toLong() + triCount.toLong() * 10 == actual) { "context_model_sections" }
            require(vocabOffset + vocabBytes == uniOffset) { "context_model_vocab_bytes" }

            val ids = HashMap<String, Int>((vocab * 4 / 3) + 16)
            var pos = vocabOffset
            val end = vocabOffset + vocabBytes
            for (i in 0 until vocab) {
                require(pos + 2 <= end) { "context_model_vocab_truncated" }
                val len = buf.getShort(pos).toInt() and 0xFFFF; pos += 2
                require(len in 1..255 && pos + len <= end) { "context_model_vocab_entry:$i:$len:$pos:$end" }
                val bytes = ByteArray(len); buf.get(pos, bytes); pos += len
                val word = String(bytes, Charsets.UTF_8)
                require(word.isNotEmpty()) { "context_model_vocab_empty:$i" }
                require(!ids.containsKey(word)) { "context_model_vocab_duplicate:$i:$len" }
                ids[word] = i
            }
            require(pos == end) { "context_model_vocab_trailing" }
            return ContextNgramModel(buf, actual, vocab, totalTokens, uniOffset, followOffset, bgOffset, bgCount, triOffset, triCount, ids)
        }

        fun describe(model: ContextNgramModel): String = String.format(
            Locale.US, "ERCI-NG1 bytes=%d vocab=%d bigram=%d trigram=%d",
            model.fileBytes, model.vocabularySize, model.bigramCount, model.trigramCount,
        )
    }
}
