package com.erci.engine.handwriting

import kotlin.math.exp
import kotlin.math.max

/**
 * 一个字形模板：label 为候选文本，ink 为按行优先排列的 [0,1] 灰度掩码（大于等于 0.25 视为墨迹）。
 * rank 为同文字优先序（1=最常用；0=无先验），只作极小的同分/近分倾向，不改变形状距离本身。
 * 默认 0 保持旧调用与测试完全兼容。
 */
data class GlyphTemplate(
    val label: String,
    val ink: FloatArray,
    val width: Int,
    val height: Int,
    val rank: Int = 0,
)

/** 匹配候选。score 为 0..1 的相对相似度：同一掩码为 1，越大越像；不是经过校准的概率。 */
data class GlyphMatch(val label: String, val score: Float)

/**
 * 离线字形匹配器（M13 手写初版，不依赖 Android）：倒角距离 + 双向覆盖。
 *
 * 对每个模板预计算“到最近墨迹像素的近似欧氏距离”，识别时对用户笔迹的归一化 48×48 掩码
 * 求一次同样的距离变换，然后比较：
 *  - 用户每一笔墨迹离模板最近墨迹的平均距离（形状/位置是否吻合）；
 *  - 模板每一笔墨迹离用户墨迹最近距离（是否漏写或写错方向）。
 * 两端都允许约 1.5 像素的线宽/抖动容差，再用 exp(-k·cost) 映射到 0..1。
 *
 * 限制：只看形状，不利用真实笔顺/连笔模型，也不是训练过的手写神经网络。对规范书写的
 * 数字、字母与简单汉字有效；潦草连笔、多字连写不应期待准确结果。
 */
class StrokeGlyphMatcher(
    templates: List<GlyphTemplate>,
    private val width: Int = 48,
    private val height: Int = 48,
) {
    private val cellCount = width * height
    private val labels: Array<String>
    private val templateDistance: Array<FloatArray>
    private val templateInkCount: IntArray
    private val templateRank: IntArray

    init {
        require(width > 0 && height > 0) { "matcher size must be positive" }
        val prepared = ArrayList<PreparedTemplate>(templates.size)
        for (template in templates) {
            require(template.width == width && template.height == height) {
                "template ${template.label} size ${template.width}x${template.height} != ${width}x${height}"
            }
            require(template.ink.size == cellCount) {
                "template ${template.label} mask size ${template.ink.size} != $cellCount"
            }
            val binary = FloatArray(cellCount) { if (template.ink[it] >= INK_THRESHOLD) 1f else 0f }
            var count = 0
            for (v in binary) if (v > 0f) count++
            if (count == 0) continue
            prepared += PreparedTemplate(template.label, distanceTransform(binary, width, height), count, template.rank)
        }
        labels = Array(prepared.size) { prepared[it].label }
        templateDistance = Array(prepared.size) { prepared[it].distance }
        templateInkCount = IntArray(prepared.size) { prepared[it].inkCount }
        templateRank = IntArray(prepared.size) { prepared[it].rank }
    }

    val size: Int get() = labels.size

    /**
     * 在已建好的模板中找最相似的 [limit] 个候选。空笔迹、尺寸不符或 limit≤0 返回空列表；
     * 同分按 label 升序，结果只读、线程安全（模板距离只在构造时写一次）。
     */
    fun match(ink: FloatArray, limit: Int = 6): List<GlyphMatch> {
        if (limit <= 0 || labels.isEmpty() || ink.size != cellCount) return emptyList()
        val user = FloatArray(cellCount) { if (ink[it] >= INK_THRESHOLD) 1f else 0f }
        var userCount = 0
        for (v in user) if (v > 0f) userCount++
        if (userCount == 0) return emptyList()
        val userDistance = distanceTransform(user, width, height)

        val matches = ArrayList<GlyphMatch>(labels.size)
        for (i in labels.indices) {
            val td = templateDistance[i]
            var userToTemplate = 0.0
            var templateToUser = 0.0
            // 双向倒角距离都裁掉约 1.5px 的线宽容差，再对超出部分求和。
            for (p in 0 until cellCount) {
                if (user[p] > 0f) {
                    val d = td[p] - TOLERANCE
                    if (d > 0f) userToTemplate += d
                }
            }
            for (p in 0 until cellCount) {
                if (td[p] == 0f) {
                    val d = userDistance[p] - TOLERANCE
                    if (d > 0f) templateToUser += d
                }
            }
            val cost = userToTemplate / userCount + templateToUser / templateInkCount[i]
            val similarity = exp(-SCORE_K * cost).toFloat().coerceIn(0f, 1f)
            // M16：常用字得到极小先验（最高约 +0.025），只在形状得分接近时改善常见字排序；
            // 不掩盖形状差异，也不把先验算进 distanceTransform/score 校准语义。
            val prior = if (templateRank[i] > 0) PRIORITY_BONUS / (1f + (templateRank[i] - 1) / 250f) else 0f
            val score = (similarity + prior).coerceIn(0f, 1f)
            matches += GlyphMatch(labels[i], score)
        }
        matches.sortWith(compareByDescending<GlyphMatch> { it.score }.thenBy { it.label })
        // 同一文本可能来自多个字形变体（例如数字 1 的字体形与手写竖线），只保留最高分候选。
        val unique = ArrayList<GlyphMatch>(limit)
        val seen = HashSet<String>()
        for (m in matches) {
            if (!seen.add(m.label)) continue
            unique += m
            if (unique.size == limit) break
        }
        return unique
    }

    private class PreparedTemplate(val label: String, val distance: FloatArray, val inkCount: Int, val rank: Int)

    companion object {
        private const val INK_THRESHOLD = 0.25f
        private const val TOLERANCE = 1.5f
        private const val SCORE_K = 0.32f
        private const val PRIORITY_BONUS = 0.025f
        private const val DIAGONAL = 1.4142135f

        /**
         * 8 邻域倒角距离变换（两趟扫描）。返回每个格子到最近墨迹的近似距离（像素单位）；
         * 供 [StrokeGlyphMatcher] 内部使用，也便于单元测试验证基本性质。
         */
        fun distanceTransform(mask: FloatArray, width: Int = 48, height: Int = 48): FloatArray {
            require(mask.size == width * height) { "mask size != width*height" }
            val inf = 1e6f
            val d = FloatArray(mask.size) { if (mask[it] >= INK_THRESHOLD) 0f else inf }
            fun relax(p: Int, q: Int, weight: Float) {
                val candidate = d[q] + weight
                if (candidate < d[p]) d[p] = candidate
            }
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val p = y * width + x
                    if (x > 0) relax(p, p - 1, 1f)
                    if (y > 0) {
                        val up = p - width
                        relax(p, up, 1f)
                        if (x > 0) relax(p, up - 1, DIAGONAL)
                        if (x + 1 < width) relax(p, up + 1, DIAGONAL)
                    }
                }
            }
            for (y in height - 1 downTo 0) {
                for (x in width - 1 downTo 0) {
                    val p = y * width + x
                    if (x + 1 < width) relax(p, p + 1, 1f)
                    if (y + 1 < height) {
                        val down = p + width
                        relax(p, down, 1f)
                        if (x > 0) relax(p, down - 1, DIAGONAL)
                        if (x + 1 < width) relax(p, down + 1, DIAGONAL)
                    }
                }
            }
            for (i in d.indices) if (d[i] > inf / 2f) d[i] = max(width, height).toFloat()
            return d
        }
    }
}
