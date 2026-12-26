package com.erci.link

import com.erci.link.platform.ClipGuard
import com.erci.link.protocol.ClipKind
import com.erci.link.protocol.ClipPayload
import com.erci.link.protocol.Protocol
import com.erci.link.protocol.platform.ClipboardBridge
import com.erci.link.service.LinkService
import com.erci.link.service.TxDirection
import com.erci.link.service.TxStatus
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.ceil
import kotlin.math.roundToLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

// --------------------------------------------------------------------------- 报告模型

@Serializable
data class LatencyStats(
    val samples: Int,
    val minMs: Double,
    val p50Ms: Double,
    val p95Ms: Double,
    val maxMs: Double,
    val meanMs: Double,
)

@Serializable
data class TimingSeries(
    val name: String,
    val description: String,
    val samplesMs: List<Double>,
    val stats: LatencyStats,
)

@Serializable
data class PairingMetrics(
    val codeIssueMs: Double,
    val dialCallMs: Double,
    val sessionVisibleBothSidesMs: Double,
    val pairingCompletedMs: Double,
    val codeDigits: Int,
    val note: String,
)

@Serializable
data class TransferMetric(
    val sizeBytes: Long,
    val chunks: Int,
    val receiverCompletedMs: Double,
    val senderCompletedMs: Double,
    val receiverThroughputMiBps: Double,
    val senderThroughputMiBps: Double,
    val digestVerified: Boolean,
)

@Serializable
data class EnvironmentInfo(
    val os: String,
    val java: String,
    val availableProcessors: Int,
    val loopbackHost: String,
    val transport: String,
)

@Serializable
data class BaselineReport(
    val schemaVersion: Int = 1,
    val label: String,
    val generatedAt: String,
    val environment: EnvironmentInfo,
    val pairing: PairingMetrics,
    val clipboard: TimingSeries,
    val transfers: List<TransferMetric>,
    val caveats: List<String>,
)

// --------------------------------------------------------------------------- 辅助

private fun round3(value: Double): Double = (value * 1000.0).roundToLong() / 1000.0

/** nearest-rank 分位：p50 = 第 ceil(0.50*n) 个，p95 = 第 ceil(0.95*n) 个（n=30 时分别是第 15、29 个）。 */
private fun statsOf(samplesMs: List<Double>): LatencyStats {
    val sorted = samplesMs.sorted()
    require(sorted.isNotEmpty())
    fun rank(q: Double): Double {
        val index = ceil(q * sorted.size).toInt().coerceIn(1, sorted.size) - 1
        return sorted[index]
    }
    return LatencyStats(
        samples = sorted.size,
        minMs = round3(sorted.first()),
        p50Ms = round3(rank(0.50)),
        p95Ms = round3(rank(0.95)),
        maxMs = round3(sorted.last()),
        meanMs = round3(sorted.average()),
    )
}

private fun writeRandomFile(path: Path, size: Long, seed: Long) {
    val chunk = ByteArray(1 shl 20)
    val rnd = java.util.Random(seed)
    var remaining = size
    RandomAccessFile(path.toFile(), "rw").use { raf ->
        while (remaining > 0) {
            val n = minOf(remaining, chunk.size.toLong()).toInt()
            if (n == chunk.size) {
                rnd.nextBytes(chunk)
            } else {
                val tail = ByteArray(n)
                rnd.nextBytes(tail)
                System.arraycopy(tail, 0, chunk, 0, n)
            }
            raf.write(chunk, 0, n)
            remaining -= n
        }
    }
}

private fun sha256(path: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path).use { input ->
        val buffer = ByteArray(1 shl 20)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun deleteRecursively(root: Path) {
    if (!Files.exists(root)) return
    Files.walk(root).use { stream ->
        stream.sorted(Comparator.reverseOrder()).forEach { p -> runCatching { Files.deleteIfExists(p) } }
    }
}

// --------------------------------------------------------------------------- 夹具（只在测试 JVM 内，不碰真实剪贴板/用户数据）

/** 内存剪贴板桥：写入瞬间通过 [onWrite] 打点，模拟「对端剪贴板已可见」的时刻。 */
private class BenchClipboardBridge : ClipboardBridge {
    val written = CopyOnWriteArrayList<String>()

    @Volatile
    var onWrite: ((String) -> Unit)? = null

    private val guard = ClipGuard()
    private val _changes = MutableSharedFlow<ClipPayload>(extraBufferCapacity = 64)
    override val changes: Flow<ClipPayload> = _changes.asSharedFlow()

    suspend fun userCopies(text: String) {
        _changes.emit(ClipPayload(ClipKind.TEXT, text = text))
    }

    override fun read(): ClipPayload? =
        written.lastOrNull()?.let { ClipPayload(ClipKind.TEXT, text = it) }

    override fun write(payload: ClipPayload) {
        val text = payload.text ?: return
        written += text
        onWrite?.invoke(text)
        _changes.tryEmit(ClipPayload(ClipKind.TEXT, text = text))
    }

    override fun markGuard(origin: String, hash: String, ttlMs: Long) = guard.mark(origin, hash, ttlMs)

    override fun isGuardHit(origin: String, hash: String): Boolean = guard.hit(hash)
}

private class BenchNode(val root: Path, val bridge: BenchClipboardBridge, val scope: CoroutineScope, val service: LinkService) {
    val downloads: Path get() = root.resolve("downloads")
}

private fun benchNode(root: Path, portRange: IntRange, autoPair: Boolean = false, autoAcceptFiles: Boolean = false): BenchNode {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val bridge = BenchClipboardBridge()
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
    return BenchNode(root, bridge, scope, service)
}

// --------------------------------------------------------------------------- 基线

/**
 * 本机回环性能基线（M5 收尾，不计入日常 `:app-desktop:test`；由 `:app-desktop:perfBaseline` 单独运行）。
 *
 * 口径：同一 JVM 内两个 LinkService，经真实 Ktor CIO WebSocket + HTTP `/v1/blob` 走 127.0.0.1。
 * 剪贴板用内存桥（写入即回调），**不含**真实 DesktopClipboardBridge 的系统剪贴板轮询相位；数字是协议栈下限，
 * 不等同于真机/真实局域网体验。详见报告 `caveats` 与 docs/m5/05-M4收尾记录.md。
 */
class PerformanceBaseline {

    private val clipboardSamples = 30 // 任务要求 ≥20；取 30 让 p95 取到第 29 个样本
    private val transferSizes = listOf(10L * 1024 * 1024, 50L * 1024 * 1024)

    @Test
    fun loopbackBaseline() = runBlocking {
        withTimeout(300_000) {
            Log.initToConsole(false)
            val tmp = Files.createTempDirectory("erci-bench-")
            val a = benchNode(tmp.resolve("a"), 49500..49507, autoPair = true, autoAcceptFiles = true)
            val b = benchNode(tmp.resolve("b"), 49510..49517)
            try {
                // ---------------- 启动 + 首次配对 ----------------
                val sa = a.service.start()
                assertTrue(sa.running, "A 启动失败：${sa.error}")
                val sb = b.service.start()
                assertTrue(sb.running, "B 启动失败：${sb.error}")

                val codeStart = System.nanoTime()
                val code = a.service.beginCodePairing().token.value
                val codeDone = System.nanoTime()
                assertEquals(6, code.length, "互联码应为 6 位")

                val dialStart = System.nanoTime()
                val dialed = b.service.dial("127.0.0.1", sa.port, code)
                val dialDone = System.nanoTime()
                assertTrue(dialed.isSuccess, "配对失败：${dialed.exceptionOrNull()}")

                withTimeout(15_000) { a.service.peers.first { list -> list.any { it.peerId == sb.deviceId } } }
                withTimeout(15_000) { b.service.peers.first { list -> list.any { it.peerId == sa.deviceId } } }
                val peersDone = System.nanoTime()

                withTimeout(15_000) { a.service.trusted.first { list -> list.any { it.deviceId == sb.deviceId } } }
                withTimeout(15_000) { b.service.trusted.first { list -> list.any { it.deviceId == sa.deviceId } } }
                val trustDone = System.nanoTime()

                val pairing = PairingMetrics(
                    codeIssueMs = round3((codeDone - codeStart) / 1e6),
                    dialCallMs = round3((dialDone - dialStart) / 1e6),
                    sessionVisibleBothSidesMs = round3((peersDone - codeStart) / 1e6),
                    pairingCompletedMs = round3((trustDone - codeStart) / 1e6),
                    codeDigits = code.length,
                    note = "冷启动后首次配对，单样本（含类加载/首次 WS 建连）；完成=两端 peers 与 trusted 流都可见对方",
                )
                println(
                    "[bench] pairing: codeIssueMs=${pairing.codeIssueMs} dialCallMs=${pairing.dialCallMs} " +
                        "sessionVisibleBothSidesMs=${pairing.sessionVisibleBothSidesMs} pairingCompletedMs=${pairing.pairingCompletedMs} codeDigits=${pairing.codeDigits}",
                )

                // 等剪贴板/传输收集协程就绪（与 LinkLoopbackTest 相同的 400ms 等待）
                delay(400)

                // ---------------- 剪贴板端到端时延（B 复制 → A 的剪贴板桥写入） ----------------
                // 预热一次：触发 WS 首次 CLIPBOARD_PUSH/ACK 路径与相关类加载，不计入样本
                run {
                    val warm = "基准预热-${System.nanoTime()}"
                    val warmDone = CompletableDeferred<Unit>()
                    a.bridge.onWrite = { text -> if (text == warm) warmDone.complete(Unit) }
                    b.bridge.userCopies(warm)
                    withTimeout(5_000) { warmDone.await() }
                    withTimeout(5_000) {
                        b.service.clipboardItems.first { list -> list.any { it.direction == "out" && it.text == warm } }
                    }
                    a.bridge.onWrite = null
                }

                val samplesMs = ArrayList<Double>(clipboardSamples)
                for (i in 1..clipboardSamples) {
                    // 每次文本唯一：避免 ClipboardSync 的 5s recentSent / appliedHashes 去重命中
                    val text = "基准样本-$i-${java.util.UUID.randomUUID()}"
                    val receivedAt = CompletableDeferred<Long>()
                    a.bridge.onWrite = { t ->
                        if (t == text) {
                            // 记录的是写进对端剪贴板桥的时刻（调用方协程内），不含测试轮询相位
                            receivedAt.complete(System.nanoTime())
                        }
                    }
                    val t0 = System.nanoTime()
                    b.bridge.userCopies(text)
                    val t1 = withTimeout(5_000) { receivedAt.await() }
                    samplesMs += (t1 - t0) / 1e6
                    // 等发送方收到 CLIP_ACK 并记录 out 条目，保证下一次样本开始前本轮完整收尾
                    withTimeout(5_000) {
                        b.service.clipboardItems.first { list -> list.any { it.direction == "out" && it.text == text } }
                    }
                }
                a.bridge.onWrite = null

                assertEquals(
                    clipboardSamples + 1,
                    a.bridge.written.size,
                    "接收端应恰好写入 1 条预热 + $clipboardSamples 条样本（无丢失/重复），实际=${a.bridge.written.size}",
                )
                val clipboard = TimingSeries(
                    name = "clipboard.text.end-to-end.receiver-visible",
                    description = "B 本机复制（bridge.changes 发射）→ 经 WS 加密传输 CLIPBOARD_PUSH → A 写入剪贴板桥的瞬间；" +
                        "不含真实桌面桥 200ms 系统剪贴板轮询相位。样本=$clipboardSamples（另有 1 次预热不计入），文本约 50-70 UTF-8 字节。",
                    samplesMs = samplesMs.map { round3(it) },
                    stats = statsOf(samplesMs),
                )
                println("[bench] clipboard: ${clipboard.stats}")

                // ---------------- 文件传输（1MB 分块、并发 2、SHA-256 校验） ----------------
                val srcDir = tmp.resolve("src").also { Files.createDirectories(it) }
                val transfers = ArrayList<TransferMetric>()
                for ((index, size) in transferSizes.withIndex()) {
                    val src = srcDir.resolve("bench-$size.bin")
                    writeRandomFile(src, size, seed = 20261220L + index)
                    val expectedSha = sha256(src)

                    val t0 = System.nanoTime()
                    val view = b.service.sendFiles(sa.deviceId, listOf(src))
                    assertNotNull(view, "sendFiles 返回 null（size=$size）")
                    view!!
                    val done = withTimeout(120_000) {
                        a.service.transferItems.first { list ->
                            list.any {
                                it.transferId == view.transferId && it.direction == TxDirection.IN && it.status == TxStatus.COMPLETED
                            }
                        }
                    }.first {
                        it.transferId == view.transferId && it.direction == TxDirection.IN && it.status == TxStatus.COMPLETED
                    }
                    val receiverDone = System.nanoTime()

                    withTimeout(30_000) {
                        b.service.transferItems.first { list ->
                            list.any {
                                it.transferId == view.transferId && it.direction == TxDirection.OUT && it.status == TxStatus.COMPLETED
                            }
                        }
                    }
                    val senderDone = System.nanoTime()

                    val out = a.downloads.resolve(src.fileName.toString())
                    assertTrue(Files.exists(out), "下载目录里没有 ${src.fileName}（size=$size）")
                    assertEquals(size, Files.size(out), "接收文件大小不符（size=$size）")
                    assertEquals(size, done.receivedBytes)
                    val digestOk = sha256(out) == expectedSha && done.files.size == 1
                    assertTrue(digestOk, "接收文件 SHA-256 与源文件不一致（size=$size）")

                    val mib = size.toDouble() / (1024.0 * 1024.0)
                    val receiverMs = (receiverDone - t0) / 1e6
                    val senderMs = (senderDone - t0) / 1e6
                    val metric = TransferMetric(
                        sizeBytes = size,
                        chunks = ((size + Protocol.CHUNK_SIZE - 1) / Protocol.CHUNK_SIZE).toInt(),
                        receiverCompletedMs = round3(receiverMs),
                        senderCompletedMs = round3(senderMs),
                        receiverThroughputMiBps = round3(mib / (receiverMs / 1000.0)),
                        senderThroughputMiBps = round3(mib / (senderMs / 1000.0)),
                        digestVerified = digestOk,
                    )
                    transfers += metric
                    println("[bench] transfer: $metric")
                }

                // ---------------- 报告 ----------------
                val environment = EnvironmentInfo(
                    os = "${System.getProperty("os.name")} ${System.getProperty("os.version")} (${System.getProperty("os.arch")})",
                    java = "${System.getProperty("java.version")} / ${System.getProperty("java.vm.name")}",
                    availableProcessors = Runtime.getRuntime().availableProcessors(),
                    loopbackHost = "127.0.0.1",
                    transport = "Ktor CIO 同端口 WebSocket (/v1/ws) + HTTP POST /v1/blob；真实 127.0.0.1 套接字",
                )
                val report = BaselineReport(
                    label = "ErciLink M4 桌面端本机回环性能基线（127.0.0.1，非真机/非局域网）",
                    generatedAt = Instant.now().toString(),
                    environment = environment,
                    pairing = pairing,
                    clipboard = clipboard,
                    transfers = transfers,
                    caveats = listOf(
                        "本机 127.0.0.1 回环、同一 JVM 内两个 LinkService：走真实 Ktor WebSocket + HTTP 与加密/分块逻辑，但共享 CPU/堆/磁盘，不是两台真机，也不含 Wi-Fi/局域网、Android ART、省电调度与手机 SoC 的影响。",
                        "剪贴板端到端 = B 的 bridge.changes 发射 → A 的 bridge.write 被调用瞬间。测试用内存 FakeBridge 即时触发，不含真实 DesktopClipboardBridge 的系统剪贴板 200ms 轮询相位，也不含 UI 渲染；是协议栈+协程调度的下限，不是用户体感的完整“复制→对端可见”耗时。",
                        "配对只有 1 个样本，且是测试期内冷进程首次建连（含首次类加载/首次 WS 建连）；剪贴板为 1 次预热后连续 $clipboardSamples 个样本；文件传输每个大小各 1 次，无预热。",
                        "吞吐按 1 MiB = 1,048,576 字节、耗时从 sendFiles 调用起到对端标记 COMPLETED 止（另给发送侧收到 file.finish 校验通过为止的 senderCompletedMs）。10/50MB 只代表本条件小文件完整传输，不等同于 1GB+ 大文件长稳吞吐，也未测断点续传吞吐或真实无线丢包重传。",
                        "本基线是参考数字，不作硬时延门禁（避免在共享/负载机器上产生 flaky 断言）；配对/剪贴板/传输结果均由断言校验正确性（成功、数量、无重复、大小与 SHA-256 一致）。",
                    ),
                )
                val outPath = Paths.get(
                    System.getProperty("erci.bench.out") ?: "build/benchmarks/loopback-baseline.json",
                ).toAbsolutePath()
                Files.createDirectories(outPath.parent)
                val json = Json { prettyPrint = true; encodeDefaults = true }
                Files.writeString(outPath, json.encodeToString(report) + "\n")
                println("[bench] report written: $outPath")
                println("[bench] summary: pairing=${pairing.pairingCompletedMs}ms (dial=${pairing.dialCallMs}ms, visible=${pairing.sessionVisibleBothSidesMs}ms); " +
                    "clipboard p50=${clipboard.stats.p50Ms}ms p95=${clipboard.stats.p95Ms}ms max=${clipboard.stats.maxMs}ms; " +
                    transfers.joinToString("; ") { "${it.sizeBytes / (1024 * 1024)}MiB recv=${it.receiverThroughputMiBps}MiB/s sender=${it.senderThroughputMiBps}MiB/s" })
                Unit
            } finally {
                a.service.stop()
                b.service.stop()
                a.scope.cancel()
                b.scope.cancel()
                // 给 Ktor/协程关闭留一点时间再删临时目录（Windows 上未关闭的文件句柄会使删除失败）
                delay(300)
                deleteRecursively(tmp)
            }
        }
    }
}
