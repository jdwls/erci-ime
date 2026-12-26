package com.erci.link.protocol

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * 错误码表（ADR-02 §2.4.6）：28 个码都有名称与中文文案、可重试性、建议动作；未知码统一按 E5001。
 */
class ErrorCodesTest {

    @Test
    fun `每个错误码都有非空文案且不超过 80 字符`() {
        assertEquals(28, ErrorCodes.ALL.size)
        for (code in ErrorCodes.ALL) {
            val body = ErrorCodes.errorBody(code)
            assertEquals(code, body.code)
            assertTrue(body.name.startsWith("E_"), "码 $code 名称不规范: ${body.name}")
            assertTrue(body.message.isNotBlank(), "码 $body.name 缺文案")
            assertTrue(body.message.length <= 80, "码 ${body.name} 文案过长: ${body.message}")
        }
    }

    @Test
    fun `错误码区间与名称一一对应`() {
        assertEquals(7, ErrorCodes.ALL.count { it in 1000..1999 })
        assertEquals(7, ErrorCodes.ALL.count { it in 2000..2999 })
        assertEquals(3, ErrorCodes.ALL.count { it in 3000..3999 })
        assertEquals(8, ErrorCodes.ALL.count { it in 4000..4999 })
        assertEquals(3, ErrorCodes.ALL.count { it in 5000..5999 })
        assertEquals(ErrorCodes.ALL.size, ErrorCodes.ALL.toSet().size)
    }

    @Test
    fun `关键码的可重试性与建议动作`() {
        assertFalse(ErrorCodes.errorBody(ErrorCodes.E_VERSION_UNSUPPORTED).retryable)
        assertTrue(ErrorCodes.errorBody(ErrorCodes.E_FILE_HASH_MISMATCH).retryable)
        assertEquals(ErrAction.SWITCH_CHANNEL, ErrorCodes.errorBody(ErrorCodes.E_CLIP_TOO_LARGE).action)
        assertEquals(ErrAction.RE_PAIR, ErrorCodes.errorBody(ErrorCodes.E_PAIR_TOKEN_EXPIRED).action)
        assertEquals(ErrAction.CLEAN_THEN_RETRY, ErrorCodes.errorBody(ErrorCodes.E_DISK_FULL).action)
        assertEquals(ErrAction.SWITCH_CHANNEL, ErrorCodes.errorBody(ErrorCodes.E_FRAME_TOO_LARGE).action)
    }

    @Test
    fun `未知码归一化为 E5001`() {
        assertEquals(ErrorCodes.E_INTERNAL, ErrorCodes.normalize(9999))
        assertEquals(ErrorCodes.E_INTERNAL, ErrorCodes.normalize(0))
        assertEquals(ErrorCodes.E_CODEC, ErrorCodes.normalize(ErrorCodes.E_CODEC))
    }

    @Test
    fun `ProtocolException 自带 errorBody 可直接上线`() {
        val e = ProtocolException(ErrorCodes.E_AEAD_FAILED)
        assertEquals(2004, e.errorBody.code)
        assertEquals("E_AEAD_FAILED", e.errorBody.name)
    }
}
