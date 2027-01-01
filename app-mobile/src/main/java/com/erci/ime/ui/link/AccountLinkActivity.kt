package com.erci.ime.ui.link

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.erci.ime.ui.theme.ThemePalette
import com.erci.ime.ui.theme.ThemeRepository
import com.erci.link.account.AccountCredentials
import com.erci.link.account.AccountLinkNode
import com.erci.link.account.AccountLinkHistory
import android.content.ClipData
import android.content.ClipboardManager

/** 账号密码自动配对页（不提供六位码/二维码，不申请相机）。 */
class AccountLinkActivity : Activity() {
    private lateinit var palette: ThemePalette
    private lateinit var account: EditText
    private lateinit var password: EditText
    private lateinit var action: TextView
    private lateinit var status: TextView
    private lateinit var error: TextView
    private lateinit var historyHost: LinearLayout
    private lateinit var transferBar: ProgressBar
    private lateinit var cancelTransfer: TextView
    private lateinit var autoClipboard: CheckBox
    private var historySignature: String? = null
    private var binder: AccountLinkService.LocalBinder? = null
    private var bound = false
    private var binding = false
    private var autoStarted = false
    private val handler = Handler(Looper.getMainLooper())
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            binder = service as? AccountLinkService.LocalBinder
            bound = binder != null
            binding = false
            tick()
            if (!bound) handler.removeCallbacks(poll) else { handler.removeCallbacks(poll); handler.postDelayed(poll, 450) }
        }
        override fun onServiceDisconnected(name: ComponentName?) { binder = null; bound = false; binding = false }
    }
    private val poll = object : Runnable {
        override fun run() {
            tick(); if (bound) handler.postDelayed(this, 450)
        }
    }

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
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(18), dp(10), dp(18), dp(6)); minimumHeight = dp(58) }
        bar.addView(TextView(this).apply {
            text = "‹"; textSize = 34f; includeFontPadding = false; gravity = Gravity.CENTER; setTextColor(palette.panelText)
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(palette.panelCard); setStroke(dp(1), palette.panelCardStroke) }
            contentDescription = "返回"; setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        bar.addView(TextView(this).apply { text = "跨设备自动配对"; textSize = 21f; includeFontPadding = false; typeface = Typeface.create("sans-serif-medium", Typeface.BOLD); gravity = Gravity.CENTER; setTextColor(palette.panelText) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(View(this), LinearLayout.LayoutParams(dp(44), dp(44)))
        root.addView(bar)
        val scroll = ScrollView(this).apply { isFillViewport = true; overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(10), dp(18), dp(32)) }
        scroll.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(TextView(this).apply {
            text = "同一 Wi-Fi 下的 Windows 电脑与手机填写相同账号、相同密码，即自动发现并完成双向身份校验。无需互联码或扫码，不申请相机权限。"
            textSize = 14f; setTextColor(palette.panelSecondary); setLineSpacing(dpF(3f), 1f)
        })
        val savedCredentials = AccountSecretStore.load(this)
        content.addView(card().apply {
            addView(fieldLabel("账号"))
            account = input("例如：home@example", false).apply {
                setText(savedCredentials?.first ?: AccountSecretStore.legacyAccount(this@AccountLinkActivity)); setSelection(text.length)
            }
            addView(account)
            addView(fieldLabel("密码"))
            password = input("至少8个字符；与账号一起由 Android Keystore 加密保存", true).apply {
                if (savedCredentials != null) { setText(savedCredentials.second); setSelection(text.length) }
            }
            addView(password)
            error = TextView(this@AccountLinkActivity).apply { textSize = 12.5f; setTextColor(palette.danger); setPadding(dp(3), dp(8), dp(3), 0); visibility = View.GONE }
            addView(error)
            action = primaryButton("开始自动配对")
            action.setOnClickListener { toggle() }
            addView(action)
            addView(fieldLabel("加密文字（仅发送到已配对在线设备）"))
            val outbound = input("输入要加密发送的纯文本，≤64KiB", false)
            addView(outbound)
            val send = primaryButton("加密发送文字")
            send.setOnClickListener {
                val text = outbound.text.toString()
                val service = binder
                if (service == null || !service.isActive()) {
                    error.text = "请先开启配对并等待对方在线"; error.visibility = View.VISIBLE; return@setOnClickListener
                }
                service.sendClipboard(text).fold(
                    onSuccess = { count -> outbound.setText(""); error.visibility = View.GONE; status.text = "已加密发送到 $count 台在线设备" },
                    onFailure = { e -> error.text = e.message ?: "发送失败"; error.visibility = View.VISIBLE }
                )
            }
            addView(send)
            val pickFile = primaryButton("选择文件并加密发送")
            pickFile.setOnClickListener {
                val service = binder
                if (service == null || !service.isActive()) { error.text = "请先开启配对并等待对方在线"; error.visibility = View.VISIBLE }
                else startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQUEST_SEND_FILE)
            }
            addView(pickFile)
            error.text = "文件通过1MiB加密分块发送；接收并校验成功的文件保存到 ${binder?.receivedDirectory()?.absolutePath ?: getExternalFilesDir("ErciLink")?.resolve("received")?.absolutePath ?: (filesDir.absolutePath + "/received")}"
            error.setTextColor(palette.panelSecondary)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(18) })
        content.addView(TextView(this).apply {
            text = "当前状态"; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; setTextColor(palette.panelSecondary)
            includeFontPadding = false; setPadding(dp(6), dp(24), 0, dp(10))
        })
        content.addView(card().apply {
            addView(TextView(this@AccountLinkActivity).apply { text = "●"; textSize = 13f; setTextColor(palette.accent); includeFontPadding = false })
            status = TextView(this@AccountLinkActivity).apply { text = "尚未开启。开启后仅在前台配对服务运行时使用本机局域网与网络权限。"; textSize = 15f; setTextColor(palette.panelText); setPadding(0, dp(8), 0, dp(4)); setLineSpacing(dpF(3f), 1f) }
            addView(status)
            transferBar = ProgressBar(this@AccountLinkActivity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; visibility = View.GONE }
            addView(transferBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10)).apply { topMargin = dp(12) })
            cancelTransfer = primaryButton("取消当前文件发送").apply { visibility = View.GONE; setOnClickListener { binder?.cancelFileSend(); status.text = "正在取消…已发送的整块保留供续传" } }
            addView(cancelTransfer)
            autoClipboard = CheckBox(this@AccountLinkActivity).apply {
                text = "自动同步剪贴板文字（仅非敏感单条文本）"; textSize = 13.5f; setTextColor(palette.panelText); setPadding(0, dp(6), 0, 0)
                isChecked = true
                setOnCheckedChangeListener { _, checked -> binder?.setAutoClipboardEnabled(checked) }
            }
            addView(autoClipboard)
            addView(TextView(this@AccountLinkActivity).apply {
                text = "安全说明：账号密码使用 Android Keystore 内的不可导出密钥经 AES-256-GCM 加密后长期保存在本机；不保存明文、不上传、不写日志，卸载应用或清除应用数据会删除本机副本。传输文字与文件均端到端加密。关闭自动同步后不会自动发送本机剪贴板，也不会把来文写入系统剪贴板；手动发送和文件传输仍可用。"
                textSize = 12.5f; setTextColor(palette.panelSecondary); setPadding(0, dp(12), 0, 0); setLineSpacing(dpF(3f), 1f)
            })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(TextView(this).apply { text = "加密历史（本地回放）"; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; setTextColor(palette.panelSecondary); setPadding(dp(6), dp(24), 0, dp(10)) })
        content.addView(card().apply {
            historyHost = LinearLayout(this@AccountLinkActivity).apply { orientation = LinearLayout.VERTICAL }; addView(historyHost)
            addView(primaryButton("清空加密历史").apply { setOnClickListener {
                val service = binder
                if (service == null) {
                    this@AccountLinkActivity.error.text = "服务尚未连接，请稍后重试"; this@AccountLinkActivity.error.visibility = View.VISIBLE
                } else {
                    service.clearHistory(); historySignature = null; tick()
                    this@AccountLinkActivity.error.text = "已清空本机加密历史"; this@AccountLinkActivity.error.setTextColor(palette.accentText); this@AccountLinkActivity.error.visibility = View.VISIBLE
                }
            } })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        // targetSdk 35 在 Android 15+ 强制 edge-to-edge，状态栏/挖孔不再自动推开内容；给整页根布局加安全区，返回按钮不再被时间/摄像头挖孔遮住。
        root.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                // 背景仍由 window 渐变铺满整屏，内容根布局避开状态栏、横向挖孔、手势导航与底部导航栏。
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            } else {
                @Suppress("DEPRECATION")
                val legacyTop = maxOf(insets.systemWindowInsetTop, if (Build.VERSION.SDK_INT >= 28) insets.displayCutout?.safeInsetTop ?: 0 else 0)
                @Suppress("DEPRECATION")
                view.setPadding(insets.systemWindowInsetLeft, legacyTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            insets
        }
        root.requestApplyInsets()
        if (savedCredentials != null) {
            // 已加密保存过：页面打开时自动恢复配对；若服务已在运行则只附着，不切换为停止。
            window.decorView.post {
                if (!autoStarted && !isFinishing && binder?.isActive() != true) { autoStarted = true; toggle() }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // 重新进入或由通知打开时也附着到已运行前台服务，避免错误显示“尚未开启”。
        if (!bound && !binding) {
            binding = bindService(Intent(this, AccountLinkService::class.java), connection, Context.BIND_AUTO_CREATE)
            handler.removeCallbacks(poll); handler.postDelayed(poll, 250)
        }
    }

    @Deprecated("Classic Activity file picker result for this minSdk26 app")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SEND_FILE || resultCode != RESULT_OK || data?.data == null) return
        val uri = data.data!!
        val service = binder ?: return
        error.visibility = View.GONE
        status.text = "正在准备文件并计算SHA-256…"
        Thread({
            val result = runCatching {
                val name = AccountLinkShareActivity.shareFileName(service.contentResolverQueryName(uri))
                var folder: java.io.File? = null
                try {
                    folder = java.io.File(cacheDir, "outbound-" + System.nanoTime()).apply { if (!mkdirs()) error("无法创建发送缓存目录") }
                    val tmp = java.io.File(folder, name)
                    contentResolver.openInputStream(uri)?.use { input -> tmp.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024); var total = 0L
                        while (true) { val n = input.read(buffer); if (n < 0) break; total += n; if (total > 4L * 1024 * 1024 * 1024) error("文件超过4GiB"); output.write(buffer, 0, n) }
                    } } ?: error("无法读取所选文件")
                    if (tmp.length() <= 0L) error("文件为空")
                    service.sendFile(tmp)
                } finally { folder?.deleteRecursively() }
            }
            runOnUiThread {
                result.fold(
                    onSuccess = { error.visibility = View.GONE },
                    onFailure = { error.text = "文件发送失败：${it.message ?: it.javaClass.simpleName}"; error.visibility = View.VISIBLE }
                )
            }
        }, "erci-outbound-file").start()
    }

    override fun onStop() {
        handler.removeCallbacks(poll)
        super.onStop()
    }

    private fun toggle() {
        if (binder?.isActive() == true) {
            binder?.stopPairing(); tick(); return
        }
        val a = account.text.toString(); val p = password.text.toString()
        val invalid = AccountLinkNode.validate(a, p)
        if (invalid != null) { error.text = invalid; error.visibility = View.VISIBLE; return }
        error.visibility = View.GONE
        // 先以 Android Keystore 保护的 AES-GCM 密文保存；失败则拒绝启动，不回退到明文。
        if (!AccountSecretStore.save(applicationContext, AccountCredentials.normalizeAccount(a), p)) {
            error.text = "账号密码无法安全保存到系统密钥库，未启动自动配对；请解锁后重试"
            error.visibility = View.VISIBLE
            return
        }
        val intent = Intent(this, AccountLinkService::class.java).setAction(Intent.ACTION_SYNC)
            .putExtra(AccountLinkService.EXTRA_ACCOUNT, a).putExtra(AccountLinkService.EXTRA_PASSWORD, p)
        startForegroundService(intent)
        // 密码框保持掩码显示，不主动清空；下次打开或系统重启服务时解密恢复。
        status.text = "正在启动局域网自动配对服务…"
        action.text = "停止自动配对"
        if (!bound) bindService(Intent(this, AccountLinkService::class.java), connection, Context.BIND_AUTO_CREATE)
        handler.removeCallbacks(poll); handler.postDelayed(poll, 450)
    }

    private fun tick() {
        val service = binder
        if (service != null) {
            val received = service.lastReceived()
            status.text = service.statusText() + if (received.isNotEmpty()) "\n最近收到：" + received else ""
            action.text = if (service.isActive()) "停止自动配对" else "开始自动配对"
            if (::autoClipboard.isInitialized && autoClipboard.isChecked != service.isAutoClipboardEnabled()) autoClipboard.isChecked = service.isAutoClipboardEnabled()
            val transferring = service.isTransferring()
            transferBar.visibility = if (service.transferPercent() >= 0) View.VISIBLE else View.GONE
            transferBar.progress = service.transferPercent().coerceAtLeast(0)
            cancelTransfer.visibility = if (transferring) View.VISIBLE else View.GONE
            val records = service.history()
            val sig = records.joinToString("|") { "${it.at}:${it.direction}:${it.kind}:${it.name}:${it.bytes}:${it.text.length}" }
            if (sig != historySignature && ::historyHost.isInitialized) {
                historySignature = sig; historyHost.removeAllViews()
                if (records.isEmpty()) historyHost.addView(TextView(this).apply { text = "暂无历史。收发成功的文字与文件会加密保存在本机。"; textSize = 13f; setTextColor(palette.panelSecondary); setPadding(dp(4), dp(8), dp(4), dp(8)) })
                for (index in records.indices.reversed().take(30)) {
                    val r = records[index]
                    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(8), dp(4), dp(8)) }
                    val label = (if (r.direction == "IN") "收到" else "发出") + if (r.kind == "clipboard") "文字：${r.text.take(36)}" else "文件：${r.name}（${r.bytes}字节）" + if (r.direction == "IN" && r.text.isNotEmpty()) "\n${r.text}" else ""
                    row.addView(TextView(this).apply { text = label; textSize = 13f; setTextColor(palette.panelText); maxLines = 4 }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    if (r.kind == "clipboard") row.addView(TextView(this).apply { text = "复制回放"; textSize = 12f; typeface = Typeface.DEFAULT_BOLD; setTextColor(palette.accentText); setPadding(dp(10), dp(7), dp(6), dp(7)); setOnClickListener { getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("ErciLink历史", r.text)); this@AccountLinkActivity.error.text = "已复制到剪贴板"; this@AccountLinkActivity.error.setTextColor(palette.accentText); this@AccountLinkActivity.error.visibility = View.VISIBLE } })
                    row.addView(TextView(this).apply { text = "删除"; textSize = 12f; typeface = Typeface.DEFAULT_BOLD; setTextColor(palette.panelSecondary); setPadding(dp(8), dp(7), dp(6), dp(7)); setOnClickListener {
                        if (service.deleteHistory(r)) {
                            historySignature = null; tick()
                            this@AccountLinkActivity.error.text = "已删除该条历史并重新加密保存"; this@AccountLinkActivity.error.setTextColor(palette.accentText); this@AccountLinkActivity.error.visibility = View.VISIBLE
                        } else {
                            this@AccountLinkActivity.error.text = "记录已不存在或加密历史不可读，未修改"; this@AccountLinkActivity.error.visibility = View.VISIBLE
                        }
                    } })
                    historyHost.addView(row)
                }
            }
            // 启动中的历史显示先保留轮询；服务处于空闲时才停止节拍（不强制解绑，避免 onStart 反复绑定）。
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        if (bound) runCatching { unbindService(connection) }
        bound = false
        super.onDestroy()
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(16), dp(18), dp(18))
        background = GradientDrawable().apply { cornerRadius = dpF(22f); setColor(palette.panelCard); setStroke(dp(1), palette.panelCardStroke) }
    }
    private fun fieldLabel(text: String): TextView = TextView(this).apply { this.text = text; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; setTextColor(palette.panelSecondary); setPadding(dp(3), dp(12), dp(3), dp(7)) }
    private fun input(hintText: String, secret: Boolean): EditText = EditText(this).apply {
        hint = hintText; textSize = 16f; setTextColor(palette.panelText); setHintTextColor(palette.panelSecondary)
        isSingleLine = true; setPadding(dp(14), 0, dp(14), 0)
        background = GradientDrawable().apply { cornerRadius = dpF(14f); setColor(palette.pinnedBg); setStroke(dp(1), palette.panelCardStroke) }
        if (secret) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
    }
    private fun primaryButton(label: String): TextView = TextView(this).apply {
        text = label; textSize = 16f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; includeFontPadding = false; setTextColor(Color.WHITE)
        background = GradientDrawable().apply { cornerRadius = dpF(17f); setColor(palette.primaryButtonBg) }
        isClickable = true; isFocusable = true; contentDescription = label
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply { topMargin = dp(18) }
    }
    private fun AccountLinkService.LocalBinder.contentResolverQueryName(uri: android.net.Uri): String? =
        this@AccountLinkActivity.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            ?.takeIf { it.isNotBlank() }

    private companion object { const val REQUEST_SEND_FILE = 1201 }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
    private fun dpF(v: Float): Float = v * resources.displayMetrics.density
}
