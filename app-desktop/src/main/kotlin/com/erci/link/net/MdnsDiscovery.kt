package com.erci.link.net

import com.erci.link.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

/**
 * mDNS 发现（ADR §2.3.1 的 L1 层），服务类型 `_erci-link._tcp.local.`。
 *
 * 按 ADR 要求 mDNS **非常开**：仅在「配对页打开（TTL 120s）」或「存在已信任设备且允许被发现」时注册；
 * 浏览则沿用发现窗口（UI 打开/手动刷新）。
 */
class MdnsDiscovery(
    private val selfId: String,
    private val onPeer: (DiscoveredPeer) -> Unit,
    private val onGone: (String) -> Unit,
) {
    private var jmDns: JmDNS? = null
    private var registered: ServiceInfo? = null
    private val instanceToId = ConcurrentHashMap<String, String>()
    private val lock = Any()

    companion object {
        const val SERVICE_TYPE = "_erci-link._tcp.local."
        fun instanceName(deviceId: String): String = "ErciLink-${deviceId.take(8)}"
    }

    fun start(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            val mdns = ensureJmDns() ?: return@launch
            mdns.addServiceListener(SERVICE_TYPE, listener)
        }
    }

    private val listener = object : ServiceListener {
        override fun serviceAdded(event: ServiceEvent) {
            runCatching { jmDns?.requestServiceInfo(SERVICE_TYPE, event.name, true, 2_000L) }
        }

        override fun serviceResolved(event: ServiceEvent) = onResolved(event.info)

        override fun serviceRemoved(event: ServiceEvent) {
            val id = instanceToId.remove(event.name)
            if (id != null) onGone(id)
        }
    }

    /** 注册本机广告；已注册时先注销再注册（端口变化时调用）。 */
    fun advertise(advert: LocalAdvert): Boolean {
        val mdns = ensureJmDns() ?: return false
        synchronized(lock) {
            stopAdvertise()
            val props = mapOf(
                "id" to advert.deviceId,
                "name" to percentEncode(advert.name),
                "platform" to advert.platform,
                "version" to advert.version,
                "protocol" to advert.protocol.toString(),
                "fingerprint" to advert.fingerprint,
                "port" to advert.port.toString(),
                "caps" to advert.caps.joinToString(","),
            )
            return runCatching {
                val info = ServiceInfo.create(
                    SERVICE_TYPE,
                    instanceName(advert.deviceId),
                    advert.port,
                    0,
                    0,
                    props,
                )
                mdns.registerService(info)
                registered = info
                true
            }.getOrElse {
                Log.warn("mDNS 注册失败（err=${it.javaClass.simpleName}）")
                false
            }
        }
    }

    fun stopAdvertise() {
        val info = registered ?: return
        registered = null
        runCatching { jmDns?.unregisterService(info) }
    }

    fun stop() {
        stopAdvertise()
        runCatching { jmDns?.close() }
        jmDns = null
    }

    private fun onResolved(info: ServiceInfo) {
        val id = info.getPropertyString("id") ?: return
        if (id == selfId) return
        val port = info.getPropertyString("port")?.toIntOrNull() ?: info.port
        if (port !in 1..65535) return
        val host = info.inetAddresses?.firstOrNull { !it.isLoopbackAddress }?.hostAddress ?: return
        instanceToId[info.name] = id
        onPeer(
            DiscoveredPeer(
                deviceId = id,
                name = percentDecode(info.getPropertyString("name") ?: ""),
                host = host,
                port = port,
                platform = info.getPropertyString("platform") ?: "unknown",
                protocol = info.getPropertyString("protocol")?.toIntOrNull() ?: 0,
                fingerprint = info.getPropertyString("fingerprint") ?: "",
                caps = (info.getPropertyString("caps") ?: "").split(',').filter { it.isNotBlank() },
                lastSeenMs = System.currentTimeMillis(),
                source = DiscoveredPeer.Source.MDNS,
            )
        )
    }

    private fun ensureJmDns(): JmDNS? {
        jmDns?.let { return it }
        synchronized(lock) {
            jmDns?.let { return it }
            val addr = localAddress() ?: return null
            return runCatching { JmDNS.create(addr, instanceName(selfId)) }
                .getOrElse {
                    Log.warn("mDNS 初始化失败（err=${it.javaClass.simpleName}）")
                    null
                }
                .also { jmDns = it }
        }
    }

    private fun localAddress(): InetAddress? =
        runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress }
        }.getOrNull()
}
