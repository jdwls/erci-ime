package com.erci.ime.ui.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Binder
import android.os.Build
import android.os.IBinder
import com.erci.ime.R
import com.erci.link.account.AccountCredentials
import com.erci.link.account.AccountLinkEvent
import com.erci.link.account.AccountLinkHistory
import com.erci.link.account.AccountLinkNode
import com.erci.link.account.AccountPeer
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Android 端按需前台服务：只有用户点“开始自动配对”才联网/监听，不进入输入法首帧。 */
class AccountLinkService : Service() {
    inner class LocalBinder : Binder() {
        fun statusText(): String = status
        fun isActive(): Boolean = node != null
        fun stopPairing() = this@AccountLinkService.stopPairing()
        /** 网络写必须在工作线程；返回真实结果给页面，错误不含文本/密钥。 */
        fun sendClipboard(text: String): Result<Int> = runCatching {
            val count = worker.submit(java.util.concurrent.Callable { requireNotNull(node) { "自动配对未开启" }.sendClipboard(text) }).get(3, java.util.concurrent.TimeUnit.SECONDS)
            if (count > 0) history?.append(AccountLinkHistory.Record("OUT", "clipboard", "加密文字", text, 0, System.currentTimeMillis()))
            count
        }
        fun lastReceived(): String = lastReceived
        /** 由页面后台线程调用；不把文件/网络工作放到主线程。 */
        fun sendFile(file: java.io.File): Result<Int> = runCatching { requireNotNull(node) { "自动配对未开启" }.sendFileToAll(file) }
        fun isFileSendCancelled(): Boolean = node?.wasFileSendCancelled() == true
        fun receivedDirectory(): java.io.File = java.io.File(getExternalFilesDir("ErciLink") ?: filesDir, "received")
        fun history(): List<AccountLinkHistory.Record> = history?.load().orEmpty()
        fun clearHistory() { history?.clear() }
        fun deleteHistory(record: AccountLinkHistory.Record): Boolean = history?.delete(record) == true
        fun transferPercent(): Int = filePercent
        fun isTransferring(): Boolean = fileTransferring
        fun cancelFileSend() { node?.cancelFileSend() }
        /** 直达目标：只发送给选中的已认证设备；离线不回退广播。 */
        fun sendClipboardTo(text: String, targetDeviceId: String): Result<Int> = runCatching {
            val count = worker.submit(java.util.concurrent.Callable { requireNotNull(node) { "自动配对未开启" }.sendClipboardTo(text, targetDeviceId) }).get(3, java.util.concurrent.TimeUnit.SECONDS)
            if (count > 0) history?.append(AccountLinkHistory.Record("OUT", "clipboard", "加密文字", text, 0, System.currentTimeMillis()))
            count
        }
        fun sendFileTo(file: java.io.File, targetDeviceId: String): Result<Long> = runCatching { requireNotNull(node) { "自动配对未开启" }.sendFileTo(file, targetDeviceId) }
        fun shareTargetName(deviceId: String): String? = synchronized(shareTargetLock) { shareTargetPeers[deviceId]?.name }
        fun isAutoClipboardEnabled(): Boolean = autoClipboard
        /** 仅控制自动监听/自动回放；手动发送、加密历史与文件传输不受影响。偏好只保存布尔值。 */
        fun setAutoClipboardEnabled(enabled: Boolean) {
            autoClipboard = enabled
            getSharedPreferences("erci_account_link", MODE_PRIVATE).edit().putBoolean("auto_clipboard", enabled).apply()
            if (!enabled) stopClipboardListening() else if (node != null) main.post { startClipboardListening() }
        }
    }

    @Volatile private var status = "尚未开启"
    @Volatile private var lastReceived = ""
    @Volatile private var history: AccountLinkHistory? = null
    @Volatile private var filePercent = -1
    @Volatile private var fileTransferring = false
    @Volatile private var node: AccountLinkNode? = null
    @Volatile private var autoClipboard = true
    private val shareTargetLock = Any()
    private val shareTargetPeers = LinkedHashMap<String, AccountPeer>()
    private val binder = LocalBinder()
    /** PBKDF2 120k 在主线程会触发 ANR：后台单线程创建，代次保证最后一次启动请求获胜。 */
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "erci-account-link-service").apply { isDaemon = true } }
    private val generation = AtomicInteger(0)
    private val main = Handler(Looper.getMainLooper())
    private var clipboard: ClipboardManager? = null
    private var clipboardListening = false
    /** 剪贴板摘要去重/回声抑制：只保存最近文本 SHA-256，不保存明文；系统可能对同一次写入回调多次。 */
    private val clipboardDigestLock = Any()
    @Volatile private var lastClipboardDigest: String? = null
    @Volatile private var lastClipboardDigestAt = 0L
    @Volatile private var lastClipboardWasRemote = false
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { onClipboardChanged() }

    override fun onCreate() {
        super.onCreate()
        autoClipboard = getSharedPreferences("erci_account_link", MODE_PRIVATE).getBoolean("auto_clipboard", true)
        // 进程可能被系统回收：旧动态目标没有活跃认证连接，启动先撤回，不把陈旧设备当在线。
        AccountLinkShareTargets.clear(this)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()
        if (intent?.action == ACTION_STOP) {
            stopPairing()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_SEND_CLIPBOARD) {
            val text = intent.getStringExtra(EXTRA_CLIPBOARD_TEXT).orEmpty()
            worker.execute {
                val sent = runCatching { requireNotNull(node) { "自动配对未开启" }.sendClipboard(text) }
                if (sent.getOrNull()?.let { it > 0 } == true) runCatching { history?.append(AccountLinkHistory.Record("OUT", "clipboard", "加密文字", text, 0, System.currentTimeMillis())) }
                status = sent.fold({ "已加密发送到 $it 台在线设备 · 当前连接 ${node?.peerCount ?: 0}" }, { "发送失败：${it.message ?: "未知错误"} · 当前连接 ${node?.peerCount ?: 0}" })
                updateNotification(status)
            }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_SEND_FILE) {
            val path = intent.getStringExtra(EXTRA_FILE_PATH).orEmpty()
            worker.execute {
                val sent = runCatching { requireNotNull(node) { "自动配对未开启" }.sendFile(java.io.File(path)) }
                status = sent.fold({ "文件已加密发送（$it 字节）" }, { "文件发送失败：${it.message ?: it.javaClass.simpleName}" })
                updateNotification(status)
            }
            return START_NOT_STICKY
        }
        val suppliedAccount = intent?.getStringExtra(EXTRA_ACCOUNT).orEmpty()
        val suppliedPassword = intent?.getStringExtra(EXTRA_PASSWORD).orEmpty()
        // START_STICKY 进程重建或 intent 未携带凭据时，从 Android Keystore 解密已长期保存的账号密码。
        val stored = if (suppliedAccount.isBlank() || suppliedPassword.isBlank()) AccountSecretStore.load(this) else null
        val account = suppliedAccount.ifBlank { stored?.first.orEmpty() }
        val password = suppliedPassword.ifBlank { stored?.second.orEmpty() }
        val invalid = AccountLinkNode.validate(account, password)
        if (invalid != null) {
            status = invalid
            stopPairing()
            return START_NOT_STICKY
        }
        val gen = generation.incrementAndGet()
        clearShareTargets()
        status = "正在启动加密连接…"
        updateNotification(status)
        worker.execute {
            if (gen != generation.get()) return@execute
            node?.stop(); node = null
            val name = listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }.joinToString(" ").take(48)
            val created = AccountLinkNode(AccountCredentials(account, password), localName = name.ifBlank { "Android" }, platform = "android", onEvent = ::onNodeEvent, receiveDir = java.io.File(getExternalFilesDir("ErciLink") ?: filesDir, "received"))
            if (gen != generation.get()) { created.stop(); return@execute }
            val outcome = try {
                created.start().fold({ Result.success(Unit) }, { Result.failure(IllegalStateException(it.message ?: "端口被占用或网络不可用")) })
            } catch (t: Throwable) { Result.failure(t) }
            if (gen != generation.get()) { created.stop(); return@execute }
            status = outcome.fold(
                onSuccess = { "正在同一局域网寻找同一账号的设备…" },
                onFailure = { "启动失败：${it.message ?: "端口被占用或网络不可用"}" },
            )
            node = if (outcome.isSuccess) created else null.also { created.stop() }
            if (outcome.isSuccess) runCatching { history = AccountLinkHistory(java.io.File(filesDir, "erci-link-history.bin").toPath(), created.historyKey()) }
                .onFailure { history = null; status += " · 历史暂不可用：${it.javaClass.simpleName}" }
            updateNotification(status)
            if (outcome.isSuccess && autoClipboard) main.post { startClipboardListening() }
        }
        // 进程被系统回收后由 START_STICKY 的 null intent 重建，并从受保护存储恢复凭据继续配对。
        return START_STICKY
    }

    /** 在线设备集合和系统快捷方式更新在同一锁内排序，避免并发断开/配对把旧集合最后写回系统。 */
    private fun updateShareTargets(event: AccountLinkEvent) {
        synchronized(shareTargetLock) {
            when (event) {
                is AccountLinkEvent.Paired -> shareTargetPeers[event.peer.deviceId] = event.peer
                is AccountLinkEvent.Disconnected -> shareTargetPeers.remove(event.peerId)
                else -> return
            }
            AccountLinkShareTargets.publish(this, shareTargetPeers.values.toList())
        }
    }

    private fun clearShareTargets() {
        synchronized(shareTargetLock) {
            shareTargetPeers.clear()
            AccountLinkShareTargets.clear(this)
        }
    }

    private fun onNodeEvent(event: AccountLinkEvent) {
        if (event is AccountLinkEvent.Paired || event is AccountLinkEvent.Disconnected) updateShareTargets(event)
        status = when (event) {
            is AccountLinkEvent.Listening -> "正在同一局域网寻找同一账号的设备…"
            is AccountLinkEvent.Paired -> "已配对：${event.peer.name}（${event.peer.platform}） · 在线连接 ${node?.peerCount ?: 0}"
            is AccountLinkEvent.AuthenticationFailed -> "认证未通过：请确认两端账号、密码完全一致"
            is AccountLinkEvent.Disconnected -> "对方已断开，继续自动寻找设备…"
            is AccountLinkEvent.Error -> "网络提示：${event.message}"
            is AccountLinkEvent.Clipboard -> {
                lastReceived = event.text
                val replay = autoClipboard
                if (replay) writeSystemClipboard(event.text)
                "收到加密文字（${event.text.length} 字符） · 在线连接 ${node?.peerCount ?: 0}；" + if (replay) "已自动回放到剪贴板" else "自动同步已关闭，未写入剪贴板"
            }
            is AccountLinkEvent.FileProgress -> { filePercent = if (event.total > 0) ((event.received * 100) / event.total).toInt().coerceIn(0, 100) else 0; fileTransferring = event.received < event.total; "正在传输 ${event.name}：${event.received}/${event.total} 字节（$filePercent%）" }
            is AccountLinkEvent.FileReceived -> { fileTransferring = false; filePercent = 100; "文件已接收并校验：${event.name}（${event.bytes} 字节）" }
            is AccountLinkEvent.FileSent -> { fileTransferring = false; filePercent = 100; "文件已发送：${event.name}（${event.bytes} 字节）" }
            is AccountLinkEvent.FileError -> { fileTransferring = false; "文件传输失败：${event.message}" }
        }
        runCatching {
            when (event) {
                is AccountLinkEvent.Clipboard -> history?.append(AccountLinkHistory.Record("IN", "clipboard", "加密文字", event.text, 0, System.currentTimeMillis()))
                is AccountLinkEvent.FileReceived -> history?.append(AccountLinkHistory.Record("IN", "file", event.name, event.path, event.bytes, System.currentTimeMillis()))
                is AccountLinkEvent.FileSent -> history?.append(AccountLinkHistory.Record("OUT", "file", event.name, "", event.bytes, System.currentTimeMillis()))
                is AccountLinkEvent.FileError -> if (event.transferId != "unknown") Unit
                else -> Unit
            }
        }
        updateNotification(status)
    }

    private fun digest(text: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun startClipboardListening() {
        if (!autoClipboard || clipboardListening) return
        val cm = getSystemService(ClipboardManager::class.java) ?: return
        clipboard = cm; cm.addPrimaryClipChangedListener(clipListener); clipboardListening = true
    }

    private fun stopClipboardListening() {
        if (!clipboardListening) return
        runCatching { clipboard?.removePrimaryClipChangedListener(clipListener) }
        clipboardListening = false
        synchronized(clipboardDigestLock) { lastClipboardDigest = null; lastClipboardDigestAt = 0L; lastClipboardWasRemote = false }
    }

    /** 默认输入法的UID可读取后台剪贴板；只发送非敏感、单条纯文本，敏感标记内容丢弃。 */
    private fun onClipboardChanged() {
        if (!autoClipboard) return
        val cm = clipboard ?: return
        val clip = runCatching { cm.primaryClip }.getOrNull() ?: return
        val desc = clip.description
        val sensitive = desc.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
        if (sensitive) return
        val text = runCatching { if (clip.itemCount == 1) clip.getItemAt(0).coerceToText(this).toString() else "" }.getOrNull().orEmpty()
        if (text.isBlank() || text.toByteArray(Charsets.UTF_8).size > 65536) return
        val d = digest(text)
        val now = android.os.SystemClock.elapsedRealtime()
        val skip = synchronized(clipboardDigestLock) {
            // 远端回写窗口内同一摘要的多次回调全部忽略；本机一次复制也可能回调两次，短暂去抖但不永久吞掉再次复制。
            val window = if (lastClipboardWasRemote) 3000L else 900L
            if (d == lastClipboardDigest && now - lastClipboardDigestAt in 0..window) { lastClipboardDigestAt = now; true }
            else { lastClipboardDigest = d; lastClipboardDigestAt = now; lastClipboardWasRemote = false; false }
        }
        if (skip) return
        worker.execute {
            if (!autoClipboard) return@execute
            val current = node ?: return@execute
            if (current.peerCount == 0) return@execute
            val sent = runCatching { current.sendClipboard(text) }
            if (sent.getOrNull()?.let { it > 0 } == true) {
                runCatching { history?.append(AccountLinkHistory.Record("OUT", "clipboard", "加密文字", text, 0, System.currentTimeMillis())) }
                status = "已自动同步剪贴板文字到 ${sent.getOrNull()} 台在线设备"
                updateNotification(status)
            }
        }
    }

    private fun writeSystemClipboard(text: String) {
        if (text.isEmpty() || text.toByteArray(Charsets.UTF_8).size > 65536) return
        val d = digest(text)
        main.post {
            if (!autoClipboard) return@post
            synchronized(clipboardDigestLock) { lastClipboardDigest = d; lastClipboardDigestAt = android.os.SystemClock.elapsedRealtime(); lastClipboardWasRemote = true }
            runCatching { clipboard?.setPrimaryClip(ClipData.newPlainText("ErciLink", text)) }
        }
    }

    private fun stopPairing() {
        generation.incrementAndGet()
        clearShareTargets()
        stopClipboardListening()
        node?.stop(); node = null
        status = "已停止自动配对"
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
        clearShareTargets()
        stopClipboardListening()
        generation.incrementAndGet()
        node?.stop(); node = null
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun ensureForeground() {
        val channelId = "erci_account_link"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            (getSystemService(NotificationManager::class.java)).createNotificationChannel(
                NotificationChannel(channelId, "ErciLink 自动配对", NotificationManager.IMPORTANCE_LOW).apply { description = "仅在主动开启跨设备自动配对时运行" })
        }
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, channelId) else @Suppress("DEPRECATION") Notification.Builder(this)
        val built = notification.setSmallIcon(R.mipmap.ic_launcher).setContentTitle("ErciLink 自动配对")
            .setContentText(status).setOngoing(true).build()
        startForeground(NOTIF_ID, built)
    }

    private fun updateNotification(text: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID,
                Notification.Builder(this, "erci_account_link").setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle("ErciLink 自动配对").setContentText(text).setOngoing(true).build())
        }
    }

    companion object {
        const val EXTRA_ACCOUNT = "erci.link.account"
        const val EXTRA_PASSWORD = "erci.link.password"
        const val ACTION_STOP = "com.erci.ime.link.STOP_ACCOUNT_PAIRING"
        const val ACTION_SEND_CLIPBOARD = "com.erci.ime.link.SEND_CLIPBOARD"
        const val EXTRA_CLIPBOARD_TEXT = "erci.link.clipboardText"
        const val ACTION_SEND_FILE = "com.erci.ime.link.SEND_FILE"
        const val EXTRA_FILE_PATH = "erci.link.filePath"
        private const val NOTIF_ID = 47833
    }
}
