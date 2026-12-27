package com.erci.link.account

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.file.Files

class AccountLinkHistoryTest {
    @Test fun `history round trips encrypted records without plaintext on disk`() {
        val dir=Files.createTempDirectory("erci-account-history"); val file=dir.resolve("history.bin"); val key=ByteArray(32){it.toByte()}
        try {
            val h=AccountLinkHistory(file,key)
            h.append(AccountLinkHistory.Record("IN","clipboard","加密文字","私密中文 fake@example.com",0,123))
            h.append(AccountLinkHistory.Record("OUT","file","报告2026.pdf","",1234567,124))
            val loaded=h.load(); assertEquals(2,loaded.size); assertEquals("私密中文 fake@example.com",loaded[0].text); assertEquals("报告2026.pdf",loaded[1].name)
            val disk=Files.readAllBytes(file); assertTrue(disk.size>=13); assertFalse(String(disk,Charsets.ISO_8859_1).contains("私密")); assertFalse(String(disk,Charsets.ISO_8859_1).contains("fake@example.com")); assertFalse(String(disk,Charsets.ISO_8859_1).contains("报告"))
            assertTrue(AccountLinkHistory(file,ByteArray(32){7}).load().isEmpty(),"错误密钥不能读出历史")
            val tampered=disk.copyOf(); tampered[tampered.lastIndex]= (tampered.last().toInt() xor 1).toByte(); Files.write(file,tampered); assertTrue(h.load().isEmpty())
            h.clear(); assertFalse(Files.exists(file))
        } finally { dir.toFile().deleteRecursively() }
    }
    @Test fun `history keeps bounded newest records`() {
        val dir=Files.createTempDirectory("erci-account-history-cap"); val file=dir.resolve("h.bin"); val h=AccountLinkHistory(file,ByteArray(32){1})
        try { repeat(110){h.append(AccountLinkHistory.Record("IN","clipboard","x","message-$it",0,it.toLong()))}; val list=h.load(); assertEquals(100,list.size); assertEquals("message-10",list.first().text); assertEquals("message-109",list.last().text) } finally { dir.toFile().deleteRecursively() }
    }
}
