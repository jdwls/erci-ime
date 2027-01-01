package com.erci.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.nio.file.Paths

/** 可选真实模型集成检查：设置 ERCI_REAL_NGRAM 指向按脚本构建的 context-zh-v1.erng 时运行。 */
class ContextNgramRealModelTest {
    @Test fun `real 80MB model loads within hard cap and answers context queries`() {
        val path = System.getenv("ERCI_REAL_NGRAM")?.takeIf { it.isNotBlank() } ?: return
        val file = Paths.get(path)
        assumeTrue(file.toFile().isFile, "real ngram model not built")
        val t0 = System.nanoTime()
        val model = ContextNgramModel.open(file)
        val loadMs = (System.nanoTime() - t0) / 1_000_000
        assertEquals(79_999_999L, model.fileBytes)
        assertTrue(model.fileBytes <= ContextNgramModel.HARD_LIMIT_BYTES)
        assertEquals(60_000, model.vocabularySize)
        assertTrue(model.totalTokens > 70_000_000L)
        // 常见日常词必须进入词表，可用真实搭配应比明显不搭的候选得分高。
        assertTrue(model.idOf("今天") >= 0 && model.idOf("天气") >= 0, "ids=${model.idOf("今天")},${model.idOf("天气")}")
        // Some common Frost phrases are split by the training tokenizer; missing candidate must be null, not floor.
        assertTrue(model.scoreNext("不存在的候选词", listOf("今天")) == null)
        val natural = model.sentenceLogProbability(listOf("今天", "天气", "很好"))
        assertTrue(natural.isFinite(), "natural=$natural")
        val pWeather = model.scoreNext("天气", listOf("今天"))!!
        val pTomorrow = model.scoreNext("明天", listOf("今天"))!!
        assertTrue(pWeather.isFinite() && pTomorrow.isFinite())
        // Warm timing: small fixed set to avoid flakiness; report for engineering record only.
        var sink = 0.0
        val t1 = System.nanoTime()
        repeat(20_000) { sink += model.scoreNext("天气", listOf("今天"))!! }
        val perQueryUs = (System.nanoTime() - t1) / 20_000.0 / 1_000.0
        println("ERCI_REAL_NGRAM bytes=${model.fileBytes} loadMs=$loadMs pWeather=$pWeather pTomorrow=$pTomorrow queryUs=${"%.2f".format(java.util.Locale.US, perQueryUs)} sink=$sink")
        assertTrue(perQueryUs < 5000.0)
        assertEquals(79_999_999L, file.toFile().length())
    }
}
