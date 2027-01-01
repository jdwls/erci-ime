package com.erci.ime.ui.settings

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.erci.engine.PinyinTypoCorrector
import com.erci.ime.R
import com.erci.ime.feedback.Haptics
import com.erci.ime.ui.FuzzyPinyinSettings
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository

/** M36 模糊拼音设置页：声母6项、韵母3项，原生开关即时持久化并控制纠错规则。 */
class FuzzyPinyinActivity : Activity() {
    private lateinit var palette: ThemePalette

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        palette = ThemeRepository.current(this)
        applyWindow()
        render()
    }

    private fun applyWindow() {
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
    }

    private fun render() {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(32))
        }
        scroll.addView(content, android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT))

        // 顶栏：左侧圆形玻璃返回，中间标题，右侧等宽留白保持标题居中。
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(58) }
        val back = TextView(this).apply {
            text = "‹"; textSize = 34f; includeFontPadding = false
            gravity = Gravity.CENTER; setTextColor(palette.panelText)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(palette.panelCard)
                setStroke(dp(1), palette.panelCardStroke); elevation = dp(2).toFloat()
            }
            contentDescription = getString(R.string.settings_back)
            setOnClickListener { finish() }
        }
        bar.addView(back, LinearLayout.LayoutParams(dp(44), dp(44)))
        bar.addView(TextView(this).apply {
            text = getString(R.string.fuzzy_pinyin_title); textSize = 21f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD); gravity = Gravity.CENTER
            includeFontPadding = false; setTextColor(palette.panelText)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(View(this), LinearLayout.LayoutParams(dp(44), dp(44)))
        content.addView(bar)

        content.addView(TextView(this).apply {
            text = getString(R.string.settings_fuzzy_desc); textSize = 13f
            setTextColor(palette.panelSecondary); setLineSpacing(dp(3f), 1f); setPadding(dp(4), dp(10), dp(4), dp(2))
        })

        addGroup(content, R.string.fuzzy_initial, PinyinTypoCorrector.FuzzyGroup.INITIAL)
        addGroup(content, R.string.fuzzy_final, PinyinTypoCorrector.FuzzyGroup.FINAL)

        // 底部两个轻量文字操作：全部开启 / 恢复默认；状态即时重绘，不改规则集合。
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        actions.addView(actionChip(getString(R.string.fuzzy_reset)) {
            FuzzyPinyinSettings.reset(this)
            render()
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(8) })
        content.addView(actions, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(18) })
        setContentView(scroll)
        // 独立页同样处于 Android 15+ edge-to-edge 窗口，避免返回键/标题进入状态栏和挖孔。
        scroll.applySystemBarInsets()
    }

    private fun addGroup(parent: LinearLayout, titleRes: Int, group: PinyinTypoCorrector.FuzzyGroup) {
        parent.addView(TextView(this).apply {
            text = getString(titleRes); textSize = 13f
            typeface = Typeface.DEFAULT_BOLD; setTextColor(palette.panelSecondary)
            includeFontPadding = false; setPadding(dp(6), dp(22), 0, dp(10))
        })
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat(); setColor(palette.panelCard); setStroke(dp(1), palette.panelCardStroke)
            }
        }
        val rules = PinyinTypoCorrector.FUZZY_RULES.filter { it.group == group }
        rules.forEachIndexed { index, rule ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(64); setPadding(dp(20), 0, dp(16), 0)
                isClickable = true; isFocusable = true
            }
            row.addView(TextView(this).apply {
                text = rule.display; textSize = 18f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(palette.panelText); includeFontPadding = false
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val toggle = Switch(this).apply {
                showText = false
                thumbTintList = ColorStateList.valueOf(Color.WHITE)
                val off = Color.argb(70, Color.red(palette.panelSecondary), Color.green(palette.panelSecondary), Color.blue(palette.panelSecondary))
                trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(palette.primaryButtonBg, off))
                isChecked = FuzzyPinyinSettings.isEnabled(this@FuzzyPinyinActivity, rule.id)
                contentDescription = getFuzzyDescription(rule)
                setOnCheckedChangeListener { button, checked ->
                    FuzzyPinyinSettings.setEnabled(this@FuzzyPinyinActivity, rule.id, checked)
                    button.contentDescription = getFuzzyDescription(rule)
                    Haptics.tap(this@FuzzyPinyinActivity)
                }
            }
            row.contentDescription = getFuzzyDescription(rule)
            row.setOnClickListener { toggle.toggle() }
            row.addView(toggle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)))
            card.addView(row)
            if (index != rules.lastIndex) card.addView(View(this).apply { setBackgroundColor(palette.panelDivider) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply { marginStart = dp(20); marginEnd = dp(12) })
        }
        parent.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun getFuzzyDescription(rule: PinyinTypoCorrector.FuzzyRule): String =
        rule.display + "，" + getString(if (FuzzyPinyinSettings.isEnabled(this, rule.id)) R.string.fuzzy_state_on else R.string.fuzzy_state_off)

    private fun actionChip(text: String, action: () -> Unit): TextView = TextView(this).apply {
        this.text = text; textSize = 13f; gravity = Gravity.CENTER; includeFontPadding = false
        setTextColor(palette.accentText); typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(16), 0, dp(16), 0)
        background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(palette.pinnedBg); setStroke(dp(1), palette.panelCardStroke) }
        isClickable = true; isFocusable = true
        setOnClickListener { Haptics.tap(this@FuzzyPinyinActivity); action() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
