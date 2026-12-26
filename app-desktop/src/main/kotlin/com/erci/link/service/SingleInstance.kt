package com.erci.link.service

import com.erci.link.Log
import com.erci.link.protocol.Protocol
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.post
import io.ktor.server.cio.CIO as ServerCIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * 单实例（ADR §2.2.3）：`%LOCALAPPDATA%\ErciLink\.lock` 的排他 FileLock 为准，
 * 47830 只作为「唤起已有实例」的控制通道，不参与抢占判定。
 */
class SingleInstanceGuard(private val lockFile: Path) {
    private var channel: FileChannel? = null
    private var lock: FileLock? = null

    fun acquire(): Boolean {
        val ch = FileChannel.open(
            lockFile,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
        )
        val acquired = runCatching { ch.tryLock() }.getOrNull()
        return if (acquired == null) {
            runCatching { ch.close() }
            false
        } else {
            channel = ch
            lock = acquired
            true
        }
    }

    fun release() {
        runCatching { lock?.release() }
        runCatching { channel?.close() }
        lock = null
        channel = null
    }
}

/** 控制通道客户端：唤醒已在运行的实例。 */
object ControlClient {
    fun activate(timeoutMs: Long = 2_000): Boolean = runCatching {
        val client = HttpClient(ClientCIO) {
            install(HttpTimeout) {
                requestTimeoutMillis = timeoutMs
                connectTimeoutMillis = timeoutMs
            }
        }
        try {
            val response = kotlinx.coroutines.runBlocking {
                client.post("http://127.0.0.1:${Protocol.CTL_PORT}/ctl/activate")
            }
            response.status.value in 200..299
        } finally {
            client.close()
        }
    }.getOrElse {
        Log.warn("控制通道不可达（err=${it.javaClass.simpleName}）")
        false
    }
}

/** 控制通道服务端：仅 127.0.0.1，POST /ctl/activate 触发「打开主窗」。 */
object ControlServer {
    fun start(onActivate: () -> Unit): EmbeddedServer<*, *>? = runCatching {
        embeddedServer(ServerCIO, host = "127.0.0.1", port = Protocol.CTL_PORT) {
            routing {
                post("/ctl/activate") {
                    onActivate()
                    call.respondText("ok")
                }
            }
        }.also { it.start(wait = false) }
    }.getOrElse {
        Log.warn("控制通道启动失败（err=${it.javaClass.simpleName}）")
        null
    }
}

