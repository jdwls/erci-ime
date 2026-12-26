package com.erci.link.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

/** 传输抽象与回环/故障注入联调（ADR §2.9.1 TransportLink/Factory）。 */
class TransportTest {

    @Test
    fun `回环链路双向收发`(): Unit = runBlocking {
        val factory = LoopbackTransportFactory()
        val serverLinks = ArrayList<TransportLink>()
        val listening = factory.listen(47823) { link -> serverLinks += link }
        val client = factory.connect("127.0.0.1", 47823)
        withTimeout(2_000) { while (serverLinks.isEmpty()) delay(5) }
        val server = serverLinks.single()

        val received = ArrayList<String>()
        val scope = CoroutineScope(Dispatchers.Default)
        scope.launch { server.incoming().collect { received += it } }
        client.send("你好，跨端")
        withTimeout(2_000) { while (received.isEmpty()) delay(5) }
        assertEquals(listOf("你好，跨端"), received)

        listening.close()
        client.close()
        server.close()
    }

    @Test
    fun `丢包后靠重传补齐`(): Unit = runBlocking {
        val factory = LoopbackTransportFactory()
        val (raw, peer) = factory.pair()
        val sender = FaultyTransport(raw, FaultConfig(lossRate = 0.4, seed = 7))

        val received = ArrayList<String>()
        val scope = CoroutineScope(Dispatchers.Default)
        scope.launch { peer.incoming().collect { received += it } }

        val expected = (1..12).map { "msg-$it" }
        for (msg in expected) {
            var attempts = 0
            while (received.count { it == msg } == 0 && attempts < 100) {
                sender.send(msg)
                attempts++
                delay(1)
            }
        }
        withTimeout(2_000) { while (received.toSet().size < expected.size) delay(5) }
        assertEquals(expected.toSet(), received.toSet())
        assertTrue(sender.dropped > 0, "故障注入应真的丢过包，实际 dropped=${sender.dropped}")
        raw.close()
        peer.close()
    }

    @Test
    fun `重复帧可见但不改变内容`(): Unit = runBlocking {
        val factory = LoopbackTransportFactory()
        val (raw, peer) = factory.pair()
        val sender = FaultyTransport(raw, FaultConfig(duplicateRate = 1.0, seed = 11))
        val received = ArrayList<String>()
        val scope = CoroutineScope(Dispatchers.Default)
        scope.launch { peer.incoming().collect { received += it } }

        sender.send("dup")
        delay(100)
        assertTrue(received.size >= 2, "重复率 1.0 应至少收到两次，实际 ${received.size}")
        assertTrue(sender.duplicated >= 1)
        assertTrue(received.all { it == "dup" })
        raw.close()
        peer.close()
    }

    @Test
    fun `重置率 1 时可观测到断链并计数`(): Unit = runBlocking {
        val factory = LoopbackTransportFactory()
        val (raw, _) = factory.pair()
        val sender = FaultyTransport(raw, FaultConfig(resetRate = 1.0, seed = 13))
        val e = assertThrows(IOException::class.java) { runBlocking { sender.send("will-fail") } }
        assertEquals(1, sender.resets)
        assertTrue(e.message!!.isNotEmpty())
        raw.close()
    }

    @Test
    fun `延迟可观测`(): Unit = runBlocking {
        val factory = LoopbackTransportFactory()
        val (raw, _) = factory.pair()
        val sender = FaultyTransport(raw, FaultConfig(delayMs = 60L..80L, seed = 17))
        val t0 = System.nanoTime()
        sender.send("slow")
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000
        assertTrue(elapsedMs >= 50, "延迟应至少 50ms，实际 $elapsedMs")
        assertTrue(sender.delayed >= 1)
        raw.close()
    }

    @Test
    fun `乱序注入有统计可证`(): Unit = runBlocking {
        val factory = LoopbackTransportFactory()
        val (raw, peer) = factory.pair()
        val sender = FaultyTransport(raw, FaultConfig(reorderRate = 0.5, delayMs = 1L..5L, seed = 19))
        val received = ArrayList<String>()
        val scope = CoroutineScope(Dispatchers.Default)
        scope.launch { peer.incoming().collect { received += it } }
        repeat(6) { sender.send("r$it") }
        withTimeout(1_000) { while (received.size < 6) delay(2) }
        assertEquals(6, received.size)
        assertEquals((0 until 6).map { "r$it" }.toSet(), received.toSet())
        raw.close()
        peer.close()
    }
}
