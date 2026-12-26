package com.erci.link.protocol

import java.io.Closeable

/** 对端地址：主机 + 端口（发现层给出；mDNS/USB tethering/手动）。 */
data class PeerAddr(
    val host: String,
    val port: Int = Protocol.TCP_PORT,
) {
    override fun toString(): String = "$host:$port"
}

/** 一条已建立的连接（ADR-02 §2.9.1 传输抽象；实现由平台提供，core-protocol 不绑 Ktor）。 */
interface TransportLink {
    /** 发一帧（WS 文本帧）。 */
    suspend fun send(text: String)

    /** 收帧流；连接关闭时流结束。 */
    fun incoming(): kotlinx.coroutines.flow.Flow<String>

    /** 数据通道上传一块；返回 HTTP 状态映射后的响应。 */
    suspend fun blob(path: String, bytes: ByteArray, headers: Map<String, String>): BlobResponse

    suspend fun close()
}

/** 监听/拨号的传输工厂（`LoopbackTransportFactory` 供单测与双 JVM 联调）。 */
interface TransportFactory {
    /** 监听端口；每来一条连接回调一次（回调可并发）。返回可关闭监听器。 */
    suspend fun listen(port: Int, onLink: suspend (TransportLink) -> Unit): Closeable

    /** 拨号连接。 */
    suspend fun connect(host: String, port: Int): TransportLink
}

/**
 * blob 通道响应（ADR-02 §2.9.2 契约辅助类型，不参与 JSON 信封）。
 * `status` 是 HTTP 状态码（200/409/413/415/507）；`ack` 在 200/409 有值。
 */
data class BlobResponse(
    val status: Int,
    val bytes: ByteArray,
    val ack: FileChunkAck?,
)

/** 发起方（拨号方）。 */
interface PeerClient {
    /** 建立会话：内部完成 hello/hello.ack（与已信任设备的 4-DH）或配对流程。 */
    suspend fun connect(peer: PeerAddr, identity: Identity): Session

    suspend fun close()
}
