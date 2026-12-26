package com.erci.ime.ui.theme

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import kotlin.math.max
import kotlin.math.min

/**
 * 一张“柔光玻璃板”：圆角、冷/暖双色柔光、上缘薄薄的一道反光。
 *
 * 只画渐变与光晕，不做像素级模糊。默认半透明，铺在键盘根部让宿主底色轻微透上来；
 * [opaque] 为 true 时基色不透明，用作盖在键盘之上的工具面板底，避免键帽从文字后透出。
 */
class GlassBackdropDrawable(
    var palette: ThemePalette,
    private val cornerRadiusPx: Float,
    private val opaque: Boolean = false,
) : Drawable() {
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val edgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = max(1f, cornerRadiusPx / 24f)
    }
    private val clip = Path()
    private val rect = RectF()
    private var dirty = true

    fun update(next: ThemePalette) {
        if (next != palette) {
            palette = next
            dirty = true
            invalidateSelf()
        }
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        dirty = true
    }

    private fun rebuild(bounds: Rect) {
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val r = min(cornerRadiusPx, min(w, h) / 2f)
        clip.reset()
        clip.addRoundRect(RectF(0f, 0f, w, h), floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f), Path.Direction.CW)
        val top = if (opaque) palette.glassTop or 0xFF000000.toInt() else palette.glassTop
        val bottom = if (opaque) palette.glassBottom or 0xFF000000.toInt() else palette.glassBottom
        basePaint.shader = LinearGradient(
            0f, 0f, 0f, h, top, bottom, Shader.TileMode.CLAMP,
        )
        glowPaint.shader = RadialGradient(
            w * 0.14f, h * 0.02f, max(1f, w * 0.82f),
            palette.ambientWarm, palette.ambientWarm and 0x00FFFFFF, Shader.TileMode.CLAMP,
        )
        sheenPaint.shader = LinearGradient(
            0f, 0f, 0f, max(1f, h * 0.30f),
            palette.glassSheen, palette.glassSheen and 0x00FFFFFF, Shader.TileMode.CLAMP,
        )
        edgePaint.color = palette.glassEdge
        dirty = false
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        if (dirty) rebuild(b)
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        rect.set(0f, 0f, w, h)
        val save = canvas.save()
        canvas.translate(b.left.toFloat(), b.top.toFloat())
        canvas.clipPath(clip)
        canvas.drawRect(rect, basePaint)
        // 左上偏暖、右上偏冷的两团柔光，让玻璃有从背景透上来的色温而不是纯灰。
        canvas.drawRect(rect, glowPaint)
        glowPaint.shader = RadialGradient(
            w * 0.94f, h * 0.10f, max(1f, w * 0.72f),
            palette.ambientCool, palette.ambientCool and 0x00FFFFFF, Shader.TileMode.CLAMP,
        )
        canvas.drawRect(rect, glowPaint)
        canvas.drawRect(rect, sheenPaint)
        canvas.restoreToCount(save)
        canvas.drawPath(clip, edgePaint)
    }

    override fun getOpacity(): Int = if (opaque) PixelFormat.OPAQUE else PixelFormat.TRANSLUCENT
    override fun setAlpha(alpha: Int) {
        basePaint.alpha = alpha
        glowPaint.alpha = alpha
        sheenPaint.alpha = alpha
        edgePaint.alpha = alpha
    }
    override fun setColorFilter(colorFilter: ColorFilter?) {
        basePaint.colorFilter = colorFilter
        glowPaint.colorFilter = colorFilter
        sheenPaint.colorFilter = colorFilter
        edgePaint.colorFilter = colorFilter
    }
}
