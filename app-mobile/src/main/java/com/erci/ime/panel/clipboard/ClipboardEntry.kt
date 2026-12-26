package com.erci.ime.panel.clipboard

/**
 * 剪贴板历史条目（M2，本期只做纯文本）。
 *
 * 字段口径对齐 docs/adr/01-移动端输入法架构.md §9.1 的 clip_item 表：
 * id 由单机自增 Long 取代 UUID（单进程、单用户，密钥与排序都不依赖 UUID），
 * createdAt / lastUsedAt 均为 epoch 毫秒。
 *
 * 扩展位（本期不做，字段可后加、不改现有语义）：
 * - type / mime / fileName / thumbnail：图片条目（≤4MB，缩略图 256px，密文放 noBackupFilesDir）；
 * - source / peerId：跨端入站来源（0=LOCAL 1=REMOTE 2=SHARE，见 ADR §9.5）；
 * - sizeBytes / digest：明文字节数与 HMAC-SHA256 去重摘要（当前按文本相等去重，见 ClipboardStore）。
 */
data class ClipboardEntry(
    val id: Long,
    val text: String,
    val pinned: Boolean,
    val createdAt: Long,
    val lastUsedAt: Long,
    /** 原文超过 1MB、按 UTF-8 边界截断后置 true；UI 可标注「已截断」。 */
    val truncated: Boolean = false,
)
