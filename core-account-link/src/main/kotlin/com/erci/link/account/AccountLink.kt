package com.erci.link.account

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.RandomAccessFile
import java.io.BufferedWriter
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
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
private const val MAX_E2E_ENVELOPE_BYTES = 12 * 1024 * 1024
private const val FILE_CHUNK_BYTES = 1024 * 1024
// v0.1.70：新端协商4MiB分块；旧端未回传能力时使用1MiB兼容线格式。
private const val PREFERRED_CHUNK_BYTES = 4 * 1024 * 1024
private const val MAX_FILE_BYTES = 4L * 1024 * 1024 * 1024
private val FILE_KINDS = setOf("file_offer", "file_chunk", "file_ack")
const val ACCOUNT_LINK_TCP_PORT = 47833
const val ACCOUNT_LINK_UDP_PORT = 48101
/** 已认证连接空闲时的应用层心跳间隔：锁屏/切网后保持 NAT 映射并尽早发现静默断线；对端忽略未知行，不改线协议。 */
const val ACCOUNT_LINK_HEARTBEAT_MS = 25_000L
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
    data class FileProgress(val transferId: String, val name: String, val received: Long, val total: Long) : AccountLinkEvent
    data class FileReceived(val transferId: String, val name: String, val path: String, val bytes: Long) : AccountLinkEvent
    data class FileSent(val transferId: String, val name: String, val bytes: Long) : AccountLinkEvent
    data class FileError(val transferId: String, val message: String) : AccountLinkEvent
}

@Serializable private data class E2eEnvelope(val v: Int = ACCOUNT_LINK_VERSION, val kind: String, val from: String, val nonce: String, val cipher: String)
@Serializable private data class ClipboardPayload(val type: String, val text: String)
@Serializable private data class FileOfferPayload(val type: String, val transfer_id: String, val name: String, val size: Long, val sha256: String, val chunk_bytes: Int? = null)
@Serializable private data class FileChunkPayload(val type: String, val transfer_id: String, val index: Int, val offset: Long, val data: String)
@Serializable private data class FileAckPayload(val type: String, val transfer_id: String, val offset: Long, val chunk_bytes: Int? = null)
private data class IncomingFile(val raf: RandomAccessFile, val temp: File, val name: String, val size: Long, val sha256: String, var received: Long, var nextIndex: Int, val digest: MessageDigest, val chunkBytes: Int = FILE_CHUNK_BYTES)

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
    /** 纯JVM/Android共享文件接收目录；为空时拒绝入站文件。 */
    private val receiveDir: File? = null,
    private val onEvent: (AccountLinkEvent) -> Unit = {},
) {
    private val account = credentials.normalizedAccount
    private val password = credentials.password.toCharArray()
    private val master = deriveKey(account, password)
    private val random = SecureRandom()
    private val running = AtomicBoolean(false)
    private val connections = ConcurrentHashMap<String, Socket>()
    private val pendingAcks = ConcurrentHashMap<String, CompletableFuture<FileAckPayload>>()
    @Volatile private var cancelFileRequested = false
    /** 请求取消当前发送：只停止后续分块，接收端已确认的.erci-part保留供下次续传。 */
    fun cancelFileSend() { cancelFileRequested = true }
    /** 仅报告最近一次发送是否收到取消；用于批量分享在部分设备已成功后暂停余下文件。 */
    fun wasFileSendCancelled(): Boolean = cancelFileRequested
    private val threads = CopyOnWriteArrayList<Thread>()
    private val json = Json { ignoreUnknownKeys = true } // v0.1.70：前向兼容可选chunk能力字段；旧端默认仍1MiB
    @Volatile private var server: ServerSocket? = null
    @Volatile private var udp: DatagramSocket? = null

    val peerCount: Int get() = connections.size
    /** 仅供同进程加密历史使用；返回主密钥副本，调用方不得写日志或持久化为明文。 */
    fun historyKey(): ByteArray = master.copyOf()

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
        // 允许多台不同设备并行拨号；完成认证得知对端ID后才去重，不能因已有一台在线就拒绝其他设备。
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(host, port), 2500)
            socket.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            val clientNonce = b64(randomBytes(32))
            writer.write(json.encodeToString(HelloWire(role = "client", deviceId = deviceId, name = localName, platform = platform, account = account, nonce = clientNonce)) + "\n"); writer.flush()
            val challenge = json.decodeFromString<ChallengeWire>(reader.readLine() ?: return)
            if (challenge.v != ACCOUNT_LINK_VERSION || challenge.deviceId == deviceId) { runCatching { socket.close() }; return }
            // 同一对端已有认证连接：放弃重复拨号，不关闭旧连接也不重复发布在线事件。
            if (connections.containsKey(challenge.deviceId)) { runCatching { socket.close() }; return }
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
        runCatching { socket.keepAlive = true; socket.tcpNoDelay = true; socket.sendBufferSize = maxOf(socket.sendBufferSize, 2 * 1024 * 1024); socket.receiveBufferSize = maxOf(socket.receiveBufferSize, 2 * 1024 * 1024) }
        onEvent(AccountLinkEvent.Paired(peer))
        val incoming = HashMap<String, IncomingFile>()
        var lastHeartbeatAt = System.currentTimeMillis()
        try {
            while (running.get() && !socket.isClosed) {
                try {
                    val line = reader.readLine()
                    if (line == null) break
                    if (line.length > MAX_E2E_ENVELOPE_BYTES + 256 * 1024 || line.length > MAX_E2E_ENVELOPE_BYTES) break
                    val env = runCatching { json.decodeFromString<E2eEnvelope>(line) }.getOrNull() ?: continue
                    if (env.v != ACCOUNT_LINK_VERSION || env.from != peer.deviceId || env.kind !in FILE_KINDS + "clipboard") continue
                    val bytes = openE2e(env.kind, env.from, master, env.nonce, env.cipher) ?: continue
                    if (env.kind != "clipboard") { handleFileEnvelope(peer, env.kind, bytes, incoming); continue }
                    if (bytes.size > MAX_CLIPBOARD_BYTES) continue
                    val payload = runCatching { json.decodeFromString<ClipboardPayload>(bytes.toString(Charsets.UTF_8)) }.getOrNull() ?: continue
                    if (payload.type == "clipboard") onEvent(AccountLinkEvent.Clipboard(env.from, payload.text))
                } catch (_: SocketTimeoutException) { /* keep-alive wait */ }
                // 空闲心跳：`{"v":1}` 是合法 JSON 但不是 E2eEnvelope，Rust/Kotlin 对端解析失败都会忽略并继续读下一行。
                // 作用：锁屏/切网后保持 TCP 与 NAT 映射、让静默断线尽快触发 Disconnected 并自动重新发现配对。
                val now = System.currentTimeMillis()
                if (now - lastHeartbeatAt >= ACCOUNT_LINK_HEARTBEAT_MS) {
                    lastHeartbeatAt = now
                    synchronized(socket) {
                        val out = socket.getOutputStream(); out.write(HEARTBEAT_LINE); out.flush()
                    }
                }
            }
        } catch (_: Exception) { }
        if (connections.remove(peer.deviceId, socket)) onEvent(AccountLinkEvent.Disconnected(peer.deviceId))
        runCatching { socket.close() }
    }

    private fun ackKey(peerId: String, transferId: String) = "$peerId|$transferId"
    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    private fun validTransferId(id: String) = id.length == 32 && id.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
    private fun safeName(name: String): Boolean = name.isNotEmpty() && name.toByteArray(Charsets.UTF_8).size <= 180 && name != "." && name != ".." &&
        name.none { it == '/' || it == '\\' || it == ':' || it == '\u0000' || it.isISOControl() }

    private fun handleFileEnvelope(peer: AccountPeer, kind: String, bytes: ByteArray, incoming: HashMap<String, IncomingFile>) {
        try {
            when (kind) {
                "file_offer" -> {
                    val p = json.decodeFromString<FileOfferPayload>(bytes.toString(Charsets.UTF_8))
                    val fail = { message: String -> onEvent(AccountLinkEvent.FileError(p.transfer_id, message)) }
                    if (p.type != "file_offer" || !validTransferId(p.transfer_id)) { fail("无效的文件请求"); return }
                    // 同一连接上取消后重发相同文件：关闭旧句柄，保留磁盘上已写完整块，按对齐偏移重新确认。元数据不一致则拒绝，不覆盖原临时文件。
                    incoming[p.transfer_id]?.let { old ->
                        if (old.name != p.name || old.size != p.size || old.sha256 != p.sha256.lowercase()) { fail("重复的文件请求与原请求不一致"); return }
                        incoming.remove(p.transfer_id); runCatching { old.raf.close() }
                    }
                    val dir = receiveDir
                    if (dir == null) { fail("本端未配置接收目录，已拒绝"); return }
                    if (!safeName(p.name) || p.size <= 0 || p.size > MAX_FILE_BYTES || p.sha256.length != 64 || !p.sha256.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) { fail("文件名、大小或摘要无效"); return }
                    if (!dir.exists() && !dir.mkdirs()) { fail("无法创建接收目录"); return }
                    val temp = File(dir, ".${p.transfer_id}.erci-part")
                    val chunkBytes = p.chunk_bytes?.takeIf { it == PREFERRED_CHUNK_BYTES || it == FILE_CHUNK_BYTES } ?: FILE_CHUNK_BYTES
                    val existing = if (temp.isFile) temp.length() else 0L
                    var aligned = (existing / chunkBytes) * chunkBytes
                    if (aligned >= p.size) aligned = 0
                    val digest = MessageDigest.getInstance("SHA-256")
                    val raf = RandomAccessFile(temp, "rw")
                    if (aligned > 0) {
                        raf.seek(0); val buf = ByteArray(64 * 1024); var left = aligned
                        while (left > 0) { val n = raf.read(buf, 0, minOf(left, buf.size.toLong()).toInt()); if (n < 0) break; digest.update(buf, 0, n); left -= n }
                    } else raf.setLength(0)
                    raf.seek(aligned)
                    incoming[p.transfer_id] = IncomingFile(raf, temp, p.name, p.size, p.sha256.lowercase(), aligned, (aligned / chunkBytes).toInt(), digest, chunkBytes)
                    onEvent(AccountLinkEvent.FileProgress(p.transfer_id, p.name, aligned, p.size))
                    sendEncryptedTo(peer.deviceId, "file_ack", json.encodeToString(FileAckPayload("file_ack", p.transfer_id, aligned, chunkBytes)))
                }
                "file_ack" -> {
                    val a = json.decodeFromString<FileAckPayload>(bytes.toString(Charsets.UTF_8))
                    if (a.type == "file_ack" && validTransferId(a.transfer_id)) pendingAcks[ackKey(peer.deviceId, a.transfer_id)]?.complete(a)
                }
                "file_chunk" -> {
                    val p = json.decodeFromString<FileChunkPayload>(bytes.toString(Charsets.UTF_8))
                    val st = incoming[p.transfer_id]
                    val fail = { message: String ->
                        incoming.remove(p.transfer_id)?.let { runCatching { it.raf.close() }; runCatching { it.temp.delete() } }
                        onEvent(AccountLinkEvent.FileError(p.transfer_id, message))
                    }
                    if (st == null) { onEvent(AccountLinkEvent.FileError(p.transfer_id, "没有对应的文件请求")); return }
                    val data = runCatching { Base64.getUrlDecoder().decode(p.data) }.getOrNull()
                    if (p.type != "file_chunk" || data == null || data.isEmpty() || data.size > st.chunkBytes || p.index != st.nextIndex || p.offset != st.received || st.received + data.size > st.size) { fail("文件分块序号/偏移不连续或超长"); return }
                    st.raf.write(data); st.digest.update(data); st.received += data.size; st.nextIndex += 1
                    onEvent(AccountLinkEvent.FileProgress(p.transfer_id, st.name, st.received, st.size))
                    if (st.received == st.size) {
                        incoming.remove(p.transfer_id); st.raf.close()
                        val actual = hex(st.digest.digest())
                        if (actual != st.sha256) { st.temp.delete(); onEvent(AccountLinkEvent.FileError(p.transfer_id, "文件SHA-256校验失败，已删除临时文件")); return }
                        val dir = st.temp.parentFile ?: run { st.temp.delete(); onEvent(AccountLinkEvent.FileError(p.transfer_id, "接收目录无效")); return }
                        var dest = File(dir, st.name); var i = 1
                        while (dest.exists() && i < 100000) { val dot = st.name.lastIndexOf('.'); val candidate = if (dot > 0) "${st.name.substring(0, dot)} ($i).${st.name.substring(dot + 1)}" else "${st.name} ($i)"; dest = File(dir, candidate); i++ }
                        if (dest.exists()) dest = File(dir, "${st.name}-${System.currentTimeMillis()}")
                        Files.move(st.temp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        onEvent(AccountLinkEvent.FileReceived(p.transfer_id, st.name, dest.absolutePath, st.size))
                    }
                }
            }
        } catch (t: Throwable) {
            val id = runCatching { json.decodeFromString<FileOfferPayload>(bytes.toString(Charsets.UTF_8)).transfer_id }.getOrNull()
                ?: runCatching { json.decodeFromString<FileChunkPayload>(bytes.toString(Charsets.UTF_8)).transfer_id }.getOrNull()
                ?: runCatching { json.decodeFromString<FileAckPayload>(bytes.toString(Charsets.UTF_8)).transfer_id }.getOrNull() ?: "unknown"
            if (id != "unknown" && id in incoming) { incoming.remove(id)?.let { runCatching { it.raf.close() }; runCatching { it.temp.delete() } } }
            onEvent(AccountLinkEvent.FileError(id, "文件处理失败：${t.javaClass.simpleName}"))
        }
    }

    private fun sendEncryptedTo(peerId: String, kind: String, plain: String): Socket {
        val socket = connections[peerId] ?: throw IllegalStateException("目标设备已离线")
        val plainBytes = plain.toByteArray(Charsets.UTF_8)
        val nonce = randomBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(master, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("erci-link-e2e-v1|$kind|$deviceId".toByteArray(Charsets.UTF_8))
        val envelope = json.encodeToString(E2eEnvelope(kind = kind, from = deviceId, nonce = b64(nonce), cipher = b64(cipher.doFinal(plainBytes)))) + "\n"
        synchronized(socket) { val out = socket.getOutputStream(); out.write(envelope.toByteArray(Charsets.UTF_8)); out.flush() }
        return socket
    }

    /** 发送普通非空文件给首个已认证在线设备；1MiB分块、逐块AES-GCM、支持.erci-part对齐续传。必须后台线程调用。 */
    fun sendFile(file: File): Long = sendFileInternal(file, null)

    /** 定向发送文件给指定已认证设备（Android 系统直达目标使用）；目标离线时不改投其他设备。 */
    fun sendFileTo(file: File, targetDeviceId: String): Long = sendFileInternal(file, targetDeviceId)

    private fun sendFileInternal(file: File, targetDeviceId: String?): Long {
        require(running.get()) { "自动配对未开启" }
        cancelFileRequested = false
        return sendFileCore(file, targetDeviceId)
    }

    /** 默认发送到全部已认证在线设备：逐台独立续传确认/分块；全部失败抛错，取消且尚未成功也抛取消错误，否则返回成功台数。 */
    fun sendFileToAll(file: File): Int {
        require(running.get()) { "自动配对未开启" }
        cancelFileRequested = false
        val peers = connections.keys.toList()
        if (peers.isEmpty()) throw IllegalStateException("没有已配对在线设备")
        // 每台设备一条并行加密流；最多4条，后续设备排队，避免低内存手机线程暴涨。共享取消标志，线格式不变。
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(peers.size, 4)) { runnable -> Thread(runnable, "erci-account-file-broadcast").apply { isDaemon = true } }
        try {
            val futures = peers.map { peerId -> pool.submit(java.util.concurrent.Callable { sendFileCore(file, peerId) }) }
            var sent = 0
            var lastError: Throwable? = null
            for (future in futures) {
                try { future.get(); sent++ } catch (t: Throwable) { lastError = t.cause ?: t }
            }
            if (sent == 0) {
                if (cancelFileRequested) throw IllegalStateException("发送已取消，保留临时文件供续传")
                throw lastError ?: IllegalStateException("没有已配对在线设备")
            }
            return sent
        } finally { pool.shutdownNow() }
    }

    /** 已在运行且取消标志已由外层重置后，向指定设备执行一次完整文件发送。 */
    private fun sendFileCore(file: File, targetDeviceId: String?): Long {
        if (cancelFileRequested) throw IllegalStateException("发送已取消，保留临时文件供续传")
        val peerId = if (targetDeviceId != null) {
            targetDeviceId.takeIf { connections.containsKey(it) } ?: throw IllegalStateException("目标设备已离线，未改投其他设备")
        } else connections.entries.firstOrNull()?.key ?: throw IllegalStateException("没有已配对在线设备")
        val name = file.name
        require(file.isFile && safeName(name)) { "只能发送有安全文件名的普通文件" }
        val total = file.length(); require(total in 1..MAX_FILE_BYTES) { "文件须为1字节至4GiB" }
        val sha = MessageDigest.getInstance("SHA-256"); file.inputStream().use { input -> val b = ByteArray(64 * 1024); while (true) { val n = input.read(b); if (n < 0) break; sha.update(b, 0, n) } }
        val digest = hex(sha.digest()); val tid = hex(MessageDigest.getInstance("SHA-256").digest("erci-file-v1|$name|$total|$digest".toByteArray(Charsets.UTF_8))).take(32)
        val ack = CompletableFuture<FileAckPayload>(); val pendingKey = ackKey(peerId, tid); pendingAcks[pendingKey] = ack
        try {
            onEvent(AccountLinkEvent.FileProgress(tid, name, 0, total))
            sendEncryptedTo(peerId, "file_offer", json.encodeToString(FileOfferPayload("file_offer", tid, name, total, digest, PREFERRED_CHUNK_BYTES)))
            val ackValue = ack.get(15, TimeUnit.SECONDS)
            val start = ackValue.offset
            val chunkBytes = ackValue.chunk_bytes?.takeIf { it == PREFERRED_CHUNK_BYTES || it == FILE_CHUNK_BYTES } ?: FILE_CHUNK_BYTES
            require(start >= 0 && start < total && start % chunkBytes == 0L) { "接收端续传偏移无效" }
            RandomAccessFile(file, "r").use { src ->
                src.seek(start); var offset = start; var index = (start / chunkBytes).toInt()
                while (offset < total) {
                    if (cancelFileRequested) throw IllegalStateException("发送已取消，保留临时文件供续传")
                    val want = minOf(total - offset, chunkBytes.toLong()).toInt(); val data = ByteArray(want); src.readFully(data)
                    sendEncryptedTo(peerId, "file_chunk", json.encodeToString(FileChunkPayload("file_chunk", tid, index, offset, b64(data))))
                    offset += want; index++; onEvent(AccountLinkEvent.FileProgress(tid, name, offset, total))
                }
            }
            onEvent(AccountLinkEvent.FileSent(tid, name, total)); return total
        } finally { pendingAcks.remove(pendingKey, ack) }
    }

    /** 向全部已认证在线设备加密发送剪贴板文字；与Rust账号通道AES-256-GCM线格式一致，上限64KiB UTF-8。 */
    fun sendClipboard(text: String): Int = sendClipboardInternal(text, null)

    /** 向指定已认证设备发送一条加密文字；离线时明确失败，不广播给其他设备。 */
    fun sendClipboardTo(text: String, targetDeviceId: String): Int = sendClipboardInternal(text, targetDeviceId)

    private fun sendClipboardInternal(text: String, targetDeviceId: String?): Int {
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
        if (targetDeviceId != null) {
            val socket = connections[targetDeviceId] ?: throw IllegalStateException("目标设备已离线，未改投其他设备")
            return runCatching { synchronized(socket) { val out = socket.getOutputStream(); out.write(envelope.toByteArray(Charsets.UTF_8)); out.flush() }; 1 }
                .getOrElse { throw IllegalStateException("目标设备写入失败：${it.javaClass.simpleName}") }
        }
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
        private val HEARTBEAT_LINE = "{\"v\":1}\n".toByteArray(Charsets.UTF_8)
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
