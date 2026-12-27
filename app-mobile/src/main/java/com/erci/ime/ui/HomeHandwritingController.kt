package com.erci.ime.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import com.erci.ime.R
import com.erci.ime.handwriting.HandwritingRecognizer
import com.erci.ime.handwriting.HandwritingStroke
import com.erci.ime.handwriting.InkPoint
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * M14 首页 26 键直接手写：不是“26键手写模式”，没有额外开关或覆盖面板。
 *
 * [KeyboardView] 把正常按键触摸同时喂给本控制器：手指按下后原地轻点仍走原字母键；
 * 一旦滑动超过阈值，就取消键帽按压并把这段轨迹当作手写笔画。墨迹直接画在现有 26 键的
 * [HandwritingInkOverlayView] 透明叠层上，候选由顶部 [CandidateBar] 以“手写候选”显示。
 * 识别与提交在后台线程/主线程之间用 generation 代号防串写；句柄/release 后不再回调。
 *
 * 行为约定：
 *  - 点候选：提交该候选并清墨迹；
 *  - 单笔候选（多为“丨/1/一”等未写完的起笔）在 1.5s 内继续落笔：**不提交**，保留已有笔画并追加，
 *    重识别整字；这就是 M16 对“慢写多笔字时第一笔被过早确认”的优化；
 *  - 多笔候选后继续落笔、或单笔候选显示后已等待超过 1.5s：自动确认首候选，再开始新字；
 *  - 上一字未识别：下一笔先清掉旧笔画重写；
 *  - 识别进行中又落笔：保留已有笔画并追加，旧快照作废，停笔后重识别整字；
 *  - 有候选/笔画时轻点字母键：有候选先提交首候选，无候选则丢弃未识别墨迹，再让按键正常生效。
 */
class HomeHandwritingController(
    private val context: Context,
    private val onCommit: (String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onCandidates: (List<String>, (String) -> Unit) -> Unit,
    private val onIdle: () -> Unit,
) {
    val overlay: HandwritingInkOverlayView = HandwritingInkOverlayView(context)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "erci-home-handwriting").apply { isDaemon = true }
    }
    private val strokes = ArrayList<HandwritingStroke>()
    /** M31：已识别成功的笔画不再显示；单笔起笔若要续写，再从这里恢复成同一草稿。 */
    private var recognizedDraft: List<HandwritingStroke> = emptyList()
    private var activeStroke: MutableList<InkPoint>? = null
    private var pending: List<String> = emptyList()
    private var pendingStrokeCount = 0
    private var pendingShownAt = 0L
    private var recognizing = false
    private var lastResultEmpty = false
    private var generation = 0
    private var released = false

    private val recognizeRunnable = Runnable { recognizeNow() }

    init {
        // 开机即预热模板；首页手写无需先进入任何模式，也不把渲染/距离场放到首笔主线程。
        worker.execute {
            if (!released) runCatching { HandwritingRecognizer.get(context).warmUp() }
        }
    }

    // ------------------------------------------------------------ 触摸接口

    /** 滑动超过阈值后由 KeyboardView 调用：轨迹从按下点开始，不丢掉起笔。 */
    fun beginNewStroke(initial: List<InkPoint>) {
        if (released || initial.isEmpty()) return
        if (pending.isNotEmpty()) {
            val recentlyAfterSingleStroke = pendingStrokeCount <= 1 &&
                SystemClock.uptimeMillis() - pendingShownAt <= SINGLE_STROKE_CONTINUE_WINDOW_MS
            if (recentlyAfterSingleStroke) {
                // 一笔只是多笔字的起笔：候选已显示但墨迹已清；续写时恢复未显示的草稿再追加这一笔。
                restoreRecognizedDraft()
                generation++
                recognizing = false
                pending = emptyList()
                pendingStrokeCount = 0
                pendingShownAt = 0L
                lastResultEmpty = false
                mainHandler.removeCallbacks(recognizeRunnable)
                onStatus(context.getString(R.string.handwriting_home_thinking))
            } else {
                // 多笔候选已完整，或单笔结果已停留超过继续补笔窗口：自动确认首候选，开始新字。
                commitAndClear(pending.first())
            }
        } else if (recognizing) {
            // 正在识别上一笔（例如多笔画的汉字）：保留已有笔画并追加，让旧快照作废。
            generation++
            recognizing = false
            mainHandler.removeCallbacks(recognizeRunnable)
        } else if (lastResultEmpty) {
            clearEverything()
        }
        val list = ArrayList<InkPoint>(initial.size + 16)
        list.addAll(initial)
        strokes.add(HandwritingStroke(list))
        activeStroke = list
        overlay.beginStroke(initial)
    }

    fun appendPoint(x: Float, y: Float) {
        val list = activeStroke ?: return
        val last = list.lastOrNull()
        if (last != null) {
            val dx = x - last.x
            val dy = y - last.y
            if (dx * dx + dy * dy < 0.5f) return
        }
        list.add(InkPoint(x, y))
        overlay.appendPoint(x, y)
    }

    fun endStroke() {
        if (activeStroke == null) return
        activeStroke = null
        overlay.finishStroke()
        if (strokes.isNotEmpty()) {
            mainHandler.removeCallbacks(recognizeRunnable)
            mainHandler.postDelayed(recognizeRunnable, PAUSE_MS)
        }
    }

    /** 未划动、作为普通按键抬起前调用；让手写候选优先落字，避免手写结果被键位吞掉。 */
    fun beforeNormalKeyTap() {
        if (pending.isNotEmpty()) {
            commitAndClear(pending.first())
        } else if (strokes.isNotEmpty() || recognizing || lastResultEmpty) {
            clearEverything()
        }
    }

    /**
     * M21：首页手写的 ⌫ 先撤回最后一笔，再识别剩余的未提交墨迹；没有草稿时返回 false，
     * 由键盘把删除交给正常缓冲/宿主。候选栏右端 × 仍走 [cancelAll] 丢弃整份草稿。
     */
    fun undoLastDraftStroke(): Boolean {
        if (released || activeStroke != null) return false
        // 识别成功已自动清墨且候选仍在：恢复被隐藏的草稿，再退掉最后一笔。
        if (strokes.isEmpty() && pending.isNotEmpty() && recognizedDraft.isNotEmpty()) restoreRecognizedDraft()
        if (strokes.isEmpty()) return false
        mainHandler.removeCallbacks(recognizeRunnable)
        generation++
        recognizing = false
        lastResultEmpty = false
        pending = emptyList()
        pendingStrokeCount = 0
        pendingShownAt = 0L
        strokes.removeAt(strokes.lastIndex)
        overlay.removeLastStroke()
        if (strokes.isEmpty()) {
            onIdle()
        } else {
            onStatus(context.getString(R.string.handwriting_home_thinking))
            recognizeNow()
        }
        return true
    }

    /** 切换布局/语言、进入面板、安全域或输入会话结束时，丢弃尚未提交的手写状态。 */
    fun cancelAll() {
        clearEverything()
    }

    fun release() {
        if (released) return
        released = true
        clearEverything()
        worker.shutdownNow()
    }

    // ------------------------------------------------------------ 识别

    private fun recognizeNow() {
        if (released || strokes.isEmpty()) return
        val snapshot = strokes.map { HandwritingStroke(it.points.toList()) }
        pending = emptyList()
        pendingStrokeCount = 0
        pendingShownAt = 0L
        recognizing = true
        lastResultEmpty = false
        val token = ++generation
        val recognizer = HandwritingRecognizer.get(context)
        onStatus(context.getString(if (recognizer.isReady) R.string.handwriting_home_thinking else R.string.handwriting_home_loading))
        worker.execute {
            val result = try {
                // 多个同字模板可能命中同一个字：多取一些再去重截断，避免候选条显示重复项。
                HandwritingRecognizer.get(context).recognize(snapshot, MAX_CANDIDATES * 2).map { it.label }.distinct().take(MAX_CANDIDATES)
            } catch (_: Throwable) {
                emptyList()
            }
            mainHandler.post {
                if (released || token != generation) return@post
                recognizing = false
                if (result.isEmpty()) {
                    lastResultEmpty = true
                    pending = emptyList()
                    onStatus(context.getString(R.string.handwriting_empty))
                } else {
                    lastResultEmpty = false
                    pending = result
                    pendingStrokeCount = snapshot.size
                    pendingShownAt = SystemClock.uptimeMillis()
                    // M31：识别成功立即清掉可见笔迹，候选仍可点选；单笔续写窗口内恢复隐藏草稿。
                    recognizedDraft = snapshot
                    strokes.clear()
                    activeStroke = null
                    overlay.clearInk()
                    onCandidates(result) { label -> commitAndClear(label) }
                }
            }
        }
    }

    private fun commitAndClear(text: String) {
        clearEverything()
        onCommit(text)
    }

    private fun clearEverything() {
        mainHandler.removeCallbacks(recognizeRunnable)
        generation++
        recognizing = false
        lastResultEmpty = false
        pending = emptyList()
        pendingStrokeCount = 0
        pendingShownAt = 0L
        activeStroke = null
        recognizedDraft = emptyList()
        strokes.clear()
        overlay.clearInk()
        onIdle()
    }

    /** 将上次识别成功但已隐藏的笔画重新放回草稿和墨迹层；调用发生在用户于续写窗口内落新笔前。 */
    private fun restoreRecognizedDraft() {
        if (recognizedDraft.isEmpty() || strokes.isNotEmpty()) return
        for (stroke in recognizedDraft) strokes.add(HandwritingStroke(stroke.points.toList()))
        overlay.restoreStrokes(recognizedDraft)
        recognizedDraft = emptyList()
    }

    private companion object {
        const val PAUSE_MS = 650L
        const val SINGLE_STROKE_CONTINUE_WINDOW_MS = 1500L
        const val MAX_CANDIDATES = 10
    }
}

/**
 * 首页 26 键上的透明墨迹层：只负责画笔画，不接收/阻断触摸（触摸由 KeyboardView 分发）。
 * 叠在键帽之上、面板宿主之下；没有重排或替换 26 键，墨迹即“写在现有键盘上”。
 */
@SuppressLint("ViewConstructor")
class HandwritingInkOverlayView(context: Context) : View(context) {
    private var palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density
    private val paths = ArrayList<Path>()
    private var activePath: Path? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.6f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val themeListener = ThemeRepository.Listener { next -> applyPalette(next) }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setBackgroundColor(0)
        applyPalette(palette)
    }

    fun beginStroke(points: List<InkPoint>) {
        if (points.isEmpty()) return
        val path = Path().apply {
            moveTo(points[0].x, points[0].y)
            for (i in 1 until points.size) lineTo(points[i].x, points[i].y)
        }
        paths.add(path)
        activePath = path
        invalidate()
    }

    fun appendPoint(x: Float, y: Float) {
        activePath?.lineTo(x, y)
        invalidate()
    }

    fun finishStroke() {
        activePath = null
        invalidate()
    }

    /** M31：恢复上次已识别但自动清除的草稿，供单笔续写或撤回后重识别。 */
    fun restoreStrokes(strokes: List<HandwritingStroke>) {
        paths.clear()
        activePath = null
        for (stroke in strokes) {
            if (stroke.points.isEmpty()) continue
            val path = Path().apply {
                moveTo(stroke.points[0].x, stroke.points[0].y)
                for (i in 1 until stroke.points.size) lineTo(stroke.points[i].x, stroke.points[i].y)
            }
            paths.add(path)
        }
        invalidate()
    }

    fun removeLastStroke() {
        if (paths.isEmpty()) return
        paths.removeAt(paths.lastIndex)
        invalidate()
    }

    fun clearInk() {
        paths.clear()
        activePath = null
        invalidate()
    }

    fun applyPalette(next: ThemePalette) {
        palette = next
        paint.color = next.accent
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (path in paths) canvas.drawPath(path, paint)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ThemeRepository.addListener(themeListener)
        applyPalette(ThemeRepository.current(context))
    }

    override fun onDetachedFromWindow() {
        ThemeRepository.removeListener(themeListener)
        super.onDetachedFromWindow()
    }
}
