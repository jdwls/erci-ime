package com.erci.link

import com.erci.link.net.parseAck
import com.erci.link.platform.ClipGuard
import com.erci.link.protocol.ClipKind
import com.erci.link.protocol.ClipPayload
import com.erci.link.protocol.CryptoBox
import com.erci.link.protocol.ErrorCodes
import com.erci.link.protocol.Protocol
import com.erci.link.protocol.Ulid
import com.erci.link.protocol.platform.ClipboardBridge
import com.erci.link.service.LinkService
import com.erci.link.service.TxDirection
import com.erci.link.service.TxStatus
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 本机回环联调（ADR-02 §6.2 / M4 契约 §3.2.5）：同一 JVM 里起两个 [LinkService]，走真实 Ktor WS + HTTP，
 * 只把系统剪贴板与数据目录换成内存/临时目录，不碰真实剪贴板与用户数据。
 */
class LinkLoopbackTest {

    /** 内存剪贴板桥：写入会像真实系统那样再触发一次「本机变化」事件，用来验证回环守卫。 */
    private class FakeClipboardBridge : ClipboardBridge {
        val written = CopyOnWriteArrayList<String>()
        private val guard = ClipGuard()
        private val _changes = MutableSharedFlow<ClipPayload>(extraBufferCapacity = 64)
        override val changes: Flow<ClipPayload> = _changes.asSharedFlow()

        /** 模拟用户在系统剪贴板里复制：直接发出一次本机变化事件。 */
        suspend fun userCopies(text: String) {
            _changes.emit(ClipPayload(ClipKind.TEXT, text = text))
        }

        override fun read(): ClipPayload? =
            written.lastOrNull()?.let { ClipPayload(ClipKind.TEXT, text = it) }

        override fun write(payload: ClipPayload) {
            val text = payload.text ?: return
            written += text
            _changes.tryEmit(ClipPayload(ClipKind.TEXT, text = text))
        }

        override fun markGuard(origin: String, hash: String, ttlMs: Long) = guard.mark(origin, hash, ttlMs)

        override fun isGuardHit(origin: String, hash: String): Boolean = guard.hit(hash)
    }

    private class Node(
        val root: Path,
        val bridge: FakeClipboardBridge,
        val scope: CoroutineScope,
        val service: LinkService,
    ) : AutoCloseable {
        val downloads: Path get() = root.resolve("downloads")
        override fun close() {
            runCatching { service.stop() }
            runCatching { scope.cancel() }
        }
    }

    private fun node(
        root: Path,
        portRange: IntRange,
        autoPair: Boolean = false,
        autoAcceptFiles: Boolean = false,
    ): Node {
        Log.initToConsole(true) // 日志进测试报告的系统流，便于失败定位（只含设备 ID 前 8 位与错误码）
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val bridge = FakeClipboardBridge()
        val service = LinkService(
            scope = scope,
            dataRoot = root.resolve("data"),
            downloadDir = { root.resolve("downloads") },
            autoPair = autoPair,
            autoAcceptFiles = autoAcceptFiles,
            discoveryEnabled = false,
            portRange = portRange,
            clipboardBridge = bridge,
        )
        return Node(root, bridge, scope, service)
    }

    private suspend fun <T : Any> awaitUntil(what: String, timeoutMs: Long = 10_000, probe: () -> T?): T {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            probe()?.let { return it }
            delay(50)
        }
        throw AssertionError("等待超时：$what")
    }

    /** 监听方（autoPair）与发起方配对，双向确认会话与信任都已就绪，返回两端实例。 */
    private suspend fun pairNodes(
        a: Node,
        b: Node,
    ): Pair<com.erci.link.service.ServiceStatus, com.erci.link.service.ServiceStatus> {
        val sa = a.service.start()
        assertTrue(sa.running, "A 启动失败：${sa.error}")
        val sb = b.service.start()
        assertTrue(sb.running, "B 启动失败：${sb.error}")
        assertEquals(a.service.status.value.port, sa.port)

        val code = a.service.beginCodePairing().token.value
        assertEquals(6, code.length, "互联码应为 6 位")
        val dialed = b.service.dial("127.0.0.1", sa.port, code)
        assertTrue(dialed.isSuccess, "配对失败：${dialed.exceptionOrNull()}")
        awaitUntil("A 看到 B 的会话") { a.service.peers.value.firstOrNull { it.peerId == sb.deviceId } }
        awaitUntil("B 看到 A 的会话") { b.service.peers.value.firstOrNull { it.peerId == sa.deviceId } }
        return sa to sb
    }

    @Test
    fun pairingThenClipboardBothWaysWithoutLoopback() = runBlocking {
        withTimeout(90_000) {
            val tmp = Files.createTempDirectory("erci-clip-")
            val a = node(tmp.resolve("a"), 49200..49207, autoPair = true)
            val b = node(tmp.resolve("b"), 49210..49217)
            try {
                val (sa, sb) = pairNodes(a, b)
                awaitUntil("信任写回 A") { a.service.trusted.value.firstOrNull { it.deviceId == sb.deviceId } }
                awaitUntil("信任写回 B") { b.service.trusted.value.firstOrNull { it.deviceId == sa.deviceId } }
                delay(400) // 等剪贴板收集协程就绪

                // 上行：B 本机复制 → A 收到并写入系统剪贴板
                val fromB = "来自手机的内容 ErciLink 测试 ✨"
                b.bridge.userCopies(fromB)
                val inA = awaitUntil("A 收到 B 的剪贴板") {
                    a.service.clipboardItems.value.firstOrNull { it.direction == "in" && it.text == fromB }
                }
                assertEquals(sb.deviceId, inA.origin)
                assertEquals(listOf(fromB), a.bridge.written.toList())

                // A 的桥因远端写入产生了本机变化事件 → 守卫命中，绝不回推给 B
                delay(1_500)
                assertTrue(
                    b.service.clipboardItems.value.none { it.text == fromB && it.direction == "in" },
                    "回环：B 收到了自己发出的内容",
                )
                assertTrue(b.bridge.written.none { it == fromB }, "回环：内容被写回 B 的剪贴板")

                // 下行：A 本机复制 → B 收到
                val fromA = "来自桌面的下行内容，hello 2026"
                a.bridge.userCopies(fromA)
                val inB = awaitUntil("B 收到 A 的剪贴板") {
                    b.service.clipboardItems.value.firstOrNull { it.direction == "in" && it.text == fromA }
                }
                assertEquals(sa.deviceId, inB.origin)
                assertEquals(listOf(fromA), b.bridge.written.toList())
                delay(1_000)
                assertEquals(1, a.service.clipboardItems.value.count { it.text == fromA }, "A 自己的复制被回环成多条")
                assertTrue(a.bridge.written.none { it == fromA }, "回环：下行内容被写回 A")

                // 历史是加密 JSONL：能解出条目，但磁盘上没有剪贴板明文
                val hist = a.root.resolve("data/history.jsonl")
                val raw = Files.readString(hist)
                assertFalse(raw.contains(fromB), "历史文件出现剪贴板明文")
            } finally {
                a.close()
                b.close()
            }
        }
    }

    @Test
    fun fileTransferSplitsIntoChunksAndVerifiesDigest() = runBlocking {
        withTimeout(120_000) {
            val tmp = Files.createTempDirectory("erci-file-")
            val a = node(tmp.resolve("a"), 49300..49307, autoPair = true, autoAcceptFiles = true)
            val b = node(tmp.resolve("b"), 49310..49317)
            try {
                val (sa, sb) = pairNodes(a, b)
                val src = tmp.resolve("src").also { Files.createDirectories(it) }.resolve("季度报告-2026.bin")
                writeRandomFile(src, 2_600_000)
                val expectedSha = sha256(src)

                val view = b.service.sendFiles(sa.deviceId, listOf(src))
                assertNotNull(view, "sendFiles 返回 null")
                view!!
                assertEquals(TxDirection.OUT, view.direction)
                assertEquals(2_600_000L, view.totalBytes)

                val done = awaitUntil("A 接收完成", 30_000) {
                    a.service.transferItems.value.firstOrNull {
                        it.transferId == view.transferId && it.direction == TxDirection.IN && it.status == TxStatus.COMPLETED
                    }
                }
                assertEquals(2_600_000L, done.receivedBytes)
                assertEquals(2_600_000L, done.totalBytes)
                assertEquals(1, done.files.size)

                val out = a.downloads.resolve("季度报告-2026.bin")
                assertTrue(Files.exists(out), "下载目录里没有成品文件")
                assertEquals(2_600_000L, Files.size(out))
                assertEquals(expectedSha, sha256(out), "接收文件 SHA-256 与源文件不一致")
                assertTrue(
                    Files.list(a.downloads).use { s -> s.noneMatch { it.fileName.toString().endsWith(".part") } },
                    "残留了 .part 临时文件",
                )

                awaitUntil("发送侧收到 file.finish 校验通过", 10_000) {
                    b.service.transferItems.value.firstOrNull {
                        it.transferId == view.transferId && it.direction == TxDirection.OUT && it.status == TxStatus.COMPLETED
                    }
                }
                Unit // 测试方法必须返回 void，否则 JUnit 5 不会发现它
            } finally {
                a.close()
                b.close()
            }
        }
    }

    @Test
    fun fileTransferResumesFromPersistedOffsetAfterDrop() = runBlocking {
        withTimeout(150_000) {
            val tmp = Files.createTempDirectory("erci-resume-")
            val rootA = tmp.resolve("a")
            val rootB = tmp.resolve("b")
            val src = tmp.resolve("src").also { Files.createDirectories(it) }.resolve("大文件-续传.bin")
            writeRandomFile(src, 2_600_000)
            val expectedSha = sha256(src)

            // ---- 第一次尝试：收下第一块（1MB）后模拟连接中断 ----
            val a1 = node(rootA, 49400..49407, autoPair = true, autoAcceptFiles = true)
            val b1 = node(rootB, 49410..49417)
            var deviceA: String
            var firstChunk = 0L
            try {
                val (sa, sb) = pairNodes(a1, b1)
                deviceA = sa.deviceId
                a1.service.transfers.afterChunkAccepted = { session, received ->
                    firstChunk = received
                    session.close()
                    throw java.io.IOException("simulated drop")
                }
                val first = b1.service.sendFiles(deviceA, listOf(src))
                assertNotNull(first)
                assertNotEquals(TxStatus.COMPLETED, first!!.status, "模拟掉线后不应直接完成")
                assertEquals(Protocol.CHUNK_SIZE.toLong(), firstChunk, "第一块应为 1MB")
                assertEquals(sb.deviceId, b1.service.status.value.deviceId)
            } finally {
                a1.close()
                b1.close()
            }

            // 掉线现场：下载目录留着 1MB 的 .part，续传元数据按内容 sha 记着 1048576
            val part = Files.list(rootA.resolve("downloads")).use { s ->
                s.filter { it.fileName.toString().endsWith(".part") }.findFirst().orElse(null)
            }
            assertNotNull(part, "掉线后应保留 .part")
            assertEquals(Protocol.CHUNK_SIZE.toLong(), Files.size(part))
            val meta = rootA.resolve("data/transfers/inbox/resume/$expectedSha.meta")
            assertTrue(Files.exists(meta), "应写入续传元数据")
            assertEquals(Protocol.CHUNK_SIZE.toLong(), Files.readString(meta).trim().toLong())

            // ---- 第二次尝试：两端重启，同一份文件重新发送，应从 1MB 处续上 ----
            val receivedSeq = CopyOnWriteArrayList<Long>()
            val a2 = node(rootA, 49400..49407, autoAcceptFiles = true)
            val b2 = node(rootB, 49410..49417)
            try {
                // B 的信任库里有 A，A2 身份从 DPAPI 保护的 identity.bin 读回 → 走已信任重连，无需配对码
                val sa2 = a2.service.start()
                val sb2 = b2.service.start()
                assertTrue(sa2.running, "A2 启动失败：${sa2.error}")
                assertTrue(sb2.running, "B2 启动失败：${sb2.error}")
                assertEquals(deviceA, sa2.deviceId, "重启后设备身份应保持不变")
                val redial = b2.service.dial("127.0.0.1", sa2.port, token = null)
                assertTrue(redial.isSuccess, "已信任重连失败：${redial.exceptionOrNull()}")
                awaitUntil("A2 看到 B 的会话") { a2.service.peers.value.firstOrNull { it.peerId == sb2.deviceId } }
                a2.service.transfers.afterChunkAccepted = { _, received -> receivedSeq += received }

                val view = b2.service.sendFiles(deviceA, listOf(src))
                assertNotNull(view)
                val done = awaitUntil("续传完成", 30_000) {
                    a2.service.transferItems.value.firstOrNull {
                        it.transferId == view!!.transferId && it.direction == TxDirection.IN && it.status == TxStatus.COMPLETED
                    }
                }
                assertEquals(2_600_000L, done.receivedBytes)
                // 续传后的第一块是 offset=1MB 的第二块 → 回报已收 2MB，而不是从 0 重来
                assertEquals(2L * Protocol.CHUNK_SIZE, receivedSeq.first(), "没有从断点续传（首块偏移不对）")
                assertEquals(2_600_000L, receivedSeq.last())

                val out = a2.downloads.resolve("大文件-续传.bin")
                assertTrue(Files.exists(out), "续传后没有成品文件")
                assertEquals(expectedSha, sha256(out), "续传文件 SHA-256 不一致")
                assertTrue(
                    Files.list(a2.downloads).use { s -> s.noneMatch { it.fileName.toString().endsWith(".part") } },
                    "续传完成后残留 .part",
                )
                assertFalse(Files.exists(meta), "完成后应清掉续传元数据")
            } finally {
                a2.close()
                b2.close()
            }
        }
    }

    @Test
    fun tamperedBlobCiphertextIsRejectedBeforeDecrypting() = runBlocking {
        withTimeout(90_000) {
            val tmp = Files.createTempDirectory("erci-tamper-")
            val a = node(tmp.resolve("a"), 49500..49507, autoPair = true, autoAcceptFiles = true)
            val b = node(tmp.resolve("b"), 49510..49517)
            try {
                val (sa, sb) = pairNodes(a, b)
                val portA = a.service.status.value.port
                val session = b.service.activeSession(sa.deviceId)
                assertNotNull(session, "B 没有指向 A 的活动会话")
                val sid = session!!.sid
                val key = session.sessionKey
                assertNotNull(sid)
                assertNotNull(key)

                val transferId = Ulid.newId()
                val fileId = Ulid.newId()
                val offset = 0L
                val plain = ByteArray(4096) { i -> (i % 251).toByte() }
                val aad = "blob|$transferId|$fileId|$offset|${plain.size}".toByteArray(Charsets.UTF_8)
                val sealed = CryptoBox(key!!).seal(plain, aad)
                val body = sealed.nonce + sealed.ciphertext
                val sha = CryptoBox.sha256Hex(plain)

                // 篡改密文最后一个字节（GCM tag）：AEAD 必须拒收，且不产生任何落盘
                val tampered = body.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }
                val bad = postBlob(portA, sid!!, transferId, fileId, offset, tampered, sha)
                assertEquals(400, bad.statusCode())
                val badAck = parseAck(bad.body())
                assertNotNull(badAck)
                assertFalse(badAck!!.sha256Ok)
                assertEquals(ErrorCodes.E_AEAD_FAILED, badAck.code)
                assertTrue(
                    Files.list(a.downloads).use { s -> s.noneMatch { it.fileName.toString().endsWith(".part") } }
                        || !Files.exists(a.downloads) || Files.list(a.downloads).use { s -> s.findAny().isEmpty },
                    "被拒的密文不应落盘",
                )

                // 对照组：同一块不改动 → AEAD 通过，只因没有对应的接收状态回 409 E_TRANSFER_GONE
                val good = postBlob(portA, sid, transferId, fileId, offset, body, sha)
                assertEquals(409, good.statusCode())
                assertEquals(ErrorCodes.E_TRANSFER_GONE, parseAck(good.body())!!.code)
                assertEquals(sb.deviceId, b.service.status.value.deviceId)
            } finally {
                a.close()
                b.close()
            }
        }
    }

    private fun postBlob(
        port: Int,
        sid: String,
        transferId: String,
        fileId: String,
        offset: Long,
        body: ByteArray,
        sha: String,
    ): HttpResponse<ByteArray> {
        val uri = URI("http://127.0.0.1:$port/v1/blob?t=$transferId&f=$fileId&o=$offset")
        val req = HttpRequest.newBuilder(uri)
            .header("X-Erci-Sid", sid)
            .header("X-Erci-Sha256", sha)
            .header("Content-Type", "application/octet-stream")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build()
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofByteArray())
    }

    private fun writeRandomFile(path: Path, size: Int) {
        val bytes = ByteArray(size)
        java.util.Random(42).nextBytes(bytes)
        Files.write(path, bytes)
    }

    private fun sha256(path: Path): String {
        val md = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
