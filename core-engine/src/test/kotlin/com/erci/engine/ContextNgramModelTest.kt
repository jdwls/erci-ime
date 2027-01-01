package com.erci.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class ContextNgramModelTest {
    private val vocab = listOf("今天", "天气", "昨天", "很好", "不错", "我们", "出去", "玩", "工", "做", "作")
    private val uni = listOf(4, 6, 2, 4, 2, 4, 2, 2, 4, 2, 4)
    private val follow = listOf(3, 3, 1, 1, 0, 2, 2, 0, 4, 0, 0)
    private val bigram = mapOf(
        key2("今天", "天气") to 3,
        key2("昨天", "天气") to 1,
        key2("天气", "很好") to 2,
        key2("天气", "不错") to 1,
        key2("很好", "我们") to 1,
        key2("我们", "出去") to 2,
        key2("出去", "玩") to 2,
        key2("工", "做") to 1,
        key2("工", "作") to 3,
    )
    private val trigram = mapOf(
        key3("今天", "天气", "很好") to 2,
    )

    private fun id(w: String) = vocab.indexOf(w)
    private fun key2(a: String, b: String) = (id(a) shl 16) or id(b)
    private fun key3(a: String, b: String, c: String) = (id(a).toLong() shl 32) or (id(b).toLong() shl 16) or id(c).toLong()

    private fun bytes(magic: ByteArray = "ERCI-NG1".toByteArray()): ByteArray {
        val vb = java.io.ByteArrayOutputStream()
        for (w in vocab) {
            val b = w.toByteArray(Charsets.UTF_8)
            vb.write(b.size and 255); vb.write(b.size shr 8); vb.write(b)
        }
        val vocabBytes = vb.size()
        val vocabOffset = 128
        val uniOffset = vocabOffset + vocabBytes
        val followOffset = uniOffset + vocab.size * 4
        val bgOffset = followOffset + vocab.size * 4
        val bg = bigram.entries.sortedBy { it.key }
        val triOffset = bgOffset + bg.size * 8
        val tri = trigram.entries.sortedBy { it.key }
        val total = triOffset + tri.size * 10
        val buf = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(magic); buf.position(8)
        buf.putInt(1); buf.putInt(128); buf.putInt(vocab.size); buf.putInt(0)
        buf.putLong(uni.sumOf { it.toLong() }); buf.putInt(vocabOffset); buf.putInt(vocabBytes)
        buf.putInt(uniOffset); buf.putInt(followOffset); buf.putInt(bgOffset); buf.putInt(bg.size)
        buf.putInt(triOffset); buf.putInt(tri.size); buf.putLong(total.toLong())
        buf.position(vocabOffset); buf.put(vb.toByteArray())
        uni.forEach { buf.putInt(it) }
        follow.forEach { buf.putInt(it) }
        bg.forEach { buf.putInt(it.key); buf.putInt(it.value) }
        tri.forEach { buf.putLong(it.key); buf.putShort(it.value.toShort()) }
        return buf.array()
    }

    @Test fun `bigram and trigram interpolation uses preceding words`() {
        val m = ContextNgramModel.fromBytesForTest(bytes())
        assertEquals(vocab.size, m.vocabularySize); assertEquals(36, m.totalTokens)
        assertTrue(m.hasContext(listOf("今天")))
        assertFalse(m.hasContext(emptyList())); assertFalse(m.hasContext(listOf("不存在")))
        val weather = m.scoreNext("天气", listOf("今天"))!!
        val veryGood = m.scoreNext("很好", listOf("今天"))!!
        // 今天->天气 count3/follow3 => .75*1+.25*(6/36)
        assertTrue(abs(weather - kotlin.math.ln(0.75 + 0.25 * 6.0 / 36.0)) < 1e-9)
        // no 今天->很好 bigram => unigram 4/36 only
        assertTrue(abs(veryGood - kotlin.math.ln(4.0 / 36.0)) < 1e-9)
        assertTrue(weather > veryGood)
        val trig = m.scoreNext("很好", listOf("今天", "天气"))!!
        val expected = 0.60 * (2.0 / 3.0) + 0.25 * (2.0 / 3.0) + 0.15 * (4.0 / 36.0)
        assertTrue(abs(trig - kotlin.math.ln(expected)) < 1e-9)
    }

    @Test fun `unknown candidate receives floor and sentence scoring is ordered`() {
        val m = ContextNgramModel.fromBytesForTest(bytes())
        assertNull(m.scoreNext("陌生词", listOf("今天")))
        // OOV candidates keep their original slot; known candidates may reorder only among their own slots.
        val freqs = mapOf("很好" to 10.0, "天气" to 5.0)
        assertEquals(
            listOf("天气", "陌生词", "很好"),
            CandidateOrderer.arrange(listOf("很好", "陌生词", "天气"), emptySet(), emptyMap(), listOf("今天"), m, freqs),
        )
        assertTrue(m.scoreNext("天气", emptyList())!! > m.scoreNext("玩", emptyList())!!)
        val plausible = m.sentenceLogProbability(listOf("今天", "天气", "很好"))
        val odd = m.sentenceLogProbability(listOf("今天", "天气", "玩"))
        assertTrue(plausible > odd)
        // History words condition later words but are not themselves scored again.
        assertEquals(plausible, m.sentenceLogProbability(listOf("天气", "很好"), listOf("今天")) + kotlin.math.ln(4.0 / 36.0), 1e-9)
        assertTrue(m.homophoneCharacters("做").contains("作")); assertEquals(emptyList<String>(), m.homophoneCharacters("很好"))
        assertEquals(-1, m.idOf("陌生词")); assertEquals(0L, m.unigramCount("陌生词"))
        assertNotNull(m.scoreNext("很好", listOf("今天", "天气")))
    }

    @Test fun `context reranks only within existing groups and preserves no-context baseline`() {
        val m = ContextNgramModel.fromBytesForTest(bytes())
        val static = listOf("很好", "天气")
        val freqs = mapOf("很好" to 10.0, "天气" to 5.0)
        assertEquals(static, CandidateOrderer.arrange(static, static.toSet(), emptyMap()))
        assertEquals(static, CandidateOrderer.arrange(static, static.toSet(), emptyMap(), emptyList(), m, freqs))
        assertEquals(static, CandidateOrderer.arrange(static, static.toSet(), emptyMap(), listOf("今天"), m))
        assertEquals(
            listOf("天气", "很好"),
            CandidateOrderer.arrange(static, static.toSet(), emptyMap(), listOf("今天"), m, freqs),
        )
        // 更长前缀仍不能在精确组前；但可以在自己的扩展组内重排。
        val mixed = listOf("很好", "天气", "天气不错")
        val exact = setOf("很好", "天气")
        val mixedFreqs = freqs + ("天气不错" to 2.0)
        val arranged = CandidateOrderer.arrange(mixed, exact, emptyMap(), listOf("今天"), m, mixedFreqs)
        assertEquals("天气", arranged[0]); assertEquals("天气不错", arranged.last())
        // A great static prior must protect the ordinary high-frequency word from a noisy context flip.
        val strongPrior = mapOf("很好" to 500000.0, "天气" to 5.0)
        assertEquals(static, CandidateOrderer.arrange(static, static.toSet(), emptyMap(), listOf("今天"), m, strongPrior))
    }

    @Test fun `personal usage remains strong prior and scorer absence never changes order`() {
        val m = ContextNgramModel.fromBytesForTest(bytes())
        val candidates = listOf("很好", "天气")
        val used = mapOf("很好" to 50)
        val freqs = mapOf("很好" to 10.0, "天气" to 5.0)
        // Personal use is a log-count bonus; with this strong history it protects the user's preferred candidate.
        val result = CandidateOrderer.arrange(candidates, candidates.toSet(), used, listOf("今天"), m, freqs)
        assertEquals(listOf("很好", "天气"), result)
        assertEquals(listOf("天气", "很好"), CandidateOrderer.arrange(candidates, candidates.toSet(), emptyMap(), listOf("今天"), m, freqs))
        val noScorer = object : ContextLanguageScorer {
            override fun scoreNext(word: String, previous: List<String>): Double? = error("must not query")
            override fun hasContext(previous: List<String>): Boolean = error("must not query")
        }
        assertEquals(candidates, CandidateOrderer.arrange(candidates, candidates.toSet(), emptyMap(), emptyList(), noScorer))
    }

    @Test fun `conservative voice rescoring fixes only context-confident homophone single characters`() {
        val m = ContextNgramModel.fromBytesForTest(bytes())
        val rescorer = ContextTextRescorer(m, maxChanges = 2, minGainNats = 0.5)
        val fixed = rescorer.rescore(listOf("工", "做", "很好"))
        assertEquals(listOf("工", "作", "很好"), fixed.words)
        assertEquals(1, fixed.changes.size); assertEquals("做", fixed.changes[0].from); assertEquals("作", fixed.changes[0].to)
        assertTrue(fixed.changes[0].gain > 0.5)
        // Already-correct text and unrelated words must never be touched.
        assertEquals(listOf("工", "作", "很好"), rescorer.rescore(listOf("工", "作", "很好")).words)
        assertEquals(listOf("工", "做", "很好"), ContextTextRescorer(m, maxChanges = 2, minGainNats = 9.0).rescore(listOf("工", "做", "很好")).words)
        assertEquals(listOf("123", "做", "OK"), rescorer.rescore(listOf("123", "做", "OK")).words)
    }

    @Test fun `personal pair and exact-pinyin selections are bounded bonuses without model context`() {
        val candidates = listOf("很好", "天气")
        // Without personal signals or a model the static order is never changed.
        assertEquals(candidates, CandidateOrderer.arrange(candidates, candidates.toSet(), emptyMap()))
        val learnedPair = CandidateOrderer.arrange(
            candidates, candidates.toSet(), emptyMap(), listOf("今天"), null, emptyMap(),
            personalPairs = mapOf("天气" to 8), personalPinyin = mapOf("天气" to 5, "很好" to 1),
        )
        assertEquals(listOf("天气", "很好"), learnedPair)
        // A large static frequency + explicit global usage keeps a familiar candidate protected.
        val protected = CandidateOrderer.arrange(
            candidates, candidates.toSet(), mapOf("很好" to 50), listOf("今天"), null,
            staticScores = mapOf("很好" to 500000.0, "天气" to 5.0), personalPairs = mapOf("天气" to 1),
        )
        assertEquals(listOf("很好", "天气"), protected)
    }

    @Test fun `malformed and truncated model is rejected not trusted`() {
        assertThrows(IllegalArgumentException::class.java) { ContextNgramModel.fromBytesForTest(bytes("BADMAGIC".toByteArray())) }
        val good = bytes()
        assertThrows(IllegalArgumentException::class.java) { ContextNgramModel.fromBytesForTest(good.copyOf(good.size - 1)) }
        val over = bytes().copyOf(); over[64] = 0x7F
        assertThrows(IllegalArgumentException::class.java) { ContextNgramModel.fromBytesForTest(over) }
        assertNull(runCatching { ContextNgramModel.open(java.nio.file.Paths.get("missing-context-model.erng")) }.getOrNull())
    }
}
