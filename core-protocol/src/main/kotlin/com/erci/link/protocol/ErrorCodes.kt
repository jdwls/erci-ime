package com.erci.link.protocol

/**
 * 错误码（ADR-02 §2.4.6）：区间 1xxx 协议 / 2xxx 安全 / 3xxx 剪贴板 / 4xxx 文件 / 5xxx 运行时。
 *
 * 每个码都有唯一名称、固定中文文案、可重试性与建议动作；未知码一律按 E5001 处理。
 */
object ErrorCodes {

    const val E_VERSION_UNSUPPORTED = 1001
    const val E_UNKNOWN_TYPE = 1002
    const val E_FRAME_TOO_LARGE = 1003
    const val E_CODEC = 1004
    const val E_SESSION_UNKNOWN = 1005
    const val E_NOT_SECURED = 1006
    const val E_PLAINTEXT_FORBIDDEN = 1007
    const val E_IDENTITY_MISMATCH = 2001
    const val E_PAIR_TOKEN_EXPIRED = 2002
    const val E_PAIR_TOKEN_INVALID = 2003
    const val E_AEAD_FAILED = 2004
    const val E_REPLAY_OR_SKEW = 2005
    const val E_UNTRUSTED_PEER = 2006
    const val E_PAIR_COOLDOWN = 2007
    const val E_CLIP_TOO_LARGE = 3001
    const val E_CLIP_SUPPRESSED = 3002
    const val E_CLIP_KIND_UNSUPPORTED = 3003
    const val E_FILE_HASH_MISMATCH = 4001
    const val E_FILE_OFFSET_GAP = 4002
    const val E_DISK_FULL = 4003
    const val E_TRANSFER_GONE = 4004
    const val E_TOO_MANY_TRANSFERS = 4005
    const val E_FILE_TOO_LARGE = 4006
    const val E_BLOB_BAD_CHUNK = 4007
    const val E_PATH_INVALID = 4008
    const val E_INTERNAL = 5001
    const val E_BUSY = 5002
    const val E_IO = 5003

    /** 建议动作（线上枚举 [ErrAction]）。 */
    private val ACTIONS: Map<Int, ErrAction> = mapOf(
        E_VERSION_UNSUPPORTED to ErrAction.NONE,
        E_UNKNOWN_TYPE to ErrAction.NONE,
        E_FRAME_TOO_LARGE to ErrAction.SWITCH_CHANNEL,
        E_CODEC to ErrAction.NONE,
        E_SESSION_UNKNOWN to ErrAction.RECONNECT,
        E_NOT_SECURED to ErrAction.RECONNECT,
        E_PLAINTEXT_FORBIDDEN to ErrAction.NONE,
        E_IDENTITY_MISMATCH to ErrAction.RE_PAIR,
        E_PAIR_TOKEN_EXPIRED to ErrAction.RE_PAIR,
        E_PAIR_TOKEN_INVALID to ErrAction.RE_PAIR,
        E_AEAD_FAILED to ErrAction.NONE,
        E_REPLAY_OR_SKEW to ErrAction.RECONNECT,
        E_UNTRUSTED_PEER to ErrAction.RE_PAIR,
        E_PAIR_COOLDOWN to ErrAction.NONE,
        E_CLIP_TOO_LARGE to ErrAction.SWITCH_CHANNEL,
        E_CLIP_SUPPRESSED to ErrAction.NONE,
        E_CLIP_KIND_UNSUPPORTED to ErrAction.NONE,
        E_FILE_HASH_MISMATCH to ErrAction.RETRY,
        E_FILE_OFFSET_GAP to ErrAction.RETRY,
        E_DISK_FULL to ErrAction.CLEAN_THEN_RETRY,
        E_TRANSFER_GONE to ErrAction.NONE,
        E_TOO_MANY_TRANSFERS to ErrAction.RETRY,
        E_FILE_TOO_LARGE to ErrAction.NONE,
        E_BLOB_BAD_CHUNK to ErrAction.RETRY,
        E_PATH_INVALID to ErrAction.NONE,
        E_INTERNAL to ErrAction.RETRY,
        E_BUSY to ErrAction.RETRY,
        E_IO to ErrAction.NONE,
    )

    /** 可重试（ADR-02 §2.4.6 表格列）。 */
    private val RETRYABLE: Set<Int> = setOf(
        E_CLIP_TOO_LARGE, E_FILE_HASH_MISMATCH, E_FILE_OFFSET_GAP, E_TOO_MANY_TRANSFERS,
        E_BLOB_BAD_CHUNK, E_INTERNAL, E_BUSY,
    )

    /** 固定中文文案（≤80 字符；测试逐条断言）。 */
    private val MESSAGES: Map<Int, String> = mapOf(
        E_VERSION_UNSUPPORTED to "协议版本不支持",
        E_UNKNOWN_TYPE to "未知消息类型",
        E_FRAME_TOO_LARGE to "帧过大，请改用 blob 通道",
        E_CODEC to "报文格式错误",
        E_SESSION_UNKNOWN to "会话不存在，请重新连接",
        E_NOT_SECURED to "会话尚未加密",
        E_PLAINTEXT_FORBIDDEN to "该消息不允许明文发送",
        E_IDENTITY_MISMATCH to "设备身份不匹配",
        E_PAIR_TOKEN_EXPIRED to "配对令牌已过期",
        E_PAIR_TOKEN_INVALID to "配对令牌无效",
        E_AEAD_FAILED to "解密校验失败",
        E_REPLAY_OR_SKEW to "重放或时间偏移超限",
        E_UNTRUSTED_PEER to "设备未受信任",
        E_PAIR_COOLDOWN to "配对尝试过多，已冷却",
        E_CLIP_TOO_LARGE to "剪贴板内容过大",
        E_CLIP_SUPPRESSED to "剪贴板内容被抑制",
        E_CLIP_KIND_UNSUPPORTED to "剪贴板类型不支持",
        E_FILE_HASH_MISMATCH to "文件校验失败",
        E_FILE_OFFSET_GAP to "分块偏移不连续",
        E_DISK_FULL to "目标磁盘空间不足",
        E_TRANSFER_GONE to "传输已失效",
        E_TOO_MANY_TRANSFERS to "并发传输过多",
        E_FILE_TOO_LARGE to "文件超过大小上限",
        E_BLOB_BAD_CHUNK to "分块数据非法",
        E_PATH_INVALID to "目标路径不合法",
        E_INTERNAL to "内部错误",
        E_BUSY to "设备忙",
        E_IO to "磁盘读写失败",
    )

    private val NAMES: Map<Int, String> = mapOf(
        E_VERSION_UNSUPPORTED to "E_VERSION_UNSUPPORTED",
        E_UNKNOWN_TYPE to "E_UNKNOWN_TYPE",
        E_FRAME_TOO_LARGE to "E_FRAME_TOO_LARGE",
        E_CODEC to "E_CODEC",
        E_SESSION_UNKNOWN to "E_SESSION_UNKNOWN",
        E_NOT_SECURED to "E_NOT_SECURED",
        E_PLAINTEXT_FORBIDDEN to "E_PLAINTEXT_FORBIDDEN",
        E_IDENTITY_MISMATCH to "E_IDENTITY_MISMATCH",
        E_PAIR_TOKEN_EXPIRED to "E_PAIR_TOKEN_EXPIRED",
        E_PAIR_TOKEN_INVALID to "E_PAIR_TOKEN_INVALID",
        E_AEAD_FAILED to "E_AEAD_FAILED",
        E_REPLAY_OR_SKEW to "E_REPLAY_OR_SKEW",
        E_UNTRUSTED_PEER to "E_UNTRUSTED_PEER",
        E_PAIR_COOLDOWN to "E_PAIR_COOLDOWN",
        E_CLIP_TOO_LARGE to "E_CLIP_TOO_LARGE",
        E_CLIP_SUPPRESSED to "E_CLIP_SUPPRESSED",
        E_CLIP_KIND_UNSUPPORTED to "E_CLIP_KIND_UNSUPPORTED",
        E_FILE_HASH_MISMATCH to "E_FILE_HASH_MISMATCH",
        E_FILE_OFFSET_GAP to "E_FILE_OFFSET_GAP",
        E_DISK_FULL to "E_DISK_FULL",
        E_TRANSFER_GONE to "E_TRANSFER_GONE",
        E_TOO_MANY_TRANSFERS to "E_TOO_MANY_TRANSFERS",
        E_FILE_TOO_LARGE to "E_FILE_TOO_LARGE",
        E_BLOB_BAD_CHUNK to "E_BLOB_BAD_CHUNK",
        E_PATH_INVALID to "E_PATH_INVALID",
        E_INTERNAL to "E_INTERNAL",
        E_BUSY to "E_BUSY",
        E_IO to "E_IO",
    )

    /** 全部已定义码（测试用；顺序即 1xxx→5xxx）。 */
    val ALL: List<Int> = NAMES.keys.sorted()

    fun isDefined(code: Int): Boolean = NAMES.containsKey(code)

    /** 未知码收敛到 E5001（ADR-02 §2.4.6）。 */
    fun normalize(code: Int): Int = if (isDefined(code)) code else E_INTERNAL

    fun name(code: Int): String = NAMES[normalize(code)] ?: NAMES.getValue(E_INTERNAL)

    fun message(code: Int): String = MESSAGES[normalize(code)] ?: MESSAGES.getValue(E_INTERNAL)

    fun isRetryable(code: Int): Boolean = normalize(code) in RETRYABLE

    fun action(code: Int): ErrAction = ACTIONS[normalize(code)] ?: ErrAction.RETRY

    /** 组装线上错误体；文案恒为常量，`ref` 用于把错误关联到具体消息。 */
    fun errorBody(code: Int, ref: String? = null): ErrorBody {
        val c = normalize(code)
        return ErrorBody(
            code = c,
            name = name(c),
            message = message(c),
            retryable = isRetryable(c),
            action = action(c),
            ref = ref,
        )
    }

    /** 由 [ProtocolException] 生成线上错误体。 */
    fun errorBody(e: ProtocolException): ErrorBody = e.payload ?: errorBody(e.code, null)
}

/** 便捷常量（`ErrCode.E1001` 形式），与 [ErrorCodes] 同源。 */
object ErrCode {
    const val E1001 = ErrorCodes.E_VERSION_UNSUPPORTED
    const val E1002 = ErrorCodes.E_UNKNOWN_TYPE
    const val E1003 = ErrorCodes.E_FRAME_TOO_LARGE
    const val E1004 = ErrorCodes.E_CODEC
    const val E1005 = ErrorCodes.E_SESSION_UNKNOWN
    const val E1006 = ErrorCodes.E_NOT_SECURED
    const val E1007 = ErrorCodes.E_PLAINTEXT_FORBIDDEN
    const val E2001 = ErrorCodes.E_IDENTITY_MISMATCH
    const val E2002 = ErrorCodes.E_PAIR_TOKEN_EXPIRED
    const val E2003 = ErrorCodes.E_PAIR_TOKEN_INVALID
    const val E2004 = ErrorCodes.E_AEAD_FAILED
    const val E2005 = ErrorCodes.E_REPLAY_OR_SKEW
    const val E2006 = ErrorCodes.E_UNTRUSTED_PEER
    const val E2007 = ErrorCodes.E_PAIR_COOLDOWN
    const val E3001 = ErrorCodes.E_CLIP_TOO_LARGE
    const val E3002 = ErrorCodes.E_CLIP_SUPPRESSED
    const val E3003 = ErrorCodes.E_CLIP_KIND_UNSUPPORTED
    const val E4001 = ErrorCodes.E_FILE_HASH_MISMATCH
    const val E4002 = ErrorCodes.E_FILE_OFFSET_GAP
    const val E4003 = ErrorCodes.E_DISK_FULL
    const val E4004 = ErrorCodes.E_TRANSFER_GONE
    const val E4005 = ErrorCodes.E_TOO_MANY_TRANSFERS
    const val E4006 = ErrorCodes.E_FILE_TOO_LARGE
    const val E4007 = ErrorCodes.E_BLOB_BAD_CHUNK
    const val E4008 = ErrorCodes.E_PATH_INVALID
    const val E5001 = ErrorCodes.E_INTERNAL
    const val E5002 = ErrorCodes.E_BUSY
    const val E5003 = ErrorCodes.E_IO
}
