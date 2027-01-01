package com.erci.ime.ui.settings

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.erci.ime.R
import com.erci.ime.memory.MemoryRecord
import com.erci.ime.memory.MemoryVault
import com.erci.ime.memory.UserWordStore
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository

/** M38 本地记忆管理：主题化卡片、高频词及真实次数、加密记录、改名/逐条删除/清空。 */
class MemoryManagerActivity : Activity() {
    private val vault by lazy { MemoryVault(this) }
    private val words by lazy { UserWordStore(this) }
    private lateinit var palette: ThemePalette
    private lateinit var list: LinearLayout
    private var selectedTab = 0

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
            window.decorView.systemUiVisibility = if (palette.isDark) 0 else
                (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR)
        }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(6)); minimumHeight = dp(58)
        }
        bar.addView(TextView(this).apply {
            text = "‹"; textSize = 34f; includeFontPadding = false; gravity = Gravity.CENTER; setTextColor(palette.panelText)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(palette.panelCard); setStroke(dp(1), palette.panelCardStroke) }
            contentDescription = getString(R.string.settings_back); setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        bar.addView(TextView(this).apply {
            text = getString(R.string.memory_manager_title); textSize = 21f; includeFontPadding = false
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD); gravity = Gravity.CENTER; setTextColor(palette.panelText)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(View(this), LinearLayout.LayoutParams(dp(44), dp(44)))
        root.addView(bar)
        val scroll = ScrollView(this).apply { isFillViewport = true; overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(4), dp(18), dp(30)) }
        scroll.addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        // 独立记忆管理页：给根布局留出状态栏、挖孔、导航栏和手势条安全区。
        root.applySystemBarInsets()
        render()
    }

    override fun onResume() {
        super.onResume()
        if (::list.isInitialized) render()
    }

    private fun render() {
        list.removeAllViews()
        list.addView(TextView(this).apply {
            text = getString(R.string.memory_manager_desc); textSize = 13.5f; setTextColor(palette.panelSecondary)
            setLineSpacing(dpF(3f), 1f)
        })
        val records = vault.load().reversed()
        val learned = words.rankedWords(100)
        // M39：按用户截图拆为“高频词”和“记忆库”两个独立界面，以分段胶囊切换。
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(16), 0, dp(4)) }
        for (i in 0..1) {
            val active = selectedTab == i
            tabs.addView(TextView(this).apply {
                text = if (i == 0) "高频词  ${words.size()}" else "记忆库  ${records.size}"
                textSize = 15f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; includeFontPadding = false
                setTextColor(if (active) Color.WHITE else palette.panelSecondary)
                background = GradientDrawable().apply { cornerRadius = dpF(19f); setColor(if (active) palette.primaryButtonBg else palette.panelCard); setStroke(dp(1), palette.panelCardStroke) }
                setOnClickListener { selectedTab = i; render() }
                contentDescription = if (i == 0) "高频词界面" else "记忆库界面"
            }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { if (i == 1) marginStart = dp(8) })
        }
        list.addView(tabs, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        if (selectedTab == 0) {
            list.addView(statCard(words.size().toString(), "已学词语").apply { setPadding(dp(18), dp(16), dp(18), dp(16)) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
            section("已学高频词", "按实际选择次数从高到低排列" + if (words.size() > 100) " · 显示前100个" else "")
            list.addView(card(buildLearned(learned), dp(0)))
            list.addView(softButton(getString(R.string.memory_clear_words), palette.accentText, palette.pinnedBg) {
                words.clear(); Toast.makeText(this, R.string.memory_done, Toast.LENGTH_SHORT).show(); render()
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(24) })
        } else {
            list.addView(statCard(records.size.toString(), "加密记录").apply { setPadding(dp(18), dp(16), dp(18), dp(16)) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
            section("加密保存的记录", "输入号码中的连续片段或备注关键词，可直接在键盘顶部召回完整内容")
            if (records.isEmpty()) {
                list.addView(TextView(this).apply {
                    text = getString(R.string.memory_empty); textSize = 14f; setTextColor(palette.panelSecondary)
                    setPadding(dp(18), dp(20), dp(18), dp(20)); setLineSpacing(dpF(3f), 1f)
                    background = surface(palette.panelCard, 18f, palette.panelCardStroke)
                })
            } else {
                records.forEachIndexed { i, r -> list.addView(recordCard(r), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = if (i == 0) 0 else dp(10) }) }
            }
            list.addView(softButton(getString(R.string.memory_clear_all), palette.voiceActionText, palette.voiceActionBg) { confirmClear() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(24) })
        }
    }

    private fun statCard(value: String, label: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(18), 0, dp(14), 0)
        background = surface(palette.pinnedBg, 18f, palette.panelCardStroke)
        addView(TextView(this@MemoryManagerActivity).apply { text = value; textSize = 26f; typeface = Typeface.DEFAULT_BOLD; setTextColor(palette.accentText); includeFontPadding = false })
        addView(TextView(this@MemoryManagerActivity).apply { text = label; textSize = 12f; setTextColor(palette.panelSecondary); setPadding(0, dp(5), 0, 0); includeFontPadding = false })
    }

    private fun section(title: String, subtitle: String) {
        list.addView(TextView(this).apply {
            text = title; textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setTextColor(palette.panelText)
            includeFontPadding = false; setPadding(dp(4), dp(24), dp(4), 0)
        })
        list.addView(TextView(this).apply {
            text = subtitle; textSize = 12f; setTextColor(palette.panelSecondary); includeFontPadding = false
            setPadding(dp(4), dp(6), dp(4), dp(10))
        })
    }

    private fun card(content: View, bottomMargin: Int): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = surface(palette.panelCard, 20f, palette.panelCardStroke)
        addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { this.bottomMargin = bottomMargin }
    }

    /** 可滚动地展示已学词及次数；空态不显示虚构计数。 */
    private fun buildLearned(learned: List<UserWordStore.WordUsage>): View {
        if (learned.isEmpty()) return TextView(this).apply {
            text = "还没有学过的中文词。主动点选中文候选后，这里会记录该词及累计使用次数，并用于候选置顶。"
            textSize = 14f; setTextColor(palette.panelSecondary); setPadding(dp(18), dp(20), dp(18), dp(20)); setLineSpacing(dpF(3f), 1f)
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        learned.forEachIndexed { index, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48); setPadding(dp(16), 0, dp(14), 0)
            }
            row.addView(TextView(this).apply {
                text = (index + 1).toString(); textSize = 12f; gravity = Gravity.CENTER; includeFontPadding = false
                setTextColor(palette.accentText); background = surface(palette.pinnedBg, 10f, palette.pinnedBg)
            }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(12) })
            row.addView(TextView(this).apply {
                text = item.word; textSize = 17f; setTextColor(palette.panelText)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(this).apply {
                text = "使用 ${item.count} 次"; textSize = 12f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; includeFontPadding = false
                setTextColor(palette.accentText); setPadding(dp(10), 0, dp(10), 0)
                background = GradientDrawable().apply { cornerRadius = dpF(12f); setColor(palette.pinnedBg) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26)))
            box.addView(row)
            if (index != learned.lastIndex) box.addView(View(this).apply { setBackgroundColor(palette.panelDivider) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { marginStart = dp(56); marginEnd = dp(14) })
        }
        return box
    }

    private fun recordCard(r: MemoryRecord): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(12), dp(12))
        background = surface(palette.panelCard, 20f, palette.panelCardStroke)
        val top = LinearLayout(this@MemoryManagerActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(TextView(this@MemoryManagerActivity).apply {
            text = r.label; textSize = 17f; typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(palette.panelText); includeFontPadding = false
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(TextView(this@MemoryManagerActivity).apply {
            text = MemoryVault.kindName(r.kind); textSize = 11f; gravity = Gravity.CENTER; includeFontPadding = false
            setTextColor(palette.accentText); setPadding(dp(9), 0, dp(9), 0)
            background = GradientDrawable().apply { cornerRadius = dpF(11f); setColor(palette.pinnedBg) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(24)).apply { marginEnd = dp(6) })
        addView(top)
        addView(TextView(this@MemoryManagerActivity).apply {
            text = masked(r); textSize = 19f; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(palette.panelText); includeFontPadding = false; setPadding(0, dp(11), 0, dp(10))
        })
        val actions = LinearLayout(this@MemoryManagerActivity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        actions.addView(smallAction(getString(R.string.memory_edit), palette.accentText, palette.pinnedBg) { rename(r) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)))
        actions.addView(smallAction(getString(R.string.memory_delete), palette.voiceActionText, palette.voiceActionBg) { vault.delete(r.id); render() },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)).apply { marginStart = dp(8) })
        addView(actions)
    }

    private fun masked(r: MemoryRecord): String {
        val v = r.value
        return when (r.kind) {
            "password" -> "••••••••"
            "phone", "landline" -> "•••• •••• " + v.takeLast(4)
            "id" -> v.take(3) + "••••••••••••" + v.takeLast(2)
            else -> if (v.length <= 4) "••••" else v.take(2) + "••••••" + v.takeLast(2)
        }
    }

    private fun rename(r: MemoryRecord) {
        val edit = EditText(this).apply { setText(r.label); setSelection(text.length); hint = getString(R.string.memory_label_hint); setTextColor(palette.panelText) }
        AlertDialog.Builder(this).setTitle(R.string.memory_rename_title).setView(edit)
            .setPositiveButton(R.string.memory_save) { _, _ -> vault.rename(r.id, edit.text.toString().trim()); render() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun confirmClear() {
        AlertDialog.Builder(this).setTitle(R.string.memory_clear_all).setMessage(R.string.memory_clear_confirm)
            .setPositiveButton(R.string.memory_delete) { _, _ -> vault.clear(); render() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun smallAction(label: String, color: Int, bg: Int, click: () -> Unit): TextView = TextView(this).apply {
        text = label; textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; includeFontPadding = false
        setTextColor(color); setPadding(dp(14), 0, dp(14), 0); setOnClickListener { click() }
        background = GradientDrawable().apply { cornerRadius = dpF(16f); setColor(bg) }
    }

    private fun softButton(label: String, color: Int, bg: Int, click: () -> Unit): TextView = TextView(this).apply {
        text = label; textSize = 14f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; includeFontPadding = false
        setTextColor(color); setOnClickListener { click() }
        background = surface(bg, 16f, palette.panelCardStroke)
    }

    private fun surface(color: Int, radiusDp: Float, stroke: Int): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dpF(radiusDp); setColor(color); setStroke(dp(1), stroke)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * resources.displayMetrics.density
}
