package com.erci.ime.ui.settings

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.net.Uri
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.erci.asr.AsrConfig
import com.erci.engine.Lexicon
import com.erci.ime.R
import com.erci.ime.ai.AiSettings
import com.erci.ime.feedback.Haptics
import com.erci.ime.ui.voice.ContextModelManager
import com.erci.ime.ui.voice.PersonalContextStore
import com.erci.ime.ui.theme.ThemeMode
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository
import java.io.File
import java.util.Locale

/**
 * 设置页（M5）：应用的 LAUNCHER 入口，也可从输入法候选栏的设置齿轮进入。
 *
 * 只放**真实存在**的内容，不摆设开关：
 *  - 应用名 + 版本（运行时读取 PackageManager 的 versionName，不手写死值）；
 *  - 主题：跟随系统 / 纸墨 / 夜墨 / 青瓷 四项单选，点选即写入 ThemeRepository（SharedPreferences
 *    `erci_theme` / 键 `theme`），当前页面与已挂载的键盘视图在 300ms 内同步换肤；
 *  - 输入法：跳系统 ACTION_INPUT_METHOD_SETTINGS、调系统输入法选择器；
 *  - 关于：一句话定位 + 签名占位（关于区唯一落点，右对齐 14sp）。
 *
 * 全部经典 View 编程式构建（不引入 AndroidX/Compose），颜色只读 ThemePalette，320dp 窄屏可滚动不溢出。
 * 主题变化时整页重建（通过 ThemeRepository.Listener），回调在主线程触发，切换后单选状态即当前模式。
 */
class SettingsActivity : Activity() {

    private var renderedPalette: ThemePalette? = null

    private val themeListener = ThemeRepository.Listener { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ThemeRepository.ensure(applicationContext)
        render()
    }

    override fun onStart() {
        super.onStart()
        ThemeRepository.addListener(themeListener)
        // 返回本页时若主题在别处被改动过（同一进程），补一次渲染。
        if (ThemeRepository.current() != renderedPalette) render()
    }

    override fun onStop() {
        ThemeRepository.removeListener(themeListener)
        super.onStop()
    }

    // ------------------------------------------------------------ 渲染

    private fun render() {
        val palette = ThemeRepository.current()
        renderedPalette = palette
        applyWindowColors(palette)

        val scroll = ScrollView(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(palette.panelBg, palette.panelHeader, palette.panelBg),
            )
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        // 首页与各二级页共用此根布局；统一应用状态栏/挖孔/导航栏安全区。
        scroll.applySystemBarInsets()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f).toInt(), dp(4f).toInt(), dp(16f).toInt(), dp(32f).toInt())
        }
        scroll.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        content.addView(buildTopBar(palette))
        // M38：三个长内容由设置主页迁入独立二级页面；复用同一套真实构建逻辑与主题热更新。
        when (intent.getStringExtra(EXTRA_PAGE)) {
            PAGE_LEXICON -> {
                content.addView(buildLexiconPreviewCard(palette), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10f).toInt() })
                showRoot(scroll); return
            }
            PAGE_VOICE -> {
                content.addView(buildVoiceModelCard(palette), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10f).toInt() })
                content.addView(buildContextModelCard(palette), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10f).toInt() })
                showRoot(scroll); return
            }
            PAGE_AI -> {
                content.addView(buildAiSettings(palette), LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10f).toInt() })
                showRoot(scroll); return
            }
        }
        content.addView(buildHeroCard(palette))

        content.addView(sectionHeader(palette, R.string.settings_section_theme))
        content.addView(buildThemePicker(palette))

        content.addView(sectionHeader(palette, R.string.settings_section_haptics))
        content.addView(buildHapticToggle(palette))

        content.addView(sectionHeader(palette, R.string.settings_section_input))
        content.addView(
            buildActionGroup(
                palette,
                R.string.settings_ime_system,
                R.string.settings_ime_system_desc,
            ) { openSystemImeSettings() },
        )
        val switchRow = buildActionGroup(
            palette,
            R.string.settings_ime_switch,
            R.string.settings_ime_switch_desc,
        ) { showImePicker() }
        content.addView(
            switchRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8f).toInt() },
        )
        content.addView(
            buildActionGroup(palette, R.string.settings_fuzzy_title, R.string.settings_fuzzy_desc) {
                startActivity(Intent(this, FuzzyPinyinActivity::class.java))
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8f).toInt() },
        )

        content.addView(
            buildActionGroup(palette, R.string.settings_voice_dictionary_title, R.string.settings_voice_dictionary_desc) {
                startActivity(Intent(this, com.erci.ime.ui.voice.VoiceLexiconActivity::class.java))
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f).toInt() },
        )

        content.addView(
            buildActionGroup(palette, R.string.settings_account_link_title, R.string.settings_account_link_desc) {
                startActivity(Intent(this, com.erci.ime.ui.link.AccountLinkActivity::class.java))
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f).toInt() },
        )

        content.addView(sectionHeader(palette, R.string.settings_section_memory))
        content.addView(buildActionGroup(palette, R.string.settings_memory_title, R.string.settings_memory_desc) {
            startActivity(Intent(this, MemoryManagerActivity::class.java))
        })
        content.addView(sectionHeader(palette, R.string.settings_section_lexicon))
        content.addView(buildActionGroup(palette, R.string.settings_lexicon_title, R.string.settings_lexicon_entry_desc) { openSettingsPage(PAGE_LEXICON) })

        content.addView(sectionHeader(palette, R.string.settings_section_voice_model))
        content.addView(buildActionGroup(palette, R.string.settings_section_voice_model, R.string.settings_voice_model_entry_desc) { openSettingsPage(PAGE_VOICE) })

        content.addView(sectionHeader(palette, R.string.settings_section_ai))
        content.addView(buildActionGroup(palette, R.string.settings_section_ai, R.string.settings_ai_entry_desc) { openSettingsPage(PAGE_AI) })

        content.addView(sectionHeader(palette, R.string.settings_section_about))
        content.addView(buildAboutCard(palette))

        showRoot(scroll)
    }

    private fun showRoot(scroll: ScrollView) {
        setContentView(scroll)
        scroll.requestApplyInsets()
    }

    private fun applyWindowColors(palette: ThemePalette) {
        window.setBackgroundDrawable(ColorDrawable(palette.panelBg))
        @Suppress("DEPRECATION")
        run {
            window.statusBarColor = palette.statusBar
            window.navigationBarColor = palette.navigationBar
            // 浅色主题用深色图标（MODEL 不透明），深色主题用浅色图标。
            val lightBars = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            window.decorView.systemUiVisibility = if (palette.isDark) 0 else lightBars
        }
    }

    // ------------------------------------------------------------ 顶栏

    /** M18 首页快捷设置卡：键盘整体瘦身/放大，一键生效并持久化。 */
    private fun buildKeyboardSizeCard(palette: ThemePalette): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f).toInt(), dp(12f).toInt(), dp(14f).toInt(), dp(10f).toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(16f); setColor(palette.panelCard); setStroke(dp(1f).toInt(), 0x22FFFFFF)
            }
        }
        card.addView(TextView(this).apply {
            text = getString(R.string.settings_size_title); textSize = 16f; setTextColor(palette.panelText)
        })
        card.addView(TextView(this).apply {
            text = getString(R.string.settings_size_desc); textSize = 12f; setTextColor(palette.panelSecondary)
            setPadding(0, dp(3f).toInt(), 0, dp(8f).toInt())
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val labels = listOf(R.string.settings_size_small, R.string.settings_size_normal, R.string.settings_size_large, R.string.settings_size_huge)
        fun render() {
            row.removeAllViews()
            val current = com.erci.ime.ui.KeyboardSizeStore.percent(this)
            com.erci.ime.ui.KeyboardSizeStore.OPTIONS.forEachIndexed { i, value ->
                val selected = value == current
                row.addView(Button(this).apply {
                    text = getString(labels[i]); textSize = 12f; isAllCaps = false
                    setTextColor(if (selected) palette.accentText else palette.panelText)
                    background = android.graphics.drawable.GradientDrawable().apply {
                        cornerRadius = dp(12f); setColor(if (selected) palette.accent else palette.panelPressed)
                    }
                    setOnClickListener {
                        com.erci.ime.ui.KeyboardSizeStore.set(this@SettingsActivity, value)
                        render()
                    }
                }, LinearLayout.LayoutParams(0, dp(46f).toInt(), 1f).apply { marginEnd = dp(5f).toInt() })
            }
        }
        render()
        card.addView(row)
        return card
    }

    private fun buildTopBar(palette: ThemePalette): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48f).toInt()
        }
        val back = TextView(this).apply {
            text = getString(R.string.settings_back_glyph)
            textSize = 22f
            setTextColor(palette.panelText)
            gravity = Gravity.CENTER
            minWidth = dp(44f).toInt()
            minHeight = dp(44f).toInt()
            setPadding(dp(8f).toInt(), 0, dp(8f).toInt(), 0)
            isClickable = true
            isFocusable = true
            contentDescription = getString(R.string.settings_back)
            background = rippleBackground(palette, circle = true)
            setOnClickListener { finish() }
        }
        bar.addView(back, LinearLayout.LayoutParams(dp(48f).toInt(), dp(44f).toInt()))
        val detailTitle = when (intent.getStringExtra(EXTRA_PAGE)) {
            PAGE_LEXICON -> R.string.settings_lexicon_title
            PAGE_VOICE -> R.string.settings_section_voice_model
            PAGE_AI -> R.string.settings_section_ai
            else -> R.string.settings_title
        }
        val title = TextView(this).apply {
            text = getString(detailTitle)
            textSize = 18f
            setTextColor(palette.panelText)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
        }
        bar.addView(
            title,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(4f).toInt() },
        )
        return bar
    }

    // ------------------------------------------------------------ 卡片

    /** M35：品牌主视觉从重复标题卡改为可自适应主题色的渐变横幅，版本改为白色描边胶囊。 */
    private fun buildHeroCard(palette: ThemePalette): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16f).toInt(), dp(18f).toInt(), dp(16f).toInt(), dp(18f).toInt())
            elevation = dp(2f)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(palette.primaryButtonBg, darken(palette.primaryButtonBg, 0.28f)),
            ).apply { cornerRadius = dp(22f) }
            contentDescription = getString(R.string.app_name) + "，" + getString(R.string.settings_version_format, versionName())
        }
        val mark = TextView(this).apply {
            text = "二"
            textSize = 25f
            setTextColor(android.graphics.Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE; cornerRadius = dp(17f)
                setColor(android.graphics.Color.argb(42, 255, 255, 255))
                setStroke(dp(1f).toInt(), android.graphics.Color.argb(76, 255, 255, 255))
            }
        }
        card.addView(mark, LinearLayout.LayoutParams(dp(56f).toInt(), dp(56f).toInt()))
        val copy = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(TextView(this).apply {
            text = getString(R.string.app_name); textSize = 23f; setTextColor(android.graphics.Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD; includeFontPadding = false
        })
        titleRow.addView(TextView(this).apply {
            text = "v" + versionName(); textSize = 11f; setTextColor(android.graphics.Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; includeFontPadding = false
            setPadding(dp(8f).toInt(), 0, dp(8f).toInt(), 0)
            background = solidBackground(android.graphics.Color.argb(44, 255, 255, 255), 10f)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(23f).toInt()).apply { marginStart = dp(9f).toInt() })
        copy.addView(titleRow)
        copy.addView(TextView(this).apply {
            text = getString(R.string.settings_brand_tagline); textSize = 12.5f
            setTextColor(android.graphics.Color.argb(225, 255, 255, 255)); includeFontPadding = false
            setPadding(0, dp(7f).toInt(), 0, 0)
        })
        card.addView(copy, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(14f).toInt() })
        return card
    }

    /** M35：四个占满整行的主题单选改为同一卡片内的 2×2 实时配色预览。 */
    private fun buildThemePicker(palette: ThemePalette): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(7f).toInt(), dp(7f).toInt(), dp(7f).toInt(), dp(7f).toInt())
            background = surface(palette, palette.panelCard, 20f, palette.panelCardStroke)
        }
        val rows = ThemeMode.entries.chunked(2)
        rows.forEachIndexed { index, pair ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (mode in pair) row.addView(buildThemeTile(palette, mode), LinearLayout.LayoutParams(0, dp(112f).toInt(), 1f).apply {
                if (row.childCount > 0) marginStart = dp(4f).toInt()
            })
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = dp(4f).toInt() })
            card.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                if (index > 0) topMargin = dp(4f).toInt()
            })
        }
        return card
    }

    private fun buildThemeTile(palette: ThemePalette, mode: ThemeMode): View {
        val selected = ThemeRepository.mode() == mode
        val title = getString(themeTitleRes(mode))
        val desc = getString(themeDescRes(mode))
        val preview = ThemeRepository.resolve(mode, palette.isDark)
        val tile = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12f).toInt(), dp(11f).toInt(), dp(10f).toInt(), dp(12f).toInt())
            minimumHeight = dp(112f).toInt()
            background = surface(palette, if (selected) palette.pinnedBg else palette.panelCard, 15f,
                if (selected) palette.primaryButtonBg else palette.panelDivider, if (selected) 2f else 1f)
            isClickable = true; isFocusable = true
            contentDescription = title + "，" + desc + if (selected) "，" + getString(R.string.settings_selected) else ""
            setOnClickListener {
                if (ThemeRepository.mode() != mode) ThemeRepository.setMode(mode)
                // SYSTEM 与显式 PAPER 解析出的调色板可能相同，仓库不会通知；设置页自己刷新选中态。
                if (renderedPalette == ThemeRepository.current()) render()
            }
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val swatch = FrameLayout(this).apply {
            background = if (mode == ThemeMode.SYSTEM) GradientDrawable(GradientDrawable.Orientation.BL_TR,
                intArrayOf(ThemePalette.Paper.primaryButtonBg, ThemePalette.Night.panelBg, ThemePalette.Celadon.accent))
                .apply { cornerRadius = dp(12f) }
            else surface(preview, preview.panelBg, 12f, preview.panelCardStroke, 2f).let { outer ->
                // 用主题实际底色作预览，再叠一枚 accent 圆点表现按键/强调色。
                GradientDrawable().apply { cornerRadius = dp(12f); setColor(preview.panelBg); setStroke(dp(1.5f).toInt(), preview.panelDivider) }
            }
        }
        swatch.addView(View(this).apply { background = solidBackground(if (mode == ThemeMode.SYSTEM) ThemePalette.Paper.accent else preview.accent, 4f) },
            FrameLayout.LayoutParams(dp(12f).toInt(), dp(12f).toInt(), Gravity.CENTER))
        top.addView(swatch, LinearLayout.LayoutParams(dp(34f).toInt(), dp(25f).toInt()))
        val check = TextView(this).apply {
            text = if (selected) "✓" else "○"; textSize = if (selected) 12f else 13f
            gravity = Gravity.CENTER; includeFontPadding = false
            setTextColor(if (selected) android.graphics.Color.WHITE else palette.panelSecondary)
            background = if (selected) solidBackground(palette.primaryButtonBg, 10f) else null
        }
        top.addView(check, LinearLayout.LayoutParams(dp(22f).toInt(), dp(22f).toInt()).apply { marginStart = dp(6f).toInt() })
        val spacer = View(this); top.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))
        top.addView(TextView(this).apply {
            text = title; textSize = 14.5f; setTextColor(palette.panelText)
            typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT; includeFontPadding = false
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(5f).toInt() })
        tile.addView(top)
        tile.addView(TextView(this).apply {
            text = desc; textSize = 11.5f; setTextColor(palette.panelSecondary); includeFontPadding = false
            maxLines = 2; setPadding(0, dp(9f).toInt(), 0, 0)
        })
        return tile
    }

    private fun buildThemeRow(palette: ThemePalette, mode: ThemeMode): View {
        val selected = ThemeRepository.mode() == mode
        val titleRes = themeTitleRes(mode)
        val descRes = themeDescRes(mode)
        val title = getString(titleRes)
        val desc = getString(descRes)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(60f).toInt()
            setPadding(dp(14f).toInt(), dp(10f).toInt(), dp(8f).toInt(), dp(10f).toInt())
            background = rippleBackground(palette, circle = false)
            isClickable = true
            isFocusable = true
            contentDescription = buildString {
                append(title).append('，').append(desc)
                if (selected) append('，').append(getString(R.string.settings_selected))
            }
            setOnClickListener { ThemeRepository.setMode(mode) }
        }

        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(
            TextView(this).apply {
                text = title
                textSize = 15f
                setTextColor(palette.panelText)
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            },
        )
        texts.addView(
            TextView(this).apply {
                text = desc
                textSize = 12f
                setTextColor(palette.panelSecondary)
                setPadding(0, dp(2f).toInt(), 0, 0)
            },
        )
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        // 单选指示灯：仅展示状态，点击由整行承担；对无障碍隐藏（状态已写进整行 contentDescription）。
        val radio = RadioButton(this).apply {
            isChecked = selected
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            buttonTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(palette.accentText, palette.panelSecondary),
            )
        }
        row.addView(
            radio,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(8f).toInt() },
        )
        return row
    }

    /** M10 触感开关：整行可点，右侧胶囊展示当前状态；开启时轻震一次作为试听。 */
    private fun buildHapticToggle(palette: ThemePalette): View {
        val title = getString(R.string.settings_haptics_title)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(60f).toInt()
            setPadding(dp(14f).toInt(), dp(10f).toInt(), dp(12f).toInt(), dp(10f).toInt())
            background = rippleBackground(palette, circle = false, cornerDp = 14f)
            isClickable = true
            isFocusable = true
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(
            TextView(this).apply {
                text = title
                textSize = 15f
                setTextColor(palette.panelText)
            },
        )
        val desc = TextView(this).apply {
            textSize = 12f
            setTextColor(palette.panelSecondary)
            setPadding(0, dp(2f).toInt(), 0, 0)
        }
        texts.addView(desc)
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val state = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
            minWidth = dp(60f).toInt()
            setPadding(dp(10f).toInt(), 0, dp(10f).toInt(), 0)
        }
        row.addView(
            state,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30f).toInt())
                .apply { marginStart = dp(8f).toInt() },
        )
        fun paint(active: Boolean) {
            state.text = getString(if (active) R.string.settings_haptics_state_on else R.string.settings_haptics_state_off)
            state.setTextColor(if (active) palette.tabSelectedText else palette.panelSecondary)
            state.background = solidBackground(if (active) palette.tabSelectedBg else palette.panelPressed, 15f)
            desc.text = getString(if (active) R.string.settings_haptics_desc_on else R.string.settings_haptics_desc_off)
            row.contentDescription = getString(if (active) R.string.settings_haptics_a11y_on else R.string.settings_haptics_a11y_off)
        }
        paint(Haptics.isEnabled(this))
        row.setOnClickListener {
            val next = !Haptics.isEnabled(this)
            Haptics.setEnabled(this, next)
            if (next) Haptics.tap(this)
            paint(next)
        }
        return row
    }

    private fun buildActionGroup(
        palette: ThemePalette,
        titleRes: Int,
        descRes: Int,
        onClick: () -> Unit,
    ): View {
        val title = getString(titleRes)
        val desc = getString(descRes)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56f).toInt()
            setPadding(dp(16f).toInt(), dp(10f).toInt(), dp(12f).toInt(), dp(10f).toInt())
            background = rippleBackground(palette, circle = false, cornerDp = 14f)
            isClickable = true
            isFocusable = true
            contentDescription = "$title，$desc"
            setOnClickListener { onClick() }
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(
            TextView(this).apply {
                text = title
                textSize = 15f
                setTextColor(palette.panelText)
            },
        )
        texts.addView(
            TextView(this).apply {
                text = desc
                textSize = 12f
                setTextColor(palette.panelSecondary)
                setPadding(0, dp(2f).toInt(), 0, 0)
            },
        )
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(
            TextView(this).apply {
                text = getString(R.string.settings_chevron)
                textSize = 20f
                setTextColor(palette.panelSecondary)
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(dp(24f).toInt(), dp(24f).toInt()).apply { marginStart = dp(8f).toInt() },
        )
        return row
    }

    /**
     * M13：在中英文词库实际就绪前不编造数字。后台只读两个 ERCI 资产，读出条目数与真实前缀样例后
     * 回到主线程重建卡片；设置页不启动输入会话、不写任何偏好，安全域下也不受影响。
     */
    private fun buildLexiconPreviewCard(palette: ThemePalette): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = solidBackground(palette.panelCard, 14f)
            setPadding(dp(14f).toInt(), dp(12f).toInt(), dp(14f).toInt(), dp(14f).toInt())
        }
        card.addView(TextView(this).apply {
            text = getString(R.string.settings_lexicon_title)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.panelText)
        })
        card.addView(TextView(this).apply {
            text = getString(R.string.settings_lexicon_desc)
            textSize = 12f
            setTextColor(palette.panelSecondary)
            setLineSpacing(0f, 1.15f)
            setPadding(0, dp(3f).toInt(), 0, dp(8f).toInt())
        })
        val cached = lexiconPreviewCache
        if (cached == null) {
            card.addView(TextView(this).apply {
                text = getString(R.string.settings_lexicon_loading)
                textSize = 13f
                setTextColor(palette.panelSecondary)
            })
            startLexiconPreviewLoad()
        } else if (cached.failed) {
            card.addView(TextView(this).apply {
                text = getString(R.string.settings_lexicon_failed)
                textSize = 13f
                setTextColor(palette.warning)
            })
        } else {
            card.addView(TextView(this).apply {
                text = getString(
                    R.string.settings_lexicon_stats,
                    cached.zhSize.formatWithGrouping(),
                    cached.enSize.formatWithGrouping(),
                )
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(palette.accentText)
            })
            card.addView(TextView(this).apply {
                text = getString(R.string.settings_lexicon_zh_sample, cached.zhSample.joinToString("  "))
                textSize = 13f
                setTextColor(palette.panelText)
                setPadding(0, dp(6f).toInt(), 0, 0)
            })
            card.addView(TextView(this).apply {
                text = getString(R.string.settings_lexicon_en_sample, cached.enSample.joinToString("  "))
                textSize = 13f
                setTextColor(palette.panelText)
                setPadding(0, dp(4f).toInt(), 0, 0)
            })
        }
        return card
    }

    private fun startLexiconPreviewLoad() {
        synchronized(lexiconPreviewLock) {
            if (lexiconPreviewLoading || lexiconPreviewCache != null) return
            lexiconPreviewLoading = true
        }
        Thread({
            val loaded = try {
                val zh = assets.open("lexicon.bin").use { Lexicon.load(it) }
                val en = assets.open("english_lexicon.bin").use { Lexicon.load(it) }
                LexiconPreview(
                    zhSize = zh.size,
                    enSize = en.size,
                    zhSample = zh.lookup("zhongguo", 5).map { it.word },
                    enSample = en.lookup("comp", 5).map { it.word },
                )
            } catch (e: Exception) {
                LexiconPreview(0, 0, emptyList(), emptyList(), failed = true)
            }
            synchronized(lexiconPreviewLock) {
                lexiconPreviewCache = loaded
                lexiconPreviewLoading = false
            }
            runOnUiThread { if (!isFinishing && !isDestroyed) render() }
        }, "erci-settings-lexicon-preview").apply { isDaemon = true }.start()
    }

    private fun Int.formatWithGrouping(): String = String.format(Locale.US, "%,d", this)

    private data class LexiconPreview(
        val zhSize: Int,
        val enSize: Int,
        val zhSample: List<String>,
        val enSample: List<String>,
        val failed: Boolean = false,
    )

    /**
     * M12：只读展示语音识别实际使用的模型及本机文件状态。
     * :asr 与设置页同应用数据目录，但识别器只在 :asr 内存中实例化；这里不启动语音、不重算大文件哈希。
     */
    private fun buildVoiceModelCard(palette: ThemePalette): View {
        // 与 :asr 使用同一个应用私有偏好；默认 TinyASR，旧 Paraformer 仅作回退保留。
        val tinyActive = getSharedPreferences("erci_asr_engine", MODE_PRIVATE).getString("engine", "tinyasr") != "paraformer"
        if (tinyActive) return buildTinyVoiceModelCard(palette)
        val dir = File(filesDir, AsrConfig.MODEL_DIR)
        val model = File(dir, AsrConfig.MODEL_FILE)
        val tokens = File(dir, AsrConfig.TOKENS_FILE)
        val downloaded = model.isFile && model.length() > 0L && tokens.isFile && tokens.length() > 0L
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = solidBackground(palette.panelCard, 14f)
            setPadding(dp(14f).toInt(), dp(12f).toInt(), dp(14f).toInt(), dp(14f).toInt())
            contentDescription = getString(R.string.settings_section_voice_model) + "，" +
                getString(R.string.settings_voice_model_title) + "，" +
                getString(if (downloaded) R.string.settings_voice_model_ready else R.string.settings_voice_model_missing)
        }
        card.addView(TextView(this).apply {
            text = getString(R.string.settings_voice_model_title)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.panelText)
        })
        card.addView(TextView(this).apply {
            text = getString(R.string.settings_voice_model_version)
            textSize = 12f
            setTextColor(palette.panelSecondary)
            setPadding(0, dp(3f).toInt(), 0, dp(8f).toInt())
        })
        card.addView(TextView(this).apply {
            text = getString(if (downloaded) R.string.settings_voice_model_ready else R.string.settings_voice_model_missing)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(if (downloaded) palette.success else palette.warning)
        })
        if (downloaded) {
            card.addView(TextView(this).apply {
                text = getString(
                    R.string.settings_voice_model_size,
                    String.format(Locale.US, "%.1f", model.length() / 1048576.0),
                    String.format(Locale.US, "%.1f", tokens.length() / 1048576.0),
                )
                textSize = 12f
                setTextColor(palette.panelSecondary)
                setPadding(0, dp(3f).toInt(), 0, 0)
            })
        }
        card.addView(TextView(this).apply {
            text = getString(R.string.settings_voice_model_languages)
            textSize = 12f
            setTextColor(palette.panelSecondary)
            setLineSpacing(0f, 1.15f)
            setPadding(0, dp(7f).toInt(), 0, 0)
        })
        card.addView(TextView(this).apply {
            text = getString(R.string.settings_voice_model_vad)
            textSize = 12f
            setTextColor(palette.panelSecondary)
            setLineSpacing(0f, 1.15f)
            setPadding(0, dp(7f).toInt(), 0, 0)
        })
        return card
    }

    /** v0.1.68：如实显示 v0.1.67 起默认启用的 TinyASR 中文引擎及解压状态；不再把旧 Paraformer 当成当前模型。 */
    private fun buildTinyVoiceModelCard(palette: ThemePalette): View {
        val dir = File(filesDir, "models/tinyasr")
        val model = File(dir, "zh.tzf")
        val vad = File(dir, "silero_vad.onnx")
        // 与 TinyAsrEngine 的公开模型解包字节数一致，仅作只读本地文件检查，不加载模型、不录音。
        val modelReady = model.isFile && model.length() == 49_852_403L
        val vadReady = vad.isFile && vad.length() == 2_204_103L
        val ready = modelReady && vadReady
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = solidBackground(palette.panelCard, 14f)
            setPadding(dp(14f).toInt(), dp(12f).toInt(), dp(14f).toInt(), dp(14f).toInt())
            contentDescription = getString(R.string.settings_section_voice_model) + "，" +
                getString(R.string.settings_voice_model_tiny_title) + "，" +
                getString(if (ready) R.string.settings_voice_model_tiny_ready else R.string.settings_voice_model_tiny_unpacking)
        }
        card.addView(TextView(this).apply {
            text = getString(R.string.settings_voice_model_tiny_title); textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setTextColor(palette.panelText)
        })
        card.addView(TextView(this).apply {
            text = getString(R.string.settings_voice_model_tiny_version); textSize = 12f; setTextColor(palette.panelSecondary)
            setPadding(0, dp(3f).toInt(), 0, dp(8f).toInt())
        })
        card.addView(TextView(this).apply {
            text = getString(if (ready) R.string.settings_voice_model_tiny_ready else R.string.settings_voice_model_tiny_unpacking)
            textSize = 13f; typeface = Typeface.DEFAULT_BOLD; setTextColor(if (ready) palette.success else palette.warning)
        })
        if (ready) {
            card.addView(TextView(this).apply {
                text = getString(R.string.settings_voice_model_tiny_size,
                    String.format(Locale.US, "%.1f", model.length() / 1048576.0),
                    String.format(Locale.US, "%.1f", vad.length() / 1048576.0),
                    String.format(Locale.US, "%.1f", (model.length() + vad.length()) / 1048576.0))
                textSize = 12f; setTextColor(palette.panelSecondary); setPadding(0, dp(3f).toInt(), 0, 0)
            })
        }
        card.addView(TextView(this).apply {
            text = getString(R.string.settings_voice_model_tiny_languages); textSize = 12f; setTextColor(palette.panelSecondary)
            setLineSpacing(0f, 1.15f); setPadding(0, dp(7f).toInt(), 0, 0)
        })
        card.addView(TextView(this).apply {
            text = getString(R.string.settings_voice_model_tiny_vad); textSize = 12f; setTextColor(palette.panelSecondary)
            setLineSpacing(0f, 1.15f); setPadding(0, dp(7f).toInt(), 0, 0)
        })
        val oldModel = File(File(filesDir, AsrConfig.MODEL_DIR), AsrConfig.MODEL_FILE)
        if (oldModel.isFile && oldModel.length() > 0L) {
            card.addView(TextView(this).apply {
                text = getString(R.string.settings_voice_model_fallback_note); textSize = 11.5f; setTextColor(palette.panelSecondary)
                setLineSpacing(0f, 1.15f); setPadding(0, dp(10f).toInt(), 0, 0)
            })
        }
        return card
    }

    /** v0.1.69：显示可选的共享只读80MB上下文n-gram状态；支持系统文件选择器导入、移除和清个人统计。 */
    private fun buildContextModelCard(palette: ThemePalette): View {
        val file = ContextModelManager.modelFile(this)
        val ready = file.isFile && file.length() in 1..ContextModelManager.MAX_BYTES
        fun actionButton(label: String, background: Int, ink: Int, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label; textSize = 14f; gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD; setTextColor(ink)
            this.background = solidBackground(background, 12f)
            setPadding(dp(12f).toInt(), dp(11f).toInt(), dp(12f).toInt(), dp(11f).toInt())
            isClickable = true; isFocusable = true; setOnClickListener { onClick() }
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = solidBackground(palette.panelCard, 14f)
            setPadding(dp(14f).toInt(), dp(12f).toInt(), dp(14f).toInt(), dp(14f).toInt())
            addView(TextView(this@SettingsActivity).apply {
                text = getString(R.string.settings_context_model_title); textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setTextColor(palette.panelText)
            })
            addView(TextView(this@SettingsActivity).apply {
                text = if (ready) getString(R.string.settings_context_model_ready, String.format(Locale.US, "%.1f", file.length() / 1_000_000.0))
                else getString(R.string.settings_context_model_missing)
                textSize = 13f; typeface = Typeface.DEFAULT_BOLD; setTextColor(if (ready) palette.success else palette.warning)
                setPadding(0, dp(6f).toInt(), 0, 0); setLineSpacing(0f, 1.15f)
            })
            addView(TextView(this@SettingsActivity).apply {
                text = getString(R.string.settings_context_model_note); textSize = 12f; setTextColor(palette.panelSecondary)
                setPadding(0, dp(7f).toInt(), 0, 0); setLineSpacing(0f, 1.15f)
            })
            addView(actionButton(getString(R.string.settings_context_import), palette.primaryButtonBg, palette.primaryButtonText) {
                try {
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), CONTEXT_IMPORT_REQUEST)
                } catch (e: ActivityNotFoundException) { Toast.makeText(this@SettingsActivity, "系统文件选择器不可用", Toast.LENGTH_SHORT).show() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10f).toInt() })
            if (ready) addView(actionButton(getString(R.string.settings_context_remove), palette.panelPressed, palette.danger) {
                AlertDialog.Builder(this@SettingsActivity).setTitle(R.string.settings_context_remove_title).setMessage(R.string.settings_context_remove_msg)
                    .setNegativeButton("取消", null).setPositiveButton("移除") { _, _ ->
                        if (ContextModelManager.remove(this@SettingsActivity)) { Toast.makeText(this@SettingsActivity, R.string.settings_context_removed, Toast.LENGTH_SHORT).show(); recreate() }
                        else Toast.makeText(this@SettingsActivity, "移除失败，文件可能被占用", Toast.LENGTH_SHORT).show()
                    }.show()
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(7f).toInt() })
            addView(actionButton(getString(R.string.settings_context_clear_personal), palette.panelPressed, palette.panelText) {
                AlertDialog.Builder(this@SettingsActivity).setTitle(R.string.settings_context_clear_title).setMessage(R.string.settings_context_clear_msg)
                    .setNegativeButton("取消", null).setPositiveButton("清除") { _, _ ->
                        PersonalContextStore.clear(this@SettingsActivity); Toast.makeText(this@SettingsActivity, R.string.settings_context_cleared, Toast.LENGTH_SHORT).show()
                    }.show()
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(7f).toInt() })
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != CONTEXT_IMPORT_REQUEST || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        Toast.makeText(this, "正在校验上下文模型（≤80MB）…", Toast.LENGTH_SHORT).show()
        Thread({
            val result = ContextModelManager.import(applicationContext, uri)
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                when (result) {
                    is ContextModelManager.ImportResult.Ok -> {
                        val detail = result.imported.sha256.take(16).uppercase(Locale.US)
                        Toast.makeText(this, getString(R.string.settings_context_import_ok, String.format(Locale.US, "%.1f", result.imported.bytes / 1_000_000.0), detail), Toast.LENGTH_LONG).show()
                        recreate()
                    }
                    is ContextModelManager.ImportResult.Failed -> Toast.makeText(this, getString(R.string.settings_context_import_failed, result.reason), Toast.LENGTH_LONG).show()
                }
            }
        }, "erci-context-model-import").start()
    }

    /** 自定义模型配置：仅保存地址/模型名/可选密钥。不在此处发请求、不显示密钥明文。 */
    private fun buildAiSettings(palette: ThemePalette): View {
        val current = AiSettings.load(this)
        fun fieldLabel(text: String): TextView = TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(palette.panelSecondary)
            setPadding(2, dp(8f).toInt(), 0, dp(4f).toInt())
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = solidBackground(palette.panelCard, 14f)
            setPadding(dp(14f).toInt(), dp(12f).toInt(), dp(14f).toInt(), dp(14f).toInt())
        }
        card.addView(TextView(this).apply {
            text = "支持 OpenAI 兼容的 Chat Completions 自定义模型。AI 润句会把选中的文字或光标所在句发送到下方接口；原文不写日志。密钥只保存在本机应用私有设置中，可留空用于免密钥的本机模型。"
            textSize = 12f
            setTextColor(palette.panelSecondary)
            setLineSpacing(0f, 1.15f)
        })
        fun input(value: String, hint: String, type: Int): EditText = EditText(this).apply {
            setText(value)
            this.hint = hint
            setSingleLine(true)
            inputType = type
            if (type and InputType.TYPE_MASK_VARIATION == InputType.TYPE_TEXT_VARIATION_PASSWORD) {
                transformationMethod = PasswordTransformationMethod.getInstance()
            }
            textSize = 14f
            setTextColor(palette.panelText)
            setHintTextColor(palette.panelSecondary)
            setBackground(solidBackground(palette.panelPressed, 10f))
            setPadding(dp(12f).toInt(), dp(9f).toInt(), dp(12f).toInt(), dp(9f).toInt())
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        card.addView(fieldLabel("接口地址（完整的 chat/completions URL；远端需 HTTPS，明文 HTTP 仅本机回环）"))
        val endpoint = input(current.endpoint, "https://…/v1/chat/completions", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        card.addView(endpoint, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        card.addView(fieldLabel("语言模型名称（显示在 AI 面板与工具中）"))
        val model = input(current.model, "例如 qwen-plus / deepseek-chat / 本机模型名", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL)
        card.addView(model, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        card.addView(fieldLabel("API Key（可选，本地输入框以密文显示）"))
        val apiKey = input(current.apiKey, "免密钥模型留空", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        card.addView(apiKey, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        val status = TextView(this).apply {
            text = if (AiSettings.isConfigured(current)) "当前模型：${AiSettings.displayName(current)}（已配置）" else "当前尚未配置模型；配置前不会发起网络请求"
            textSize = 12f
            setTextColor(palette.panelSecondary)
            setPadding(2, dp(9f).toInt(), 0, dp(4f).toInt())
        }
        card.addView(status)
        val save = TextView(this).apply {
            text = "保存模型配置"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(palette.primaryButtonText)
            background = solidBackground(palette.primaryButtonBg, 14f)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                val modelName = model.text?.toString()?.trim().orEmpty()
                if (modelName.isEmpty()) {
                    status.setTextColor(palette.warning)
                    status.text = "请填写语言模型名称后再保存"
                    return@setOnClickListener
                }
                val address = endpoint.text?.toString()?.trim().orEmpty().ifEmpty { AiSettings.DEFAULT_ENDPOINT }
                if (!address.startsWith("https://", ignoreCase = true) && !address.startsWith("http://localhost", true) &&
                    !address.startsWith("http://127.0.0.1", true) && !address.startsWith("http://10.0.2.2", true)
                ) {
                    status.setTextColor(palette.warning)
                    status.text = "远端接口必须使用 HTTPS；明文 HTTP 仅允许本机回环地址"
                    return@setOnClickListener
                }
                AiSettings.save(this@SettingsActivity, address, modelName, apiKey.text?.toString().orEmpty())
                Haptics.tap(this@SettingsActivity)
                status.setTextColor(palette.success)
                status.text = "已保存：$modelName。AI 面板将显示此模型，润色时才发起请求"
            }
        }
        card.addView(save, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44f).toInt()))
        return card
    }

    private fun buildAboutCard(palette: ThemePalette): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f).toInt(), dp(14f).toInt(), dp(16f).toInt(), dp(8f).toInt())
            background = solidBackground(palette.panelCard, 14f)
        }
        card.addView(
            TextView(this).apply {
                text = getString(R.string.settings_about_tagline)
                textSize = 14f
                setTextColor(palette.panelText)
            },
        )
        card.addView(
            TextView(this).apply {
                text = getString(R.string.settings_about_offline_note)
                textSize = 12f
                setTextColor(palette.panelSecondary)
                setPadding(0, dp(6f).toInt(), 0, 0)
            },
        )
        // 签名占位：关于页唯一落点，右对齐、14sp、panel.secondary、高 40dp、宽 ≤160dp（DS-00 §6.9）。
        // 文案来自 strings.settings_signature（当前为用户确认前的占位“二词输入法”），不编造姓名/职称/日期。
        card.addView(
            TextView(this).apply {
                text = getString(R.string.settings_signature)
                textSize = 14f
                setTextColor(palette.panelSecondary)
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                maxWidth = dp(160f).toInt()
                maxLines = 1
                includeFontPadding = false
                contentDescription = getString(R.string.settings_signature_desc)
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(40f).toInt(),
            ).apply {
                gravity = Gravity.END
                topMargin = dp(4f).toInt()
                marginEnd = dp(8f).toInt()
            },
        )
        return card
    }

    private fun sectionHeader(palette: ThemePalette, textRes: Int): View = TextView(this).apply {
        text = getString(textRes)
        textSize = 13f
        setTextColor(palette.panelSecondary)
        typeface = Typeface.DEFAULT_BOLD
        includeFontPadding = false
        setPadding(dp(4f).toInt(), dp(18f).toInt(), dp(4f).toInt(), dp(8f).toInt())
    }

    // ------------------------------------------------------------ 动作

    private fun openSystemImeSettings() {
        try {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        } catch (e: ActivityNotFoundException) {
            reportUnavailable()
        }
    }

    private fun showImePicker() {
        try {
            getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
        } catch (e: RuntimeException) {
            // 少数厂商 ROM 在无输入法会话时直接抛异常；给提示即可。
            reportUnavailable()
        }
    }

    private fun reportUnavailable() {
        Toast.makeText(this, R.string.settings_open_failed, Toast.LENGTH_SHORT).show()
    }

    private fun versionName(): String = try {
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(packageName, 0).versionName ?: FALLBACK_VERSION
    } catch (e: PackageManager.NameNotFoundException) {
        FALLBACK_VERSION
    }

    // ------------------------------------------------------------ 主题/文本资源映射

    private fun themeTitleRes(mode: ThemeMode): Int = when (mode) {
        ThemeMode.SYSTEM -> R.string.theme_system
        ThemeMode.PAPER -> R.string.theme_paper
        ThemeMode.NIGHT -> R.string.theme_night
        ThemeMode.CELADON -> R.string.theme_celadon
    }

    private fun themeDescRes(mode: ThemeMode): Int = when (mode) {
        ThemeMode.SYSTEM -> R.string.theme_system_desc
        ThemeMode.PAPER -> R.string.theme_paper_desc
        ThemeMode.NIGHT -> R.string.theme_night_desc
        ThemeMode.CELADON -> R.string.theme_celadon_desc
    }

    // ------------------------------------------------------------ 绘制小工具

    private fun surface(palette: ThemePalette, color: Int, cornerDp: Float, strokeColor: Int, strokeDp: Float = 1f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(cornerDp)
            setColor(color)
            setStroke(dp(strokeDp).toInt().coerceAtLeast(1), strokeColor)
        }

    private fun darken(color: Int, amount: Float): Int {
        val factor = 1f - amount.coerceIn(0f, 1f)
        return android.graphics.Color.rgb(
            (android.graphics.Color.red(color) * factor).toInt(),
            (android.graphics.Color.green(color) * factor).toInt(),
            (android.graphics.Color.blue(color) * factor).toInt(),
        )
    }

    private fun solidBackground(color: Int, cornerDp: Float): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(cornerDp)
        setColor(color)
    }

    private fun rippleBackground(palette: ThemePalette, circle: Boolean, cornerDp: Float = 12f): RippleDrawable {
        val content = if (circle) {
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(android.graphics.Color.TRANSPARENT)
            }
        } else {
            solidBackground(palette.panelCard, cornerDp)
        }
        return RippleDrawable(ColorStateList.valueOf(palette.panelPressed), content, null)
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    private fun openSettingsPage(page: String) {
        startActivity(Intent(this, SettingsActivity::class.java).putExtra(EXTRA_PAGE, page))
    }

    private companion object {
        const val EXTRA_PAGE = "settings_page"
        const val PAGE_LEXICON = "lexicon"
        const val PAGE_VOICE = "voice"
        const val PAGE_AI = "ai"
        const val FALLBACK_VERSION = "0.1.69"
        const val CONTEXT_IMPORT_REQUEST = 0x4691
        val lexiconPreviewLock = Any()
        @Volatile var lexiconPreviewCache: LexiconPreview? = null
        var lexiconPreviewLoading: Boolean = false
    }
}
