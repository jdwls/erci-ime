package com.erci.link.net

import com.erci.link.protocol.Caps
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * UDP 发现层（ADR-02 §2.3.2）单测：不走 --self-check、不碰真实网卡/系统剪贴板。
 *
 * 端口遮蔽回归（M4 实测曾抛 `port out of range:-1`）就在第一条用例：构造 UdpDiscovery 本身必须成功。
 * 报文层用例用 127.0.0.1 的真实 DatagramSocket 收发，不 mock 序列化。
 */
class UdpDiscoveryTest {

    private val loopback: InetAddress = InetAddress.getLoopbackAddress()

    private fun advert(
        id: String = "a".repeat(32),
        name: String = "我的笔记本",
    ) = LocalAdvert(
        deviceId = id,
        name = name,
        platform = "windows",
        version = "0.1.0",
        protocol = 1,
        port = 47823,
        fingerprint = "a1b2c3d4",
        caps = Caps.DEFAULT,
    )

    private fun freeUdpPort(): Int = DatagramSocket(0, loopback).use { it.localPort }

    private fun sendDatagram(socket: DatagramSocket, text: String, target: InetSocketAddress) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        socket.send(DatagramPacket(bytes, bytes.size, target.address, target.port))
    }

    private fun receiveText(socket: DatagramSocket): String {
        val buffer = ByteArray(1024)
        val packet = DatagramPacket(buffer, buffer.size)
        socket.receive(packet)
        return String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
    }

    private fun receiveJson(socket: DatagramSocket) =
        Json.parseToJsonElement(receiveText(socket)).jsonObject

    private fun field(json: Map<String, kotlinx.serialization.json.JsonElement>, name: String): String =
        json.getValue(name).jsonPrimitive.content

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ---------------------------------------------------------------- 绑定 / 端口

    @Test
    fun udpDiscoveryBindsConfiguredPortAndStopReleasesIt() {
        val port = freeUdpPort()
        val discovery = UdpDiscovery(
            selfId = "self-self-self-self-self-self-se",
            advertProvider = { null },
            port = port,
            onPeer = {},
            bindAddress = loopback,
        )
        try {
            // 回归：M4 早先 `apply` 内的 `port` 解析到 DatagramSocket.port（绑定前 -1）→ 构造即抛 IllegalArgumentException
            assertEquals(port, discovery.boundPort, "应绑定到构造参数指定的端口")
            assertTrue(discovery.boundPort in 1..65535)
        } finally {
            discovery.stop()
        }
        assertEquals(-1, discovery.boundPort, "stop() 后 socket 应关闭")
        // 释放后可立即在同一端口重新绑定
        DatagramSocket(null).use { s ->
            s.reuseAddress = true
            s.bind(InetSocketAddress(loopback, port))
            assertEquals(port, s.localPort)
        }
    }

    @Test
    fun udpDiscoveryAcceptsEphemeralPortZeroAndReleasesIt() {
        val discovery = UdpDiscovery(
            selfId = "self-self-self-self-self-self-se",
            advertProvider = { null },
            port = 0,
            onPeer = {},
            bindAddress = loopback,
        )
        val bound = discovery.boundPort
        try {
            assertTrue(bound in 1..65535, "port=0 应由系统分配临时端口，实际=$bound")
        } finally {
            discovery.stop()
        }
        assertEquals(-1, discovery.boundPort)
    }

    @Test
    fun discoveryManagerBindsUdpOnLoopbackAndStopsCleanly() {
        val scope = newScope()
        val manager = DiscoveryManager(
            selfId = "self-self-self-self-self-self-se",
            scope = scope,
            advertProvider = { null },
            udpPort = 0,
            udpBindAddress = loopback,
        )
        try {
            assertTrue(manager.udpBoundPort in 1..65535, "DiscoveryManager 的 UDP 应已绑定，实际=${manager.udpBoundPort}")
        } finally {
            manager.stop()
            scope.cancel()
        }
        assertEquals(-1, manager.udpBoundPort, "stop() 后 UDP socket 应关闭")
    }

    // ---------------------------------------------------------------- 百分号编码

    @Test
    fun percentEncodingUsesUtf8BytesAsInAdrExample() {
        // ADR §2.3.2 逐字示例
        assertEquals("%E6%88%91%E7%9A%84%E7%AC%94%E8%AE%B0%E6%9C%AC", percentEncode("我的笔记本"))
        assertEquals("我的笔记本", percentDecode("%E6%88%91%E7%9A%84%E7%AC%94%E8%AE%B0%E6%9C%AC"))
        // 小写 hex 也应按 UTF-8 正确解码
        assertEquals("我的笔记本", percentDecode("%e6%88%91%e7%9a%84%e7%ac%94%e8%ae%b0%e6%9c%ac"))
        // 旧实现按 Char 取低 8 位：会把“我”(U+6211) 截成 0x11，绝不能出现这种结果
        assertFalse(percentEncode("我").contains("%11"))
        assertEquals("%E6%88%91", percentEncode("我"))
    }

    @Test
    fun percentEncodingRoundTripsReservedAndNonBmpCharacters() {
        val tricky = "ErciLink 100% a=b&c+d e / 中文 ✨ 😀"
        val encoded = percentEncode(tricky)
        assertTrue(encoded.all { it.code in 0x20..0x7E }, "编码结果应只含可打印 ASCII：$encoded")
        assertTrue(encoded.contains("%20"), "空格应编码为 %20")
        assertTrue(encoded.contains("%25"), "% 应编码为 %25")
        assertTrue(encoded.contains("%26"), "& 应编码为 %26")
        assertTrue(encoded.contains("%3D"), "= 应编码为 %3D")
        assertTrue(encoded.contains("%2B"), "+ 应编码为 %2B")
        assertTrue(encoded.contains("%E2%9C%A8"), "✨(U+2728) 的 UTF-8 字节应为 E2 9C A8")
        assertTrue(encoded.contains("%F0%9F%98%80"), "😀(U+1F600, 代理对) 的 UTF-8 字节应为 F0 9F 98 80")
        assertEquals(tricky, percentDecode(encoded), "percentDecode(percentEncode(x)) 必须还原原文")
        // 没有 % 的字符串原样返回；非法转义按字面量保留
        assertEquals("plain-text", percentDecode("plain-text"))
        assertEquals("100%", percentDecode("100%"))
        assertEquals("%ZZ", percentDecode("%ZZ"))
        // 字面量与转义混排
        assertEquals("我%", percentDecode("%E6%88%91%"))
    }

    // ---------------------------------------------------------------- 报文层

    @Test
    fun discoverPacketCarriesTypeVersionDeviceNonceAndTimestampAndRetriesWithSameNonce() {
        val scope = newScope()
        val receiver = DatagramSocket(0, loopback).apply { soTimeout = 5_000 }
        val senderId = "d".repeat(32)
        val sender = UdpDiscovery(
            selfId = senderId,
            advertProvider = { null },
            port = 0,
            onPeer = {},
            bindAddress = loopback,
            explicitTargets = listOf(InetSocketAddress(loopback, receiver.localPort)),
        )
        try {
            val beforeMs = System.currentTimeMillis()
            sender.discover() // 同步阻塞约 1.2s：第 1 包立即、第 2 包 +300ms、第 3 包 +900ms
            val afterMs = System.currentTimeMillis()

            val packets = List(3) { receiveJson(receiver) }
            for (packet in packets) {
                assertEquals("discover", field(packet, "t"))
                assertEquals(1, packet.getValue("v").jsonPrimitive.int, "ADR 示例带 v:1，必须始终编码")
                assertEquals(senderId, field(packet, "id"))
                val ts = packet.getValue("ts").jsonPrimitive.long
                assertTrue(ts in (beforeMs - 1_000)..(afterMs + 1_000), "ts 应为发送时刻，实际=$ts")
                val nonce = field(packet, "nonce")
                assertTrue(nonce.isNotBlank())
                assertTrue(nonce.all { it in "0123456789abcdefABCDEF" }, "nonce 应为十六进制字符串：$nonce")
                assertFalse(packet.containsKey("platform"), "discover 不应带 announce 专属字段")
            }
            assertEquals(1, packets.map { field(it, "nonce") }.distinct().size, "重发 3 次应沿用同一 nonce")
            // 重发节奏至少覆盖 300ms + 900ms 两次等待（给调度留余量，不设易抖动的上界）
            assertTrue(afterMs - beforeMs >= 1_100, "discover 应阻塞到三次发送完成，实际 ${afterMs - beforeMs}ms")
            // 第 4 包不存在（只有 3 次）
            receiver.soTimeout = 200
            assertThrows(SocketTimeoutException::class.java) { receiveText(receiver) }
        } finally {
            sender.stop()
            receiver.close()
            scope.cancel()
        }
    }

    @Test
    fun discoverIsAnsweredWithAnnounceThatDecodesUtf8NameAndDuplicateNonceIsIgnored() {
        val scope = newScope()
        val name = "我的笔记本 ✨ 100% a=b&c+d"
        val adv = advert(name = name)
        val responder = UdpDiscovery(
            selfId = adv.deviceId,
            advertProvider = { adv },
            port = 0,
            onPeer = {},
            bindAddress = loopback,
        )
        responder.start(scope)
        val client = DatagramSocket(0, loopback).apply { soTimeout = 3_000 }
        try {
            val target = InetSocketAddress(loopback, responder.boundPort)
            val requesterId = "c".repeat(32)
            val nonce = "0badc0de"
            val now = System.currentTimeMillis()
            sendDatagram(
                client,
                """{"t":"discover","v":1,"id":"$requesterId","nonce":"$nonce","ts":$now,"futureField":"ignored"}""",
                target,
            )

            val reply = receiveJson(client)
            assertEquals("announce", field(reply, "t"))
            assertEquals(1, reply.getValue("v").jsonPrimitive.int)
            assertEquals(adv.deviceId, field(reply, "id"))
            assertEquals("windows", field(reply, "platform"))
            assertEquals(1, reply.getValue("protocol").jsonPrimitive.int)
            assertEquals(47823, reply.getValue("port").jsonPrimitive.int)
            assertEquals("a1b2c3d4", field(reply, "fingerprint"))
            // TXT / UDP 的 name 必须是 UTF-8 百分号编码的纯 ASCII（ADR §2.3.2）
            val encodedName = field(reply, "name")
            assertEquals(percentEncode(name), encodedName)
            assertTrue(encodedName.all { it.code in 0x20..0x7E })
            assertEquals(name, percentDecode(encodedName), "收方解码后应与原文逐字一致")
            assertEquals(Caps.DEFAULT, reply.getValue("caps").jsonArray.map { it.jsonPrimitive.content })
            val replyTs = reply.getValue("ts").jsonPrimitive.long
            assertTrue(kotlin.math.abs(replyTs - System.currentTimeMillis()) < 10_000)
            assertFalse(reply.containsKey("nonce"), "announce 不应回显 nonce")

            // 同一来源 + 同一 nonce 再发一次：10s 去重窗口内不得再次应答
            client.soTimeout = 800
            sendDatagram(
                client,
                """{"t":"discover","v":1,"id":"$requesterId","nonce":"$nonce","ts":${System.currentTimeMillis()}}""",
                target,
            )
            assertThrows(SocketTimeoutException::class.java) { receiveText(client) }

            // 换一个新 nonce：应恢复应答
            client.soTimeout = 3_000
            sendDatagram(
                client,
                """{"t":"discover","v":1,"id":"$requesterId","nonce":"0badc0df","ts":${System.currentTimeMillis()}}""",
                target,
            )
            assertEquals("announce", field(receiveJson(client), "t"))
        } finally {
            responder.stop()
            client.close()
            scope.cancel()
        }
    }

    @Test
    fun loopbackDiscoverDeliversDecodedPeerExactlyOnce() {
        val scope = newScope()
        val advId = "a".repeat(32)
        val adv = advert(id = advId, name = "我的笔记本")
        val found = CopyOnWriteArrayList<DiscoveredPeer>()
        val responder = UdpDiscovery(
            selfId = advId,
            advertProvider = { adv },
            port = 0,
            onPeer = {},
            bindAddress = loopback,
        )
        val requesterId = "b".repeat(32)
        val requester = UdpDiscovery(
            selfId = requesterId,
            advertProvider = { null },
            port = 0,
            onPeer = { found += it },
            bindAddress = loopback,
            explicitTargets = listOf(InetSocketAddress(loopback, responder.boundPort)),
        )
        responder.start(scope)
        requester.start(scope)
        try {
            requester.discover()
            val deadline = System.currentTimeMillis() + 3_000
            while (found.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertEquals(1, found.size, "discover 重发 3 次只应收到 1 条 announce")
            val peer = found.first()
            assertEquals(advId, peer.deviceId)
            assertEquals("我的笔记本", peer.name, "中文名称经 announce→percentDecode 后应完整还原")
            assertEquals("127.0.0.1", peer.host, "应取 announce 的源地址")
            assertEquals(47823, peer.port, "应取 advert 的 TCP 端口")
            assertEquals("windows", peer.platform)
            assertEquals(1, peer.protocol)
            assertEquals("a1b2c3d4", peer.fingerprint)
            assertEquals(Caps.DEFAULT, peer.caps)
            assertEquals(DiscoveredPeer.Source.UDP, peer.source)
            assertTrue(peer.lastSeenMs > 0)
            // 再等一会儿：重发不应带来重复回调
            Thread.sleep(300)
            assertEquals(1, found.size, "同一 nonce 的重复 discover 不应重复出 peer")
        } finally {
            requester.stop()
            responder.stop()
            scope.cancel()
        }
    }

    @Test
    fun announceFromSelfOrWithInvalidFieldsIsIgnored() {
        val scope = newScope()
        val selfId = "e".repeat(32)
        val found = CopyOnWriteArrayList<DiscoveredPeer>()
        val listener = UdpDiscovery(
            selfId = selfId,
            advertProvider = { null },
            port = 0,
            onPeer = { found += it },
            bindAddress = loopback,
        )
        listener.start(scope)
        val sender = DatagramSocket(0, loopback)
        try {
            val target = InetSocketAddress(loopback, listener.boundPort)
            val now = System.currentTimeMillis()
            val valid = """{"t":"announce","v":1,"id":"%s","platform":"windows","protocol":1,"port":%d,"fingerprint":"ff","name":"%%E6%%88%%91","caps":["clip.text"],"ts":$now}"""
            // 1) 自己的 deviceId：忽略；2) 非法端口：忽略；3) 未知类型：忽略
            sendDatagram(sender, valid.format(selfId, 47823), target)
            sendDatagram(sender, valid.format("f".repeat(32), 0), target)
            sendDatagram(sender, valid.format("f".repeat(32), 70000), target)
            sendDatagram(
                sender,
                """{"t":"hello","v":1,"id":"${"f".repeat(32)}","port":47823,"ts":$now}""",
                target,
            )
            Thread.sleep(300)
            assertTrue(found.isEmpty(), "自身 announce / 非法端口 / 未知类型都不应回调 onPeer，实际=$found")

            // 4) 合法 announce（含 UTF-8 百分号编码中文名）：应被接受
            sendDatagram(sender, valid.format("f".repeat(32), 47823), target)
            val deadline = System.currentTimeMillis() + 2_000
            while (found.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertEquals(1, found.size)
            val peer = found.first()
            assertEquals("f".repeat(32), peer.deviceId)
            assertEquals("我", peer.name)
            assertEquals("127.0.0.1", peer.host)
            assertEquals(47823, peer.port)
            assertEquals(listOf("clip.text"), peer.caps)
            assertTrue(peer.lastSeenMs >= now - 5_000)
        } finally {
            sender.close()
            listener.stop()
            scope.cancel()
        }
    }
}
