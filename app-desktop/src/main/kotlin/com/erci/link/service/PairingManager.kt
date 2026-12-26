package com.erci.link.service

import com.erci.link.protocol.ErrorCodes
import com.erci.link.protocol.PairDecision
import com.erci.link.protocol.PairGate
import com.erci.link.protocol.PairRequest
import com.erci.link.protocol.PairToken
import com.erci.link.protocol.Platform
import com.erci.link.protocol.SystemClock
import com.erci.link.protocol.Ulid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/** 等待用户确认的配对请求（UI 对话框数据源）。 */
data class PairPrompt(
    val id: String,
    val deviceId: String,
    val name: String,
    val platform: Platform,
    /** 6 位互联码，供用户人工比对。 */
    val sas: String,
    val createdAt: Long,
)

/**
 * 配对编排：令牌（二维码 120s / 互联码 300s、5 次）由 PairGate 维护，
 * 这里只负责「弹窗 → 用户确认/拒绝」这条人机流程。
 */
class PairingManager(
    private val promptTimeoutMs: Long = 60_000,
    /** 自动化测试/无 UI 自检时直接放行。 */
    private val autoApprove: Boolean = false,
) {
    val gate = PairGate(SystemClock)

    private val _prompt = MutableStateFlow<PairPrompt?>(null)
    val prompt: StateFlow<PairPrompt?> = _prompt.asStateFlow()

    private val waiting = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    /** 生成二维码令牌（120s）。 */
    fun issueQr(): PairToken = gate.issueQr()

    /** 生成 6 位互联码（300s、最多 5 次尝试）。 */
    fun issueCode(): PairToken = gate.issueCode()

    fun activeTokens(): List<PairToken> = gate.active(SystemClock.nowMs())

    fun cancelTokens() {
        gate.burnAll()
        waiting.values.forEach { it.complete(false) }
        waiting.clear()
        _prompt.value = null
    }

    /** 交给 DesktopPeerServer 的审批回调。 */
    val approval: suspend (PairRequest, String) -> PairDecision = { req, sas ->
        requestApproval(req, sas)
    }

    /** UI 回调；返回 false 表示该 id 已失效。 */
    fun respond(id: String, accept: Boolean): Boolean {
        val d = waiting[id] ?: return false
        return d.complete(accept)
    }

    private suspend fun requestApproval(req: PairRequest, sas: String): PairDecision {
        if (autoApprove) return PairDecision.Accept(Ulid.newId())
        val item = PairPrompt(Ulid.newId(), req.deviceId, req.name, req.platform, sas, SystemClock.nowMs())
        val decision = CompletableDeferred<Boolean>()
        waiting[item.id] = decision
        _prompt.value = item
        val accepted = try {
            withTimeoutOrNull(promptTimeoutMs) { decision.await() } ?: false
        } finally {
            waiting.remove(item.id)
            if (_prompt.value?.id == item.id) _prompt.value = null
        }
        return if (accepted) {
            PairDecision.Accept(Ulid.newId())
        } else {
            PairDecision.Reject(ErrorCodes.E_PAIR_TOKEN_INVALID)
        }
    }
}

