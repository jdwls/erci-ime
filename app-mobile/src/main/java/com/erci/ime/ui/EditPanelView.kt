package com.erci.ime.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.erci.ime.R
import com.erci.ime.feedback.Haptics
import com.erci.ime.ui.theme.GlassBackdropDrawable
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository

/**
 * M14 编辑工具（学习讯飞式“一屏大按钮”）：替换 M13 的横向滚动小胶囊。
 *
 * 整块不透明面板直接铺满键盘区（276dp），不再有需要横向滑动才能找到“全选/光标”的按钮：
 *  - 第一排：全选 / 复制 / 剪切 / 粘贴；
 *  - 第二排：按词删除 / 删一字 / 撤销 / 表情；
 *  - 第三排（光标主区）：← 光标左移 / → 光标右移 / 剪贴板；
 *  - 左上角返回，底部一行操作提示。光标键轻点移动一格，按住每 65ms 连续移动，松手即停。
 *
 * 动作仍全部交给 [EditToolbar.Listener] → InputController → EditorSession，界面不直接碰
 * InputConnection；安全域由控制器调用 [setEnabled]/[setPanelEntriesEnabled] 置灰。
 */
@SuppressLint("ViewConstructor")
class EditPanelView(context: Context) : FrameLayout(context) {

    var listener: EditToolbar.Listener? = null
    var onClose: (() -> Unit)? = null

    private var palette: ThemePalette = ThemeRepository.current(context)
    private val density = resources.displayMetrics.density
    private val glass = GlassBackdropDrawable(palette, 26f * density, opaque = true)
    private val buttons = LinkedHashMap<EditToolbar.Action, View>()
    private val enabledState = HashMap<EditToolbar.Action, Boolean>()
    private val rowsHost = LinearLayout(context)
    private var hintView: TextView? = null
    private var titleView: TextView? = null
    private var backIcon: GlyphIconView? = null

    private val repeatHandler = Handler(Looper.getMainLooper())
    private var repeatAction: EditToolbar.Action? = null
    private var repeatView: View? = null
    private val repeatRunnable = object : Runnable {
        override fun run() {
            val action = repeatAction ?: return
            val view = repeatView ?: return
            if (!view.isEnabled) {
                stopRepeat()
                return
            }
            Haptics.tap(context)
            dispatch(action, view)
            repeatHandler.postDelayed(this, REPEAT_INTERVAL_MS)
        }
    }

    private val themeListener = ThemeRepository.Listener { next -> applyPalette(next) }

    /** 四列一排的工具；光标排在最后一排（三列，按键更宽）。 */
    private val screenRows: List<List<EditToolbar.Action>> = listOf(
        listOf(
            EditToolbar.Action.SELECT_ALL,
            EditToolbar.Action.COPY,
            EditToolbar.Action.CUT,
            EditToolbar.Action.PASTE,
        ),
        listOf(
            EditToolbar.Action.DELETE_WORD,
            EditToolbar.Action.DELETE_CHAR,
            EditToolbar.Action.UNDO,
            EditToolbar.Action.EMOJI,
        ),
        listOf(
            EditToolbar.Action.CURSOR_LEFT,
            EditToolbar.Action.CURSOR_RIGHT,
            EditToolbar.Action.CLIPBOARD,
        ),
    )

    init {
        background = glass
        setPadding(dp(9), dp(2), dp(9), dp(4))
        for (action in EditToolbar.Action.entries) enabledState[action] = true
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        addView(column, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // ---------------------------------------------------------- 头部：返回 + 标题
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val back = FrameLayout(context).apply {
            contentDescription = context.getString(R.string.tools_back)
            isClickable = true
            isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf(palette.panelPressed), null, null)
            setOnClickListener {
                Haptics.tap(context)
                stopRepeat()
                onClose?.invoke()
            }
        }
        backIcon = GlyphIconView(context, Glyph.CHEVRON_LEFT, 23, palette.panelSecondary)
        back.addView(backIcon, LayoutParams(dp(23), dp(23), Gravity.CENTER))
        header.addView(back, LinearLayout.LayoutParams(dp(36), dp(34)))
        titleView = TextView(context).apply {
            text = context.getString(R.string.edit_panel_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.panelText)
            includeFontPadding = false
            setPadding(dp(5), 0, 0, 0)
        }
        header.addView(titleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            gravity = Gravity.CENTER_VERTICAL
        })
        column.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)))

        // ---------------------------------------------------------- 一屏大按钮（不滚动、不藏按钮）
        rowsHost.orientation = LinearLayout.VERTICAL
        rowsHost.setPadding(0, dp(2), 0, 0)
        column.addView(rowsHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // ---------------------------------------------------------- 底部提示
        hintView = TextView(context).apply {
            text = context.getString(R.string.edit_panel_hint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(palette.panelSecondary)
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            maxLines = 1
            setPadding(dp(4), 0, dp(4), 0)
        }
        column.addView(hintView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(22)))

        rebuildTiles()
        applyPalette(palette)
    }

    private fun rebuildTiles() {
        stopRepeat()
        rowsHost.removeAllViews()
        buttons.clear()
        screenRows.forEachIndexed { rowIndex, actions ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            actions.forEachIndexed { col, action ->
                val tile = buildTile(action)
                buttons[action] = tile
                val enabled = enabledState[action] ?: true
                tile.isEnabled = enabled
                tile.alpha = if (enabled) 1f else DISABLED_ALPHA
                row.addView(
                    tile,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        if (col > 0) marginStart = dp(6)
                    },
                )
            }
            rowsHost.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                    if (rowIndex > 0) topMargin = dp(6)
                },
            )
        }
        // EMOJI/CLIPBOARD 在安全域只置灰但保持可点，交由宿主给出“密码框不可用”的提示。
        val e = enabledState[EditToolbar.Action.EMOJI] != false
        val c = enabledState[EditToolbar.Action.CLIPBOARD] != false
        buttons[EditToolbar.Action.EMOJI]?.alpha = if (e) 1f else PANEL_BLOCKED_ALPHA
        buttons[EditToolbar.Action.CLIPBOARD]?.alpha = if (c) 1f else PANEL_BLOCKED_ALPHA
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildTile(action: EditToolbar.Action): View {
        val cursor = action == EditToolbar.Action.CURSOR_LEFT || action == EditToolbar.Action.CURSOR_RIGHT
        val tile = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = tileBackground()
            contentDescription = when (action) {
                EditToolbar.Action.CURSOR_LEFT -> context.getString(R.string.edit_cursor_left_desc)
                EditToolbar.Action.CURSOR_RIGHT -> context.getString(R.string.edit_cursor_right_desc)
                else -> context.getString(action.labelRes)
            }
        }
        if (cursor) {
            val arrow = TextView(context).apply {
                text = if (action == EditToolbar.Action.CURSOR_LEFT) "←" else "→"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.accentText)
                includeFontPadding = false
                gravity = Gravity.CENTER
            }
            val label = TextView(context).apply {
                text = context.getString(action.labelRes)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(palette.panelText)
                includeFontPadding = false
                gravity = Gravity.CENTER
            }
            tile.addView(arrow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28)).apply { gravity = Gravity.CENTER })
            tile.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER
                topMargin = dp(2)
            })
            tile.setOnLongClickListener { view ->
                if (!view.isEnabled) return@setOnLongClickListener false
                Haptics.longPress(context)
                stopRepeat()
                repeatAction = action
                repeatView = view
                dispatch(action, view)
                repeatHandler.postDelayed(repeatRunnable, REPEAT_INTERVAL_MS)
                true
            }
            // 只旁听抬起/取消停止连续移动，不拦截普通点击（普通点击仍由系统 OnClick 处理）。
            tile.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> stopRepeat()
                }
                false
            }
        } else {
            val label = TextView(context).apply {
                text = context.getString(action.labelRes)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (action == EditToolbar.Action.DELETE_WORD) 13.5f else 15.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(palette.panelText)
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
            }
            tile.addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        tile.setOnClickListener {
            if (it.isEnabled) {
                Haptics.tap(context)
                dispatch(action, it)
            }
        }
        return tile
    }

    private fun tileBackground(): RippleDrawable {
        val content = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(palette.panelCard, palette.panelCardBottom),
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(14f)
            setStroke((density * 0.7f + 0.5f).toInt().coerceAtLeast(1), palette.panelCardStroke)
        }
        return RippleDrawable(ColorStateList.valueOf(palette.candidatePressed), content, null)
    }

    // ------------------------------------------------------------ 状态与回调

    fun setEnabled(action: EditToolbar.Action, enabled: Boolean) {
        if (!enabled && repeatAction == action) stopRepeat()
        enabledState[action] = enabled
        buttons[action]?.let { tile ->
            tile.isEnabled = enabled
            tile.alpha = when {
                !enabled && (action == EditToolbar.Action.EMOJI || action == EditToolbar.Action.CLIPBOARD) -> PANEL_BLOCKED_ALPHA
                !enabled -> DISABLED_ALPHA
                else -> 1f
            }
        }
    }

    fun setEnabled(vararg pairs: Pair<EditToolbar.Action, Boolean>) {
        for ((action, enabled) in pairs) setEnabled(action, enabled)
    }

    /** 安全域：表情/剪贴板只降透明度但仍可点，宿主统一提示；复制/剪切/粘贴由 InputController 真禁用。 */
    fun setPanelEntriesEnabled(enabled: Boolean) {
        enabledState[EditToolbar.Action.EMOJI] = true
        enabledState[EditToolbar.Action.CLIPBOARD] = true
        val blockedAlpha = if (enabled) 1f else PANEL_BLOCKED_ALPHA
        buttons[EditToolbar.Action.EMOJI]?.let {
            it.isEnabled = true
            it.alpha = blockedAlpha
        }
        buttons[EditToolbar.Action.CLIPBOARD]?.let {
            it.isEnabled = true
            it.alpha = blockedAlpha
        }
    }

    private fun dispatch(action: EditToolbar.Action, view: View) {
        val l = listener ?: return
        when (action) {
            EditToolbar.Action.DELETE_WORD -> l.onDeleteWord()
            EditToolbar.Action.DELETE_CHAR -> l.onDeleteChar()
            EditToolbar.Action.UNDO -> l.onUndo()
            EditToolbar.Action.COPY -> l.onCopy()
            EditToolbar.Action.PASTE -> l.onPaste()
            EditToolbar.Action.SELECT_ALL -> l.onSelectAll()
            EditToolbar.Action.CUT -> l.onCut()
            EditToolbar.Action.CURSOR_LEFT -> l.onMoveCursor(-1)
            EditToolbar.Action.CURSOR_RIGHT -> l.onMoveCursor(1)
            EditToolbar.Action.EMOJI -> l.onOpenPanel(PanelKind.EMOJI)
            EditToolbar.Action.CLIPBOARD -> l.onOpenPanel(PanelKind.CLIPBOARD)
        }
    }

    private fun stopRepeat() {
        repeatHandler.removeCallbacks(repeatRunnable)
        repeatAction = null
        repeatView = null
    }

    private fun applyPalette(next: ThemePalette) {
        palette = next
        glass.update(next)
        titleView?.setTextColor(next.panelText)
        hintView?.setTextColor(next.panelSecondary)
        backIcon?.setTint(next.panelSecondary)
        rebuildTiles()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ThemeRepository.addListener(themeListener)
        applyPalette(ThemeRepository.current(context))
    }

    override fun onDetachedFromWindow() {
        stopRepeat()
        ThemeRepository.removeListener(themeListener)
        super.onDetachedFromWindow()
    }

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * density

    private companion object {
        const val DISABLED_ALPHA = 0.38f
        const val PANEL_BLOCKED_ALPHA = 0.45f
        const val REPEAT_INTERVAL_MS = 65L
    }
}
