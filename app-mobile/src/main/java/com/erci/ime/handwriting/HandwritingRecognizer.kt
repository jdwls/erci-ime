package com.erci.ime.handwriting

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.util.Log
import com.erci.engine.handwriting.GlyphMatch
import com.erci.engine.handwriting.GlyphTemplate
import com.erci.engine.handwriting.StrokeGlyphMatcher
import kotlin.math.max
import kotlin.math.min

/**
 * Android 侧的离线手写识别适配（M13 初版，M16 优化）。
 *
 * 离线字形匹配，不是训练型手写模型；仍只比较静态形状。
 * M16 的优化针对实际使用中四个最大短板：
 *  1. **覆盖**：汉字模板从 1,000 扩到 3,000 个最常用字（jieba 单字词频，前 1000 与旧资产逐字一致）；
 *  2. **尺度一致**：旧版印刷模板没有按墨迹包围盒归一化，小写字母/数字只占 48px 画布中间一小块；
 *     M16 把字体模板与用户笔迹按 bbox 横纵独立拉伸到同一 40×40 形状框（宽板里写“十”不因扁平被误判）。
 *     M17 补充极窄/单线形（一、丨、1、L 等 aspect>6）保持比例居中，否则单独一竖会被拉到边沿误成 L/人；
 *     正常字形仍独立铺满 40×40，模板上下左右留白一致；
 *  3. **书体覆盖**：数字、大小写字母各渲染 5 种字面（无衬线常规/细体/粗体/衬线/等宽），
 *     同一标签只取最高分；竖线手写变体同时给 1 / l / I，避免只有一个印刷体 1；
 *  4. **时序/候选**：首页控制器的单笔候选允许继续补笔，候选扩到 10 个；常用字有极小频率先验。
 *
 * 构建只在后台预热/首次识别发生；提供 `isReady` 与模板数/耗时诊断日志（不记录用户笔迹内容）。
 * 连笔草书、多字连写、超出 3000 字的生僻字仍不保证；不做联网/模型下载。
 */
class HandwritingRecognizer private constructor(context: Context) {

    private val appContext = context.applicationContext

    @Volatile private var ready = false
    @Volatile private var lastBuildMs = 0L
    @Volatile private var lastMatchMs = 0L

    /** 懒加载：首次 warmUp/recognize 才读资产/渲染/建距离表，避免键盘创建时卡主线程。 */
    private val matcher: StrokeGlyphMatcher by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        val started = SystemClock.elapsedRealtime()
        val templates = buildTemplates()
        val m = StrokeGlyphMatcher(templates, SIZE, SIZE)
        lastBuildMs = SystemClock.elapsedRealtime() - started
        ready = true
        Log.i(TAG, "templates=${m.size} ready in ${lastBuildMs}ms")
        m
    }

    val isReady: Boolean get() = ready
    val templateCount: Int get() = matcher.size
    val lastBuildMillis: Long get() = lastBuildMs
    val lastMatchMillis: Long get() = lastMatchMs

    fun recognize(strokes: List<HandwritingStroke>, limit: Int = 10): List<GlyphMatch> {
        if (strokes.isEmpty()) return emptyList()
        val started = SystemClock.elapsedRealtime()
        val ink = rasterize(strokes)
        val result = matcher.match(ink, limit)
        lastMatchMs = SystemClock.elapsedRealtime() - started
        // 只记录笔画数/候选数/耗时，不记录笔画坐标所对应的文字或候选内容。
        Log.i(TAG, "match strokes=${strokes.size} limit=$limit -> ${result.size} in ${lastMatchMs}ms")
        return result
    }

    /** 首页键盘启动时后台预热模板距离场；只触发一次懒加载，不产生用户数据。 */
    fun warmUp(): Int = matcher.size

    private fun cjkLabels(): List<String> {
        val asset = appContext.assets.open(CHAR_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        return asset.filter { it in '\u4e00'..'\u9fff' }.toList().distinct().map { it.toString() }
    }

    private fun buildTemplates(): List<GlyphTemplate> {
        val result = ArrayList<GlyphTemplate>(3400)
        val rawBitmap = Bitmap.createBitmap(RENDER_SIZE, RENDER_SIZE, Bitmap.Config.ARGB_8888)
        val rawCanvas = Canvas(rawBitmap)
        val outBitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val outCanvas = Canvas(outBitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            color = Color.WHITE
            textSize = RENDER_SIZE * 0.80f
        }
        val resample = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            color = Color.WHITE
        }
        val bounds = Rect()
        val rawPixels = IntArray(RENDER_SIZE * RENDER_SIZE)
        val outPixels = IntArray(SIZE * SIZE)
        val src = Rect()
        val dst = RectF()

        fun renderNormalized(label: String, face: Typeface, rank: Int): Boolean {
            paint.typeface = face
            rawBitmap.eraseColor(Color.TRANSPARENT)
            paint.getTextBounds(label, 0, label.length, bounds)
            val baselineX = (RENDER_SIZE - bounds.width()) / 2f - bounds.left
            val baselineY = (RENDER_SIZE - bounds.height()) / 2f - bounds.top
            rawCanvas.drawText(label, baselineX, baselineY, paint)
            rawBitmap.getPixels(rawPixels, 0, RENDER_SIZE, 0, 0, RENDER_SIZE, RENDER_SIZE)
            var minX = RENDER_SIZE
            var minY = RENDER_SIZE
            var maxX = -1
            var maxY = -1
            for (y in 0 until RENDER_SIZE) {
                val row = y * RENDER_SIZE
                for (x in 0 until RENDER_SIZE) {
                    if ((rawPixels[row + x].ushr(24) and 0xFF) >= 64) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            if (maxX < minX || maxY < minY) return false
            src.set(minX, minY, maxX + 1, maxY + 1)
            // M16：横纵独立归一化到同一 40×40 形状框（手写“二”可能比印刷体扁平很多，
            // 保持印刷体纵横比会把两横压短后输给复杂字）。每个字形都填满相同可用框，
            // 笔画相对位置、长度比例和拓扑仍保留，只有整体宽高比不再作为硬约束。
            outBitmap.eraseColor(Color.TRANSPARENT)
            val bwF = (maxX - minX + 1).toFloat()
            val bhF = (maxY - minY + 1).toFloat()
            val aspect = max(bwF, bhF) / max(min(bwF, bhF), 0.01f)
            if (aspect > MAX_ASPECT_DISTORTION) {
                // 极窄/单线形（一、丨、1、/ 等）不拉成方块，否则会从竖线变成 L/人；保持原比例居中。
                val s = AVAILABLE / max(bwF, bhF)
                val dw = bwF * s
                val dh = bhF * s
                val left = (SIZE - dw) / 2f
                val top = (SIZE - dh) / 2f
                dst.set(left, top, left + dw, top + dh)
            } else {
                // 普通字形横纵独立铺满 40×40：手写“十/二”写宽写扁不影响，宽高比不作为硬约束。
                dst.set(PADDING, PADDING, PADDING + AVAILABLE, PADDING + AVAILABLE)
            }
            outCanvas.drawBitmap(rawBitmap, src, dst, resample)
            outBitmap.getPixels(outPixels, 0, SIZE, 0, 0, SIZE, SIZE)
            val ink = FloatArray(SIZE * SIZE) { i -> (outPixels[i].ushr(24) and 0xFF) / 255f }
            var any = false
            for (v in ink) if (v >= 0.25f) { any = true; break }
            if (any) result += GlyphTemplate(label, ink, SIZE, SIZE, rank)
            return any
        }

        // 1) 数字与大小写字母：多字面覆盖手写中常见的直/圆、粗细、衬线风格。
        val asciiFaces = listOf(
            Typeface.create("sans-serif", Typeface.NORMAL),
            Typeface.create("sans-serif-light", Typeface.NORMAL),
            Typeface.create("sans-serif", Typeface.BOLD),
            Typeface.create("serif", Typeface.NORMAL),
            Typeface.create("monospace", Typeface.NORMAL),
        )
        val ascii = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
        for (label in ascii.map { it.toString() }) {
            for (face in asciiFaces) renderNormalized(label, face, 0)
        }
        // 2) 中文标点用常规体；英文键盘常用标点额外提供常规无衬线/衬线两种。
        val cjkPunct = "，。？！：；、（）《》【】"
        val sans = Typeface.create("sans-serif", Typeface.NORMAL)
        for (label in cjkPunct.map { it.toString() }) renderNormalized(label, sans, 0)
        for (ch in ".,!?;:'\"-/()") {
            val label = ch.toString()
            renderNormalized(label, sans, 0)
            renderNormalized(label, Typeface.create("serif", Typeface.NORMAL), 0)
        }
        // 3) 常用汉字：按词频顺序赋 rank=1..N；同一标签只有一种规范字面，避免内存翻倍。
        val cjk = cjkLabels()
        val sansBold = Typeface.create("sans-serif", Typeface.BOLD)
        val sansLight = Typeface.create("sans-serif-light", Typeface.NORMAL)
        for ((index, label) in cjk.withIndex()) {
            renderNormalized(label, sans, index + 1)
            // M18 增加识别率：最高频 800 字额外提供粗/细两种字面，贴合连笔/顿挫造成的笔画粗细差异；
            // 同一标签取最高分；总模板约 4,950 个，仍在后台预热，不阻塞主线程。
            if (index < COMMON_CJK_STYLE_LIMIT) {
                renderNormalized(label, sansBold, index + 1)
                renderNormalized(label, sansLight, index + 1)
            }
        }
        // 4) 手写直竖线变体：一笔竖线可能被写作 1、l 或 I；中文“丨”不在常用字集也可由后续候选覆盖。
        simpleLineMask()?.let { ink ->
            for (label in listOf("1", "l", "I")) result += GlyphTemplate(label, ink, SIZE, SIZE, 0)
        }
        rawBitmap.recycle()
        outBitmap.recycle()
        return result
    }

    /** 48×48 居中竖直主线的手写“1/l/I”变体（粗细与用户归一化笔迹接近，上下留白与用户一致）。 */
    private fun simpleLineMask(): FloatArray? {
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = USER_STROKE_PX
            strokeCap = Paint.Cap.ROUND
        }
        canvas.drawLine(SIZE / 2f, PADDING, SIZE / 2f, SIZE - PADDING, paint)
        val pixels = IntArray(SIZE * SIZE)
        bitmap.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        bitmap.recycle()
        val ink = FloatArray(SIZE * SIZE) { i -> (pixels[i].ushr(24) and 0xFF) / 255f }
        return if (ink.any { it >= 0.25f }) ink else null
    }

    private fun rasterize(strokes: List<HandwritingStroke>): FloatArray {
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        var count = 0
        for (stroke in strokes) for (p in stroke.points) {
            minX = min(minX, p.x); maxX = max(maxX, p.x)
            minY = min(minY, p.y); maxY = max(maxY, p.y)
            count++
        }
        if (count == 0) return FloatArray(SIZE * SIZE)
        val rawW = maxX - minX
        val rawH = maxY - minY
        val aspect = max(rawW, rawH) / max(min(rawW, rawH), 0.01f)
        val scaleX: Float
        val scaleY: Float
        val offsetX: Float
        val offsetY: Float
        if (rawW < 0.75f && rawH < 0.75f) {
            // 单点（轻触/句点）：放中心，不把 0.5px 当整幅宽度拉满。
            scaleX = 1f
            scaleY = 1f
            offsetX = SIZE / 2f - (minX + maxX) / 2f
            offsetY = SIZE / 2f - (minY + maxY) / 2f
        } else if (aspect > MAX_ASPECT_DISTORTION) {
            // 单竖/单横/极窄笔画保持比例并居中（与模板规则一致），避免竖线被铺到左边界误成 L/人。
            val s = AVAILABLE / max(rawW, rawH)
            scaleX = s
            scaleY = s
            offsetX = (SIZE - rawW * s) / 2f - minX * s
            offsetY = (SIZE - rawH * s) / 2f - minY * s
        } else {
            // 正常字形横纵独立铺满 40×40 形状框，与模板的独立归一化一致；笔迹线宽仍恒定 2.7px。
            scaleX = AVAILABLE / max(rawW, 0.5f)
            scaleY = AVAILABLE / max(rawH, 0.5f)
            offsetX = PADDING - minX * scaleX
            offsetY = PADDING - minY * scaleY
        }

        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = USER_STROKE_PX
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        for (stroke in strokes) {
            val pts = stroke.points
            if (pts.isEmpty()) continue
            if (pts.size == 1) {
                canvas.drawCircle(SIZE / 2f, SIZE / 2f, USER_STROKE_PX / 2f, paint.apply { style = Paint.Style.FILL })
                paint.style = Paint.Style.STROKE
                continue
            }
            val path = Path()
            path.moveTo(pts[0].x * scaleX + offsetX, pts[0].y * scaleY + offsetY)
            for (i in 1 until pts.size) path.lineTo(pts[i].x * scaleX + offsetX, pts[i].y * scaleY + offsetY)
            canvas.drawPath(path, paint)
        }
        val pixels = IntArray(SIZE * SIZE)
        bitmap.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        bitmap.recycle()
        return FloatArray(SIZE * SIZE) { i -> (pixels[i].ushr(24) and 0xFF) / 255f }
    }

    companion object {
        const val SIZE = 48
        private const val PADDING = 4f
        private const val AVAILABLE = SIZE - PADDING * 2f
        private const val USER_STROKE_PX = 2.7f
        private const val CHAR_ASSET = "handwriting_chars.txt"
        private const val RENDER_SIZE = 64
        private const val MAX_ASPECT_DISTORTION = 6f
        private const val COMMON_CJK_STYLE_LIMIT = 800
        private const val TAG = "ErciHandwriting"

        @Volatile
        private var instance: HandwritingRecognizer? = null

        fun get(context: Context): HandwritingRecognizer =
            instance ?: synchronized(this) {
                instance ?: HandwritingRecognizer(context).also { instance = it }
            }

        /** 清掉一次构建缓存（仅测试/调试释放用；不强制回收已在进行中的匹配）。 */
        fun resetForTest() {
            instance = null
        }
    }
}
