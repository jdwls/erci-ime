package com.erci.link.account

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

const val ACCOUNT_LINK_VERSION = 1
private const val MAX_CLIPBOARD_BYTES = 64 * 1024
private const val MAX_E2E_ENVELOPE_BYTES = 2 * 1024 * 1024
const val ACCOUNT_LINK_TCP_PORT = 47833
const val ACCOUNT_LINK_UDP_PORT = 48101
private const val TAG_PREFIX = "ERCALINK_ACCOUNT|1|"

@Serializable
data class AccountCredentials(val account: String, val password: String) {
    val normalizedAccount: String get() = normalizeAccount(account)

    companion object {
        fun normalizeAccount(raw: String): String = raw.trim().lowercase(Locale.ROOT)
        /** 返回 null 表示合法，否则是用户可读原因；不记录或回显密码。 */
        fun validate(account: String, password: String): String? {
            val a = normalizeAccount(account)
            return when {
                a.length !in 2..64 -> "账号长度需为2–64个字符"
                a.any { it.isWhitespace() || it.isISOControl() } -> "账号不能包含空格或控制字符"
                password.length !in 8..128 -> "密码长度需为8–128个字符"
                password.any { it == '\n' || it == '\r' || it == '\u0000' } -> "密码包含非法字符"
                else -> null
            }
        }
    }
}

enum class AccountRole { CLIENT, SERVER }

data class AccountPeer(
    val deviceId: String,
    val name: String,
    val platform: String,
    val host: String,
    val pairedAt: Long,
)

sealed interface AccountLinkEvent {
    data class Listening(val tcpPort: Int, val udpPort: Int, val deviceId: String) : AccountLinkEvent
    data class Paired(val peer: AccountPeer) : AccountLinkEvent
    data class AuthenticationFailed(val peerAddress: String) : AccountLinkEvent
    data class Disconnected(val peerId: String) : AccountLinkEvent
    data class Error(val message: String) : AccountLinkEvent
    data class Clipboard(val fromId: String, val text: String) : AccountLinkEvent
}

@Serializable private data class E2eEnvelope(val v: Int = ACCOUNT_LINK_VERSION, val kind: String, val from: String, val nonce: String, val cipher: String)
@Serializable private data class ClipboardPayload(val type: String, val text: String)

@Serializable private data class HelloWire(
    val v: Int = ACCOUNT_LINK_VERSION,
    val role: String,
    val deviceId: String,
    val name: String,
    val platform: String,
    val account: String,
    val nonce: String,
)

@Serializable private data class ChallengeWire(
    val v: Int = ACCOUNT_LINK_VERSION,
    val deviceId: String,
    val name: String,
    val platform: String,
    val nonce: String,
)

@Serializable private data class ProofWire(val account: String, val proof: String)
@Serializable private data class AcceptWire(val proof: String)
@Serializable private data class FailWire(val code: String)

/**
 * 账号密码自动配对内核（协议 ACCOUNT_LINK_VERSION，独立于 v1 ErciLink）。
 * 同一局域网内相同账号的设备通过 UDP 发现，设备 ID 较小的一端主动连接，互不重复拨号。
 * 密码仅在本机经 PBKDF2-HMAC-SHA256 派生 HMAC 密钥，从不出现在网络/磁盘/日志；双向 HMAC 挑战证明后才配对。
 * 这是认证配对与在线状态闭环，尚未承载剪贴板/文件业务；纯 JVM 实现可直接被 Android/Windows 复用。
 */
class AccountLinkNode(
    credentials: AccountCredentials,
    private val localName: String,
    private val platform: String,
    val deviceId: String = UUID.randomUUID().toString(),
    private val tcpPort: Int = ACCOUNT_LINK_TCP_PORT,
    private val udpPort: Int = ACCOUNT_LINK_UDP_PORT,
    /** 测试可指定本机回环接收方；生产为 null 时发送局域网定向/广播。 */
    private val announceTargets: List<InetSocketAddress>? = null,
    private val onEvent: (AccountLinkEvent) -> Unit = {},
) {
    private val account = credentials.normalizedAccount
    private val password = credentials.password.toCharArray()
    private val master = deriveKey(account, password)
    private val random = SecureRandom()
    private val running = AtomicBoolean(false)
    private val connections = ConcurrentHashMap<String, Socket>()
    private val threads = CopyOnWriteArrayList<Thread>()
    private val json = Json { ignoreUnknownKeys = false }
    @Volatile private var server: ServerSocket? = null
    @Volatile private var udp: DatagramSocket? = null

    val peerCount: Int get() = connections.size

    fun start(): Result<Unit> = runCatching {
        val invalid = AccountCredentials.validate(account, String(password))
        require(invalid == null) { invalid ?: "账号密码不合法" }
        require(running.compareAndSet(false, true)) { "自动配对已在运行" }
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            try { ss.bind(InetSocketAddress(tcpPort)) } catch (e: Exception) { ss.close(); throw e }
            server = ss
            val ds = try { DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(udpPort)) } } catch (_: Exception) { null }
            udp = ds
            launch("account-link-accept") { acceptLoop(ss) }
            if (ds != null) {
                launch("account-link-udp") { udpLoop(ds) }
                launch("account-link-announce") { announceLoop(ds) }
            }
            onEvent(AccountLinkEvent.Listening(ss.localPort, ds?.localPort ?: 0, deviceId))
        } catch (t: Throwable) {
            running.set(false); closeResources(null); server = null; udp = null
            throw t
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        closeResources(null)
        for (s in connections.values) runCatching { s.close() }
        connections.clear()
        for (t in threads) t.interrupt()
        threads.clear()
        server = null; udp = null
    }

    private fun closeResources(except: Socket?) {
        runCatching { if (except == null) server?.close() }
        runCatching { if (except == null) udp?.close() }
    }

    private fun launch(name: String, body: () -> Unit) {
        val t = Thread(body, name).apply { isDaemon = true }
        threads += t
        t.start()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            try {
                val socket = ss.accept()
                launch("account-link-server-${socket.port}") { handleServer(socket) }
            } catch (_: Exception) { if (!running.get()) break }
        }
    }

    private fun udpLoop(ds: DatagramSocket) {
        val buf = ByteArray(1024)
        while (running.get()) {
            try {
                val packet = DatagramPacket(buf, buf.size)
                ds.receive(packet)
                val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                val parts = text.split('|')
                if (parts.size != 8 || parts[0] != "ERCALINK_ACCOUNT" || parts[1] != "1") continue
                if (parts[2] != accountTag(account)) continue
                val peerId = parts[3]
                if (peerId == deviceId) continue
                val port = parts[6].toIntOrNull()?.takeIf { it in 1..65535 } ?: continue
                // 只有设备 ID 字典序较小的一方发起；另一侧只监听，避免双方同时拨号。
                if (deviceId < peerId) {
                    val host = packet.address.hostAddress ?: continue
                    launch("account-link-dial-$peerId") { runCatching { connectClient(host, port) } }
                }
            } catch (_: Exception) { if (!running.get()) break }
        }
    }

    private fun announceLoop(ds: DatagramSocket) {
        val payload = listOf("ERCALINK_ACCOUNT", "1", accountTag(account), deviceId,
            java.net.URLEncoder.encode(localName, "UTF-8"), platform, tcpPort.toString(), deviceId).joinToString("|").toByteArray(Charsets.UTF_8)
        while (running.get()) {
            val targets: List<InetSocketAddress> = announceTargets ?: run {
                val set = LinkedHashSet<InetSocketAddress>()
                runCatching { set += InetSocketAddress(InetAddress.getByName("255.255.255.255"), udpPort) }
                runCatching {
                    java.net.NetworkInterface.getNetworkInterfaces()?.toList()?.filter { it.isUp && !it.isLoopback }?.flatMap { it.interfaceAddresses }
                        ?.mapNotNull { iface -> iface.broadcast?.let { InetSocketAddress(it, udpPort) } }?.let { set.addAll(it) }
                }
                set.toList()
            }
            for (target in targets) runCatching { ds.send(DatagramPacket(payload, payload.size, target.address, target.port)) }
            try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
        }
    }

    private fun handleServer(socket: Socket) {
        try {
            socket.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            val hello = json.decodeFromString<HelloWire>(reader.readLine() ?: return)
            if (hello.v != ACCOUNT_LINK_VERSION || hello.role != "client" || hello.account != account ||
                hello.deviceId == deviceId || hello.deviceId.length !in 8..80) { reject(writer, "auth_failed"); return }
            val serverNonce = b64(randomBytes(32))
            writer.write(json.encodeToString(ChallengeWire(deviceId = deviceId, name = localName, platform = platform, nonce = serverNonce)) + "\n"); writer.flush()
            val proof = json.decodeFromString<ProofWire>(reader.readLine() ?: return)
            if (proof.account != account) { reject(writer, "auth_failed"); return }
            val expected = proof(master, "client", account, hello.nonce, serverNonce, hello.deviceId, deviceId)
            if (!constantTime(proof.proof, expected)) { reject(writer, "auth_failed"); return }
            writer.write(json.encodeToString(AcceptWire(proof = proof(master, "server", account, hello.nonce, serverNonce, hello.deviceId, deviceId))) + "\n"); writer.flush()
            val peer = AccountPeer(hello.deviceId, hello.name.take(64), hello.platform.take(24), socket.inetAddress.hostAddress ?: "LAN", System.currentTimeMillis())
            holdConnection(peer, socket, reader)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            // 仅上报异常类名，便于区分真实认证失败与Android运行时缺类/序列化异常；不记录密文、nonce或凭据。
            if (running.get()) onEvent(AccountLinkEvent.Error("握手处理异常：${t.javaClass.simpleName}"))
        }
    }

    private fun connectClient(host: String, port: Int) {
        if (connections.isNotEmpty()) return
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(host, port), 2500)
            socket.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            val clientNonce = b64(randomBytes(32))
            writer.write(json.encodeToString(HelloWire(role = "client", deviceId = deviceId, name = localName, platform = platform, account = account, nonce = clientNonce)) + "\n"); writer.flush()
            val challenge = json.decodeFromString<ChallengeWire>(reader.readLine() ?: return)
            if (challenge.v != ACCOUNT_LINK_VERSION || challenge.deviceId == deviceId) return
            writer.write(json.encodeToString(ProofWire(account, proof(master, "client", account, clientNonce, challenge.nonce, deviceId, challenge.deviceId))) + "\n"); writer.flush()
            val accept = json.decodeFromString<AcceptWire>(reader.readLine() ?: return)
            val expected = proof(master, "server", account, clientNonce, challenge.nonce, deviceId, challenge.deviceId)
            if (!constantTime(accept.proof, expected)) { onEvent(AccountLinkEvent.AuthenticationFailed(host)); return }
            val peer = AccountPeer(challenge.deviceId, challenge.name.take(64), challenge.platform.take(24), host, System.currentTimeMillis())
            holdConnection(peer, socket, reader)
        } catch (e: Exception) {
            runCatching { socket.close() }
            if (running.get() && e !is SocketTimeoutException) onEvent(AccountLinkEvent.AuthenticationFailed(host))
        }
    }

    private fun holdConnection(peer: AccountPeer, socket: Socket, reader: BufferedReader) {
        if (!running.get()) { runCatching { socket.close() }; return }
        val old = connections.put(peer.deviceId, socket)
        if (old != null && old !== socket) runCatching { old.close() }
        socket.soTimeout = 1000
        onEvent(AccountLinkEvent.Paired(peer))
        try {
            while (running.get() && !socket.isClosed) {
                try {
                    val line = reader.readLine()
                    if (line == null) break
                    if (line.length > MAX_E2E_ENVELOPE_BYTES + 256 * 1024 || line.length > MAX_E2E_ENVELOPE_BYTES) break
                    val env = runCatching { json.decodeFromString<E2eEnvelope>(line) }.getOrNull() ?: continue
                    if (env.v != ACCOUNT_LINK_VERSION || env.from != peer.deviceId || env.kind != "clipboard") continue
                    val bytes = openE2e(env.kind, env.from, master, env.nonce, env.cipher) ?: continue
                    if (bytes.size > MAX_CLIPBOARD_BYTES) continue
                    val payload = runCatching { json.decodeFromString<ClipboardPayload>(bytes.toString(Charsets.UTF_8)) }.getOrNull() ?: continue
                    if (payload.type == "clipboard") onEvent(AccountLinkEvent.Clipboard(env.from, payload.text))
                } catch (_: SocketTimeoutException) { /* keep-alive wait */ }
            }
        } catch (_: Exception) { }
        if (connections.remove(peer.deviceId, socket)) onEvent(AccountLinkEvent.Disconnected(peer.deviceId))
        runCatching { socket.close() }
    }

    /** 向全部已认证在线设备加密发送剪贴板文字；与Rust账号通道AES-256-GCM线格式一致，上限64KiB UTF-8。 */
    fun sendClipboard(text: String): Int {
        require(running.get()) { "自动配对未开启" }
        val raw = text.toByteArray(Charsets.UTF_8)
        require(raw.isNotEmpty()) { "剪贴板文字为空" }
        require(raw.size <= MAX_CLIPBOARD_BYTES) { "文字超过64KiB限制" }
        val plain = json.encodeToString(ClipboardPayload(type = "clipboard", text = text)).toByteArray(Charsets.UTF_8)
        val nonce = randomBytes(12)
        val aad = "erci-link-e2e-v1|clipboard|$deviceId".toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(master, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val encrypted = cipher.doFinal(plain)
        val envelope = json.encodeToString(E2eEnvelope(kind = "clipboard", from = deviceId, nonce = b64(nonce), cipher = b64(encrypted))) + "\n"
        if (connections.isEmpty()) throw IllegalStateException("没有已认证在线连接（连接表为空）")
        var sent = 0
        var lastError: String? = null
        for ((_, socket) in connections) {
            synchronized(socket) {
                runCatching { socket.getOutputStream().write(envelope.toByteArray(Charsets.UTF_8)); socket.getOutputStream().flush(); sent++ }
                    .onFailure { lastError = it.javaClass.simpleName }
            }
        }
        if (sent == 0) throw IllegalStateException("加密完成但写入失败：${lastError ?: "unknown"}")
        return sent
    }

    private fun openE2e(kind: String, from: String, key: ByteArray, nonceB64: String, cipherB64: String): ByteArray? = runCatching {
        val nonce = Base64.getUrlDecoder().decode(nonceB64)
        require(nonce.size == 12)
        val data = Base64.getUrlDecoder().decode(cipherB64)
        require(data.size <= MAX_E2E_ENVELOPE_BYTES + 16)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("erci-link-e2e-v1|$kind|$from".toByteArray(Charsets.UTF_8))
        cipher.doFinal(data)
    }.getOrNull()

    private fun reject(writer: BufferedWriter, code: String) {
        onEvent(AccountLinkEvent.AuthenticationFailed("remote"))
        runCatching { writer.write(json.encodeToString(FailWire(code)) + "\n"); writer.flush() }
    }

    companion object {
        fun validate(account: String, password: String): String? = AccountCredentials.validate(account, password)
        fun deriveKey(account: String, password: CharArray): ByteArray {
            val normalized = AccountCredentials.normalizeAccount(account)
            val spec = PBEKeySpec(password, "erci-link-account-v1|$normalized".toByteArray(Charsets.UTF_8), 120_000, 256)
            return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
        }
        private fun accountTag(account: String): String = hex(MessageDigest.getInstance("SHA-256").digest("erci-account-tag|$account".toByteArray(Charsets.UTF_8))).take(20)
        private fun proof(key: ByteArray, role: String, account: String, clientNonce: String, serverNonce: String, clientId: String, serverId: String): String {
            val message = "erci-link-account-auth-v1|$role|$account|$clientNonce|$serverNonce|$clientId|$serverId".toByteArray(Charsets.UTF_8)
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
            return b64(mac.doFinal(message))
        }
        private fun constantTime(a: String, b: String): Boolean = MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
        private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { SecureRandom().nextBytes(it) }
        private fun b64(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    }
}
