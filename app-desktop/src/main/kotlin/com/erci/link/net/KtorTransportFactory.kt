package com.erci.link.net

import com.erci.link.Log
import com.erci.link.protocol.BlobResponse
import com.erci.link.protocol.FileChunkAck
import com.erci.link.protocol.Protocol
import com.erci.link.protocol.TransportFactory
import com.erci.link.protocol.TransportLink
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.utils.io.toByteArray
import io.ktor.client.request.url
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** 一条 blob 请求（传输层把「原始字节 + 头 + 查询串」交给会话驱动解密处理）。 */
class BlobRequest(
    val sid: String?,
    val query: Map<String, String>,
    val sha256Header: String?,
    val body: ByteArray,
)

/** 会话驱动向传输层注册的 blob 处理器（按 sid 路由）。 */
fun interface BlobHandler {
    suspend fun handle(request: BlobRequest): BlobResponse
}

private val blobJson = Json { ignoreUnknownKeys = true }

/**
 * Ktor CIO 传输（ADR §2.4.1/§2.4.7）：同一端口承载 WS `/v1/ws`（JSON 帧）与 `POST /v1/blob`（二进制分块）。
 * 只做搬运与 WebSocket 生命周期管理；加密/分帧/回执语义全在 `:core-protocol` 与会话驱动层。
 */
class KtorTransportFactory : TransportFactory {

    private val http = HttpClient(ClientCIO) {
        // 客户端也必须装 WebSockets 插件，否则 webSocketSession 报「plugin not installed」
        install(ClientWebSockets)
        install(HttpTimeout) {
            requestTimeoutMillis = Protocol.CHUNK_TIMEOUT_MS
            connectTimeoutMillis = 5_000
            socketTimeoutMillis = Protocol.CHUNK_TIMEOUT_MS
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val handlers = ConcurrentHashMap<String, BlobHandler>()
    private var server: EmbeddedServer<*, *>? = null

    /** 最近一次监听的**实际**端口（`listen(0)` 时由引擎分配）。 */
    var boundPort: Int = 0
        private set

    /** 注册/注销某会话的 blob 处理器（会话驱动拿到 sid 后调用）。 */
    fun registerBlobHandler(sid: String, handler: BlobHandler) {
        handlers[sid] = handler
    }

    fun unregisterBlobHandler(sid: String) {
        handlers.remove(sid)
    }

    /** 入站连接的源 IP（配对失败计数按 IP 键控，ADR §2.5.9）；非本工厂连接返回 null。 */
    fun remoteIpOf(link: TransportLink): String? = (link as? ServerLink)?.remoteHost

    override suspend fun listen(port: Int, onLink: suspend (TransportLink) -> Unit): Closeable {
        val embedded = embeddedServer(ServerCIO, host = "0.0.0.0", port = port) {
            install(WebSockets)
            routing {
                webSocket("/v1/ws") {
                    val link = ServerLink(http, this)
                    launch {
                        try {
                            for (frame in incoming) {
                                if (frame is Frame.Text) link.feed(frame.readText())
                            }
                        } catch (_: Throwable) {
                            // 连接断开
                        } finally {
                            link.closeFromPeer()
                        }
                    }
                    try {
                        onLink(link)
                    } catch (t: Throwable) {
                        Log.warn("入站连接处理异常（err=${t.javaClass.simpleName}）")
                        link.closeFromPeer()
                    }
                    link.awaitClosed()
                }
                post("/v1/blob") {
                    val sid = call.request.headers["X-Erci-Sid"]
                    val handler = sid?.let { handlers[it] }
                    if (handler == null) {
                        call.respondText("""{"code":2004}""", ContentType.Application.Json, HttpStatusCode.Unauthorized)
                        return@post
                    }
                    val body = try {
                        call.receiveChannel().toByteArray()
                    } catch (t: Throwable) {
                        call.respondText("""{"code":1003}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
                        return@post
                    }
                    val response = handler.handle(
                        BlobRequest(
                            sid = sid,
                            query = call.request.queryParameters.entries().associate { it.key to it.value.first() },
                            sha256Header = call.request.headers["X-Erci-Sha256"],
                            body = body,
                        ),
                    )
                    call.respondBytes(
                        response.bytes,
                        ContentType.Application.OctetStream,
                        HttpStatusCode.fromValue(response.status),
                    )
                }
            }
        }
        server = embedded
        embedded.start(wait = false)
        // 绑定失败（端口占用）时 resolvedConnectors 抛异常 → 由 LinkService 决定换端口
        val bound = withTimeoutOrNull(5_000) { embedded.engine.resolvedConnectors() }
        if (bound == null) {
            runCatching { embedded.stop(500, 1_000) }
            server = null
            throw IOException("监听 $port 超时")
        }
        boundPort = bound.firstOrNull()?.port ?: port
        return Closeable {
            runCatching { embedded.stop(500, 2_000) }
            if (server === embedded) server = null
        }
    }

    override suspend fun connect(host: String, port: Int): TransportLink {
        val wsUrl = "ws://$host:$port/v1/ws"
        val ws = withTimeoutOrNull(5_000) {
            http.webSocketSession { url(wsUrl) }
        } ?: throw IOException("WS 连接超时 $host:$port")
        return ClientLink(http, host, port, ws)
    }

    fun close() {
        runCatching { server?.stop(500, 2_000) }
        runCatching { http.close() }
        scope.cancel()
    }


    internal class ServerLink(private val http: HttpClient, private val ws: DefaultWebSocketServerSession) : TransportLink {
        private val inbox = Channel<String>(Channel.UNLIMITED)
        private val closed = Channel<Unit>(Channel.CONFLATED)
        private val sendLock = Mutex()
        private val peer = ws.call.request.local.let { it.remoteHost to it.remotePort }

        val remoteHost: String = peer.first

        fun feed(text: String) {
            inbox.trySend(text)
        }

        fun closeFromPeer() {
            inbox.close()
            closed.trySend(Unit)
        }

        suspend fun awaitClosed() {
            closed.receive()
        }

        override suspend fun send(text: String) {
            sendLock.withLock { ws.send(Frame.Text(text)) }
        }

        override fun incoming(): Flow<String> = inbox.receiveAsFlow()

        override suspend fun blob(path: String, bytes: ByteArray, headers: Map<String, String>): BlobResponse =
            postBlob(http, peer.first, peer.second, path, bytes, headers)

        override suspend fun close() {
            closeFromPeer()
            runCatching { ws.close() }
        }
    }

    private class ClientLink(
        private val http: HttpClient,
        private val host: String,
        private val port: Int,
        private val ws: DefaultClientWebSocketSession,
    ) : TransportLink {
        private val inbox = Channel<String>(Channel.UNLIMITED)
        private val sendLock = Mutex()
        private val pump = CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                for (frame in ws.incoming) {
                    if (frame is Frame.Text) inbox.trySend(frame.readText())
                }
            } catch (_: Throwable) {
                // 连接断开
            } finally {
                inbox.close()
            }
        }

        override suspend fun send(text: String) {
            sendLock.withLock { ws.send(Frame.Text(text)) }
        }

        override fun incoming(): Flow<String> = inbox.receiveAsFlow()

        override suspend fun blob(path: String, bytes: ByteArray, headers: Map<String, String>): BlobResponse =
            postBlob(http, host, port, path, bytes, headers)

        override suspend fun close() {
            runCatching { ws.close() }
            inbox.close()
            pump.cancel()
        }
    }
}

/** 发送一块密文；`path` 形如 `/v1/blob?t=..&f=..&o=..`（含查询串）。 */
internal suspend fun postBlob(
    http: HttpClient,
    host: String,
    port: Int,
    path: String,
    bytes: ByteArray,
    headers: Map<String, String>,
): BlobResponse {
    val response = http.post("http://$host:$port$path") {
        headers.forEach { (k, v) -> header(k, v) }
        contentType(ContentType.Application.OctetStream)
        setBody(bytes)
    }
    val body = response.bodyAsBytes()
    return BlobResponse(status = response.status.value, bytes = body, ack = parseAck(body))
}

internal fun parseAck(body: ByteArray): FileChunkAck? {
    if (body.isEmpty()) return null
    return runCatching {
        val obj = blobJson.parseToJsonElement(body.decodeToString()) as? JsonObject ?: return null
        val received = (obj["received"] as? JsonPrimitive)?.content?.toLongOrNull() ?: return null
        FileChunkAck(
            received = received,
            duplicate = (obj["duplicate"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false,
            sha256Ok = (obj["sha256Ok"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: true,
            transferId = (obj["transferId"] as? JsonPrimitive)?.contentOrNull,
            fileId = (obj["fileId"] as? JsonPrimitive)?.contentOrNull,
            code = (obj["code"] as? JsonPrimitive)?.content?.toIntOrNull(),
        )
    }.getOrNull()
}
