package com.erci.ime.panel.clipboard

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 剪贴板历史存储（M2）：单文件密文 + 内存缓存，所有方法都在主线程即可调用。
 *
 * 容量与排序口径（docs/adr/01-移动端输入法架构.md §9.1/§9.6）：
 * - 最多 200 条（含置顶项）；置顶最多 30 条，置顶项不受 7 天保留期限制；
 * - 非置顶条目自 lastUsedAt 起保留 7 天，读写时自动清理；
 * - 单条文本 ≤1MB（按 UTF-8 边界截断并记 truncated）；历史明文总量 ≤3.5MB；
 * - 排序恒为「置顶优先 → lastUsedAt 降序 → createdAt 降序 → id 降序」。
 *
 * 加密（ADR §9.2 / AMO-11）：
 * - AES-256-GCM，密钥在 Android Keystore（alias erci_clip_v1），不可导出、不迁移、
 *   不要求用户认证；setRandomizedEncryptionRequired(true) 下加密 IV 必须由 Keystore 生成
 *   （读 cipher.iv），解密时回传文件头里的 IV；
 * - 文件被整体拷贝也无明文：只加密整个载荷，AAD 绑定文件头标识与版本。
 *
 * 文件格式 clipboard.bin（大端）：
 * `ERCB`(4B) | version(1B，当前 1) | ivLen(1B) | iv(ivLen B) | ciphertext
 * 明文载荷：entryCount(int32) + 每条 { id(int64) | flags(1B，bit0 置顶/bit1 截断) |
 * createdAt(int64) | lastUsedAt(int64) | textLen(int32) | text(UTF-8) }。
 *
 * 读失败（文件损坏、密钥失效、版本不认识）视为空历史，只把异常类名记进 [lastError] 与日志，
 * 日志不含任何剪贴板内容（C9）。写失败同样只降级为「本次会话内存可用、下次再落盘」。
 */
class ClipboardStore(
    context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private val appContext: Context = context.applicationContext
    private val file: File = File(appContext.filesDir, FILE_NAME)
    private val crypto = FileCrypto()

    /** 已解密的历史（排序后的不可变列表）；null 表示尚未从磁盘加载。 */
    private var entries: List<ClipboardEntry>? = null

    /** 最近一次读写失败的异常类名（不含剪贴板内容）；null 表示正常。 */
    var lastError: String? = null
        private set

    /**
     * 读取历史。首次调用会解密整个文件（≤3.5MB 明文），允许调用方放到后台线程；
     * 之后的调用只返回内存缓存。
     */
    @Synchronized
    fun load(): List<ClipboardEntry> = ensureLoaded()

    /**
     * 新增一条文本：相同文本只提升 lastUsedAt（去重），否则生成新 id 插到最近位置。
     *
     * @return 落库后的条目；空白文本不记录，返回 null。
     */
    @Synchronized
    fun add(text: String): ClipboardEntry? {
        if (text.isBlank()) return null
        val now = clock()
        val fitted = ClipboardRules.fitText(text)
        val list = ensureLoaded().toMutableList()

        val index = list.indexOfFirst { it.text == fitted.text }
        val entry: ClipboardEntry
        if (index >= 0) {
            val old = list[index]
            // 同文本视为同一条：内容不变，只刷新使用时间；置顶状态由用户决定，不因重复复制改变。
            entry = old.copy(lastUsedAt = now)
            list[index] = entry
        } else {
            entry = ClipboardEntry(
                id = ClipboardRules.nextId(list),
                text = fitted.text,
                pinned = false,
                createdAt = now,
                lastUsedAt = now,
                truncated = fitted.truncated,
            )
            list.add(entry)
        }

        val updated = ClipboardRules.trim(list, now)
        entries = updated
        persist(updated)
        return entry
    }

    /**
     * 切换置顶。置顶总数已达 30 条时拒绝新的置顶（取消置顶不受限）。
     * @return false 表示 id 不存在或已超过置顶上限。
     */
    @Synchronized
    fun togglePin(id: Long): Boolean {
        val list = ensureLoaded().toMutableList()
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) return false
        val old = list[index]
        if (!old.pinned && list.count { it.pinned } >= ClipboardRules.MAX_PINNED) return false

        list[index] = old.copy(pinned = !old.pinned)
        val updated = ClipboardRules.trim(list, clock())
        entries = updated
        persist(updated)
        return true
    }

    /** 删除一条；不存在返回 false。 */
    @Synchronized
    fun delete(id: Long): Boolean {
        val list = ensureLoaded()
        if (list.none { it.id == id }) return false
        val updated = list.filterNot { it.id == id }
        entries = updated
        persist(updated)
        return true
    }

    /** 清空历史并删除密文文件（不动系统剪贴板）。 */
    @Synchronized
    fun clearAll() {
        entries = emptyList()
        File(appContext.filesDir, "$FILE_NAME.tmp").delete()
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "clipboard clear failed (file delete)")
        }
    }

    /**
     * 大小写不敏感的子串搜索；空查询返回全部。顺序继承存储顺序（置顶优先、再按 lastUsedAt 降序）。
     */
    @Synchronized
    fun search(query: String): List<ClipboardEntry> {
        val keyword = query.trim()
        val all = ensureLoaded()
        if (keyword.isEmpty()) return all
        return all.filter { it.text.contains(keyword, ignoreCase = true) }
    }

    // ------------------------------------------------------------ 内部：加载与落盘

    private fun ensureLoaded(): List<ClipboardEntry> {
        entries?.let { return it }

        val loaded: List<ClipboardEntry> = try {
            if (!file.exists()) emptyList() else decodeFile(file.readBytes())
        } catch (e: Exception) {
            lastError = e.javaClass.simpleName
            Log.w(TAG, "clipboard load failed (${e.javaClass.simpleName})")
            emptyList()
        }

        val pruned = ClipboardRules.trim(loaded, clock())
        entries = pruned
        if (pruned.size != loaded.size) {
            // 过期清理后的结果写回；失败也只是内存态继续可用。
            persist(pruned)
        }
        return pruned
    }

    private fun decodeFile(bytes: ByteArray): List<ClipboardEntry> {
        if (bytes.size < HEADER_FIXED) throw IOException("short header")
        if (!bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) throw IOException("bad magic")

        val version = bytes[4].toInt()
        if (version != FILE_VERSION) throw IOException("unsupported version")
        val ivLen = bytes[5].toInt()
        if (ivLen <= 0 || bytes.size < HEADER_FIXED + ivLen) throw IOException("bad iv length")

        val iv = bytes.copyOfRange(HEADER_FIXED, HEADER_FIXED + ivLen)
        val ciphertext = bytes.copyOfRange(HEADER_FIXED + ivLen, bytes.size)
        return PayloadCodec.decode(crypto.decrypt(iv, ciphertext))
    }

    private fun persist(list: List<ClipboardEntry>) {
        try {
            val plain = PayloadCodec.encode(list)
            val sealed = crypto.encrypt(plain)

            val buffer = ByteArrayOutputStream()
            buffer.write(MAGIC)
            buffer.write(FILE_VERSION)
            buffer.write(sealed.iv.size)
            buffer.write(sealed.iv)
            buffer.write(sealed.ciphertext)
            val bytes = buffer.toByteArray()

            // 先写临时文件再改名：写到一半被杀不会留下半截密文（旧文件仍可读）。
            val tmp = File(appContext.filesDir, "$FILE_NAME.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) throw IOException("rename failed")
            }
            lastError = null
        } catch (e: Exception) {
            lastError = e.javaClass.simpleName
            Log.w(TAG, "clipboard persist failed (${e.javaClass.simpleName})")
        }
    }

    private companion object {
        const val TAG = "ErciIme"
        const val FILE_NAME = "clipboard.bin"
        const val FILE_VERSION = 1
        const val HEADER_FIXED = 6

        val MAGIC: ByteArray = "ERCB".toByteArray(StandardCharsets.US_ASCII)
    }
}

/** 1MB 截断后的文本与标记。 */
internal data class FittedText(val text: String, val truncated: Boolean)

/**
 * 容量、排序、搜索与截断规则（纯 Kotlin，不依赖 Android，便于后续抽 JVM 单测）。
 */
internal object ClipboardRules {

    /** 200 条（含置顶项），ADR §9.1。 */
    const val MAX_ENTRIES = 200

    /** 置顶最多 30 条，ADR §9.1。 */
    const val MAX_PINNED = 30

    /** 非置顶条目自 lastUsedAt 起保留 7 天，ADR §9.1。 */
    const val RETENTION_MS = 7L * 24 * 60 * 60 * 1000

    /** 单条明文 ≤1MB（1MiB）。 */
    const val MAX_TEXT_BYTES = 1024 * 1024

    /** 历史明文总量 ≤3.5MB（≈3.5×10^6，ADR §9.1 的设计值）。 */
    const val MAX_TOTAL_BYTES = 3_500_000L

    /** 置顶优先 → lastUsedAt 降序 → createdAt 降序 → id 降序。 */
    fun sort(entries: List<ClipboardEntry>): List<ClipboardEntry> =
        entries.sortedWith(
            compareByDescending<ClipboardEntry> { it.pinned }
                .thenByDescending { it.lastUsedAt }
                .thenByDescending { it.createdAt }
                .thenByDescending { it.id },
        )

    /** 按 UTF-8 边界截到 maxBytes 以内：不会把多字节字符或代理对劈开。 */
    fun fitText(text: String): FittedText {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size <= MAX_TEXT_BYTES) return FittedText(text, false)

        var end = MAX_TEXT_BYTES
        // 落在续字节（10xxxxxx）上说明截断点在一个多字节字符中间，向前退到它所属字符的首字节。
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return FittedText(String(bytes, 0, end, StandardCharsets.UTF_8), true)
    }

    /** 下一次自增 id（单机单进程，取现有最大值 + 1）。 */
    fun nextId(entries: List<ClipboardEntry>): Long =
        (entries.maxOfOrNull { it.id } ?: 0L) + 1L

    /**
     * 清理过期项、按条数/总量裁剪（只淘汰非置顶项中最旧的），返回排序后的列表。
     */
    fun trim(entries: List<ClipboardEntry>, now: Long): List<ClipboardEntry> {
        val kept = ArrayList<ClipboardEntry>(entries.size)
        for (entry in entries) {
            val expired = !entry.pinned && now - entry.lastUsedAt > RETENTION_MS
            if (!expired) kept.add(entry)
        }

        var totalBytes = 0L
        for (entry in kept) totalBytes += utf8Size(entry.text)

        while (kept.size > MAX_ENTRIES || totalBytes > MAX_TOTAL_BYTES) {
            val victim = kept.filter { !it.pinned }
                .minWithOrNull(
                    compareBy<ClipboardEntry> { it.lastUsedAt }
                        .thenBy { it.createdAt }
                        .thenBy { it.id },
                ) ?: break // 全是置顶项：不再淘汰
            kept.remove(victim)
            totalBytes -= utf8Size(victim.text)
        }
        return sort(kept)
    }

    fun utf8Size(text: String): Int = text.toByteArray(StandardCharsets.UTF_8).size
}

/** 文件名之外的载荷编解码（加密前/解密后的明文结构）。 */
private object PayloadCodec {

    private const val FLAG_PINNED = 0x01
    private const val FLAG_TRUNCATED = 0x02
    private const val MAX_DECODED_ENTRIES = 2000

    fun encode(entries: List<ClipboardEntry>): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(entries.size)
            for (entry in entries) {
                out.writeLong(entry.id)
                var flags = 0
                if (entry.pinned) flags = flags or FLAG_PINNED
                if (entry.truncated) flags = flags or FLAG_TRUNCATED
                out.writeByte(flags)
                out.writeLong(entry.createdAt)
                out.writeLong(entry.lastUsedAt)
                val bytes = entry.text.toByteArray(StandardCharsets.UTF_8)
                out.writeInt(bytes.size)
                out.write(bytes)
            }
        }
        return buffer.toByteArray()
    }

    fun decode(plain: ByteArray): List<ClipboardEntry> {
        DataInputStream(ByteArrayInputStream(plain)).use { input ->
            val count = input.readInt()
            if (count < 0 || count > MAX_DECODED_ENTRIES) throw IOException("bad entry count")

            val result = ArrayList<ClipboardEntry>(count)
            repeat(count) {
                val id = input.readLong()
                val flags = input.readUnsignedByte()
                val createdAt = input.readLong()
                val lastUsedAt = input.readLong()
                val textLength = input.readInt()
                if (textLength < 0 || textLength > ClipboardRules.MAX_TEXT_BYTES) {
                    throw IOException("bad text length")
                }
                val textBytes = ByteArray(textLength)
                input.readFully(textBytes)
                result.add(
                    ClipboardEntry(
                        id = id,
                        text = String(textBytes, StandardCharsets.UTF_8),
                        pinned = flags and FLAG_PINNED != 0,
                        createdAt = createdAt,
                        lastUsedAt = lastUsedAt,
                        truncated = flags and FLAG_TRUNCATED != 0,
                    ),
                )
            }
            return result
        }
    }
}

/** 一次加密产出的 IV 与密文（IV 由 Keystore provider 生成，随文件头存储）。 */
private data class SealedBlob(val iv: ByteArray, val ciphertext: ByteArray)

/** Keystore AES-256-GCM 加解密；加密 IV 只能由 Keystore 生成（ADR §9.2）。 */
private class FileCrypto {

    private var cachedKey: SecretKey? = null

    fun encrypt(plain: ByteArray): SealedBlob {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // 不传 GCMParameterSpec：setRandomizedEncryptionRequired(true) 下必须由 provider 生成 IV。
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(AAD)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain)
        return SealedBlob(iv, ciphertext)
    }

    fun decrypt(iv: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(AAD)
        return cipher.doFinal(ciphertext)
    }

    private fun key(): SecretKey {
        cachedKey?.let { return it }
        val key = loadOrGenerate()
        cachedKey = key
        return key
    }

    private fun loadOrGenerate(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey?.let { return it }

        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(false)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
            .apply { init(spec) }
            .generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "erci_clip_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val TAG_BITS = 128
        val AAD: ByteArray = "ERCB-clip-v1".toByteArray(StandardCharsets.UTF_8)
    }
}
