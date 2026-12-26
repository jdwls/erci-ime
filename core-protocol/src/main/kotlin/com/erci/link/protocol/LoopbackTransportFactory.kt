package com.erci.link.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * 内存回环传输（ADR-02 §6.2；`:core-protocol` 单测与双 JVM 联调用，不启动真实网络）。
 *
 * 两条 [Channel] 组成管道：`client.send` 进 `server.incoming`，反之亦然。
 * blob 上传由 [onBlob] 统一应答（测试可注入分块校验逻辑）。
 */
class LoopbackTransportFactory(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : TransportFactory {

    private val listeners = ConcurrentHashMap<Int, suspend (TransportLink) -> Unit>()

    /** 服务端 blob 应答（测试注入；null 时返回 501）。 */
    @Volatile
    var onBlob: (suspend (path: String, bytes: ByteArray, headers: Map<String, String>) -> BlobResponse)? = null

    override suspend fun listen(port: Int, onLink: suspend (TransportLink) -> Unit): Closeable {
        listeners[port] = onLink
        return Closeable { listeners.remove(port, onLink) }
    }

    override suspend fun connect(host: String, port: Int): TransportLink {
        val handler = listeners[port]
            ?: throw IOException("loopback: 端口 $port 没有监听者（host=$host）")
        val pair = LoopbackTransport.pipePair(scope)
        pair.second.blobHandler = { path, bytes, headers ->
            onBlob?.invoke(path, bytes, headers) ?: BlobResponse(501, ByteArray(0), null)
        }
        scope.launch { handler(pair.second) }
        return pair.first
    }

    /** 供测试直接取一对互连通路（server 侧已有监听语义，无需 listen）。 */
    fun newPair(): Pair<TransportLink, TransportLink> {
        val pair = LoopbackTransport.pipePair(scope)
        pair.second.blobHandler = { path, bytes, headers ->
            onBlob?.invoke(path, bytes, headers) ?: BlobResponse(501, ByteArray(0), null)
        }
        return pair.first to pair.second
    }
}

/**
 * 一对内存管道通路。`send` 阻塞直到对端缓冲有空位（背压），对端关闭后抛 [IOException]。
 */
class LoopbackTransport private constructor(
    private val scope: CoroutineScope,
    private val outbox: Channel<String>,
    private val inbox: Channel<String>,
) : TransportLink {

    @Volatile
    var blobHandler: (suspend (path: String, bytes: ByteArray, headers: Map<String, String>) -> BlobResponse)? = null

    @Volatile
    private var closed = false

    override suspend fun send(text: String) {
        if (closed) throw IOException("loopback: 通路已关闭")
        try {
            outbox.send(text)
        } catch (e: Exception) {
            throw IOException("loopback: 对端已关闭", e)
        }
    }

    override fun incoming(): Flow<String> = inbox.receiveAsFlow()

    override suspend fun blob(
        path: String,
        bytes: ByteArray,
        headers: Map<String, String>,
    ): BlobResponse {
        if (closed) throw IOException("loopback: 通路已关闭")
        val handler = blobHandler ?: return BlobResponse(501, ByteArray(0), null)
        return handler(path, bytes, headers)
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        outbox.close()
        inbox.cancel()
    }

    companion object {
        fun pipePair(scope: CoroutineScope, capacity: Int = 64): Pair<LoopbackTransport, LoopbackTransport> {
            val c2s = Channel<String>(capacity)
            val s2c = Channel<String>(capacity)
            val client = LoopbackTransport(scope, outbox = c2s, inbox = s2c)
            val server = LoopbackTransport(scope, outbox = s2c, inbox = c2s)
            return client to server
        }
    }
}

/** 回环工厂的便捷构造（`newPair()` 等价物，测试里更顺手）。 */
fun LoopbackTransportFactory.pair(capacity: Int = 64): Pair<TransportLink, TransportLink> {
    val holder = LoopbackTransport.pipePair(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        capacity = capacity,
    )
    return holder.first to holder.second
}
