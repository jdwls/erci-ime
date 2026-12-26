package com.erci.ime.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/** M6 界面使用的一套统一线性图标；全部本地自绘，不引入字体或图片依赖。 */
enum class Glyph {
    GRID, CLIPBOARD, KEYPAD, SPARK_CYCLE, CHEVRON_DOWN, CHEVRON_LEFT,
    SETTINGS, VOICE, EMOJI, THEME, SYMBOLS, PHRASES, EDIT,
    BACKSPACE, SHRINK_DIAGONAL, SHIFT, MIC, BROOM, LINK, LOCK, UNLOCK,
    HANDWRITE, SLIDERS, CHECK, NINE_DOTS, STROKE,
    VOICE_CANCEL, TRANSLATE, SEARCH,
}

/**
 * 24×24 设计网格的矢量图标。颜色跟随主题，尺寸由调用方给 dp 值。
 * 笔画圆头圆角，线宽 1.9dp；填充只用于圆点与四角星点缀。
 */
class GlyphIconView(
    context: Context,
    val glyph: Glyph,
    private val sizeDp: Int = 24,
    color: Int = Color.BLACK,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 1.9f * density
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var tint: Int = color

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        setTint(color)
    }

    fun setTint(color: Int) {
        tint = color
        stroke.color = color
        fill.color = color
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val px = (sizeDp * density).toInt().coerceAtLeast(1)
        setMeasuredDimension(
            resolveSize(px, widthMeasureSpec),
            resolveSize(px, heightMeasureSpec),
        )
    }

    private fun x(v: Float) = paddingLeft + v * density
    private fun y(v: Float) = paddingTop + v * density

    private fun line(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) =
        c.drawLine(x(x1), y(y1), x(x2), y(y2), stroke)

    private fun rrect(c: Canvas, l: Float, t: Float, r: Float, b: Float, radius: Float, fillIt: Boolean = false) {
        val rect = RectF(x(l), y(t), x(r), y(b))
        c.drawRoundRect(rect, radius * density, radius * density, if (fillIt) fill else stroke)
    }

    private fun dot(c: Canvas, cx: Float, cy: Float, radius: Float) {
        c.drawCircle(x(cx), y(cy), radius * density, fill)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val c = canvas
        when (glyph) {
            Glyph.GRID -> {
                rrect(c, 3f, 3f, 10.2f, 10.2f, 2.2f)
                rrect(c, 13.8f, 3f, 21f, 10.2f, 2.2f)
                rrect(c, 3f, 13.8f, 10.2f, 21f, 2.2f)
                rrect(c, 13.8f, 13.8f, 21f, 21f, 2.2f)
            }
            Glyph.CLIPBOARD -> {
                rrect(c, 3.5f, 4.5f, 15.5f, 19.5f, 2.4f)
                rrect(c, 8.5f, 7.5f, 20.5f, 21.5f, 2.4f, fillIt = true)
                rrect(c, 9.5f, 8.5f, 19.5f, 20.5f, 1.8f)
                line(c, 12.2f, 12.3f, 16.8f, 12.3f)
                line(c, 12.2f, 15.8f, 16.8f, 15.8f)
            }
            Glyph.KEYPAD -> {
                for (row in 0..1) for (col in 0..3) dot(c, 5.2f + col * 4.5f, 6.2f + row * 4.8f, 1.45f)
                line(c, 4.5f, 19.2f, 19.5f, 19.2f)
                line(c, 4.5f, 19.2f, 4.5f, 18.2f)
            }
            Glyph.SPARK_CYCLE -> {
                val rect = RectF(x(4.5f), y(5f), x(19.5f), y(20f))
                c.drawArc(rect, -38f, 295f, false, stroke)
                val head = Path().apply {
                    moveTo(x(16.8f), y(4.6f)); lineTo(x(20.4f), y(5.6f)); lineTo(x(17.1f), y(8.6f))
                }
                c.drawPath(head, stroke)
                // 四角星
                val star = Path().apply {
                    moveTo(x(8.6f), y(11f)); quadTo(x(8.6f), y(14f), x(5.8f), y(14.2f))
                    quadTo(x(8.6f), y(14.2f), x(8.8f), y(17f)); quadTo(x(8.8f), y(14.2f), x(11.6f), y(14f))
                    quadTo(x(8.8f), y(14f), x(8.6f), y(11f)); close()
                }
                c.drawPath(star, fill)
            }
            Glyph.CHEVRON_DOWN -> {
                val p = Path().apply { moveTo(x(6.5f), y(9.2f)); lineTo(x(12f), y(14.8f)); lineTo(x(17.5f), y(9.2f)) }
                c.drawPath(p, stroke)
            }
            Glyph.CHEVRON_LEFT -> {
                val p = Path().apply { moveTo(x(14.5f), y(5.5f)); lineTo(x(7.5f), y(12f)); lineTo(x(14.5f), y(18.5f)) }
                c.drawPath(p, stroke)
            }
            Glyph.SETTINGS -> {
                val hex = Path().apply {
                    moveTo(x(12f), y(2.8f)); lineTo(x(19.9f), y(7.4f)); lineTo(x(19.9f), y(16.6f))
                    lineTo(x(12f), y(21.2f)); lineTo(x(4.1f), y(16.6f)); lineTo(x(4.1f), y(7.4f)); close()
                }
                c.drawPath(hex, stroke)
                c.drawCircle(x(12f), y(12f), 3.1f * density, stroke)
                dot(c, 12f, 12f, 1.15f)
            }
            Glyph.VOICE, Glyph.MIC -> {
                rrect(c, 8.6f, 2.8f, 15.4f, 13.2f, 3.4f)
                val arc = RectF(x(5.4f), y(5.4f), x(18.6f), y(18.6f))
                c.drawArc(arc, 0f, 180f, false, stroke)
                line(c, 12f, 18.6f, 12f, 21.4f)
                line(c, 8.2f, 21.4f, 15.8f, 21.4f)
            }
            Glyph.EMOJI -> {
                c.drawCircle(x(12f), y(12f), 9f * density, stroke)
                dot(c, 8.3f, 9.6f, 1.15f)
                dot(c, 15.7f, 9.6f, 1.15f)
                val arc = RectF(x(6.6f), y(7.2f), x(17.4f), y(17.2f))
                c.drawArc(arc, 32f, 116f, false, stroke)
            }
            Glyph.THEME -> {
                c.drawCircle(x(12f), y(12f), 3.6f * density, stroke)
                for (i in 0 until 8) {
                    val a = Math.toRadians(i * 45.0)
                    val cx = 12f + 6.4f * Math.cos(a).toFloat()
                    val cy = 12f + 6.4f * Math.sin(a).toFloat()
                    val ex = 12f + 8.6f * Math.cos(a).toFloat()
                    val ey = 12f + 8.6f * Math.sin(a).toFloat()
                    line(c, cx, cy, ex, ey)
                }
            }
            Glyph.SYMBOLS -> {
                rrect(c, 3f, 3f, 21f, 21f, 4.2f)
                // “#” 井号：两竖两横
                line(c, 9.5f, 7f, 8.2f, 17f)
                line(c, 15.6f, 7f, 14.3f, 17f)
                line(c, 6.6f, 10.2f, 17.2f, 10.2f)
                line(c, 6.2f, 13.8f, 16.8f, 13.8f)
            }
            Glyph.PHRASES -> {
                rrect(c, 3.2f, 4.5f, 20.8f, 16.2f, 3.2f)
                val tail = Path().apply {
                    moveTo(x(8f), y(15.8f)); lineTo(x(8f), y(20.3f)); lineTo(x(13f), y(15.8f))
                }
                c.drawPath(tail, stroke)
                line(c, 7f, 8.6f, 17f, 8.6f)
                line(c, 7f, 12.2f, 14f, 12.2f)
            }
            Glyph.EDIT -> {
                val p = Path().apply {
                    moveTo(x(4.2f), y(19.8f)); lineTo(x(6f), y(14.2f)); lineTo(x(15.2f), y(5f))
                    lineTo(x(19f), y(8.8f)); lineTo(x(9.8f), y(18f)); close()
                }
                c.drawPath(p, stroke)
                line(c, 13.2f, 7f, 17f, 10.8f)
            }
            Glyph.BACKSPACE -> {
                val p = Path().apply {
                    moveTo(x(8.2f), y(6f)); lineTo(x(19.5f), y(6f)); lineTo(x(21f), y(7.5f))
                    lineTo(x(21f), y(16.5f)); lineTo(x(19.5f), y(18f)); lineTo(x(8.2f), y(18f))
                    lineTo(x(3f), y(12f)); close()
                }
                c.drawPath(p, stroke)
                line(c, 11.7f, 9.4f, 17.2f, 14.6f)
                line(c, 17.2f, 9.4f, 11.7f, 14.6f)
            }
            Glyph.SHRINK_DIAGONAL -> {
                // 全屏手写底栏左键：两支对角内收箭头，切回半屏手写（参考小米全屏手写底栏）。
                line(c, 4.6f, 4.6f, 11.2f, 11.2f)
                line(c, 6.1f, 11.2f, 11.2f, 11.2f)
                line(c, 11.2f, 11.2f, 11.2f, 6.1f)
                line(c, 19.4f, 19.4f, 12.8f, 12.8f)
                line(c, 17.9f, 12.8f, 12.8f, 12.8f)
                line(c, 12.8f, 12.8f, 12.8f, 17.9f)
            }
            Glyph.SHIFT -> {
                val p = Path().apply {
                    moveTo(x(12f), y(3.8f)); lineTo(x(20.5f), y(12.2f)); lineTo(x(16f), y(12.2f))
                    lineTo(x(16f), y(20.2f)); lineTo(x(8f), y(20.2f)); lineTo(x(8f), y(12.2f))
                    lineTo(x(3.5f), y(12.2f)); close()
                }
                c.drawPath(p, stroke)
            }
            Glyph.LOCK -> {
                rrect(c, 5f, 10.5f, 19f, 21f, 2.6f)
                val arc = RectF(x(7.6f), y(3.2f), x(16.4f), y(15f))
                c.drawArc(arc, 180f, 180f, false, stroke)
                dot(c, 12f, 15.2f, 1.3f)
                line(c, 12f, 15.2f, 12f, 17.8f)
            }
            Glyph.UNLOCK -> {
                rrect(c, 5f, 10.5f, 19f, 21f, 2.6f)
                val arc = RectF(x(11.2f), y(3.2f), x(20f), y(15f))
                c.drawArc(arc, 180f, 160f, false, stroke)
                dot(c, 12f, 15.2f, 1.3f)
            }
            Glyph.BROOM -> {
                line(c, 18.8f, 4.2f, 12.6f, 11.2f)
                val bristles = Path().apply {
                    moveTo(x(11.2f), y(9.6f)); lineTo(x(14.4f), y(12.6f))
                    lineTo(x(18.8f), y(18f)); lineTo(x(13f), y(20.3f)); lineTo(x(5.8f), y(13.6f)); close()
                }
                c.drawPath(bristles, stroke)
                line(c, 9.2f, 12.2f, 15.5f, 18.1f)
                line(c, 10.4f, 15.6f, 15.2f, 15.8f)
            }
            Glyph.LINK -> {
                c.save()
                c.rotate(-45f, x(12f), y(12f))
                rrect(c, 2.4f, 8.4f, 12.2f, 15.6f, 3.6f)
                rrect(c, 11.8f, 8.4f, 21.6f, 15.6f, 3.6f)
                c.restore()
            }
            Glyph.HANDWRITE -> {
                // 一笔起伏的手写线 + 右下留白，和“编辑”的铅笔图标区分。
                val ink = Path().apply {
                    moveTo(x(3.4f), y(16.2f))
                    cubicTo(x(6.4f), y(7.4f), x(8.4f), y(7.4f), x(9.8f), y(14.8f))
                    cubicTo(x(11.2f), y(21.2f), x(13.6f), y(7.8f), x(16.4f), y(11.2f))
                    cubicTo(x(18.2f), y(13.6f), x(19.4f), y(15.4f), x(21f), y(12.6f))
                }
                c.drawPath(ink, stroke)
                line(c, 4f, 20.4f, 20f, 20.4f)
            }
            Glyph.SLIDERS -> {
                line(c, 3.5f, 6.4f, 20.5f, 6.4f)
                line(c, 3.5f, 12f, 20.5f, 12f)
                line(c, 3.5f, 17.6f, 20.5f, 17.6f)
                dot(c, 8.2f, 6.4f, 2.1f)
                dot(c, 15.2f, 12f, 2.1f)
                dot(c, 10.4f, 17.6f, 2.1f)
            }
            Glyph.CHECK -> {
                // 两段圆头线组成对勾；不在 onDraw 里分配 Path，避免每帧产生垃圾对象。
                line(c, 4.4f, 12.4f, 9.6f, 17.6f)
                line(c, 9.6f, 17.6f, 19.6f, 6.4f)
            }
            Glyph.NINE_DOTS -> {
                for (row in 0 until 3) for (col in 0 until 3) {
                    dot(c, 6.2f + col * 5.8f, 6.2f + row * 5.8f, 1.55f)
                }
            }
            Glyph.STROKE -> {
                line(c, 4.6f, 6.6f, 19.2f, 18.4f)
                line(c, 19.2f, 18.4f, 20f, 8.2f)
            }
            Glyph.VOICE_CANCEL -> {
                // 回转箭头：弧线 + 左端箭头，像小米语音面板的取消图标一样是弯的回退符号。
                val paint = stroke
                canvas.drawArc(x(4.6f), y(6.8f), x(19.4f), y(18.6f), 200f, 135f, false, paint)
                line(c, 4.8f, 6.8f, 4.8f, 12.2f)
                line(c, 4.8f, 12.2f, 10f, 10.2f)
            }
            Glyph.TRANSLATE -> {
                rrect(c, 3.4f, 4f, 14.4f, 15f, 2.4f)
                rrect(c, 9.6f, 9f, 20.6f, 20f, 2.4f)
                line(c, 6.4f, 9.4f, 11.4f, 9.4f)
                line(c, 8.9f, 7.6f, 8.9f, 9.4f)
                line(c, 7.6f, 12.2f, 10.4f, 12.2f)
                line(c, 13.2f, 16.4f, 17f, 16.4f)
                line(c, 15.1f, 13f, 15.1f, 16.4f)
            }
            Glyph.SEARCH -> {
                canvas.drawCircle(x(10.4f), y(10.4f), 6.6f * density, stroke)
                line(c, 15.4f, 15.4f, 20.2f, 20.2f)
            }
        }
    }
}
