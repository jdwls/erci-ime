package com.erci.link.account

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 真实跨语言互操作：Kotlin 作为 LAN 发起端，Rust release exe 作为桌面监听端。 */
class RustInteropTest {
    private fun freeTcp(): Int = ServerSocket(0).use { it.localPort }
    private fun freeUdp(): Int = DatagramSocket(0).use { it.localPort }

    @Test
    fun `Kotlin Android endpoint auto pairs with Rust Windows executable`() {
        val root = generateSequence(Path.of("").toAbsolutePath()) { it.parent }.firstOrNull { Files.isDirectory(it.resolve("desktop-rs")) } ?: Path.of("").toAbsolutePath()
        val exe = root.resolve("desktop-rs/target/release/erci-link-desktop.exe")
        assumeTrue(Files.isRegularFile(exe), "先构建 Rust release：cargo build --release --manifest-path desktop-rs/Cargo.toml")
        val kotlinTcp = freeTcp(); val kotlinUdp = freeUdp(); val rustTcp = freeTcp(); val rustUdp = freeUdp()
        val process = ProcessBuilder(exe.toString(), "--account-pair", "Family@Example", "Shared-Password-2026",
            "--tcp-port", rustTcp.toString(), "--udp-port", rustUdp.toString(), "--peer-udp", "127.0.0.1:$kotlinUdp")
            .redirectErrorStream(true).start()
        val lines = java.util.Collections.synchronizedList(ArrayList<String>())
        val reader = Thread { process.inputStream.bufferedReader().forEachLine { lines += it } }.apply { isDaemon = true; start() }
        val paired = CountDownLatch(1); val failed = CountDownLatch(1)
        val node = AccountLinkNode(AccountCredentials("family@example", "Shared-Password-2026"), "Android Phone", "android",
            "00000000-0000-0000-0000-000000000000", kotlinTcp, kotlinUdp, listOf(InetSocketAddress("127.0.0.1", rustUdp))) { event ->
            if (event is AccountLinkEvent.Paired) paired.countDown()
            if (event is AccountLinkEvent.AuthenticationFailed) failed.countDown()
        }
        try {
            val start = node.start(); assertTrue(start.isSuccess, "Kotlin端启动失败：${start.exceptionOrNull()}")
            val deadline = System.currentTimeMillis() + 10_000
            while (System.currentTimeMillis() < deadline && !lines.any { it.startsWith("LISTENING") }) Thread.sleep(25)
            assertTrue(lines.any { it.startsWith("LISTENING") }, "Rust未启动：$lines")
            assertTrue(paired.await(10, TimeUnit.SECONDS), "Kotlin未配对Rust：kotlinEvents? rust=$lines failed=${failed.count == 0L}")
            val rustPaired = CountDownLatch(1)
            while (System.currentTimeMillis() < deadline && !lines.any { it.startsWith("PAIRED") }) Thread.sleep(25)
            assertTrue(lines.any { it.startsWith("PAIRED") }, "Rust未报告已配对：$lines")
            assertEquals(1, node.peerCount)
            assertTrue(lines.none { it.contains("Shared-Password-2026") })
        } finally {
            node.stop()
            runCatching { process.outputStream.write('\n'.code); process.outputStream.flush() }
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
            reader.join(1000)
        }
    }
}
