package com.erci.link.protocol

/**
 * 协议常量（ADR-02 §2.4 / §2.9.2 / 附录 B）。
 *
 * 这里是全模块**唯一真源**：`ProtocolCodec` 的伴生常量只是引用本对象，避免两处字面量漂移。
 * 本文件不含任何平台调用、IO 与协程。
 */
object Protocol {

    /** 协议主版本（当前 1）。 */
    const val VERSION: Int = 1
    const val PROTOCOL_VERSION: Int = VERSION

    /** 客户端可解析的版本集合：收到不在集合内的 `v` 直接 E1001（不尝试解码）。 */
    val PARSABLE_VERSIONS: Set<Int> = setOf(1)

    /** 服务端接受的版本集合；N-1 时把 [PARSABLE_VERSIONS] 扩为 `1..2` 即可（ADR-02 §2.10.2）。 */
    val ACCEPTED_VERSIONS: Set<Int> = PARSABLE_VERSIONS

    /** 唯一允许明文的 7 类（ADR-02 §2.4.2）。 */
    val PLAINTEXT_TYPES: Set<String> = setOf(
        "hello", "hello.ack", "pair.request", "pair.reject", "ping", "pong", "error",
    )

    /** 免 `seq` 的密文帧：只有配对确认（会话未建立，序号无语义）。 */
    val SEQ_EXEMPT_TYPES: Set<String> = setOf("pair.confirm")

    /** 引导帧（一律不校验 `ts`）：5 类，全文档唯一一处定义（ADR-02 §2.4.2 不变量 6）。 */
    val BOOTSTRAP_TYPES: Set<String> = setOf(
        "hello", "hello.ack", "pair.request", "pair.reject", "pair.confirm",
    )

    // ---- 端口 ----
    const val TCP_PORT: Int = 47823
    val TCP_PORT_RANGE: IntRange = 47823..47829          // 共 7 个候选，47820–47822 明确不用
    const val UDP_PORT: Int = 48100
    const val UDP_BROADCAST_PORT: Int = UDP_PORT
    const val CTL_PORT: Int = 47830                      // 单实例激活，仅 127.0.0.1

    // ---- 帧与内容上限 ----
    const val MAX_WS_FRAME: Int = 512 * 1024             // WS 文本帧硬上限（E1003）
    const val CLIP_INLINE_MAX: Int = 262144              // 文本内容 UTF-8 字节上限（E3001 判定）
    const val CLIP_JSON_MAX: Int = 327680                // 内层 payload JSON 序列化后字节上限（ADF-22）
    const val CHUNK_SIZE: Int = 1048576                  // 1MB 分块
    const val CHUNK_MIN: Int = 64 * 1024                 // FileAccept.maxChunk 下限
    const val CHUNK_MAX: Int = 4 * 1024 * 1024           // FileAccept.maxChunk 上限
    const val MAX_FILE_SIZE: Long = 4L shl 30            // 4 GiB
    const val MAX_OFFER_FILES: Int = 200                 // 单次 offer 条目上限
    const val MAX_TOTAL_SIZE: Long = 16L shl 30          // 单次 offer 总量软上限 16 GiB
    const val MAX_CONCURRENCY: Int = 2                   // 文件级并发

    // ---- 时间与重放 ----
    const val TS_WINDOW_MS: Long = 30_000
    const val ID_CACHE_CAPACITY: Int = 16384
    const val ID_CACHE_WINDOW_MS: Long = 300_000
    const val NONCE_CACHE_CAPACITY: Int = 16384
    const val NONCE_CACHE_TTL_MS: Long = 300_000

    // ---- 超时 ----
    const val HELLO_TIMEOUT_MS: Long = 5_000
    const val PAIR_TIMEOUT_MS: Long = 10_000
    const val CLIP_ACK_TIMEOUT_MS: Long = 3_000
    const val OFFER_TIMEOUT_MS: Long = 120_000
    const val CHUNK_TIMEOUT_MS: Long = 30_000
    const val ACK_TIMEOUT_MS: Long = CLIP_ACK_TIMEOUT_MS

    // ---- 心跳 ----
    const val HEARTBEAT_INTERVAL_MS: Long = 30_000
    const val OFFLINE_AFTER_MISSES: Int = 3

    // ---- 剪贴板守卫环 / 离线队列 ----
    const val CLIP_GUARD_CAPACITY: Int = 128
    const val CLIP_GUARD_TTL_MS: Long = 5_000
    const val CLIP_HISTORY_CAPACITY: Int = 200
    const val CLIP_PULL_LIMIT: Int = 5
    const val OFFLINE_QUEUE_CAPACITY: Int = 32
    const val OFFLINE_QUEUE_TTL_MS: Long = 600_000
    const val CLIP_SEND_RATE_PER_SEC: Int = 10

    // ---- 配对 ----
    const val PAIR_TOKEN_TTL_MS: Long = 120_000          // 二维码 120s
    const val PAIR_CODE_TTL_MS: Long = 300_000           // 6 位互联码 300s
    const val PAIR_FAIL_LIMIT: Int = 5
    const val PAIR_COOLDOWN_MS: Long = 600_000            // E2007 冷却 10 分钟
    const val PAIR_CONFIRM_DEADLINE_MS: Long = 10_000     // confirmPending → trusted 的 10s 窗口
    const val SAS_LENGTH: Int = 6
    const val MAX_TRUSTED_PEERS: Int = 8

    // ---- 会话密钥轮换 ----
    const val SESSION_ROTATE_MS: Long = 2 * 60 * 60 * 1000L
    const val SESSION_ROTATE_BYTES: Long = 4L shl 30

    // ---- 重连退避 ----
    val RECONNECT_BACKOFF_MS: List<Long> = listOf(1_000, 2_000, 4_000, 8_000, 16_000, 30_000)

    // ---- 版本协商 ----
    /** 监听方协商：`v_conn = min(自身上限, 收到的 v)`（ADR-02 §2.4.8）。 */
    fun negotiateVersion(ownMax: Int, peerVersion: Int): Int = minOf(ownMax, peerVersion)
}

/** 消息类型名（ADR-02 §2.4.4 总表，20 条）。 */
object MsgType {
    const val HELLO = "hello"
    const val HELLO_ACK = "hello.ack"
    const val PAIR_REQUEST = "pair.request"
    const val PAIR_CONFIRM = "pair.confirm"
    const val PAIR_REJECT = "pair.reject"
    const val DEVICE_REVOKE = "device.revoke"
    const val CLIPBOARD_PUSH = "clipboard.push"
    const val CLIPBOARD_ACK = "clipboard.ack"
    const val CLIPBOARD_PULL = "clipboard.pull"
    const val FILE_OFFER = "file.offer"
    const val FILE_ACCEPT = "file.accept"
    const val FILE_CHUNK = "file.chunk"
    const val FILE_CHUNK_ACK = "file.chunk.ack"
    const val FILE_PROGRESS = "file.progress"
    const val FILE_FINISH = "file.finish"
    const val FILE_CANCEL = "file.cancel"
    const val PING = "ping"
    const val PONG = "pong"
    const val ERROR = "error"
    const val SESSION_READY = "session.ready"

    /** 全部已知类型（`decodeFrame` 用它拒绝未知 `type`，E1002）。 */
    val ALL: Set<String> = setOf(
        HELLO, HELLO_ACK, PAIR_REQUEST, PAIR_CONFIRM, PAIR_REJECT, DEVICE_REVOKE,
        CLIPBOARD_PUSH, CLIPBOARD_ACK, CLIPBOARD_PULL,
        FILE_OFFER, FILE_ACCEPT, FILE_CHUNK, FILE_CHUNK_ACK, FILE_PROGRESS, FILE_FINISH, FILE_CANCEL,
        PING, PONG, ERROR, SESSION_READY,
    )

    /**
     * 请求帧期望的应答类型集合（`Session.request` 的关联依据）。
     * ADR-02 未定义通用关联字段，应答按 payload 自带 `itemId`/`transferId` 关联；此处只给出类型级映射。
     */
    val RESPONSE_OF: Map<String, Set<String>> = mapOf(
        HELLO to setOf(HELLO_ACK),
        PAIR_REQUEST to setOf(PAIR_CONFIRM, PAIR_REJECT, ERROR),
        CLIPBOARD_PUSH to setOf(CLIPBOARD_ACK, ERROR),
        CLIPBOARD_PULL to setOf(CLIPBOARD_PUSH, ERROR),
        FILE_OFFER to setOf(FILE_ACCEPT, FILE_CANCEL, ERROR),
        FILE_ACCEPT to setOf(ERROR),
        FILE_PROGRESS to setOf(ERROR),
        PING to setOf(PONG, ERROR),
        SESSION_READY to setOf(SESSION_READY),
        DEVICE_REVOKE to setOf(ERROR),
    )
}

/** 能力位（`hello`/`hello.ack` 的 `caps`；未知位必须忽略）。 */
object Caps {
    const val CLIP_TEXT = "clip.text"
    const val FILE = "file"
    const val FOLDER = "folder"
    const val RESUME = "resume"
    val ALL: Set<String> = setOf(CLIP_TEXT, FILE, FOLDER, RESUME)
    val DEFAULT: List<String> = listOf(CLIP_TEXT, FILE, FOLDER, RESUME)

    /** 双向取交集后才生效；未知位忽略（ADR-02 §2.4.8）。 */
    fun intersect(a: List<String>, b: List<String>): Set<String> =
        (a.toSet() intersect b.toSet()) intersect ALL
}
