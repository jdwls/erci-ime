package com.erci.link.net

import com.erci.link.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * 三层发现（ADR §2.3）：L1 mDNS + L2 UDP 48100 并行，L3 二维码/手输 IP 由 UI 直接并入。
 *
 * 只有一个 `peers` 快照流给 UI 和 PeerRegistry 用；过期（5 分钟无更新）自动剔除。
 */
class DiscoveryManager(
    private val selfId: String,
    private val scope: CoroutineScope,
    private val advertProvider: () -> LocalAdvert?,
    udpPort: Int = 48100,
    udpBindAddress: InetAddress? = null,
    udpTargets: List<InetSocketAddress> = emptyList(),
) {
    private val byId = ConcurrentHashMap<String, DiscoveredPeer>()
    private val manual = ConcurrentHashMap<String, DiscoveredPeer>()
    private val _peers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredPeer>> = _peers.asStateFlow()

    private val mdns = MdnsDiscovery(selfId, onPeer = ::note, onGone = ::forget)
    private val udp = UdpDiscovery(
        selfId = selfId,
        advertProvider = advertProvider,
        port = udpPort,
        onPeer = ::note,
        bindAddress = udpBindAddress,
        explicitTargets = udpTargets,
    )

    private var cleanupJob: Job? = null
    private var started = false

    val udpBoundPort: Int get() = udp.boundPort

    fun start() {
        if (started) return
        started = true
        mdns.start(scope)
        udp.start(scope)
        cleanupJob = scope.launch {
            while (isActive) {
                delay(30_000)
                val now = System.currentTimeMillis()
                val stale = byId.entries.filter { now - it.value.lastSeenMs > STALE_MS }.map { it.key }
                stale.forEach(byId::remove)
                if (stale.isNotEmpty()) publish()
            }
        }
    }

    fun stop() {
        started = false
        cleanupJob?.cancel()
        mdns.stop()
        udp.stop()
    }

    /** 手动刷新：广播 DISCOVER（阻塞约 1.2s，调用方应在 IO 线程）。 */
    fun refresh() = udp.discover()

    fun advertise(advert: LocalAdvert): Boolean = mdns.advertise(advert)

    fun stopAdvertise() = mdns.stopAdvertise()

    /** L3：手输 IP（可选指定 deviceId，未指定时端口即身份线索，由握手校准）。 */
    fun addManual(host: String, port: Int, deviceId: String = "", name: String = "") {
        val key = deviceId.ifBlank { "$host:$port" }
        manual[key] = DiscoveredPeer(
            deviceId = deviceId,
            name = name,
            host = host,
            port = port,
            platform = "unknown",
            protocol = 1,
            fingerprint = "",
            caps = emptyList(),
            lastSeenMs = System.currentTimeMillis(),
            source = DiscoveredPeer.Source.MANUAL,
        )
        publish()
    }

    /** 由 PeerRegistry/握手回调把真实 deviceId 补回手动条目。 */
    fun adoptManual(host: String, port: Int, advert: DiscoveredPeer) {
        val key = "$host:$port"
        val old = manual.remove(key) ?: return
        manual[advert.deviceId] = advert.copy(
            name = advert.name.ifBlank { old.name },
            lastSeenMs = System.currentTimeMillis(),
            source = DiscoveredPeer.Source.MANUAL,
        )
        publish()
    }

    private fun note(peer: DiscoveredPeer) {
        byId[peer.deviceId] = peer
        publish()
        Log.info("发现对端 id=${peer.deviceId.take(8)} via=${peer.source} proto=${peer.protocol}")
    }

    private fun forget(deviceId: String) {
        if (byId.remove(deviceId) != null) publish()
    }

    private fun publish() {
        _peers.value = (byId.values + manual.values)
            .sortedWith(compareByDescending<DiscoveredPeer> { it.lastSeenMs })
    }

    private companion object {
        const val STALE_MS = 300_000L
    }
}
