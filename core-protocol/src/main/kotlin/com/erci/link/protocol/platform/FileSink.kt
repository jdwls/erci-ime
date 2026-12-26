package com.erci.link.protocol.platform

import com.erci.link.protocol.FileEntry

/**
 * 分块接收的落盘抽象（ADR-02 §2.9.3 / §2.7.3）。
 *
 * `:core-protocol` 只做逻辑，`.part` 的创建/追加/fsync/原子改名全部由平台实现。
 * 每个方法都在协程中调用，实现方需自行保证同 `fileId` 的串行（[com.erci.link.protocol.ChunkAssembler] 已串行）。
 */
interface FileSink {

    /** 平台实现携带的接收句柄；`extras` 供实现方挂自己的状态（如文件句柄、临时路径）。 */
    class Handle(val fileId: String, val entry: FileEntry) {
        val extras: MutableMap<String, Any> = mutableMapOf()

        override fun toString(): String = "SinkHandle(fileId=$fileId, size=${entry.size})"
    }

    /** 打开（或按已有 `.part` 续传）目标文件，返回句柄。 */
    suspend fun begin(entry: FileEntry): Handle

    /** 按绝对偏移追加一块（调用方已保证 offset == 已收字节数）。 */
    suspend fun append(h: Handle, offset: Long, bytes: ByteArray)

    /** 关闭 + 校验（可选）+ 原子改名，返回最终路径（仅本机可见，不入日志）。 */
    suspend fun commit(h: Handle): String

    /** 丢弃 `.part` 与临时状态。 */
    suspend fun abort(h: Handle)

    /**
     * 可选能力：返回 `.part` 目前的整文件 SHA-256 hex（用于断点续传后的整文件校验）。
     * 默认返回 null，表示平台未提供，[com.erci.link.protocol.ChunkAssembler] 退化为流式摘要。
     */
    suspend fun digest(h: Handle): String? = null
}
