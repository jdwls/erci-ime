package com.erci.link.service

import com.erci.link.APP_VERSION
import com.erci.link.AppPaths
import com.erci.link.AppSettings
import com.erci.link.Log
import com.erci.link.SettingsStore
import com.erci.link.identity.IdentityStore
import com.erci.link.net.DiscoveryManager
import com.erci.link.net.KtorTransportFactory
import com.erci.link.net.LocalAdvert
import com.erci.link.platform.DesktopClipboardBridge
import com.erci.link.platform.DesktopDeviceInfo
import com.erci.link.platform.DesktopFileSink
import com.erci.link.platform.NativeKeyProtector
import com.erci.link.protocol.B64
import com.erci.link.protocol.Caps
import com.erci.link.protocol.CryptoBox
import com.erci.link.protocol.Hex
import com.erci.link.protocol.LocalProfile
import com.erci.link.protocol.PairMode
import com.erci.link.protocol.PairPinTracker
import com.erci.link.protocol.PairToken
import com.erci.link.protocol.PeerAddr
import com.erci.link.protocol.Platform
import com.erci.link.protocol.Protocol
import com.erci.link.protocol.TrustStore
import com.erci.link.protocol.TrustedPeer
import com.erci.link.protocol.platform.ClipboardBridge
import com.erci.link.store.HistoryStore
import com.erci.link.store.JsonTrustStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

data class PeerView(
    val peerId: String,
    val name: String,
    val platform: Platform,
    val online: Boolean,
    val state: String,
    val lastSeenAt: Long,
)

data class ServiceStatus(
    val running: Boolean = false,
    val port: Int = 0,
    val deviceName: String = "",
    val deviceId: String = "",
    val paused: Boolean = false,
    val discovered: Int = 0,
    val error: String? = null,
)

/**
 * 桌面端能力装配（ADR-02 §2.2）：端口选择 → Ktor 监听 → mDNS/UDP 发现 → 信任库/配对/剪贴板/文件。
 *
 * 桌面是**监听方**（手机扫码/互联码连入）；已信任设备重连由本类按发现到的地址退回拨号。
 */
class LinkService(
    private val scope: CoroutineScope,
    private val dataRoot: Path,
    private val downloadDir: () -> Path,
    private val settingsStore: SettingsStore = SettingsStore(dataRoot.resolve("settings.json")),
    autoPair: Boolean = false,
    private val autoAcceptFiles: Boolean = false,
    /** 测试/自检可关掉 mDNS+UDP 发现，只用显式地址拨号。 */
    private val discoveryEnabled: Boolean = true,
    /** 测试可换成独立的端口段，避免占用默认的 47823-47829。 */
    private val portRange: IntRange = Protocol.TCP_PORT..Protocol.TCP_PORT + 6,
    val factory: KtorTransportFactory = KtorTransportFactory(),
    val clipboardBridge: ClipboardBridge = DesktopClipboardBridge(scope),
    private val trustStore: TrustStore? = null,
    private val historyStore: HistoryStore? = null,
    private val identityStore: IdentityStore = IdentityStore(NativeKeyProtector(), dataRoot.resolve("identity.bin")),
) : AutoCloseable {

    val identity: com.erci.link.protocol.Identity = identityStore.identity
    val deviceId: String = identityStore.deviceId

    val pairing = PairingManager(autoApprove = autoPair)

    private val settings0: AppSettings = settingsStore.load()
    private val localName: String = settings0.deviceName?.takeIf { it.isNotBlank() } ?: DesktopDeviceInfo.hostName()
    private val local = LocalProfile(deviceId, localName, DesktopDeviceInfo.currentPlatform(), APP_VERSION)

    val trust: TrustStore = trustStore ?: JsonTrustStore(dataRoot.resolve("trust.json"), NativeKeyProtector())

    private val history: HistoryStore? = historyStore ?: if (settings0.historyEnabled) {
        HistoryStore(dataRoot.resolve("history.jsonl"), dataRoot.resolve("history.key"), NativeKeyProtector())
    } else {
        null
    }

    private val sink = DesktopFileSink { downloadDir() }

    val clipboard = ClipboardSync(scope, clipboardBridge, deviceId, history)
    val transfers = TransferManager(scope, sink, dataRoot.resolve("transfers").resolve("inbox"), history)

    private val server = DesktopPeerServer(
        factory = factory,
        local = local,
        gate = pairing.gate,
        pins = PairPinTracker(),
        scope = scope,
        onListening = { port -> _status.value = _status.value.copy(port = port) },
    )
    private val client = DesktopPeerClient(factory, local, scope, trust)
    private var discovery: DiscoveryManager? = null
    private var listener: Closeable? = null
    private var maintenance: Job? = null
    private var trustedJob: Job? = null
    private var started = false

    private val sessions = ConcurrentHashMap<String, DesktopSession>()
    private val backoffUntil = ConcurrentHashMap<String, Long>()
    private val backoffMs = ConcurrentHashMap<String, Long>()

    private val _status = MutableStateFlow(ServiceStatus(deviceName = localName, deviceId = deviceId))
    val status: StateFlow<ServiceStatus> = _status.asStateFlow()

    private val _peers = MutableStateFlow<List<PeerView>>(emptyList())
    val peers: StateFlow<List<PeerView>> = _peers.asStateFlow()

    private val _trusted = MutableStateFlow<List<TrustedPeer>>(emptyList())
    val trusted: StateFlow<List<TrustedPeer>> = _trusted.asStateFlow()

    val clipboardItems get() = clipboard.items
    val transferItems get() = transfers.transfers
    val pairingPrompt get() = pairing.prompt

    // ---------------- 生命周期 ----------------

    suspend fun start(): ServiceStatus {
        if (started) return _status.value
        started = true
        runCatching {
            Files.createDirectories(dataRoot)
            Files.createDirectories(downloadDir())
            Files.createDirectories(dataRoot.resolve("transfers").resolve("inbox"))
        }
        (clipboardBridge as? DesktopClipboardBridge)?.start()
        clipboard.paused = settings0.paused
        server.approval = pairing.approval
        server.onDesktopSession = { session -> adopt(session) }
        if (autoAcceptFiles) {
            transfers.approval = { _, _ -> true }
        } else {
            transfers.approval = null
        }

        var lastError: Throwable? = null
        for (port in portRange) {
            try {
                listener = server.listen(
                    bindPort = port,
                    identity = identity,
                    trust = trust,
                    approval = server.approval ?: pairing.approval,
                ) { session -> adopt(session) }
                lastError = null
                break
            } catch (e: IOException) {
                lastError = e
                Log.warn("端口 $port 不可用，尝试下一个")
            } catch (e: Exception) {
                lastError = e
                break
            }
        }
        if (listener == null) {
            started = false
            val msg = "无法监听 ${portRange.first}-${portRange.last}（${lastError?.javaClass?.simpleName}）"
            _status.value = _status.value.copy(running = false, error = msg)
            Log.error(msg)
            return _status.value
        }

        val advert: () -> LocalAdvert = {
            LocalAdvert(
                deviceId = deviceId,
                name = localName,
                platform = DesktopDeviceInfo.currentPlatform().wire,
                version = APP_VERSION,
                protocol = Protocol.VERSION,
                port = _status.value.port,
                fingerprint = CryptoBox.fingerprint(identity.pub),
                caps = Caps.DEFAULT,
            )
        }
        if (discoveryEnabled) {
            val disco = DiscoveryManager(deviceId, scope, advert)
            disco.start()
            disco.advertise(advert())
            discovery = disco
        }

        clipboard.start()
        trustedJob = scope.launch {
            while (isActive) {
                refreshTrusted()
                delay(3_000)
            }
        }
        maintenance = scope.launch {
            while (isActive) {
                delay(5_000)
                tick()
            }
        }
        _status.value = _status.value.copy(running = true, error = null, port = _status.value.port)
        Log.info("服务已启动 port=${_status.value.port} device=${deviceId.take(8)}")
        return _status.value
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { discovery?.stop() }
        discovery = null
        maintenance?.cancel()
        trustedJob?.cancel()
        maintenance = null
        clipboard.stop()
        sessions.keys.toList().forEach { peerId ->
            sessions.remove(peerId)?.let { s ->
                s.sid?.let { sid -> runCatching { factory.unregisterBlobHandler(sid) } }
                transfers.detach(peerId)
                clipboard.detach(peerId)
                scope.launch { runCatching { s.close() } }
            }
        }
        runCatching { listener?.close() }
        listener = null
        runCatching { factory.close() }
        pairing.cancelTokens()
        _status.value = _status.value.copy(running = false)
        Log.info("服务已停止")
    }

    override fun close() = stop()

    suspend fun refreshTrusted() {
        runCatching { trust.all() }.onSuccess { _trusted.value = it }
    }

    // ---------------- 会话 ----------------

    private fun adopt(session: DesktopSession) {
        val peerId = session.peerId
        val existing = sessions[peerId]
        if (existing === session) return
        if (existing != null) {
            scope.launch { runCatching { existing.close() } }
        }
        sessions[peerId] = session
        clipboard.attach(session)
        transfers.attach(session)
        session.sid?.let { sid -> factory.registerBlobHandler(sid, transfers.blobHandler(session)) }
        session.onClosed = {
            sessions.remove(peerId, session)
            session.sid?.let { sid -> runCatching { factory.unregisterBlobHandler(sid) } }
            clipboard.detach(peerId)
            transfers.detach(peerId)
            publishPeers()
        }
        backoffMs.remove(peerId)
        backoffUntil.remove(peerId)
        scope.launch { runCatching { trust.markSeen(peerId, com.erci.link.protocol.SystemClock.nowMs()); refreshTrusted() } }
        publishPeers()
        Log.info("会话就绪 peer=${peerId.take(8)}")
    }

    suspend fun dial(host: String, port: Int = Protocol.TCP_PORT, token: String? = null): Result<PeerView> {
        return runCatching {
            val session = if (token.isNullOrBlank()) {
                client.connect(PeerAddr(host, port), identity)
            } else {
                client.pair(PeerAddr(host, port), identity, token)
            } as? DesktopSession ?: throw IllegalStateException("会话类型不符")
            adopt(session)
            _peers.value.firstOrNull { it.peerId == session.peerId }
                ?: PeerView(session.peerId, session.peerId.take(8), Platform.WINDOWS, true, "online", System.currentTimeMillis())
        }
    }

    /** 测试用：拿到与某对端的活动会话（读 sid/会话密钥构造边界用例）。 */
    internal fun activeSession(peerId: String): DesktopSession? = sessions[peerId]

    suspend fun sendFiles(peerId: String, paths: List<Path>): TransferView? {
        val session = sessions[peerId] ?: return null
        return transfers.send(session, paths)
    }

    suspend fun unpair(peerId: String) {
        runCatching { trust.remove(peerId) }
        sessions.remove(peerId)?.let { s ->
            s.sid?.let { sid -> runCatching { factory.unregisterBlobHandler(sid) } }
            runCatching { s.close() }
        }
        refreshTrusted()
        publishPeers()
    }

    fun setPaused(paused: Boolean) {
        clipboard.paused = paused
        val next = settingsStore.load().copy(paused = paused)
        settingsStore.save(next)
        _status.value = _status.value.copy(paused = paused)
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        settingsStore.save(transform(settingsStore.load()))
    }

    // ---------------- 配对载荷 ----------------

    /** 生成二维码凭据并返回 `erci://pair?...` 正文（ADR §2.3.4）。 */
    fun beginQrPairing(): Pair {
        val token = pairing.issueQr()
        return Pair(token, pairingUri(token))
    }

    fun beginCodePairing(): Pair {
        val token = pairing.issueCode()
        return Pair(token, pairingUri(token))
    }

    /** 6 位互联码（仅 UI 展示，不上线）。 */
    fun codeOf(pair: Pair): String = pair.token.value

    private fun pairingUri(token: PairToken): String {
        val host = localIpv4() ?: "127.0.0.1"
        val pub = B64.encode(identity.pub)
        val fp = CryptoBox.fingerprint(identity.pub)
        return "erci://pair?v=1&h=$host:${_status.value.port}&d=$deviceId&k=$pub&t=${token.value}&fp=$fp"
    }

    data class Pair(val token: PairToken, val uri: String)

    // ---------------- 后台维护 ----------------

    private fun publishPeers() {
        val now = System.currentTimeMillis()
        _peers.value = sessions.values.map { s ->
            PeerView(
                peerId = s.peerId,
                name = _trusted.value.firstOrNull { it.deviceId == s.peerId }?.name ?: s.peerId.take(8),
                platform = _trusted.value.firstOrNull { it.deviceId == s.peerId }?.platform ?: Platform.WINDOWS,
                online = true,
                state = s.state.value.name.lowercase(),
                lastSeenAt = now,
            )
        }
    }

    private suspend fun tick() {
        val disco = discovery ?: return
        _status.value = _status.value.copy(discovered = disco.peers.value.size, paused = clipboard.paused)
        val known = disco.peers.value
        val now = System.currentTimeMillis()
        for (peer in _trusted.value) {
            if (sessions.containsKey(peer.deviceId)) continue
            val at = backoffUntil[peer.deviceId] ?: 0L
            if (now < at) continue
            val found = known.firstOrNull { it.deviceId == peer.deviceId } ?: continue
            val r = runCatching { dial(found.host, found.port) }
            if (r.isSuccess) {
                backoffMs.remove(peer.deviceId)
                backoffUntil.remove(peer.deviceId)
            } else {
                val next = ((backoffMs[peer.deviceId] ?: 1_000L) * 2).coerceIn(2_000L, 60_000L)
                backoffMs[peer.deviceId] = next
                backoffUntil[peer.deviceId] = now + next
                Log.info("重连失败 peer=${peer.deviceId.take(8)} 下次=${next}ms")
            }
        }
        publishPeers()
    }

    private fun localIpv4(): String? = runCatching {
        java.util.Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .flatMap { java.util.Collections.list(it.inetAddresses) }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }
            ?.hostAddress
    }.getOrNull()

    companion object {
        /** 默认数据根（`%LOCALAPPDATA%\ErciLink`）。 */
        fun defaultRoot(): Path = AppPaths.root

        fun withDefaults(scope: CoroutineScope, downloadDir: () -> Path = { AppPaths.defaultDownloadDir }) =
            LinkService(scope, defaultRoot(), downloadDir)
    }
}
