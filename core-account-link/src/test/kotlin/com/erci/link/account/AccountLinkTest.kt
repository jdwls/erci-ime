package com.erci.link.account

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AccountLinkTest {
    private fun freeTcp(): Int = ServerSocket(0).use { it.localPort }
    private fun freeUdp(): Int = DatagramSocket(0).use { it.localPort }

    @Test fun `credentials validation and deterministic derivation never expose password`() {
        assertNull(AccountLinkNode.validate(" Alice ", "correct horse battery"))
        assertTrue(AccountLinkNode.validate("a", "correct horse").orEmpty().contains("2–64"))
        assertTrue(AccountLinkNode.validate("alice", "short").orEmpty().contains("8–128"))
        assertTrue(AccountLinkNode.validate("a lice", "12345678") != null)
        val k1 = AccountLinkNode.deriveKey(" Alice ", "Test-Pass-123".toCharArray())
        val k2 = AccountLinkNode.deriveKey("alice", "Test-Pass-123".toCharArray())
        val bad = AccountLinkNode.deriveKey("alice", "Test-Pass-124".toCharArray())
        assertEquals(k1.toList(), k2.toList())
        assertNotEquals(k1.toList(), bad.toList())
        assertEquals(32, k1.size)
        assertFalse(String(k1, Charsets.ISO_8859_1).contains("Test-Pass"))
    }

    @Test fun `same account password auto discovers and mutually authenticates over loopback`() {
        val tcpA = freeTcp(); val tcpB = freeTcp(); val udpA = freeUdp(); val udpB = freeUdp()
        val eventsA = CopyOnWriteArrayList<AccountLinkEvent>(); val eventsB = CopyOnWriteArrayList<AccountLinkEvent>()
        val latch = CountDownLatch(2)
        val creds = AccountCredentials("home@example", "Strong-Password-2026")
        val a = AccountLinkNode(creds, "Windows PC", "windows", "00000000-0000-0000-0000-000000000001", tcpA, udpA, listOf(InetSocketAddress("127.0.0.1", udpB))) { eventsA += it; if (it is AccountLinkEvent.Paired) latch.countDown() }
        val b = AccountLinkNode(creds, "Android Phone", "android", "00000000-0000-0000-0000-000000000002", tcpB, udpB, listOf(InetSocketAddress("127.0.0.1", udpA))) { eventsB += it; if (it is AccountLinkEvent.Paired) latch.countDown() }
        try {
            assertTrue(a.start().isSuccess); assertTrue(b.start().isSuccess)
            assertTrue(latch.await(12, TimeUnit.SECONDS), "eventsA=$eventsA eventsB=$eventsB")
            val pa = eventsA.filterIsInstance<AccountLinkEvent.Paired>().first()
            val pb = eventsB.filterIsInstance<AccountLinkEvent.Paired>().first()
            assertEquals("Android Phone", pa.peer.name)
            assertEquals("Windows PC", pb.peer.name)
            assertEquals(AccountPeer::class.java, pa.peer::class.java)
            // 事件中不含密码；节点在线互认。两台设备的 ID 顺序使只有 A 拨号。
            assertFalse(eventsA.toString().contains("Strong-Password-2026"))
            assertFalse(eventsB.toString().contains("Strong-Password-2026"))
        } finally { a.stop(); b.stop() }
    }

    @Test fun `same account wrong password is rejected with no paired event`() {
        val tcpA = freeTcp(); val tcpB = freeTcp(); val udpA = freeUdp(); val udpB = freeUdp()
        val failed = CountDownLatch(1); val paired = CopyOnWriteArrayList<AccountLinkEvent>()
        val a = AccountLinkNode(AccountCredentials("alice", "Correct-Pass-1"), "Windows", "windows", "00000000-0000-0000-0000-000000000001", tcpA, udpA, listOf(InetSocketAddress("127.0.0.1", udpB))) { }
        val b = AccountLinkNode(AccountCredentials("alice", "Wrong-Pass-22"), "Phone", "android", "00000000-0000-0000-0000-000000000002", tcpB, udpB, listOf(InetSocketAddress("127.0.0.1", udpA))) {
            if (it is AccountLinkEvent.AuthenticationFailed) failed.countDown(); if (it is AccountLinkEvent.Paired) paired += it
        }
        try {
            assertTrue(a.start().isSuccess); assertTrue(b.start().isSuccess)
            assertTrue(failed.await(8, TimeUnit.SECONDS))
            Thread.sleep(400)
            assertTrue(paired.isEmpty(), "错误密码不可配对: $paired")
        } finally { a.stop(); b.stop() }
    }

    @Test fun `authenticated peers exchange AES-GCM clipboard text in both directions`() {
        val tcpA=freeTcp(); val tcpB=freeTcp(); val udpA=freeUdp(); val udpB=freeUdp()
        val paired=CountDownLatch(2); val gotByB=CountDownLatch(1); val gotByA=CountDownLatch(1)
        val seenB=CopyOnWriteArrayList<String>(); val seenA=CopyOnWriteArrayList<String>()
        val creds=AccountCredentials("clip@example","Clipboard-Password-2026")
        val a=AccountLinkNode(creds,"桌面","windows","00000000-0000-0000-0000-000000000011",tcpA,udpA,listOf(InetSocketAddress("127.0.0.1",udpB))) { if(it is AccountLinkEvent.Paired)paired.countDown(); if(it is AccountLinkEvent.Clipboard){seenA+=it.text;gotByA.countDown()} }
        val b=AccountLinkNode(creds,"手机","android","00000000-0000-0000-0000-000000000012",tcpB,udpB,listOf(InetSocketAddress("127.0.0.1",udpA))) { if(it is AccountLinkEvent.Paired)paired.countDown(); if(it is AccountLinkEvent.Clipboard){seenB+=it.text;gotByB.countDown()} }
        try {
            assertTrue(a.start().isSuccess); assertTrue(b.start().isSuccess)
            assertTrue(paired.await(12,TimeUnit.SECONDS))
            assertEquals(1,a.sendClipboard("来自桌面 AES-GCM ✓ 123"))
            assertTrue(gotByB.await(5,TimeUnit.SECONDS)); assertEquals(listOf("来自桌面 AES-GCM ✓ 123"),seenB)
            // 覆盖保持连接读超时后的空闲期：服务端不能因为1秒读超时把已认证写连接移除。
            Thread.sleep(2200)
            assertEquals(1,b.peerCount)
            assertEquals(1,a.peerCount)
            assertEquals(1,b.sendClipboard("来自手机回传"))
            assertTrue(gotByA.await(5,TimeUnit.SECONDS)); assertEquals(listOf("来自手机回传"),seenA)
            assertTrue(runCatching { a.sendClipboard("") }.isFailure)
            assertTrue(runCatching { a.sendClipboard("x".repeat(65537)) }.isFailure)
        } finally { a.stop(); b.stop() }
    }

    @Test fun `multi chunk encrypted file is received verified and renamed without overwriting`() {
        val tcpA=freeTcp(); val tcpB=freeTcp(); val udpA=freeUdp(); val udpB=freeUdp(); val dir=Files.createTempDirectory("erci-file-test").toFile()
        val paired=CountDownLatch(2); val received=CopyOnWriteArrayList<AccountLinkEvent.FileReceived>(); val done=CountDownLatch(1)
        val creds=AccountCredentials("file@example","File-Password-2026")
        val a=AccountLinkNode(creds,"桌面","windows","00000000-0000-0000-0000-000000000021",tcpA,udpA,listOf(InetSocketAddress("127.0.0.1",udpB))) { if(it is AccountLinkEvent.Paired)paired.countDown() }
        val b=AccountLinkNode(creds,"手机","android","00000000-0000-0000-0000-000000000022",tcpB,udpB,listOf(InetSocketAddress("127.0.0.1",udpA)),receiveDir=dir) { if(it is AccountLinkEvent.Paired)paired.countDown(); if(it is AccountLinkEvent.FileReceived){received+=it;done.countDown()} }
        val dir2=Files.createTempDirectory("erci-file-src").toFile(); val file=java.io.File(dir2,"传输报告.bin")
        val payload=ByteArray(1024*1024+177777){((it*31+it/251)%251).toByte()}; file.writeBytes(payload)
        try {
            assertTrue(a.start().isSuccess); assertTrue(b.start().isSuccess); assertTrue(paired.await(12,TimeUnit.SECONDS))
            assertEquals(file.length(),a.sendFile(file))
            assertTrue(done.await(15,TimeUnit.SECONDS)); val r=received.first(); assertEquals("传输报告.bin",r.name); assertEquals(file.length(),r.bytes)
            assertTrue(java.io.File(r.path).readBytes().contentEquals(payload)); assertFalse(java.io.File(r.path).name.startsWith("."))
            // 同名冲突第二次接收自动改名，旧文件不被覆盖。
            assertEquals(file.length(),a.sendFile(file)); val deadline=System.currentTimeMillis()+5000
            while(received.size<2 && System.currentTimeMillis()<deadline)Thread.sleep(50)
            assertEquals(2,received.size); assertNotEquals(received[0].path,received[1].path); assertTrue(java.io.File(received[1].path).readBytes().contentEquals(payload))
        } finally { a.stop(); b.stop(); dir.deleteRecursively(); dir2.deleteRecursively() }
    }

    @Test fun `resumes from persisted aligned part and sends only remaining chunks`() {
        val tcpA=freeTcp(); val tcpB=freeTcp(); val udpA=freeUdp(); val udpB=freeUdp(); val dir=Files.createTempDirectory("erci-resume-dst").toFile(); val dir2=Files.createTempDirectory("erci-resume-src").toFile()
        val paired=CountDownLatch(2); val senderOffsets=CopyOnWriteArrayList<Long>(); val received=CopyOnWriteArrayList<AccountLinkEvent.FileReceived>(); val done=CountDownLatch(1)
        val creds=AccountCredentials("resume@example","Resume-Password-2026"); val chunk=1024*1024
        val total=chunk*2+333333
        val payload=ByteArray(total){((it*17+it/31)%253).toByte()}; val file=java.io.File(dir2,"断点续传.bin").apply{writeBytes(payload)}
        val hash=java.security.MessageDigest.getInstance("SHA-256").digest(payload).joinToString(""){"%02x".format(it)}
        val tid=java.security.MessageDigest.getInstance("SHA-256").digest("erci-file-v1|${file.name}|$total|$hash".toByteArray()).joinToString(""){"%02x".format(it)}.take(32)
        // 模拟上次中断：已确认第一整块，再加一点未确认尾字节；接收端必须截回1MiB边界再续传。
        val part=java.io.File(dir,".$tid.erci-part"); part.writeBytes(payload.copyOfRange(0,chunk+1234))
        val a=AccountLinkNode(creds,"桌面","windows","00000000-0000-0000-0000-000000000031",tcpA,udpA,listOf(InetSocketAddress("127.0.0.1",udpB)),receiveDir=null){if(it is AccountLinkEvent.Paired)paired.countDown();if(it is AccountLinkEvent.FileProgress && it.received>0)senderOffsets+=it.received}
        val b=AccountLinkNode(creds,"手机","android","00000000-0000-0000-0000-000000000032",tcpB,udpB,listOf(InetSocketAddress("127.0.0.1",udpA)),receiveDir=dir){if(it is AccountLinkEvent.Paired)paired.countDown();if(it is AccountLinkEvent.FileReceived){received+=it;done.countDown()}}
        try {
            assertTrue(a.start().isSuccess); assertTrue(b.start().isSuccess); assertTrue(paired.await(12,TimeUnit.SECONDS))
            assertEquals(total.toLong(),a.sendFile(file)); assertTrue(done.await(15,TimeUnit.SECONDS)); assertEquals(1,received.size)
            assertTrue(java.io.File(received.first().path).readBytes().contentEquals(payload)); assertEquals(".$tid.erci-part",part.name)
            assertFalse(part.exists()); assertFalse(chunk.toLong() in senderOffsets,"第一整块不应重发，实际 sender offsets=$senderOffsets"); assertEquals((chunk*2).toLong(),senderOffsets.first()); assertEquals(total.toLong(),senderOffsets.last())
        } finally { a.stop(); b.stop(); dir.deleteRecursively(); dir2.deleteRecursively() }
    }

    @Test fun `invalid credentials fail before binding sockets`() {
        val node = AccountLinkNode(AccountCredentials("a", "short"), "x", "android")
        assertTrue(node.start().isFailure)
        node.stop()
    }
}
