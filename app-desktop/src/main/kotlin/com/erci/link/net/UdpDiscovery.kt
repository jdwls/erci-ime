package com.erci.link.net

import com.erci.link.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** 本机对外广播的信息（mDNS TXT / UDP announce 共用）。 */
data class LocalAdvert(
    val deviceId: String,
    val name: String,
    val platform: String,
    val version: String,
    val protocol: Int,
    val port: Int,
    val fingerprint: String,
    val caps: List<String>,
)

/** 发现到的对端（协议层会转成 `PeerAddr`）。 */
data class DiscoveredPeer(
    val deviceId: String,
    val name: String,
    val host: String,
    val port: Int,
    val platform: String,
    val protocol: Int,
    val fingerprint: String,
    val caps: List<String>,
    val lastSeenMs: Long,
    val source: Source,
) {
    enum class Source { MDNS, UDP, MANUAL }
}

/** UDP 广播报文（ADR §2.3.2）。字段与 ADR 逐字对应，未知字段忽略。 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class UdpPacket(
    val t: String,
    // 全局 udpJson 设了 encodeDefaults=false（省掉 announce 里的空字段），但 ADR §2.3.2 的报文示例带 `v:1`：
    // 协议版本是收方判断兼容性的依据，必须始终上线，因此单独强制编码。
    @EncodeDefault(EncodeDefault.Mode.ALWAYS)
    val v: Int = 1,
    val id: String? = null,
    val platform: String? = null,
    val protocol: Int? = null,
    val port: Int? = null,
    val fingerprint: String? = null,
    val name: String? = null,
    val caps: List<String>? = null,
    val nonce: String? = null,
    val ts: Long? = null,
)

private val udpJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
}

/**
 * UDP 48100 发现（ADR §2.3.2 的 L2 层）。
 *
 * - 收到 `discover` 时在 50ms 内单播回 `announce`（不做随机抖动）。
 * - 自身报文不处理（按 deviceId 过滤）。
 * - 同源限流 5 包/s，`ts` 与本机差 >300s 丢弃。
 */
class UdpDiscovery(
    private val selfId: String,
    private val advertProvider: () -> LocalAdvert?,
    private val port: Int,
    private val onPeer: (DiscoveredPeer) -> Unit,
    private val bindAddress: InetAddress? = null,
    private val explicitTargets: List<InetSocketAddress> = emptyList(),
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val socket: DatagramSocket = DatagramSocket(null).apply {
        reuseAddress = true
        broadcast = true
        // 注意：在 apply 内直接写 `port` 会解析到 DatagramSocket.port（绑定前为 -1），必须显式引用构造参数
        val localPort = this@UdpDiscovery.port
        bind(if (bindAddress != null) InetSocketAddress(bindAddress, localPort) else InetSocketAddress(localPort))
    }

    private val seenNonce = ConcurrentHashMap<String, Long>()
    private val rate: ConcurrentHashMap<String, RateWindow> = ConcurrentHashMap()
    private var receiveJob: Job? = null
    private val discoverSeq = AtomicLong(0)

    val boundPort: Int get() = socket.localPort

    fun start(scope: CoroutineScope) {
        receiveJob = scope.launch(Dispatchers.IO) {
            val buffer = ByteArray(1024)
            while (isActive) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (e: java.net.SocketException) {
                    if (!isActive) break
                    Log.warn("UDP 接收循环异常退出（err=${e.javaClass.simpleName}）")
                    break
                }
                runCatching { handle(packet) }
                    .onFailure { Log.warn("UDP 报文处理失败（err=${it.javaClass.simpleName}）") }
            }
        }
    }

    fun stop() {
        receiveJob?.cancel()
        runCatching { socket.close() }
    }

    /** 主动发现：双发（受限广播 + 各网卡定向广播），并按 300/900ms 重发两次。 */
    fun discover() {
        val nonce = Integer.toHexString((discoverSeq.incrementAndGet().toInt() and 0x7FFFFFFF) or 0x10000000)
        val packet = UdpPacket(t = "discover", id = selfId, nonce = nonce, ts = nowMs())
        val text = udpJson.encodeToString(packet).toByteArray()
        repeat(3) { attempt ->
            if (attempt > 0) {
                val waitMs = if (attempt == 1) 300L else 900L
                Thread.sleep(waitMs)
            }
            targets().forEach { target ->
                runCatching { socket.send(DatagramPacket(text, text.size, target.address, target.port)) }
            }
        }
    }

    private fun targets(): List<InetSocketAddress> {
        if (explicitTargets.isNotEmpty()) return explicitTargets
        val list = mutableListOf(InetSocketAddress(InetAddress.getByName("255.255.255.255"), port))
        runCatching {
            NetworkInterface.getNetworkInterfaces().toList().forEach { nif ->
                if (!nif.isUp || nif.isLoopback || !nif.supportsMulticast()) return@forEach
                nif.interfaceAddresses.forEach { addr: InterfaceAddress ->
                    val b = addr.broadcast ?: return@forEach
                    list += InetSocketAddress(b, port)
                }
            }
        }
        return list.distinctBy { it.address.hostAddress }
    }

    private fun announce(target: InetSocketAddress) {
        val advert = advertProvider() ?: return
        val packet = UdpPacket(
            t = "announce",
            id = advert.deviceId,
            platform = advert.platform,
            protocol = advert.protocol,
            port = advert.port,
            fingerprint = advert.fingerprint,
            name = percentEncode(advert.name),
            caps = advert.caps,
            ts = nowMs(),
        )
        val bytes = udpJson.encodeToString(packet).toByteArray()
        runCatching { socket.send(DatagramPacket(bytes, bytes.size, target.address, target.port)) }
    }

    private fun handle(packet: DatagramPacket) {
        if (packet.length <= 0 || packet.length > 512) return
        val text = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
        val pkt = runCatching { udpJson.decodeFromString<UdpPacket>(text) }.getOrNull() ?: return
        val from = packet.address ?: return
        if (!allowRate(from.hostAddress)) return
        val ts = pkt.ts
        if (ts != null && kotlin.math.abs(nowMs() - ts) > 300_000L) return

        when (pkt.t) {
            "discover" -> {
                val nonce = pkt.nonce ?: return
                val key = "${from.hostAddress}:$nonce"
                val previous = seenNonce.putIfAbsent(key, nowMs())
                if (previous != null) return
                if (seenNonce.size > 256) seenNonce.entries.removeIf { nowMs() - it.value > 10_000 }
                // 50ms 内单播应答
                Thread.sleep(20)
                announce(InetSocketAddress(from, packet.port))
            }
            "announce" -> {
                val id = pkt.id ?: return
                if (id == selfId) return
                val p = pkt.port ?: return
                if (p !in 1..65535) return
                onPeer(
                    DiscoveredPeer(
                        deviceId = id,
                        name = percentDecode(pkt.name ?: ""),
                        host = from.hostAddress,
                        port = p,
                        platform = pkt.platform ?: "unknown",
                        protocol = pkt.protocol ?: 0,
                        fingerprint = pkt.fingerprint ?: "",
                        caps = pkt.caps ?: emptyList(),
                        lastSeenMs = nowMs(),
                        source = DiscoveredPeer.Source.UDP,
                    )
                )
            }
            else -> Unit
        }
    }

    private fun allowRate(source: String): Boolean {
        val now = nowMs()
        val window = rate.computeIfAbsent(source) { RateWindow(now, 0) }
        synchronized(window) {
            if (now - window.start >= 1_000L) {
                window.start = now
                window.count = 0
            }
            window.count++
            if (window.count > 5) return false
        }
        if (rate.size > 256) {
            rate.entries.removeIf { now - it.value.start > 10_000 }
        }
        return true
    }

    private class RateWindow(var start: Long, var count: Int)
}

private const val HEX_UPPER = "0123456789ABCDEF"

/**
 * 与 mDNS TXT 一致的百分号编码（ADR §2.3.2：UTF-8 字节的 `%XX`）。
 *
 * 必须按 UTF-8 **字节**编码：中文是多字节序列，按 Char 取低 8 位会把每个码点截断成错误的单字节。
 * 例：“我的笔记本” → `%E6%88%91%E7%9A%84%E7%AC%94%E8%AE%B0%E6%9C%AC`。
 * `% = & + 空格`、控制字符与非 ASCII 字节一律转为大写 `%XX`；其余可打印 ASCII 原样保留。
 */
internal fun percentEncode(value: String): String {
    val bytes = value.toByteArray(StandardCharsets.UTF_8)
    val out = StringBuilder(bytes.size * 3)
    for (b in bytes) {
        val code = b.toInt() and 0xFF
        val reserved = code < 0x20 || code > 0x7E ||
            code == '%'.code || code == '='.code || code == '&'.code || code == '+'.code || code == ' '.code
        if (reserved) {
            out.append('%').append(HEX_UPPER[code shr 4]).append(HEX_UPPER[code and 0x0F])
        } else {
            out.append(code.toChar())
        }
    }
    return out.toString()
}

/**
 * [percentEncode] 的逆操作：把连续的 `%XX` 还原为字节，再整体按 UTF-8 解码。
 * 非法的 `%` 转义（不足两位或非十六进制）按字面量保留，不抛异常。
 */
internal fun percentDecode(value: String): String {
    if ('%' !in value) return value
    val out = ByteArrayOutputStream(value.length)
    var i = 0
    while (i < value.length) {
        val ch = value[i]
        if (ch == '%' && i + 2 < value.length) {
            val hi = Character.digit(value[i + 1], 16)
            val lo = Character.digit(value[i + 2], 16)
            if (hi >= 0 && lo >= 0) {
                out.write((hi shl 4) or lo)
                i += 3
                continue
            }
        }
        // 字面量字符（可能是代理对）按 UTF-8 写字节，与 `%XX` 字节拼在同一个字节流里
        val cp = value.codePointAt(i)
        val chunk = String(Character.toChars(cp)).toByteArray(StandardCharsets.UTF_8)
        out.write(chunk, 0, chunk.size)
        i += Character.charCount(cp)
    }
    return out.toString(StandardCharsets.UTF_8)
}

internal fun sha256Prefix(bytes: ByteArray, len: Int = 8): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).take(len).joinToString("") { "%02x".format(it) }
