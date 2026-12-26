package com.erci.ime.panel.clipboard

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.ListView
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import com.erci.ime.feedback.Haptics
import com.erci.ime.ui.PanelTextTarget
import com.erci.ime.ui.theme.GlassBackdropDrawable
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * M6 改版的剪贴板 / 常用语面板。
 *
 * 视觉：面板底色 + 圆角搜索框 + 蓝色胶囊页签（剪贴板 / 常用语）+ 白色圆角历史卡片。
 * 功能沿用 M2：本地加密历史、搜索、点选上屏、长按置顶/取消置顶/删除（置顶删除需确认）。
 * 新增“常用语”页：本地 [PhraseStore] 的短语可点选上屏、手动新增、删除，不伪造云端语料。
 * 切主题原地改色，搜索词与当前页签保持。
 * 不直接读系统剪贴板：系统文本由宿主（KeyboardView）传入 [importSystemClipboard]。
 */
class ClipboardPanel(
    context: Context,
    private val onPick: (String) -> Unit,
    private val onClose: () -> Unit,
    /** 搜索框/常用语输入框需要打字时，把面板自己的输入目标交给键盘接管。 */
    private val onCaptureRequested: (PanelTextTarget) -> Unit = {},
) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private var palette: ThemePalette = ThemeRepository.current(context)
    // M9：与工具面板同款的柔光玻璃底板；不透明底盖住下层键帽，顶部 26dp 圆角与整张键盘对齐。
    private val glass = GlassBackdropDrawable(palette, 26f * density, opaque = true)
    private val themeListener = ThemeRepository.Listener { next -> applyPalette(next) }

    private val dateFormat = SimpleDateFormat("MM-dd", Locale.CHINA)

    private var boundStore: ClipboardStore? = null
    private val store: ClipboardStore
        get() = boundStore ?: ClipboardStore(context).also { boundStore = it }
    private val phraseStore by lazy { PhraseStore(context) }

    private var allEntries: List<ClipboardEntry> = emptyList()
    private var menu: PopupWindow? = null
    private var tabIndex = 0

    private val adapter = EntryAdapter()
    private val phraseAdapter = PhraseAdapter()

    private val searchInput: EditText = EditText(context).apply {
        hint = "搜索剪贴板"
        setSingleLine()
        gravity = Gravity.CENTER_VERTICAL
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(dp(16), 0, dp(16), 0)
        background = GradientDrawable().apply {
            setColor(palette.panelCard)
            cornerRadius = dpF(22f)
        }
        // 不成为系统输入焦点（IME 窗口内的 EditText 会把系统输入送给宿主）；点按后走键盘接管。
        isFocusable = false
        isFocusableInTouchMode = false
        isCursorVisible = false
        isClickable = true
        contentDescription = "搜索剪贴板，点按后用键盘输入"
        setOnClickListener {
            Haptics.tap(context)
            requestCapture(searchTarget)
        }
    }

    private val closeButton = TextView(context).apply {
        text = "关闭"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        gravity = Gravity.CENTER
        minWidth = dp(56)
        setPadding(dp(12), 0, dp(12), 0)
        isClickable = true
        isFocusable = true
        contentDescription = "关闭剪贴板面板"
        setOnClickListener {
            Haptics.tap(context)
            dismissMenu()
            onClose()
        }
    }

    private val tabClipboard = buildTab("剪贴板") { selectTab(0) }
    private val tabPhrases = buildTab("常用语") { selectTab(1) }

    private val emptyView = TextView(context).apply {
        text = EMPTY_TEXT
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setLineSpacing(dp(6).toFloat(), 1f)
        setPadding(dp(24), dp(24), dp(24), dp(24))
    }

    private val listView = ListView(context).apply {
        adapter = this@ClipboardPanel.adapter
        divider = null
        dividerHeight = 0
        setPadding(dp(10), dp(2), dp(10), dp(8))
        clipToPadding = false
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
    }

    private val clipContent = FrameLayout(context)

    private val phraseInput: EditText = EditText(context).apply {
        hint = "输入常用语"
        setSingleLine()
        gravity = Gravity.CENTER_VERTICAL
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(dp(16), 0, dp(14), 0)
        isFocusable = false
        isFocusableInTouchMode = false
        isCursorVisible = false
        isClickable = true
        contentDescription = "输入常用语，点按后用键盘输入"
        setOnClickListener {
            Haptics.tap(context)
            requestCapture(phraseTarget)
        }
    }

    // ------------------------------------------------------------ 面板文本捕获目标

    private val searchTarget: PanelTextTarget = object : PanelTextTarget {
        override val label = "搜索剪贴板 · 回车完成"
        override val tabIndex = 0

        override fun append(text: String) {
            val e = searchInput.text ?: return
            e.append(text)
        }

        override fun deleteBackward() {
            val e = searchInput.text ?: return
            if (e.isNotEmpty()) e.delete(e.length - 1, e.length)
        }

        override fun finish() = Unit
    }

    private val phraseTarget: PanelTextTarget = object : PanelTextTarget {
        override val label = "常用语 · 回车完成"
        override val tabIndex = 1

        override fun append(text: String) {
            val e = phraseInput.text ?: return
            e.append(text)
        }

        override fun deleteBackward() {
            val e = phraseInput.text ?: return
            if (e.isNotEmpty()) e.delete(e.length - 1, e.length)
        }

        override fun finish() = Unit
    }

    private fun requestCapture(target: PanelTextTarget) {
        dismissMenu()
        // 键盘会先收起面板；面板实例与两个输入框的文本都保留，完成后再带回原页签。
        onCaptureRequested(target)
    }

    private val phraseAdd = TextView(context).apply {
        text = "添加"
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        isClickable = true
        isFocusable = true
        contentDescription = "添加常用语"
        setOnClickListener {
            Haptics.tap(context)
            addPhrase()
        }
    }

    private val phraseEmptyView = TextView(context).apply {
        text = "还没有常用语\n在上方输入后点“添加”"
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setLineSpacing(dp(6).toFloat(), 1f)
        setPadding(dp(24), dp(24), dp(24), dp(24))
    }

    private val phraseListView = ListView(context).apply {
        adapter = this@ClipboardPanel.phraseAdapter
        divider = null
        dividerHeight = 0
        setPadding(dp(10), dp(2), dp(10), dp(8))
        clipToPadding = false
        isVerticalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
    }

    private val phraseContent = LinearLayout(context).apply {
        orientation = VERTICAL
    }

    init {
        orientation = VERTICAL
        background = glass
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        clipChildren = false

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(6))
        }
        header.addView(searchInput, LayoutParams(0, dp(44), 1f))
        header.addView(closeButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(40)).apply { marginStart = dp(8) })
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val tabs = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(2), dp(14), dp(6))
        }
        tabs.addView(tabClipboard, LayoutParams(dp(88), dp(36)))
        tabs.addView(tabPhrases, LayoutParams(dp(88), dp(36)).apply { marginStart = dp(6) })
        addView(tabs, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        clipContent.addView(listView, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        clipContent.addView(emptyView, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        listView.emptyView = emptyView
        addView(clipContent, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        val addRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(4), dp(14), dp(8))
        }
        addRow.addView(phraseInput, LayoutParams(0, dp(44), 1f))
        addRow.addView(phraseAdd, LayoutParams(dp(64), dp(40)).apply { marginStart = dp(8) })
        phraseContent.addView(addRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val phraseListWrap = FrameLayout(context)
        phraseListWrap.addView(phraseListView, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        phraseListWrap.addView(phraseEmptyView, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        phraseListView.emptyView = phraseEmptyView
        phraseContent.addView(phraseListWrap, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(phraseContent, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        phraseInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                addPhrase()
                true
            } else {
                false
            }
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = applyFilter()
        })

        applyPalette(palette)
        selectTab(0)
    }

    // ------------------------------------------------------------ 主题

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ThemeRepository.addListener(themeListener)
        applyPalette(ThemeRepository.current())
    }

    override fun onDetachedFromWindow() {
        ThemeRepository.removeListener(themeListener)
        dismissMenu()
        super.onDetachedFromWindow()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ThemeRepository.refreshSystem(newConfig)
    }

    private fun pillRipple(fill: Int, pressed: Int, radiusDp: Float): RippleDrawable {
        val content = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dpF(radiusDp)
        }
        return RippleDrawable(ColorStateList.valueOf(pressed), content, null)
    }

    private fun styleTab(tab: TextView, selected: Boolean, p: ThemePalette) {
        tab.setTextColor(if (selected) p.tabSelectedText else p.panelSecondary)
        tab.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        tab.background = pillRipple(if (selected) p.tabSelectedBg else Color.TRANSPARENT, p.panelPressed, 18f)
    }

    private fun applyPalette(next: ThemePalette) {
        palette = next
        dismissMenu()
        glass.update(next)
        searchInput.setTextColor(next.panelText)
        searchInput.setHintTextColor(next.panelSecondary)
        searchInput.background = GradientDrawable().apply {
            setColor(next.panelCard)
            cornerRadius = dpF(22f)
        }
        closeButton.setTextColor(next.panelText)
        closeButton.background = pillRipple(next.panelCard, next.panelPressed, 20f)
        styleTab(tabClipboard, tabIndex == 0, next)
        styleTab(tabPhrases, tabIndex == 1, next)
        emptyView.setTextColor(next.panelSecondary)
        phraseEmptyView.setTextColor(next.panelSecondary)
        phraseInput.setTextColor(next.panelText)
        phraseInput.setHintTextColor(next.panelSecondary)
        phraseInput.background = GradientDrawable().apply {
            setColor(next.panelCard)
            cornerRadius = dpF(22f)
        }
        phraseAdd.setTextColor(next.primaryButtonText)
        phraseAdd.background = pillRipple(next.accent, next.panelPressed, 20f)
        listView.setBackgroundColor(Color.TRANSPARENT)
        phraseListView.setBackgroundColor(Color.TRANSPARENT)
        clipContent.setBackgroundColor(Color.TRANSPARENT)
        phraseContent.setBackgroundColor(Color.TRANSPARENT)
        adapter.notifyDataSetChanged()
        phraseAdapter.notifyDataSetChanged()
        // 面板实例会跨主题复用；重新附加时强制用新配色重绑已缓存的列表行，避免旧主题白卡片残留。
        listView.invalidateViews()
        phraseListView.invalidateViews()
    }

    // ------------------------------------------------------------ 对外 API

    fun bind(store: ClipboardStore) {
        boundStore = store
        refresh()
    }

    /** 从本地历史与常用语重新加载渲染。 */
    fun refresh() {
        allEntries = store.load()
        applyFilter()
        refreshPhrases()
    }

    /** 宿主把系统剪贴板文本传进来时调用；重复文本会自动去重。 */
    fun importSystemClipboard(text: String?) {
        if (text.isNullOrBlank()) return
        store.add(text)
        refresh()
    }

    /** 0=剪贴板历史，1=常用语；宿主可在打开后立即调用切换页签。 */
    fun selectTab(index: Int) {
        tabIndex = index.coerceIn(0, 1)
        val clip = tabIndex == 0
        searchInput.visibility = if (clip) VISIBLE else GONE
        clipContent.visibility = if (clip) VISIBLE else GONE
        phraseContent.visibility = if (clip) GONE else VISIBLE
        styleTab(tabClipboard, clip, palette)
        styleTab(tabPhrases, !clip, palette)
        if (!clip) refreshPhrases()
    }

    // ------------------------------------------------------------ 剪贴板渲染与交互

    private fun applyFilter() {
        val query = searchInput.text?.toString()?.trim().orEmpty()
        val shown = if (query.isEmpty()) allEntries else store.search(query)
        adapter.submit(shown)
        emptyView.text = if (query.isEmpty()) EMPTY_TEXT else "没有匹配的剪贴板记录"
        emptyView.contentDescription = emptyView.text
    }

    private fun pickEntry(entry: ClipboardEntry) {
        dismissMenu()
        store.add(entry.text)
        onPick(entry.text)
    }

    private fun togglePin(entry: ClipboardEntry) {
        val wasPinned = entry.pinned
        val changed = store.togglePin(entry.id)
        if (!changed && !wasPinned) {
            Toast.makeText(context, "最多固定 ${ClipboardRules.MAX_PINNED} 条记录", Toast.LENGTH_SHORT).show()
        }
        refreshClips()
    }

    private fun refreshClips() {
        allEntries = store.load()
        applyFilter()
    }

    private fun requestDelete(entry: ClipboardEntry) {
        if (!entry.pinned) {
            store.delete(entry.id)
            refreshClips()
            return
        }
        val dialog = AlertDialog.Builder(context)
            .setMessage("删除已置顶的这条记录？")
            .setPositiveButton("删除") { _, _ ->
                store.delete(entry.id)
                refreshClips()
            }
            .setNegativeButton("取消", null)
            .create()
        try {
            dialog.show()
        } catch (e: WindowManager.BadTokenException) {
            store.delete(entry.id)
            refreshClips()
        }
    }

    private fun showItemMenu(anchor: View, entry: ClipboardEntry) {
        val labels = arrayOf(if (entry.pinned) "取消置顶" else "置顶", "删除", "取消")
        val handler: (Int) -> Unit = { which ->
            when (which) {
                0 -> togglePin(entry)
                1 -> requestDelete(entry)
                else -> Unit
            }
        }
        val dialog = AlertDialog.Builder(context).setItems(labels) { _, which -> handler(which) }.create()
        try {
            dialog.show()
        } catch (e: WindowManager.BadTokenException) {
            dialog.dismiss()
            showPopupMenu(anchor, labels, handler)
        }
    }

    private fun showPopupMenu(anchor: View, labels: Array<String>, handler: (Int) -> Unit) {
        dismissMenu()
        val column = LinearLayout(context).apply {
            orientation = VERTICAL
            background = GradientDrawable().apply {
                setColor(palette.panelCard)
                cornerRadius = dpF(12f)
            }
            elevation = dpF(6f)
            setPadding(0, dp(4), 0, dp(4))
        }
        for ((index, label) in labels.withIndex()) {
            val item = TextView(context).apply {
                text = label
                setTextColor(palette.panelText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), 0, dp(18), 0)
                isClickable = true
                background = RippleDrawable(ColorStateList.valueOf(palette.panelPressed), null, null)
                setOnClickListener {
                    Haptics.tap(context)
                    dismissMenu()
                    handler(index)
                }
            }
            column.addView(item, LayoutParams(LayoutParams.MATCH_PARENT, dp(46)))
        }
        val popup = PopupWindow(column, dp(168), LayoutParams.WRAP_CONTENT, true).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dpF(6f)
        }
        menu = popup
        popup.showAsDropDown(anchor, 0, dp(6))
    }

    private fun dismissMenu() {
        menu?.dismiss()
        menu = null
    }

    // ------------------------------------------------------------ 剪贴板列表

    private class Row(
        val root: FrameLayout,
        val card: LinearLayout,
        val pin: TextView,
        val text: TextView,
        val time: TextView,
    )

    private inner class EntryAdapter : BaseAdapter() {
        private val items = ArrayList<ClipboardEntry>()

        fun submit(entries: List<ClipboardEntry>) {
            items.clear()
            items.addAll(entries)
            notifyDataSetChanged()
        }

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): ClipboardEntry = items[position]
        override fun getItemId(position: Int): Long = items[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row: Row
            val view: View
            if (convertView == null) {
                row = createRow()
                view = row.root
                view.tag = row
            } else {
                view = convertView
                row = convertView.tag as Row
            }
            val entry = items[position]
            val p = palette
            row.text.setTextColor(p.panelText)
            row.time.setTextColor(p.panelSecondary)
            row.pin.setTextColor(p.accentText)
            row.text.text = entry.text.replace('\n', ' ').replace('\r', ' ')
            row.pin.visibility = if (entry.pinned) VISIBLE else GONE
            row.time.text = relativeTime(entry.lastUsedAt) + if (entry.truncated) " · 已截断" else ""
            row.card.background = pillRipple(if (entry.pinned) p.pinnedBg else p.panelCard, p.panelPressed, 16f)
            row.root.contentDescription = "剪贴板记录：" + entry.text.take(80)
            row.card.setOnClickListener {
                Haptics.tap(context)
                pickEntry(entry)
            }
            // 卡片长按同样走 Haptics 双脉冲，关掉 View 默认的 LONG_PRESS，避免两套反馈互相抢占。
            row.card.isHapticFeedbackEnabled = false
            row.card.setOnLongClickListener {
                Haptics.longPress(context)
                showItemMenu(row.card, entry)
                true
            }
            return view
        }
    }

    private fun createRow(): Row {
        val outer = FrameLayout(context).apply {
            isClickable = false
            setPadding(0, dp(5), 0, dp(5))
        }
        val card = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(66)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            isClickable = true
            isLongClickable = true
        }
        val text = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        val time = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            includeFontPadding = false
        }
        val pin = TextView(context).apply {
            this.text = "置顶"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            includeFontPadding = false
            visibility = GONE
        }
        val meta = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        meta.addView(time, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        meta.addView(pin, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(10) })

        val column = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        column.addView(text, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        column.addView(meta, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        card.addView(column)
        outer.addView(card, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        return Row(outer, card, pin, text, time)
    }

    // ------------------------------------------------------------ 常用语

    private fun refreshPhrases() {
        phraseAdapter.submit(phraseStore.load())
    }

    private fun addPhrase() {
        val raw = phraseInput.text?.toString().orEmpty()
        if (phraseStore.add(raw)) {
            phraseInput.setText("")
            refreshPhrases()
        } else {
            Toast.makeText(context, "无法添加：内容为空、重复或已达上限", Toast.LENGTH_SHORT).show()
        }
    }

    private class PhraseRow(val root: FrameLayout, val card: LinearLayout, val text: TextView, val remove: TextView)

    private inner class PhraseAdapter : BaseAdapter() {
        private val items = ArrayList<String>()

        fun submit(list: List<String>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): String = items[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row: PhraseRow
            val view: View
            if (convertView == null) {
                val outer = FrameLayout(context).apply { setPadding(0, dp(5), 0, dp(5)) }
                val card = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(56)
                    setPadding(dp(18), dp(10), dp(12), dp(10))
                    isClickable = true
                }
                val text = TextView(context).apply {
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                val remove = TextView(context).apply {
                    this.text = "删除"
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    isClickable = true
                    isFocusable = true
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                }
                card.addView(text, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                card.addView(remove, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
                outer.addView(card, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                row = PhraseRow(outer, card, text, remove)
                outer.tag = row
                view = outer
            } else {
                view = convertView
                row = convertView.tag as PhraseRow
            }
            val phrase = items[position]
            val p = palette
            row.text.setTextColor(p.panelText)
            row.text.text = phrase
            row.card.background = pillRipple(p.panelCard, p.panelPressed, 16f)
            row.remove.setTextColor(p.panelSecondary)
            row.remove.background = pillRipple(p.panelPressed, p.keyPressed, 10f)
            row.card.contentDescription = "常用语：$phrase"
            row.card.setOnClickListener {
                Haptics.tap(context)
                onPick(phrase)
            }
            row.remove.setOnClickListener {
                Haptics.tap(context)
                phraseStore.remove(phrase)
                refreshPhrases()
            }
            return view
        }
    }

    private fun buildTab(label: String, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        isClickable = true
        isFocusable = true
        setOnClickListener {
            Haptics.tap(context)
            onClick()
        }
    }

    private fun relativeTime(at: Long): String {
        val diff = System.currentTimeMillis() - at
        return when {
            diff < MINUTE -> "刚刚"
            diff < HOUR -> "${diff / MINUTE} 分钟前"
            diff < DAY -> "${diff / HOUR} 小时前"
            diff < RETENTION_DAYS_MS -> "${diff / DAY} 天前"
            else -> dateFormat.format(Date(at))
        }
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    private fun dpF(value: Float): Float = value * density

    private companion object {
        const val EMPTY_TEXT = "暂无剪贴板记录\n复制过的内容会出现在这里"
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
        const val RETENTION_DAYS_MS = 7 * DAY
    }
}
