package com.erci.link.protocol

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * 故障注入参数（ADR-02 §6.2）：丢包、重复、乱序、延迟、连接重置。
 *
 * [seed] 固定可复现；每条链路 fork 出独立随机流。
 */
data class FaultConfig(
    val lossRate: Double = 0.0,
    val duplicateRate: Double = 0.0,
    val reorderRate: Double = 0.0,
    val resetRate: Double = 0.0,
    val delayMs: LongRange = 0L..0L,
    val seed: Long = 20241231L,
) {
    init {
        listOf(lossRate, duplicateRate, reorderRate, resetRate).forEach {
            require(it in 0.0..1.0) { "概率必须落在 0..1：$it" }
        }
        require(delayMs.first >= 0 && delayMs.last >= delayMs.first) { "非法延迟区间 $delayMs" }
    }

    fun fork(index: Int): FaultConfig = copy(seed = seed + index.toLong() * 7919L)
}

/**
 * 包装任意 [TransportFactory]：在 WS 文本帧上注入故障（blob 直通，由上层按 blob 重试规则处理）。
 */
class FaultyTransportFactory(
    private val inner: TransportFactory,
    private val config: FaultConfig = FaultConfig(),
) : TransportFactory {

    private val counter = AtomicInteger(0)

    override suspend fun listen(port: Int, onLink: suspend (TransportLink) -> Unit): Closeable =
        inner.listen(port) { link -> onLink(link.wrap(config.fork(counter.incrementAndGet()))) }

    override suspend fun connect(host: String, port: Int): TransportLink =
        inner.connect(host, port).wrap(config.fork(counter.incrementAndGet()))

    private fun TransportLink.wrap(fork: FaultConfig): TransportLink =
        if (this is FaultyTransport) this else FaultyTransport(this, fork)
}

/**
 * 带统计的故障链路：测试断言 [dropped]/[duplicated]/[reordered] 用来确认故障真的发生了。
 */
class FaultyTransport(
    private val delegate: TransportLink,
    private val config: FaultConfig,
) : TransportLink {

    private val random = Random(config.seed)
    private var held: String? = null

    @Volatile var dropped: Int = 0
        private set

    @Volatile var duplicated: Int = 0
        private set

    @Volatile var delayed: Int = 0
        private set

    @Volatile var reordered: Int = 0
        private set

    @Volatile var resets: Int = 0
        private set

    override suspend fun send(text: String) {
        // 连接重置：本次发送直接失败（上层按重连策略处理）
        if (random.nextDouble() < config.resetRate) {
            resets += 1
            throw IOException("faulty: 注入连接重置")
        }
        applyDelay()
        if (random.nextDouble() < config.lossRate) {
            dropped += 1
            return
        }
        delegate.send(text)
        if (random.nextDouble() < config.duplicateRate) {
            duplicated += 1
            delegate.send(text)
        }
    }

    override fun incoming(): Flow<String> = flow {
        delegate.incoming().collect { text ->
            applyDelay()
            val reorder = random.nextDouble() < config.reorderRate
            when {
                reorder && held != null -> {
                    emit(held!!)
                    held = text
                    reordered += 1
                }
                reorder -> {
                    held = text
                    reordered += 1
                }
                else -> emit(text)
            }
        }
        // 流结束时冲刷滞留帧，避免永久丢尾
        held?.let {
            emit(it)
            held = null
        }
    }

    override suspend fun blob(
        path: String,
        bytes: ByteArray,
        headers: Map<String, String>,
    ): BlobResponse = delegate.blob(path, bytes, headers)

    override suspend fun close() {
        delegate.close()
    }

    private suspend fun applyDelay() {
        val d = config.delayMs.random(random)
        if (d > 0) {
            delayed += 1
            delay(d)
        }
    }
}
