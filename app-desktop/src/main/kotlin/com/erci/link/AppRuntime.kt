package com.erci.link

import com.erci.link.account.AccountCredentials
import com.erci.link.account.AccountLinkEvent
import com.erci.link.account.AccountLinkNode
import com.erci.link.platform.DesktopDeviceInfo
import com.erci.link.protocol.FileOffer
import com.erci.link.protocol.Platform
import com.erci.link.protocol.Protocol
import com.erci.link.service.LinkService
import com.erci.link.service.ServiceStatus
import com.erci.link.service.TransferView
import com.erci.link.service.TxDirection
import com.erci.link.service.TxStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.nio.file.Path
import java.nio.file.Paths

/** 待用户确认的入站文件邀约（UI 对话框数据源）。 */
data class FilePrompt(
    val id: String,
    val peerId: String,
    val peerName: String,
    val offer: FileOffer,
    val createdAt: Long,
)

/** 配对码/二维码展示模型。 */
data class PairDisplay(
    val kind: String,
    /** 二维码模式为 `erci://pair?...` 正文；互联码模式为 6 位数字。 */
    val primary: String,
    val uri: String?,
    val expiresAt: Long,
)

/**
 * 桌面端运行时装配（ADR-02 §2.2）：把 [LinkService]（能力层）与界面所需的状态、用户审批回调绑在一起。
 * UI 只读这里的 StateFlow，不直接碰协议。
 */
class AppRuntime(
    val scope: CoroutineScope,
    val settingsStore: SettingsStore,
    val service: LinkService,
) {
    private val _settings = MutableStateFlow(settingsStore.load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _pairDisplay = MutableStateFlow<PairDisplay?>(null)
    val pairDisplay: StateFlow<PairDisplay?> = _pairDisplay.asStateFlow()

    private val _filePrompt = MutableStateFlow<FilePrompt?>(null)
    val filePrompt: StateFlow<FilePrompt?> = _filePrompt.asStateFlow()
    private var fileDecision: CompletableDeferred<Boolean>? = null

    /** 控制通道（第二实例唤起）回调，由窗口层注入「带到前台」。 */
    @Volatile
    var onActivate: (() -> Unit)? = null

    /** 托盘等外部入口请求切换页签；界面消费后清空。 */
    val requestedTab = MutableStateFlow<String?>(null)

    fun requestTab(tab: String) {
        requestedTab.value = tab
    }

    @Volatile
    var started: Boolean = false
        private set

    /** 启动协程里抛出的未预期异常摘要（供自检与 UI 展示，避免静默卡在「未运行」）。 */
    val lastStartError: StateFlow<String?> get() = _lastStartError
    private val _lastStartError = MutableStateFlow<String?>(null)

    fun start() {
        if (started) return
        started = true
        scope.launch {
            try {
                val status = service.start()
                Log.info("桌面服务启动 running=${status.running} port=${status.port}")
                service.refreshTrusted()
                // 入站文件由用户在对话框里确认（LinkService 默认的 approval 为空=拒绝）
                service.transfers.approval = { offer, peerId -> askFileApproval(offer, peerId) }
            } catch (t: Throwable) {
                Log.error("服务启动异常 err=${t.javaClass.simpleName} ${t.message ?: ""}", t)
                _lastStartError.value = "${t.javaClass.simpleName}: ${t.message ?: ""}"
            }
        }
    }

    private suspend fun askFileApproval(offer: FileOffer, peerId: String): Boolean {
        val item = FilePrompt(
            id = offer.transferId,
            peerId = peerId,
            peerName = service.trusted.value.firstOrNull { it.deviceId == peerId }?.name ?: peerId.take(8),
            offer = offer,
            createdAt = System.currentTimeMillis(),
        )
        val deferred = CompletableDeferred<Boolean>()
        fileDecision = deferred
        _filePrompt.value = item
        return try {
            deferred.await()
        } finally {
            if (_filePrompt.value?.id == item.id) _filePrompt.value = null
            if (fileDecision === deferred) fileDecision = null
        }
    }

    fun respondFile(id: String, accept: Boolean): Boolean {
        val cur = _filePrompt.value ?: return false
        if (cur.id != id) return false
        _filePrompt.value = null
        return fileDecision?.complete(accept) ?: false
    }

    fun beginQrPairing() {
        val p = service.beginQrPairing()
        _pairDisplay.value = PairDisplay("qr", p.uri, p.uri, p.token.createdAt + p.token.ttlMs)
    }

    fun beginCodePairing() {
        val p = service.beginCodePairing()
        _pairDisplay.value = PairDisplay("code", service.codeOf(p), p.uri, p.token.createdAt + p.token.ttlMs)
    }

    fun cancelPairing() {
        _pairDisplay.value = null
        service.pairing.cancelTokens()
    }

    fun setPaused(paused: Boolean) {
        service.setPaused(paused)
        _settings.value = settingsStore.load()
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val next = transform(settingsStore.load())
        settingsStore.save(next)
        _settings.value = next
    }

    private val accountLock = Any()
    @Volatile private var accountNode: AccountLinkNode? = null
    private val _accountStatus = MutableStateFlow("尚未开启。输入与手机相同的账号和密码后开启自动配对。")
    val accountStatus: StateFlow<String> = _accountStatus.asStateFlow()

    /** 账号密码只用于本次内存派生，密码不入设置/日志/信号。返回 null 表示成功启动，否则为错误文案。 */
    fun startAccountLink(account: String, password: String): String? {
        val invalid = AccountCredentials.validate(account, password)
        if (invalid != null) return invalid
        synchronized(accountLock) {
            accountNode?.stop()
            val name = settingsStore.load().deviceName?.takeIf { it.isNotBlank() } ?: DesktopDeviceInfo.hostName()
            val node = AccountLinkNode(AccountCredentials(account, password), name, "windows", onEvent = { event ->
                _accountStatus.value = when (event) {
                    is AccountLinkEvent.Listening -> "正在同一局域网寻找同一账号的设备…"
                    is AccountLinkEvent.Paired -> "已配对：${event.peer.name}（${event.peer.platform}）"
                    is AccountLinkEvent.AuthenticationFailed -> "认证未通过：请确认两端账号、密码完全一致"
                    is AccountLinkEvent.Disconnected -> "对方已断开，继续自动寻找设备…"
                    is AccountLinkEvent.Error -> "网络提示：${event.message}"
                }
            })
            val started = node.start()
            if (started.isFailure) {
                _accountStatus.value = "启动失败：${started.exceptionOrNull()?.message ?: "未知错误"}"
                accountNode = null
                return _accountStatus.value
            }
            accountNode = node
            _accountStatus.value = "正在同一局域网寻找同一账号的设备…"
            return null
        }
    }

    fun stopAccountLink() {
        synchronized(accountLock) { accountNode?.stop(); accountNode = null }
        _accountStatus.value = "已停止自动配对"
    }

    /** 下载目录：每次落盘时读取，改设置后即时生效。 */
    fun downloadDir(): Path = settingsStore.load().downloadDir
        ?.takeIf { it.isNotBlank() }
        ?.let { runCatching { Paths.get(it) }.getOrNull() }
        ?: AppPaths.defaultDownloadDir

    fun shutdown() {
        runCatching { stopAccountLink() }
        runCatching { service.stop() }
        runCatching { scope.cancel() }
    }
}

/** 平台名中文显示。 */
fun platformLabel(p: Platform): String = when (p) {
    Platform.WINDOWS -> "Windows"
    Platform.MACOS -> "macOS"
    Platform.LINUX -> "Linux"
    Platform.ANDROID -> "Android"
    else -> p.name.lowercase().replaceFirstChar { it.uppercase() }
}

/** 版本自检用的摘要行（`--self-check` 输出）。 */
fun statusSummary(s: ServiceStatus): String =
    "ErciLink $APP_VERSION 运行=${s.running} 端口=${s.port} 设备=${s.deviceName} ID=${s.deviceId.take(8)} 协议=v${Protocol.VERSION} 错误=${s.error ?: "-"}"

/** 单元/自检可用的默认装配（下载目录随设置走）。 */
fun buildRuntime(scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)): AppRuntime {
    val store = SettingsStore(AppPaths.settingsFile)
    val service = LinkService(
        scope = scope,
        dataRoot = AppPaths.root,
        downloadDir = {
            store.load().downloadDir?.takeIf { it.isNotBlank() }?.let { runCatching { Paths.get(it) }.getOrNull() }
                ?: AppPaths.defaultDownloadDir
        },
        settingsStore = store,
    )
    return AppRuntime(scope, store, service)
}

/** 传输状态的中文标签（界面与自检共用）。 */
fun transferStatusLabel(v: TransferView): String = when (v.status) {
    TxStatus.PENDING -> "等待接收方确认"
    TxStatus.ACTIVE -> if (v.direction == TxDirection.IN) "接收中" else "发送中"
    TxStatus.COMPLETED -> "已完成"
    TxStatus.FAILED -> "失败" + (v.errorCode?.let { "（错误码 $it）" } ?: "")
    TxStatus.CANCELED -> "已取消"
}
