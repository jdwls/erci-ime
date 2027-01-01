package com.erci.ime

import android.app.SearchManager
import android.content.ClipboardManager
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.text.InputType
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import com.erci.asr.IAsrService
import com.erci.engine.ai.AiClient
import com.erci.ime.ai.AiSettings
import com.erci.ime.editor.EditorSession
import com.erci.ime.ui.AiPanelView
import com.erci.ime.ui.CandidateBar
import com.erci.ime.ui.EditToolbar
import com.erci.ime.ui.FullscreenDockPalette
import com.erci.ime.ui.FullscreenHandwritingView
import com.erci.ime.ui.InputController
import com.erci.ime.ui.KeyboardView
import com.erci.ime.ui.LexiconProvider
import com.erci.ime.ui.PanelKind
import com.erci.ime.ui.QuickToolbarAction
import com.erci.ime.ui.settings.SettingsActivity
import com.erci.ime.ui.theme.GlassBackdropDrawable
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository
import com.erci.ime.voice.VoiceController
import com.erci.engine.VoiceLexiconCorrector
import com.erci.ime.ui.voice.VoiceLexiconStore
import com.erci.ime.voice.VoiceOverlayView

/**
 * 输入法服务：组装「候选栏 + 编辑工具条/键盘」并把事件交给 InputController。
 * 视图只构造一次并缓存；onFinishInput 清空拼音缓冲与候选，普通键盘布局保持不变。
 * M24：全屏手写是同一个输入法窗口的透明全屏模式（隐藏普通键盘、透出宿主、整屏收笔迹），
 * 没有独立系统悬浮窗/悬浮窗权限；退出立即恢复底部停靠的普通候选栏与键盘。
 *
 * 尺寸（M7 对照用户参考图复核定稿）：收起态 276dp = 候选栏 52dp + 键体 224dp。参考图的键高与该比例吻合；
 * M12 起按实际导航栏/手势条 inset 给根玻璃板留白，按键不再被手势条压住；底色仍由根背景连续铺到屏幕底。
 * 编辑工具条展开时候选栏内的工具条仍占候选栏位置，面板（工具宫格/剪贴板等）打开时候选栏隐藏，
 * 键盘 View 由 224dp 撑到整高 276dp，窗口总高不变。
 */
class ErciImeService : InputMethodService() {

    private var cachedInputView: View? = null
    private var controller: InputController? = null
    private var keyboardView: KeyboardView? = null
    /** M24：全屏手写是当前 InputMethodService 自己的透明全屏布局，不再是系统悬浮窗。 */
    private var fullscreenHandwritingView: FullscreenHandwritingView? = null
    private var fullscreenHandwritingActive = false
    /** 仅退出手写后的那一次窗口重配需要显式恢复普通键盘的底部停靠，之后交还系统处理旋转等状态。 */
    private var restoreWindowAfterFullscreenHandwriting = false
    private var lastTopInsetPx = 0
    private var candidateBar: CandidateBar? = null
    private var memoryBar: com.erci.ime.ui.MemoryBar? = null
    private var memoryAssistant: com.erci.ime.ui.MemoryAssistant? = null
    private var keyboardColumn: LinearLayout? = null
    private fun scaled(baseDp: Int): Int = (baseDp * com.erci.ime.ui.KeyboardSizeStore.percent(this) / 100f).toInt()
    private var voiceOverlay: VoiceOverlayView? = null
    private var voiceController: VoiceController? = null
    private var voiceLexiconCorrector: VoiceLexiconCorrector? = null
    /** 最近一次稳定终稿，仅内存作下一句上下文提示；不写日志、不自动进入ErciLink历史。 */
    private var lastVoiceStableText: String = ""
    private var aiPanel: AiPanelView? = null
    private var voiceHoldActive = false
    private var voiceHoldReleasedHide = false
    private var secureInput = false
    private var lastVoiceState: VoiceController.State = VoiceController.State.IDLE
    private lateinit var lexiconProvider: LexiconProvider

    /** 输入视图根容器与它独有的整块玻璃薄板；候选、工具条、键盘和透明工具面板都叠在它上面。 */
    private var rootView: View? = null
    private var glassBackdrop: GlassBackdropDrawable? = null
    private var lastBottomInsetPx = -1
    private val mainHandler = Handler(Looper.getMainLooper())

    private val themeListener = ThemeRepository.Listener { next -> applyRootPalette(next) }

    /** 键盘显示后延迟后台预热 :asr 模型；只加载，不录音、不触碰宿主输入、不改变安全域限制。 */
    private val warmVoiceRunnable = Runnable {
        if (!secureInput && isInputViewShown) voiceController?.warmUp()
    }

    /** 转写完成后的短暂停留：让用户看清“已转成文字”，随后自动收起；新会话会先取消它。 */
    private val hideVoiceAfterResult = Runnable {
        if (!voiceHoldActive && voiceController?.state == VoiceController.State.READY) hideVoiceOverlay()
    }

    /**
     * 语音回调（VoiceController 已切回主线程）：只负责视图映射，上屏交给 InputController。
     * 分段语音的每段 onFinal 都直接 commit（ADR §7.2），不建 composing。
     */
    private val voiceListener = object : VoiceController.Listener {
        override fun onStateChanged(state: VoiceController.State, detail: String?) {
            val previous = lastVoiceState
            lastVoiceState = state
            Log.i(TAG, "voice ui $previous -> $state")
            val overlay = voiceOverlay ?: return
            when (state) {
                VoiceController.State.LISTENING -> {
                    positionVoiceOverlay()
                    // 按住空格：标题提示松手结束，字幕区实时显示识别预览；点按麦克风仍为再次点击结束。
                    overlay.showListening(releaseToStop = voiceHoldActive)
                    setVoiceListening(true)
                }

                VoiceController.State.FINALIZING -> {
                    // 松手后不立即撤掉面板：保留字幕并显示“正在转文字”，等最后一段结果回来再上屏。
                    if (previous == VoiceController.State.LISTENING || previous == VoiceController.State.LOADING) {
                        positionVoiceOverlay()
                    }
                    overlay.showFinalizing(holdingReleased = voiceHoldReleasedHide)
                    setVoiceListening(false)
                }

                VoiceController.State.LOADING -> {
                    positionVoiceOverlay()
                    overlay.showPreparing()
                    setVoiceListening(false)
                }

                VoiceController.State.READY -> {
                    setVoiceListening(false)
                    // 只有“停止录音 → 最后一段识别完”的正常收尾才短暂展示结果；
                    // 模型加载过程中的 READY 不能把浮层提前收掉。
                    if (previous == VoiceController.State.FINALIZING) {
                        // 若识别结束仍只有实时预览、从未收到最终段：撤回宿主 composing 草稿，不把中间结果留在输入框。
                        if (controller?.isVoicePartialComposing() == true) controller?.discardVoicePartial()
                        overlay.showRecognized()
                        rootView?.removeCallbacks(hideVoiceAfterResult)
                        rootView?.postDelayed(hideVoiceAfterResult, RESULT_HIDE_MS)
                    } else if (voiceHoldReleasedHide) {
                        hideVoiceOverlay()
                    }
                    voiceHoldReleasedHide = false
                }

                VoiceController.State.ERROR -> {
                    controller?.discardVoicePartial()
                    val hideAfterRelease = voiceHoldReleasedHide
                    voiceHoldReleasedHide = false
                    if (hideAfterRelease) overlay.hide()
                    setVoiceListening(false)
                }
                VoiceController.State.IDLE -> {
                    voiceHoldReleasedHide = false
                    hideVoiceOverlay()
                }
            }
        }

        override fun onPartial(text: String) {
            // 预览只应用用户显式登记的高权重别名，不做同音猜测，避免字幕闪烁或误改。
            val shown = voiceLexiconCorrector?.correctPreview(text)?.text ?: text
            voiceOverlay?.setPartial(shown)
            // M17：实时预览直接写进当前宿主输入框的 composing 区；后续 onFinal commit 替换它。
            controller?.showVoicePartial(shown)
        }

        override fun onFinal(text: String) {
            if (text.isEmpty()) return
            // 稳定最终句才应用完整词典规则；随后直接commit整句，不回改已提交文字。
            val corrected = voiceLexiconCorrector?.correctFinal(text)?.text ?: text
            if (corrected.isNotEmpty()) lastVoiceStableText = corrected.takeLast(256)
            voiceOverlay?.setPartial(corrected)
            controller?.commitVoiceText(corrected)
        }

        override fun onError(code: Int, detail: String?) {
            setVoiceListening(false)
            val overlay = voiceOverlay ?: return
            positionVoiceOverlay()
            when (code) {
                IAsrService.ERROR_PERMISSION -> overlay.showPermission()
                IAsrService.ERROR_MODEL_MISSING, IAsrService.ERROR_MODEL_LOAD -> overlay.showModelUnavailable()
                IAsrService.ERROR_BUSY -> {
                    hideVoiceOverlay()
                    Toast.makeText(this@ErciImeService, R.string.voice_busy, Toast.LENGTH_SHORT).show()
                }

                IAsrService.ERROR_AUDIO -> overlay.showError(
                    R.string.voice_error_recording,
                    R.string.voice_error_hint,
                )

                else -> overlay.showError(R.string.voice_error_recognize, R.string.voice_error_hint)
            }
        }

        override fun onDownloadProgress(done: Long, total: Long) {
            val overlay = voiceOverlay ?: return
            positionVoiceOverlay()
            val percent = if (total > 0) ((done * 100L) / total).toInt() else null
            overlay.showLoading(percent)
        }

        override fun onPermissionRequired() {
            positionVoiceOverlay()
            voiceOverlay?.showPermission()
            setVoiceListening(false)
        }

        override fun onServiceRestarting() {
            setVoiceListening(false)
            hideVoiceOverlay()
            Toast.makeText(this@ErciImeService, R.string.voice_service_restarting, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate() {
        // 必须在 super.onCreate() 之前设定，Android 会据主题给全屏输入法区域着色。
        setTheme(R.style.ErciImeTheme)
        super.onCreate()
        if (isDebuggableForTesting()) debugInstanceForTesting = this
        ThemeRepository.ensure(this)
        ThemeRepository.addListener(themeListener)
        lexiconProvider = LexiconProvider(this)
        // 词库解析放后台线程（ADR-01 §4.5：首帧路径禁止全量加载），未就绪时按键不阻塞。
        lexiconProvider.preload()
        // 只绑定 :asr，主进程不实例化 OfflineRecognizer（契约 §2）。
        voiceController = VoiceController(this, voiceListener)
    }

    override fun onCreateInputView(): View {
        // 配置变化后系统会重新 setInputView；缓存的视图若仍挂在旧父容器上必须先摘下，
        // 否则 ViewGroup.addView 抛 "The specified child already has a parent"（实测崩溃）。
        cachedInputView?.let { view ->
            (view.parent as? android.view.ViewGroup)?.removeView(view)
            return view
        }

        lexiconProvider.preload()
        val initialPalette = ThemeRepository.current()
        // M13：键盘底板不再让宿主内容透出。仍保留柔光与上缘高光，但基色完全不透明；
        // 键帽/候选的轻微瓷面层次只叠在这块不透明底板上，不影响文字对比度。
        val backdrop = GlassBackdropDrawable(initialPalette, dp(GLASS_CORNER_RADIUS_DP).toFloat(), opaque = true)
        glassBackdrop = backdrop
        val root = FrameLayout(this).apply {
            background = backdrop
            minimumHeight = dp(scaled(KEYBOARD_TOTAL_HEIGHT_DP))
        }
        lastBottomInsetPx = -1
        // M12：target 35 的边缘到边缘绘制下，键盘窗口会延伸进手势导航区。玻璃背景仍铺满到底，
        // 但内容区让出底部系统 inset，否则最下一排按键与空格会被手势条遮挡、误触。
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bottom = bottomSystemInset(insets)
            val top = if (fullscreenHandwritingActive) topSystemInset(insets) else 0
            if (bottom != lastBottomInsetPx || top != lastTopInsetPx) {
                lastBottomInsetPx = bottom
                lastTopInsetPx = top
                view.setPadding(0, top, 0, bottom)
                view.minimumHeight = if (fullscreenHandwritingActive) screenHeightPx() else dp(scaled(KEYBOARD_TOTAL_HEIGHT_DP)) + bottom
                view.requestLayout()
            }
            insets
        }
        rootView = root
        applyWindowChrome(initialPalette)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val candidateBar = CandidateBar(this)
        val keyboard = KeyboardView(this)
        // 编辑器唯一出口：InputConnection 只在 EditorSession 内部被拿到（ADR §5.1）。
        val editorSession = EditorSession(
            connection = { currentInputConnection },
            clipboard = getSystemService(ClipboardManager::class.java),
        )
        val inputController = InputController(
            connection = { currentInputConnection },
            candidateBar = candidateBar,
            keyboardView = keyboard,
            lexiconProvider = lexiconProvider,
            editorSession = editorSession,
            openPanel = { kind ->
                // 安全域在控制器侧已拦截；这里只是最后一道防线。
                if (!keyboard.openPanel(kind)) {
                    Toast.makeText(this, R.string.editor_secure_blocked, Toast.LENGTH_SHORT).show()
                }
            },
        )
        keyboard.listener = inputController
        keyboard.editToolbar.listener = inputController
        keyboard.panelCommitListener = { text -> inputController.commitFromPanel(text) }
        keyboard.onPanelStateChanged = { open ->
            // M17：数字/手写是“键盘布局”而不是全屏面板，保留顶部候选工具栏与 224dp 键盘体；
            // 其他面板仍隐藏候选栏并把键盘区扩到 276dp。每次打开或跨面板切换都重算一次。
            val compact = open && keyboard.currentPanelKind in setOf(PanelKind.NUMBERS, PanelKind.HANDWRITING_HALF)
            candidateBar.visibility = if ((open && !compact) || memoryBar?.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            keyboard.layoutParams?.let { lp ->
                val target = dp(scaled(if (open && !compact) KEYBOARD_TOTAL_HEIGHT_DP else KEYBOARD_BODY_HEIGHT_DP))
                if (lp.height != target) {
                    lp.height = target
                    keyboard.layoutParams = lp
                }
            }
            if (!open) {
                keyboard.setListening(false)
                candidateBar.refreshQuickActions()
            }
        }
        keyboard.onVoiceRequest = { onMicClicked() }
        keyboard.onVoiceHoldStart = { startVoiceHold() }
        keyboard.onVoiceHoldEnd = { finishVoiceHold() }
        keyboard.onOpenSettings = { openSettings() }
        keyboard.onOpenAiRequested = { showAiPanel() }
        keyboard.onOpenAiSettings = { openSettings() }
        keyboard.onCollapseRequested = { requestHideSelf(0) }
        // 工具编辑面板改一项就刷新内存中的首页快捷工具；关闭面板时也再读一次持久化结果。
        keyboard.onQuickToolbarChanged = { candidateBar.refreshQuickActions() }
        keyboard.onKeyboardSizeChanged = { applyKeyboardScale() }
        keyboard.onFullscreenHandwritingRequested = { enterFullscreenHandwriting() }
        candidateBar.onHandwritingDismiss = { keyboard.dismissHandwriting() }

        val memoryBar = com.erci.ime.ui.MemoryBar(this).apply { visibility = View.GONE }
        val memoryAssistant = com.erci.ime.ui.MemoryAssistant(
            context = this,
            bar = memoryBar,
            connection = { currentInputConnection },
            onFill = { value, replaceBefore, password -> inputController.fillMemory(value, replaceBefore, password) },
        )
        memoryBar.onOverlayVisibility = { visible ->
            if (visible) candidateBar.visibility = View.GONE
            else candidateBar.visibility = View.VISIBLE
        }
        this.memoryBar = memoryBar
        this.memoryAssistant = memoryAssistant
        controller = inputController
        keyboardView = keyboard
        this.candidateBar = candidateBar
        candidateBar.onToolsClick = {
            if (secureInput) Toast.makeText(this, R.string.editor_secure_blocked, Toast.LENGTH_SHORT).show()
            else keyboard.openPanel(PanelKind.TOOLS)
        }
        candidateBar.onQuickAction = { action -> handleQuickAction(action) }
        // M14 首页 26 键直接手写：候选/状态都复用顶部候选栏，不弹第二套键盘或“手写模式”。
        keyboard.onHandwritingStatus = { text -> candidateBar.setHandwritingStatus(text) }
        keyboard.onHandwritingCandidates = { words, pick -> candidateBar.showHandwritingCandidates(words, pick) }
        keyboard.onHandwritingIdle = { candidateBar.clearHandwriting() }
        // 词库在后台线程就绪后，若用户已在输入则补一次查询（ADR-01 §6.2）。
        lexiconProvider.onReady = { inputController.refreshIfBuffering() }

        column.addView(
            candidateBar,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(CANDIDATE_BAR_HEIGHT_DP)),
        )
        column.addView(
            memoryBar,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(CANDIDATE_BAR_HEIGHT_DP)),
        )
        keyboardColumn = column
        column.addView(
            keyboard,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(scaled(KEYBOARD_BODY_HEIGHT_DP))),
        )
        root.addView(
            column,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
        )

        // 语音浮层叠在候选栏下缘：96dp 高，键盘高度不变（不重排、不推挤候选栏）。
        val overlay = VoiceOverlayView(this)
        overlay.onCancelRequested = { endVoiceSession() }
        overlay.onRetryRequested = {
            positionVoiceOverlay()
            overlay.showPreparing()
            voiceController?.retry()
        }
        overlay.onGrantRequested = { voiceController?.openPermissionSettings() }
        overlay.onTranslateRequested = { translateVoiceTranscript() }
        overlay.onSearchRequested = { searchVoiceTranscript() }
        // M15：语音面板是整窗大底板（含圆角上缘与底部点状声波），不再是候选栏下的 96dp 小卡片。
        // 固定 276dp，和收起态键盘同高：不再 MATCH_PARENT，否则 InputMethod 窗口在 wrap-content
        // 测量阶段会把输入视图撑到整屏，把键盘上方的宿主应用也盖住。底部导航区由根底板延续。
        root.addView(
            overlay,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(KEYBOARD_TOTAL_HEIGHT_DP), Gravity.TOP),
        )
        voiceOverlay = overlay

        cachedInputView = root
        return root
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        // 手写坐标绑定当前方向与全屏尺寸；旋转/折叠屏变化直接结束本次全屏手写，避免旧墨迹错位。
        exitFullscreenHandwriting(refreshWindow = false)
        super.onConfigurationChanged(newConfig)
        // “跟随系统”时由 repository 重算并通知；强制主题（纸墨/夜墨/青瓷）不随系统深浅变化。
        ThemeRepository.refreshSystem(newConfig)
    }

    private fun applyRootPalette(next: ThemePalette) {
        glassBackdrop?.update(next)
        applyWindowChrome(next)
    }

    override fun onWindowShown() {
        super.onWindowShown()
        // 窗口每次显示都重新着色：系统在切换前台/重建窗口后可能把导航栏恢复成默认黑色。
        applyWindowChrome(ThemeRepository.current())
        applyKeyboardScale()
    }

    /** M18 应用持久化的键盘尺寸：候选栏保持 52dp，键体与主面板按同一比例缩放。 */
    private fun applyKeyboardScale() {
        if (fullscreenHandwritingActive) {
            // 全屏手写不跟随普通键盘 85/100/115/125% 高度；否则调小键盘会把透明全屏模式缩回半屏。
            rootView?.let { it.minimumHeight = screenHeightPx() }
            return
        }
        rootView?.let { it.minimumHeight = dp(scaled(KEYBOARD_TOTAL_HEIGHT_DP)) + maxOf(0, it.paddingBottom) }
        keyboardColumn?.let { col ->
            for (i in 0 until col.childCount) {
                val child = col.getChildAt(i)
                val lp = child.layoutParams as? LinearLayout.LayoutParams ?: continue
                val h = when {
                    child === candidateBar || child === memoryBar -> dp(CANDIDATE_BAR_HEIGHT_DP)
                    child === keyboardView -> dp(scaled(KEYBOARD_BODY_HEIGHT_DP))
                    else -> continue
                }
                if (lp.height != h) { lp.height = h; child.layoutParams = lp }
            }
        }
    }

    /**
     * M9 柔光玻璃的窗口层：窗口本身透明，让根视图的 GlassBackdropDrawable 在键盘区域
     * 叠上带通透感的渐变薄板。刻意不用 Android 12 的 FLAG_BLUR_BEHIND：实测它会把
     * 输入法窗口背后的整页宿主内容（包括键盘上方的输入文字）一起模糊，严重影响阅读；
     * 这里改用不含背景模糊的材质方案，只在键盘内部形成柔光与层次。
     * 导航区铺主题底部合成色，并随明暗切换系统手势条深浅；失败只降级，不影响输入。
     */
    private fun applyWindowChrome(next: ThemePalette) {
        try {
            // InputMethodService.window 是 SoftInputWindow(Dialog)；真正的系统窗口在它的 window 上。
            val w = window?.window ?: return
            // 普通键盘保留主题导航条；M25 全屏手写时导航区与底部停靠键盘同色，Dock 的实色底连续到屏底。
            // 书写区仍透出宿主，但不能把 target35 下的导航栏设成全透明（实测会露黑条）。
            w.navigationBarColor = if (fullscreenHandwritingActive) FullscreenDockPalette.background(next) else next.navigationBar
            // 去掉旧的不透明窗口底；根视图的半透明薄板才是唯一可见的键盘底。
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // 清掉可能残留的跨窗口模糊标志（实测 AOSP 模拟器会连宿主上半屏一起模糊）。
                val lp = w.attributes
                lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
                lp.blurBehindRadius = 0
                w.attributes = lp
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                w.isNavigationBarContrastEnforced = false
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val lightBars = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                w.insetsController?.setSystemBarsAppearance(if (next.isDark) 0 else lightBars, lightBars)
            } else {
                @Suppress("DEPRECATION")
                val flags = w.decorView.systemUiVisibility
                @Suppress("DEPRECATION")
                w.decorView.systemUiVisibility =
                    if (next.isDark) flags and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
                    else flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "ime nav bar color failed: ${e.javaClass.simpleName}")
        }
    }

    // ------------------------------------------------------------ M24 输入法自身窗口的透明全屏手写

    /**
     * 在同一个 InputMethodService 窗口内进入全屏手写：普通候选栏/键盘隐藏，根背景与窗口透明，
     * 全屏书写板作为输入视图的顶层子 View 接收整屏触摸。由系统把当前 IME 窗口作为顶层输入法窗口
     * 布局，不需要 SYSTEM_ALERT_WINDOW，也不存在“授权返回后重选”流程。
     */
    private fun enterFullscreenHandwriting() {
        val root = rootView ?: return
        if (fullscreenHandwritingActive || fullscreenHandwritingView != null) return
        if (secureInput) {
            toastSecureBlocked()
            return
        }
        keyboardView?.closePanel()
        dismissAiPanel()
        keyboardView?.cancelHomeHandwriting()
        endVoiceSession()

        val panel = FullscreenHandwritingView(this)
        // M25：底栏按参考图停靠；工具、语音、切换语言和主键全部接回现有真实能力，未新增权限或独立窗口。
        val editorInfo = currentInputEditorInfo
        val searchAction = ((editorInfo?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION) == EditorInfo.IME_ACTION_SEARCH
        panel.configureEditorAction(editorInfo)
        panel.onText = { text -> controller?.commitFromPanel(text) }
        panel.onBackspace = { controller?.onBackspace() }
        panel.onSpace = { controller?.onSpace() }
        panel.onEnter = { controller?.onEnter() }
        panel.onAction = { if (searchAction) controller?.onSearchAction() else controller?.onEnter() }
        panel.onDismiss = { exitFullscreenHandwriting() }
        panel.onHalfScreen = { exitFullscreenHandwriting(reopenHalf = true) }
        panel.onOpenSymbols = {
            exitFullscreenHandwriting()
            keyboardView?.openPanel(PanelKind.SYMBOLS)
        }
        panel.onOpenNumbers = {
            exitFullscreenHandwriting()
            keyboardView?.openPanel(PanelKind.NUMBERS)
        }
        panel.onSymbol = { symbol -> controller?.onSymbol(symbol) }
        panel.onOpenTools = {
            exitFullscreenHandwriting()
            keyboardView?.openPanel(PanelKind.TOOLS)
        }
        panel.onToolbarAction = { action ->
            exitFullscreenHandwriting()
            handleQuickAction(action)
        }
        panel.onLanguage = {
            exitFullscreenHandwriting()
            keyboardView?.toggleLanguage()
        }
        panel.onVoiceHoldStart = {
            startVoiceHold()
            // 语音大面板原本在输入视图层级里早于全屏手写层；仅聆听期间置顶，结果收起后自动露出原全屏手写与草稿。
            voiceOverlay?.bringToFront()
        }
        panel.onVoiceHoldEnd = { finishVoiceHold() }

        fullscreenHandwritingView = panel
        fullscreenHandwritingActive = true
        restoreWindowAfterFullscreenHandwriting = false
        // 隐藏整套普通键盘，而不是把它留在透明手写层下面；宿主应用内容由透明的 IME 窗口露出来。
        keyboardColumn?.visibility = View.GONE
        root.setBackgroundColor(Color.TRANSPARENT)
        applyWindowChrome(ThemeRepository.current())
        lastTopInsetPx = root.rootWindowInsets?.let { topSystemInset(it) } ?: lastTopInsetPx
        lastBottomInsetPx = maxOf(lastBottomInsetPx, root.paddingBottom)
        root.setPadding(0, lastTopInsetPx, 0, lastBottomInsetPx)
        root.minimumHeight = screenHeightPx()
        (root as FrameLayout).addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        panel.bringToFront()
        // 允许系统重新把同一 IME 窗口布局到整屏；不涉及任何其它应用窗口或悬浮窗权限。
        updateFullscreenMode()
        setExtractViewShown(false)
        root.requestLayout()
        Log.i(TAG, "own-window fullscreen handwriting entered")
    }

    /**
     * 退出全屏手写并恢复同一个输入法窗口里的普通键盘。reopenHalf=true 对应用户主动点“半屏”；
     * 返回键盘、切换输入框、收起键盘、安全域、销毁时只移除全屏层。幂等，可在生命周期回调重复调用。
     */
    private fun exitFullscreenHandwriting(reopenHalf: Boolean = false, refreshWindow: Boolean = true) {
        val wasActive = fullscreenHandwritingActive
        val panel = fullscreenHandwritingView
        fullscreenHandwritingActive = false
        fullscreenHandwritingView = null
        if (panel != null) {
            panel.release()
            (panel.parent as? android.view.ViewGroup)?.removeView(panel)
        }
        if (!wasActive && panel == null) return
        val root = rootView
        if (root != null) {
            root.setBackgroundDrawable(glassBackdrop)
            root.setPadding(0, 0, 0, maxOf(lastBottomInsetPx, 0))
            root.minimumHeight = dp(scaled(KEYBOARD_TOTAL_HEIGHT_DP)) + maxOf(lastBottomInsetPx, 0)
            root.requestLayout()
        }
        lastTopInsetPx = 0
        keyboardColumn?.visibility = View.VISIBLE
        applyKeyboardScale()
        applyWindowChrome(ThemeRepository.current())
        // 标记留给紧接着的 onConfigureWindow：主动退出时由本次 updateFullscreenMode 消费；
        // onWindowHidden 不自行更新窗口，由系统随后的 updateFullscreenMode 消费，避免双重递归。
        restoreWindowAfterFullscreenHandwriting = true
        if (refreshWindow) updateFullscreenMode()
        if (reopenHalf && !secureInput && fullscreenHandwritingView == null) {
            keyboardView?.openPanel(PanelKind.HANDWRITING_HALF)
        }
    }

    /** 全屏手写只在当前输入法窗口有效；其它宿主/安全域/生命周期状态不得继承该布局。 */
    override fun onEvaluateFullscreenMode(): Boolean =
        if (fullscreenHandwritingActive) true else super.onEvaluateFullscreenMode()

    override fun onConfigureWindow(win: Window, isFullscreen: Boolean, isCandidatesOnly: Boolean) {
        super.onConfigureWindow(win, isFullscreen, isCandidatesOnly)
        if (fullscreenHandwritingActive) {
            // 同一 TYPE_INPUT_METHOD 窗口自己铺满整屏；退出手写后必须恢复底部停靠的普通键盘。
            win.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            win.setGravity(Gravity.TOP or Gravity.START)
        } else if (restoreWindowAfterFullscreenHandwriting) {
            // SoftInputWindow 的默认 onConfigureWindow 只改尺寸，不会清掉上面设置的 TOP/SIZE。
            // 在退出时显式还原为普通输入法键盘：宽度占满、高度自适应根视图、底部居中。
            restoreWindowAfterFullscreenHandwriting = false
            win.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            win.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        }
    }

    override fun onComputeInsets(outInsets: InputMethodService.Insets) {
        super.onComputeInsets(outInsets)
        if (!fullscreenHandwritingActive) return
        // 透明全屏模式仍让宿主按完整可见窗口布局（不把宿主压成 0 高/藏到背后），
        // 输入法自己用完整窗口接收并消费书写触摸。退出后恢复普通键盘 inset。
        val fullHeight = window?.window?.decorView?.height?.takeIf { it > 0 } ?: screenHeightPx()
        // AOSP 全屏输入法约定：contentTop=整窗高度表示 IME 覆盖到屏底但不挤压底层 app；
        // visibleTop=0 表示整屏都是输入法可接管区；FRAME 令整个透明窗口接收落笔。
        outInsets.contentTopInsets = fullHeight
        outInsets.visibleTopInsets = 0
        outInsets.touchableInsets = InputMethodService.Insets.TOUCHABLE_INSETS_FRAME
        outInsets.touchableRegion.setEmpty()
    }

    override fun onCreateExtractTextView(): View? =
        if (fullscreenHandwritingActive) null else super.onCreateExtractTextView()

    override fun onUpdateExtractingViews(info: EditorInfo?) {
        // 手写时框架不应注入自己的提取输入条/动作区，否则会盖在透明书写层上并干扰原输入连接。
        if (fullscreenHandwritingActive) return
        super.onUpdateExtractingViews(info)
    }

    override fun onUpdateExtractingVisibility(info: EditorInfo?) {
        if (fullscreenHandwritingActive) {
            // 全屏手写是透明书写，不允许系统另外显示不透明的提取输入框覆盖宿主。
            setExtractViewShown(false)
            return
        }
        super.onUpdateExtractingVisibility(info)
    }

    private fun screenHeightPx(): Int = resources.displayMetrics.heightPixels

    /** 候选栏齿轮 → 设置页（独立 Activity，从 IME Service 启动需带 NEW_TASK）。 */
    private fun openSettings() {
        try {
            dismissAiPanel()
            startActivity(
                Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: RuntimeException) {
            // 不允许后台启动 Activity 等极端情况：只提示不可用，不崩溃、不打印堆栈细节之外的数据。
            Log.w(TAG, "settings launch failed: ${e.javaClass.simpleName}")
            Toast.makeText(this, R.string.settings_open_failed, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        val secure = isSecureInput(info)
        secureInput = secure
        // 切换输入框或进入安全域：全屏手写状态不能跨会话继承，更不能把结果写进密码框。
        exitFullscreenHandwriting()
        controller?.onStartInputView(secure)
        applyKeyboardScale()
        memoryAssistant?.onStartInput(info)
        keyboardView?.panelsAllowed = !secure
        // 切换输入框/进入安全域前先收掉上一段语音，避免残留浮层盖住新会话。
        voiceController?.setSecure(secure)
        candidateBar?.setRestricted(secure)
        dismissAiPanel()
        keyboardView?.cancelHomeHandwriting()
        endVoiceSession()
        // 先让键盘首帧与正常按键就绪，约1.2秒后在后台进程预热离线模型；点麦克风时若仍在加载，startListening会排在prepare之后无缝开录。
        mainHandler.removeCallbacks(warmVoiceRunnable)
        if (!secure && voiceController?.hasPermission() == true) {
            mainHandler.postDelayed(warmVoiceRunnable, VOICE_WARMUP_DELAY_MS)
        }
        // IME_FLAG_NO_PERSONALIZED_LEARNING 由宿主设置，输入法无法写回；
        // 本实现没有学习模块，安全域只是把“不联想/不候选/不碰剪贴板”全部落到位。
        keyboardView?.editToolbar?.setPanelEntriesEnabled(!secure)
    }

    override fun onUpdateSelection(
        selectionStart: Int,
        selectionEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
        candidatesSelStart: Int,
        candidatesSelEnd: Int,
    ) {
        super.onUpdateSelection(selectionStart, selectionEnd, candidatesStart, candidatesEnd, candidatesSelStart, candidatesSelEnd)
        controller?.onUpdateSelection(selectionStart, selectionEnd)
        memoryAssistant?.onHostChanged()
    }

    /** 面板/语音浮层打开时返回键先关它们，不收起键盘。 */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK && fullscreenHandwritingView != null) {
            exitFullscreenHandwriting()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (aiPanel != null) {
                dismissAiPanel()
                return true
            }
            if (voiceOverlay?.visibility == View.VISIBLE) {
                endVoiceSession()
                return true
            }
            val keyboard = keyboardView
            if (keyboard != null && keyboard.handleBackKey()) return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /** 按 Home、切换应用或锁屏导致输入法窗口不可见时，结束本次全屏手写并恢复普通输入视图状态。 */
    override fun onWindowHidden() {
        mainHandler.removeCallbacks(warmVoiceRunnable)
        exitFullscreenHandwriting(refreshWindow = false)
        super.onWindowHidden()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        mainHandler.removeCallbacks(warmVoiceRunnable)
        exitFullscreenHandwriting()
        dismissAiPanel()
        memoryAssistant?.onFinish()
        keyboardView?.cancelHomeHandwriting()
        endVoiceSession()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        exitFullscreenHandwriting()
        dismissAiPanel()
        memoryAssistant?.onFinish()
        keyboardView?.cancelHomeHandwriting()
        endVoiceSession()
        controller?.reset()
        super.onFinishInput()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(warmVoiceRunnable)
        if (debugInstanceForTesting === this) debugInstanceForTesting = null
        exitFullscreenHandwriting(refreshWindow = false)
        ThemeRepository.removeListener(themeListener)
        dismissAiPanel()
        rootView = null
        endVoiceSession()
        voiceController?.release()
        voiceController = null
        voiceOverlay = null
        candidateBar = null
        controller?.reset()
        controller = null
        keyboardView?.listener = null
        keyboardView?.editToolbar?.listener = null
        keyboardView?.release()
        keyboardView = null
        cachedInputView = null
        lexiconProvider.onReady = null
        super.onDestroy()
    }

    /** M14 首页快捷工具与实际能力一一对应；安全域只允许布局、主题、收起与纯符号这类不读数据的动作。 */
    private fun handleQuickAction(action: QuickToolbarAction) {
        val keyboard = keyboardView ?: return
        when (action) {
            QuickToolbarAction.CLIPBOARD -> {
                if (secureInput) toastSecureBlocked() else if (!keyboard.openPanel(PanelKind.CLIPBOARD)) toastSecureBlocked()
            }
            QuickToolbarAction.LAYOUT -> keyboard.openPanel(PanelKind.KEYBOARD_PICKER)
            QuickToolbarAction.THEME -> keyboard.cycleTheme()
            QuickToolbarAction.VOICE -> onMicClicked()
            QuickToolbarAction.EMOJI -> if (secureInput) toastSecureBlocked() else keyboard.openPanel(PanelKind.EMOJI)
            QuickToolbarAction.SYMBOLS -> keyboard.openPanel(PanelKind.SYMBOLS)
            QuickToolbarAction.PHRASES -> if (secureInput) toastSecureBlocked() else keyboard.reopenClipboardTab(1)
            QuickToolbarAction.EDIT -> if (secureInput) toastSecureBlocked() else keyboard.openPanel(PanelKind.EDIT)
            QuickToolbarAction.AI -> if (secureInput) toastSecureBlocked() else showAiPanel()
            QuickToolbarAction.TOOL_EDIT -> if (secureInput) toastSecureBlocked() else keyboard.openPanel(PanelKind.TOOL_EDIT)
            QuickToolbarAction.SETTINGS -> if (secureInput) toastSecureBlocked() else openSettings()
            QuickToolbarAction.COLLAPSE -> requestHideSelf(0)
        }
    }

    private fun toastSecureBlocked() {
        Toast.makeText(this, R.string.editor_secure_blocked, Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------ AI 润句浮层

    private fun showAiPanel() {
        if (secureInput) return
        val input = controller ?: return
        val root = rootView as? FrameLayout ?: return
        keyboardView?.closePanel()
        keyboardView?.cancelHomeHandwriting()
        endVoiceSession()
        dismissAiPanel()
        val panel = AiPanelView(this, input) { dismissAiPanel() }
        aiPanel = panel
        root.addView(panel, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))
    }

    private fun dismissAiPanel() {
        val panel = aiPanel ?: return
        aiPanel = null
        (panel.parent as? android.view.ViewGroup)?.removeView(panel)
    }

    // ------------------------------------------------------------ 语音 UI

    /** 宽空格按住达到长按阈值：开始一轮语音；松手由 finishVoiceHold 立即收尾。 */
    private fun startVoiceHold() {
        if (secureInput) return
        val voice = voiceController ?: return
        val overlay = voiceOverlay ?: return
        if (!voice.hasPermission()) {
            voiceHoldActive = true
            positionVoiceOverlay()
            overlay.showPermission()
            return
        }
        if (voice.state == VoiceController.State.LISTENING ||
            voice.state == VoiceController.State.FINALIZING ||
            voice.state == VoiceController.State.LOADING
        ) return
        voiceHoldActive = true
        voiceHoldReleasedHide = false
        rootView?.removeCallbacks(hideVoiceAfterResult)
        overlay.newSession()
        positionVoiceOverlay()
        overlay.showPreparing()
        mainHandler.removeCallbacks(warmVoiceRunnable)
        prepareVoiceLexicon()
        voice.start()
    }

    /** 每次新听写读取加密词典一次：构造纯规则器并把小预算上下文交给:asr；明文仅驻留进程RAM。 */
    private fun prepareVoiceLexicon() {
        val entries = runCatching { VoiceLexiconStore.load(this) }.getOrDefault(emptyList())
        voiceLexiconCorrector = VoiceLexiconCorrector(entries)
        val (title, description, caption) = VoiceLexiconStore.contextFor(this, lastVoiceStableText)
        voiceController?.setLexiconContext(title, description, caption)
    }

    private fun finishVoiceHold() {
        if (!voiceHoldActive) return
        voiceHoldActive = false
        val voice = voiceController ?: return
        when (voice.state) {
            VoiceController.State.LISTENING -> {
                // 松手只是停止录音；浮层留在“正在转文字”，最后一段 onFinal/READY 后再收起。
                voiceHoldReleasedHide = true
                voice.stop()
            }
            VoiceController.State.FINALIZING -> {
                voiceHoldReleasedHide = true
                voiceOverlay?.showFinalizing(holdingReleased = true)
            }
            VoiceController.State.LOADING -> {
                voiceHoldReleasedHide = true
                voice.cancel()
                hideVoiceOverlay()
            }
            else -> hideVoiceOverlay()
        }
    }

    /** 麦克风键：未授权先提示；聆听中再点=停止；识别中/加载中忽略。 */
    private fun onMicClicked() {
        if (secureInput) return
        val voice = voiceController ?: return
        val overlay = voiceOverlay ?: return
        if (!voice.hasPermission()) {
            positionVoiceOverlay()
            overlay.showPermission()
            return
        }
        when (voice.state) {
            VoiceController.State.LISTENING -> {
                voiceHoldReleasedHide = false
                voice.stop()
            }
            VoiceController.State.FINALIZING, VoiceController.State.LOADING -> Unit
            else -> {
                voiceHoldReleasedHide = false
                rootView?.removeCallbacks(hideVoiceAfterResult)
                overlay.newSession()
                positionVoiceOverlay()
                overlay.showPreparing()
                mainHandler.removeCallbacks(warmVoiceRunnable)
                prepareVoiceLexicon()
                voice.start()
            }
        }
    }

    /** 收起浮层并取消当前语音段（切输入框、收键盘、返回键都走这里）。 */
    private fun endVoiceSession() {
        voiceHoldActive = false
        voiceHoldReleasedHide = false
        rootView?.removeCallbacks(hideVoiceAfterResult)
        voiceController?.cancel()
        controller?.discardVoicePartial()
        hideVoiceOverlay()
    }

    private fun hideVoiceOverlay() {
        rootView?.removeCallbacks(hideVoiceAfterResult)
        voiceOverlay?.hide()
        setVoiceListening(false)
    }

    /**
     * M15 语音“搜索”：把当前已经显示在面板里的识别字幕交给系统浏览器搜索；没有字幕只提示先说话，
     * 不猜测、不自动结束语音。真正发起搜索前先结束并收起本轮语音，避免最后一段又写入输入框。
     */
    private fun searchVoiceTranscript() {
        val text = voiceOverlay?.currentTranscript()?.trim().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(this, R.string.voice_search_need_text, Toast.LENGTH_SHORT).show()
            return
        }
        endVoiceSession()
        try {
            startActivity(
                Intent(Intent.ACTION_WEB_SEARCH)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(SearchManager.QUERY, text),
            )
        } catch (e: RuntimeException) {
            Log.w(TAG, "voice search launch failed (${e.javaClass.simpleName})")
            Toast.makeText(this, R.string.voice_search_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * M15 语音“翻译”：使用用户在设置中已配置的 OpenAI 兼容模型，仅将 system prompt 换成翻译；
     * 中文为主→英文、否则→中文，译文成功后上屏。没有字幕/没有配置模型都明确提示，
     * 不伪造译文，也不把字幕发往用户未配置的端点。
     */
    private fun translateVoiceTranscript() {
        val text = voiceOverlay?.currentTranscript()?.trim().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(this, R.string.voice_translate_need_text, Toast.LENGTH_SHORT).show()
            return
        }
        val config = AiSettings.load(this)
        if (config.model.isBlank() || config.endpoint.isBlank()) {
            Toast.makeText(this, R.string.voice_translate_need_ai, Toast.LENGTH_LONG).show()
            return
        }
        endVoiceSession()
        Toast.makeText(this, R.string.voice_translating, Toast.LENGTH_SHORT).show()
        Thread({
            val outcome = AiClient.translate(config, text)
            mainHandler.post {
                when (outcome) {
                    is AiClient.Outcome.Success -> {
                        val controller = this@ErciImeService.controller
                        if (controller == null) {
                            Toast.makeText(this@ErciImeService, R.string.voice_search_unavailable, Toast.LENGTH_SHORT).show()
                        } else {
                            controller.commitVoiceText(outcome.text)
                            Toast.makeText(this@ErciImeService, R.string.voice_translation_done, Toast.LENGTH_SHORT).show()
                        }
                    }
                    is AiClient.Outcome.Failure -> Toast.makeText(
                        this@ErciImeService,
                        getString(R.string.voice_translation_failed, AiClient.message(outcome)),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }, "erci-voice-translate").apply { isDaemon = true }.start()
    }

    /** 语音聆听态同时点亮工具栏麦克风与宽空格麦克风。 */
    private fun setVoiceListening(active: Boolean) {
        candidateBar?.setListening(active)
        keyboardView?.setListening(active)
    }

    /** 语音大底板铺满输入法自身窗口（不改变键盘根底部的安全区，也不盖住键盘上方的宿主内容）。 */
    private fun positionVoiceOverlay() {
        val overlay = voiceOverlay ?: return
        val params = overlay.layoutParams as? FrameLayout.LayoutParams ?: return
        val sheetHeight = dp(KEYBOARD_TOTAL_HEIGHT_DP)
        if (params.topMargin != 0 || params.height != sheetHeight) {
            params.topMargin = 0
            params.height = sheetHeight
            overlay.layoutParams = params
        }
    }

    /**
     * 安全域判定按 ADR §5.6 的「class + variation 成对」规则：
     * TEXT+PASSWORD / VISIBLE_PASSWORD / WEB_PASSWORD、NUMBER+NUMBER_VARIATION_PASSWORD；
     * DATETIME+DATE（variation 同为 0x10）不得误判。
     * 宿主显式声明 IME_FLAG_NO_PERSONALIZED_LEARNING 时也按安全域处理。
     */
    private fun isSecureInput(info: EditorInfo?): Boolean {
        val type = info?.inputType ?: return false
        val inputClass = type and InputType.TYPE_MASK_CLASS
        val variation = type and InputType.TYPE_MASK_VARIATION
        val password = when (inputClass) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD

            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
        if (password) return true
        val imeOptions = info?.imeOptions ?: 0
        return (imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
    }

    /** 手势导航条或屏底刘海占用的高度；旧系统回退到软键盘能拿到的系统窗口底部 inset。 */
    private fun bottomSystemInset(insets: WindowInsets): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            insets.getInsets(WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout()).bottom
        } else {
            @Suppress("DEPRECATION")
            insets.systemWindowInsetBottom
        }

    private fun topSystemInset(insets: WindowInsets): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            insets.getInsets(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()).top
        } else {
            @Suppress("DEPRECATION")
            insets.systemWindowInsetTop
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** 仅 debuggable 构建：供 debug-only M0ProbeActivity 注入“伪语音回调”验证宿主实时写入，不接触真实音频。 */
    private fun isDebuggableForTesting(): Boolean =
        (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    fun debugInjectVoicePartialForTesting(text: String) {
        if (!isDebuggableForTesting()) return
        controller?.showVoicePartial(text)
    }

    fun debugInjectVoiceFinalForTesting(text: String) {
        if (!isDebuggableForTesting()) return
        controller?.commitVoiceText(text)
    }

    companion object {
        @Volatile
        var debugInstanceForTesting: ErciImeService? = null
        private const val TAG = "ErciIme"
        const val KEYBOARD_TOTAL_HEIGHT_DP = 276
        const val CANDIDATE_BAR_HEIGHT_DP = 52
        const val KEYBOARD_BODY_HEIGHT_DP = 224

        const val RESULT_HIDE_MS = 700L

        /** 键盘首帧与候选就绪后再预热模型，避免在打开键盘的第一瞬间抢 CPU/磁盘。 */
        private const val VOICE_WARMUP_DELAY_MS = 1_200L

        /** M9 柔光玻璃板上缘圆角。 */
        const val GLASS_CORNER_RADIUS_DP = 26
    }
}
