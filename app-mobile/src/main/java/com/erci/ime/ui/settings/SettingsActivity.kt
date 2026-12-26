package com.erci.ime.ui.settings

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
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
            setBackgroundColor(palette.panelBg)
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f).toInt(), dp(6f).toInt(), dp(16f).toInt(), dp(24f).toInt())
        }
        scroll.addView(
            content,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        content.addView(buildTopBar(palette))
        content.addView(buildHeroCard(palette))

        content.addView(sectionHeader(palette, R.string.settings_section_theme))
        val themeGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (mode in ThemeMode.entries) {
            themeGroup.addView(
                buildThemeRow(palette, mode),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = dp(8f).toInt() },
            )
        }
        content.addView(themeGroup)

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

        content.addView(sectionHeader(palette, R.string.settings_section_memory))
        content.addView(buildActionGroup(palette, R.string.settings_memory_title, R.string.settings_memory_desc) {
            startActivity(Intent(this, MemoryManagerActivity::class.java))
        })
        content.addView(sectionHeader(palette, R.string.settings_section_lexicon))
        content.addView(buildLexiconPreviewCard(palette))

        content.addView(sectionHeader(palette, R.string.settings_section_voice_model))
        content.addView(buildVoiceModelCard(palette))

        content.addView(sectionHeader(palette, R.string.settings_section_ai))
        content.addView(buildAiSettings(palette))

        content.addView(sectionHeader(palette, R.string.settings_section_about))
        content.addView(buildAboutCard(palette))

        setContentView(scroll)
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
        val title = TextView(this).apply {
            text = getString(R.string.settings_title)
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

    private fun buildHeroCard(palette: ThemePalette): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f).toInt(), dp(14f).toInt(), dp(16f).toInt(), dp(14f).toInt())
            background = solidBackground(palette.panelCard, 14f)
        }
        card.addView(
            TextView(this).apply {
                text = getString(R.string.app_name)
                textSize = 22f
                setTextColor(palette.panelText)
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
            },
        )
        card.addView(
            TextView(this).apply {
                text = getString(R.string.settings_version_format, versionName())
                textSize = 13f
                setTextColor(palette.panelSecondary)
                setPadding(0, dp(4f).toInt(), 0, 0)
            },
        )
        return card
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

    private companion object {
        const val FALLBACK_VERSION = "0.1.0"
        val lexiconPreviewLock = Any()
        @Volatile var lexiconPreviewCache: LexiconPreview? = null
        var lexiconPreviewLoading: Boolean = false
    }
}
