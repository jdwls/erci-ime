package com.erci.ime.ui.voice

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.erci.engine.VoiceLexiconEntry
import com.erci.ime.R
import com.erci.ime.ui.settings.applySystemBarInsets
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository
import java.util.UUID

/**
 * 本地语音词典管理：增改删、启用、置顶、显式别名、可选置顶同音纠错。全部条目由 VoiceLexiconStore 加密落盘。
 * 只影响语音输入草稿/终稿；不改普通按键输入，不联网，也不自动添加到 ErciLink 历史。
 */
class VoiceLexiconActivity : Activity() {
    private lateinit var palette: ThemePalette
    private lateinit var canonicalInput: EditText
    private lateinit var aliasesInput: EditText
    private lateinit var categoryInput: EditText
    private lateinit var pinnedSwitch: Switch
    private lateinit var autoSwitch: Switch
    private lateinit var saveButton: TextView
    private lateinit var formTitle: TextView
    private lateinit var listTitle: TextView
    private lateinit var status: TextView
    private lateinit var listHost: LinearLayout
    private lateinit var scroll: ScrollView
    private var editingId: String? = null
    private var entries: MutableList<VoiceLexiconEntry> = mutableListOf()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        palette = ThemeRepository.current(this)
        window.setBackgroundDrawable(GradientDrawable().apply {
            orientation = GradientDrawable.Orientation.TOP_BOTTOM
            colors = intArrayOf(palette.panelBg, palette.panelHeader, palette.panelBg)
        })
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = palette.panelBg
            window.navigationBarColor = palette.panelBg
            window.decorView.systemUiVisibility = if (palette.isDark) 0 else (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR)
        }
        entries = VoiceLexiconStore.load(this).toMutableList()
        buildUi()
        renderList()
    }

    private fun buildUi() {
        scroll = ScrollView(this).apply { isFillViewport = true; overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(10), dp(18), dp(32)) }
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(58) }
        bar.addView(TextView(this).apply {
            text = "‹"; textSize = 34f; includeFontPadding = false; gravity = Gravity.CENTER; setTextColor(palette.panelText)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(palette.panelCard); setStroke(dp(1), palette.panelCardStroke) }
            contentDescription = getString(R.string.settings_back); setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        bar.addView(TextView(this).apply {
            text = getString(R.string.voice_dictionary_title); textSize = 21f; includeFontPadding = false
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD); gravity = Gravity.CENTER; setTextColor(palette.panelText)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(View(this), LinearLayout.LayoutParams(dp(44), dp(44)))
        content.addView(bar)
        content.addView(TextView(this).apply {
            text = "TinyASR 先用这些词做解码偏置；稳定终稿再按显式别名纠错。可选同音字纠正只对置顶且已开启的条目等长替换，默认关闭，避免把正确的话改错。"
            textSize = 13f; setTextColor(palette.panelSecondary); setLineSpacing(dp(3).toFloat(), 1f); setPadding(dp(4), dp(10), dp(4), dp(12))
        })
        content.addView(card().apply {
            formTitle = TextView(this@VoiceLexiconActivity).apply { text = "添加词典条目"; textSize = 17f; setTextColor(palette.panelText); typeface = Typeface.DEFAULT_BOLD }
            addView(formTitle)
            addView(label("正确写法（必需，1–32 字）"))
            canonicalInput = input("例如：二词输入法、联系人姓名", false)
            addView(canonicalInput)
            addView(label("显式误识别别名（可选，逗号分隔）"))
            aliasesInput = input("例如：二词书入法，二词舒入法；确定映射后总是替换", false)
            addView(aliasesInput)
            addView(label("类别（可选）"))
            categoryInput = input("例如：人名、地名、术语、联系人", false)
            addView(categoryInput)
            pinnedSwitch = Switch(this@VoiceLexiconActivity).apply { text = "置顶（高优先进入 TinyASR 上下文）"; textSize = 14f; setTextColor(palette.panelText); isChecked = true }
            addView(pinnedSwitch)
            autoSwitch = Switch(this@VoiceLexiconActivity).apply { text = "允许置顶同音字纠正（保守，默认关闭）"; textSize = 14f; setTextColor(palette.panelText); isChecked = false }
            addView(autoSwitch)
            addView(TextView(this@VoiceLexiconActivity).apply {
                text = "提示：自动同音不做语义猜测；同音误伤通用词的风险由你为该条目开启授权。数字、金额、英文和普通输入不受影响。"
                textSize = 12f; setTextColor(palette.panelSecondary); setPadding(0, dp(6), 0, dp(8)); setLineSpacing(dp(2).toFloat(), 1f)
            })
            status = TextView(this@VoiceLexiconActivity).apply { textSize = 13f; setTextColor(palette.panelSecondary); setPadding(dp(2), dp(4), dp(2), dp(8)) }
            addView(status)
            saveButton = primaryButton("添加到词典")
            saveButton.setOnClickListener { submitEntry() }
            addView(saveButton)
        })
        content.addView(TextView(this).apply {
            text = "本地加密词典"; textSize = 17f; typeface = Typeface.DEFAULT_BOLD; setTextColor(palette.panelText); setPadding(dp(4), dp(20), dp(2), dp(4))
        })
        listTitle = TextView(this).apply { textSize = 13f; setTextColor(palette.panelSecondary); setPadding(dp(4), 0, dp(4), dp(8)) }
        content.addView(listTitle)
        listHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(listHost)
        content.addView(TextView(this).apply {
            text = "隐私：词典正文经 Android Keystore 内的 AES-256-GCM 密钥加密保存；传给语音进程的上下文只在内存，不写日志、不上传。卸载或清除应用数据会删除词典。"
            textSize = 12f; setTextColor(palette.panelSecondary); setPadding(dp(4), dp(16), dp(4), 0); setLineSpacing(dp(2).toFloat(), 1f)
        })
        setContentView(scroll)
        scroll.applySystemBarInsets()
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(16), dp(18), dp(16))
        background = GradientDrawable().apply { cornerRadius = dp(22).toFloat(); setColor(palette.panelCard); setStroke(dp(1), palette.panelCardStroke) }
    }

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text; textSize = 12.5f; setTextColor(palette.panelSecondary); setPadding(dp(2), dp(12), dp(2), dp(5))
    }

    private fun input(hint: String, multiline: Boolean): EditText = EditText(this).apply {
        this.hint = hint; textSize = 15f; setTextColor(palette.panelText); setHintTextColor(palette.panelSecondary)
        background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(palette.panelPressed); setStroke(dp(1), palette.panelDivider) }
        setPadding(dp(14), dp(10), dp(14), dp(10)); inputType = InputType.TYPE_CLASS_TEXT or (if (multiline) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0); isSingleLine = !multiline
    }

    private fun primaryButton(label: String): TextView = TextView(this).apply {
        text = label; textSize = 15f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; includeFontPadding = false; setTextColor(palette.primaryButtonText)
        background = GradientDrawable().apply { cornerRadius = dp(15).toFloat(); setColor(palette.primaryButtonBg) }
        isClickable = true; isFocusable = true
        setPadding(dp(10), dp(12), dp(10), dp(12))
    }

    private fun submitEntry() {
        val canonical = canonicalInput.text.toString().trim()
        if (canonical.isEmpty() || canonical.codePointCount(0, canonical.length) !in 1..32 || canonical.any { it.isISOControl() || it == '\n' }) {
            report("正确写法需为 1–32 个字符且不能含控制字符或换行", true); return
        }
        val aliases = aliasesInput.text.toString().split('，', ',', '；', ';').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (aliases.size > 16 || aliases.any { it.codePointCount(0, it.length) !in 1..32 || it.any { c -> c.isISOControl() || c == '\n' } }) {
            report("别名最多 16 个，每个 1–32 字符且不含换行", true); return
        }
        if (aliases.any { it == canonical }) { report("别名不能与正确写法相同（无需重复登记）", true); return }
        val category = categoryInput.text.toString().trim().take(16).ifBlank { "常用" }
        val pinned = pinnedSwitch.isChecked
        val auto = autoSwitch.isChecked
        if (auto && !pinned) { report("自动同音纠正仅对置顶条目开放，请先开启置顶或关闭自动同音", true); return }
        val old = editingId?.let { id -> entries.firstOrNull { it.id == id } }
        val entry = old?.copy(canonical = canonical, aliases = aliases, category = category, weight = if (pinned) 5 else 3, autoHomophone = auto)
            ?: VoiceLexiconEntry(UUID.randomUUID().toString(), canonical, aliases, category = category, weight = if (pinned) 5 else 3, autoHomophone = auto)
        if (!VoiceLexiconStore.upsert(this, entry)) { report("词典加密保存失败，未修改", true); return }
        entries = VoiceLexiconStore.load(this).toMutableList()
        resetForm()
        renderList()
        report(if (old == null) "已加密保存：$canonical" else "已更新：$canonical", false)
        scroll.post { scroll.smoothScrollTo(0, 0) }
    }

    private fun resetForm() {
        editingId = null; canonicalInput.setText(""); aliasesInput.setText(""); categoryInput.setText("")
        pinnedSwitch.isChecked = true; autoSwitch.isChecked = false
        formTitle.text = "添加词典条目"; saveButton.text = "添加到词典"
    }

    private fun renderList() {
        listHost.removeAllViews()
        val sorted = entries.sortedWith(compareByDescending<VoiceLexiconEntry> { it.enabled }.thenByDescending { it.weight }.thenByDescending { it.lastUsedAt })
        listTitle.text = "共 ${entries.size} 条 · 已启用 ${entries.count { it.enabled }} 条（置顶优先，最多3条进入标题偏置）"
        if (sorted.isEmpty()) {
            listHost.addView(TextView(this).apply { text = "还没有词条。先添加联系人姓名、地名或容易听错的术语。"; textSize = 13f; setTextColor(palette.panelSecondary); setPadding(dp(4), dp(8), dp(4), dp(8)) })
            return
        }
        for (entry in sorted) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(11), dp(14), dp(10))
                background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(palette.panelPressed); setStroke(dp(1), palette.panelDivider) }
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(7) }
            }
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isClickable = true; setOnClickListener { loadForEdit(entry) } }
            head.addView(TextView(this).apply {
                text = buildString { append(entry.canonical); if (entry.weight >= 5) append("  [置顶]"); if (entry.autoHomophone) append("  [同音]") }
                textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setTextColor(palette.panelText)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val enabledSwitch = Switch(this).apply { isChecked = entry.enabled; contentDescription = "启用 ${entry.canonical}" }
            enabledSwitch.setOnCheckedChangeListener { _, checked ->
                val updated = entries.map { if (it.id == entry.id) it.copy(enabled = checked) else it }
                if (VoiceLexiconStore.save(this@VoiceLexiconActivity, updated)) { entries = updated.toMutableList(); renderList(); report(if (checked) "已启用 ${entry.canonical}" else "已停用 ${entry.canonical}", false) }
                else report("保存失败，启用状态未改变", true)
            }
            head.addView(enabledSwitch)
            row.addView(head)
            row.addView(TextView(this).apply {
                text = "别名：" + (entry.aliases.takeIf { it.isNotEmpty() }?.joinToString(" / ") ?: "无") + "  · 类别：" + entry.category
                textSize = 12.5f; setTextColor(palette.panelSecondary); setPadding(0, dp(4), 0, dp(7))
            })
            val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
            actions.addView(TextView(this).apply { text = "编辑"; textSize = 13f; setTextColor(palette.accentText); setPadding(dp(8), dp(5), dp(8), dp(5)); setOnClickListener { loadForEdit(entry) } })
            actions.addView(TextView(this).apply {
                text = "删除"; textSize = 13f; setTextColor(palette.danger); setPadding(dp(14), dp(5), dp(8), dp(5))
                setOnClickListener {
                    val updated = entries.filterNot { it.id == entry.id }
                    if (VoiceLexiconStore.save(this@VoiceLexiconActivity, updated)) {
                        entries = updated.toMutableList(); if (editingId == entry.id) resetForm(); renderList(); report("已删除 ${entry.canonical}", false)
                    } else report("保存失败，未删除", true)
                }
            })
            row.addView(actions)
            listHost.addView(row)
        }
    }

    private fun loadForEdit(entry: VoiceLexiconEntry) {
        editingId = entry.id; canonicalInput.setText(entry.canonical); aliasesInput.setText(entry.aliases.joinToString("，")); categoryInput.setText(entry.category)
        pinnedSwitch.isChecked = entry.weight >= 5; autoSwitch.isChecked = entry.autoHomophone
        formTitle.text = "编辑词典条目"; saveButton.text = "保存修改"
        scroll.post { scroll.smoothScrollTo(0, 0) }
        Toast.makeText(this, "已载入上方表单，可修改后保存", Toast.LENGTH_SHORT).show()
    }

    private fun report(message: String, error: Boolean) {
        status.text = message; status.setTextColor(if (error) palette.danger else palette.success)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
