package com.erci.engine.handwriting

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs

class StrokeGlyphMatcherTest {

    private val n = 32

    /** 在浮点掩码上画一条带圆头近似的粗线。 */
    private fun line(mask: FloatArray, x0: Float, y0: Float, x1: Float, y1: Float, thickness: Float = 1f) {
        val steps = 80
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val cx = x0 + (x1 - x0) * t
            val cy = y0 + (y1 - y0) * t
            val r = thickness + 0.4f
            for (y in 0 until n) for (x in 0 until n) {
                if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= r * r) mask[y * n + x] = 1f
            }
        }
    }

    private fun empty() = FloatArray(n * n)

    private fun vertical(): FloatArray = empty().also { line(it, 16f, 4f, 16f, 28f) }
    private fun horizontal(): FloatArray = empty().also { line(it, 4f, 16f, 28f, 16f) }
    private fun lShape(): FloatArray = empty().also { line(it, 10f, 4f, 10f, 27f); line(it, 10f, 27f, 27f, 27f) }
    private fun tShape(): FloatArray = empty().also { line(it, 3f, 6f, 28f, 6f); line(it, 16f, 6f, 16f, 28f) }

    private fun templates() = listOf(
        GlyphTemplate("|", vertical(), n, n),
        GlyphTemplate("—", horizontal(), n, n),
        GlyphTemplate("L", lShape(), n, n),
        GlyphTemplate("T", tShape(), n, n),
    )

    @Test fun `identical mask ranks its own template first with score one`() {
        val matcher = StrokeGlyphMatcher(templates(), n, n)
        for ((label, mask) in templates().map { it.label to it.ink }) {
            val top = matcher.match(mask, 1).single()
            assertEquals(label, top.label)
            assertTrue(abs(top.score - 1f) < 1e-4f, "score=${top.score}")
        }
    }

    @Test fun `small one pixel shift still matches with high score`() {
        val matcher = StrokeGlyphMatcher(templates(), n, n)
        val shifted = empty().also { line(it, 17f, 4f, 17f, 28f) }
        val top = matcher.match(shifted, 1).single()
        assertEquals("|", top.label)
        assertTrue(top.score > 0.75f, "score=${top.score}")
    }

    @Test fun `thicker slightly wobbly line still beats different shapes`() {
        val matcher = StrokeGlyphMatcher(templates(), n, n)
        val wobbly = empty().also { line(it, 16.4f, 3.5f, 15.5f, 28.5f, thickness = 1.8f) }
        val top = matcher.match(wobbly, 1).single()
        assertEquals("|", top.label)
        assertTrue(top.score > 0.7f, "score=${top.score}")
    }

    @Test fun `different orientation is distinguished`() {
        val matcher = StrokeGlyphMatcher(templates(), n, n)
        val verticalTop = matcher.match(vertical(), 4)
        val horizontalTop = matcher.match(horizontal(), 4)
        assertEquals("|", verticalTop.first().label)
        assertEquals("—", horizontalTop.first().label)
        assertTrue(verticalTop.first().score > verticalTop[1].score)
        assertTrue(horizontalTop.first().score > horizontalTop[1].score)
    }

    @Test fun `empty and invalid inputs return empty`() {
        val matcher = StrokeGlyphMatcher(templates(), n, n)
        assertTrue(matcher.match(empty(), 5).isEmpty())
        assertTrue(matcher.match(FloatArray(4), 5).isEmpty())
        assertTrue(matcher.match(vertical(), 0).isEmpty())
        assertTrue(StrokeGlyphMatcher(emptyList(), n, n).match(vertical(), 5).isEmpty())
    }

    @Test fun `results are ordered descending and tie broken by label`() {
        val matcher = StrokeGlyphMatcher(templates(), n, n)
        val matches = matcher.match(lShape(), 3)
        assertEquals(3, matches.size)
        for (i in 0 until matches.lastIndex) assertTrue(matches[i].score >= matches[i + 1].score)
        val same = listOf(GlyphTemplate("b", vertical(), n, n), GlyphTemplate("a", vertical(), n, n))
        val tied = StrokeGlyphMatcher(same, n, n).match(vertical(), 2)
        assertEquals(listOf("a", "b"), tied.map { it.label })
        assertEquals(tied[0].score, tied[1].score, 1e-6f)
    }

    @Test fun `distance transform is zero on ink and grows with distance`() {
        val mask = empty().also { it[5 * n + 5] = 1f }
        val d = StrokeGlyphMatcher.distanceTransform(mask, n, n)
        assertEquals(0f, d[5 * n + 5], 0f)
        assertTrue(abs(d[5 * n + 8] - 3f) < 1e-4f)
        assertTrue(abs(d[8 * n + 5] - 3f) < 1e-4f)
        assertTrue(d[20 * n + 20] > d[8 * n + 8])
    }
}
