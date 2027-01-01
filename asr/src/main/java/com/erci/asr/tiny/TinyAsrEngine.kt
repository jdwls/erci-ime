package com.erci.asr.tiny

import android.content.Context
import com.erci.asr.AsrConfig
import com.erci.asr.AsrError
import com.erci.asr.IAsrService
import java.io.File
import java.io.FileOutputStream

/** Loads the bundled official Chinese TinyASR pack once per :asr process; every dictation gets its own native session. */
class TinyAsrEngine private constructor(private var nativeHandle: Long) {
    val version: Int = TinyAsrNative.nativeVersion()

    @Synchronized
    fun newSession(context: TinyLexiconContext): TinyAsrSession {
        if (nativeHandle == 0L) throw AsrError(IAsrService.ERROR_MODEL_MISSING, "tiny_engine_closed")
        val native = TinyAsrNative.nativeNewSession(
            nativeHandle,
            CHINESE_LANGUAGE,
            context.title,
            context.description,
            context.caption,
            context.score,
        )
        if (native == 0L) throw AsrError(IAsrService.ERROR_MODEL_LOAD, "tiny_session:" + TinyAsrNative.lastErrorBytes().decode())
        return TinyAsrSession(native)
    }

    @Synchronized
    fun release() {
        val handle = nativeHandle
        nativeHandle = 0L
        if (handle != 0L) TinyAsrNative.nativeDestroy(handle)
    }

    companion object {
        const val CHINESE_LANGUAGE = "zh-Hans"
        const val MODEL_TZF_BYTES = 49_852_403L
        const val VAD_ONNX_BYTES = 2_204_103L
        private const val TAG = "ErciTinyAsr"
        // AAPT 会透明解开 assets 里的 *.gz 并去掉扩展名；APK 中实际路径是这两个无 .gz 名称。
        private const val MODEL_ASSET = "tinyasr/zh.tzf"
        private const val VAD_ASSET = "tinyasr/silero_vad.onnx"

        /** Blocking model extraction/load; only called on :asr command thread. */
        fun create(context: Context): TinyAsrEngine {
            val t0 = android.os.SystemClock.elapsedRealtime()
            val dir = File(context.filesDir, "models/tinyasr")
            val model = ensureAsset(context, MODEL_ASSET, File(dir, "zh.tzf"), MODEL_TZF_BYTES)
            val vad = ensureAsset(context, VAD_ASSET, File(dir, "silero_vad.onnx"), VAD_ONNX_BYTES)
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            val native = TinyAsrNative.nativeCreate(model.absolutePath, vad.absolutePath, threads)
            if (native == 0L) throw AsrError(IAsrService.ERROR_MODEL_LOAD, "tiny_load:" + TinyAsrNative.lastErrorBytes().decode())
            val elapsed = android.os.SystemClock.elapsedRealtime() - t0
            android.util.Log.i(TAG, "tiny engine loaded ms=$elapsed threads=$threads")
            return TinyAsrEngine(native)
        }

        private fun ByteArray?.decode(): String = this?.toString(Charsets.UTF_8)?.take(160)?.ifBlank { "unknown" } ?: "jni_error"

        private fun ensureAsset(context: Context, asset: String, destination: File, expectedBytes: Long): File {
            if (destination.isFile && destination.length() == expectedBytes) return destination
            val parent = destination.parentFile ?: throw AsrError(IAsrService.ERROR_IO, "tiny_model_dir")
            if (!parent.isDirectory && !parent.mkdirs()) throw AsrError(IAsrService.ERROR_IO, "tiny_model_mkdirs")
            val temp = File(parent, destination.name + ".part")
            try {
                context.assets.open(asset).buffered(64 * 1024).use { input ->
                    FileOutputStream(temp).buffered(64 * 1024).use { output -> input.copyTo(output) }
                }
                if (temp.length() != expectedBytes) throw AsrError(IAsrService.ERROR_IO, "tiny_model_size")
                if (destination.exists() && !destination.delete()) throw AsrError(IAsrService.ERROR_IO, "tiny_model_replace")
                if (!temp.renameTo(destination)) throw AsrError(IAsrService.ERROR_IO, "tiny_model_rename")
                android.util.Log.i(TAG, "tiny asset unpacked bytes=$expectedBytes")
                return destination
            } catch (e: AsrError) {
                temp.delete(); throw e
            } catch (t: Throwable) {
                temp.delete(); throw AsrError(IAsrService.ERROR_IO, "tiny_unpack:" + t.javaClass.simpleName, t)
            }
        }
    }
}

/** One native dictation. push/finish are called serially by the recorder; free may run after the recorder has joined. */
class TinyAsrSession internal constructor(internal var nativeHandle: Long) {
    private var closed = false

    fun push(samples: FloatArray, offset: Int, count: Int): List<TinyEvent> {
        check(!closed)
        val bytes = TinyAsrNative.nativePush(nativeHandle, samples, offset, count)
            ?: throw AsrError(IAsrService.ERROR_DECODE, "tiny_push:" + TinyAsrNative.lastErrorBytes().decodeError())
        return TinyAsrProtocol.parseUtf8(bytes)
    }

    fun finish(): List<TinyEvent> {
        check(!closed)
        val bytes = TinyAsrNative.nativeFinish(nativeHandle)
            ?: throw AsrError(IAsrService.ERROR_DECODE, "tiny_finish:" + TinyAsrNative.lastErrorBytes().decodeError())
        return TinyAsrProtocol.parseUtf8(bytes)
    }

    fun cancel() {
        if (closed) return
        closed = true
        val handle = nativeHandle
        nativeHandle = 0L
        if (handle != 0L) TinyAsrNative.nativeFreeSession(handle)
    }

    private fun ByteArray?.decodeError(): String = this?.toString(Charsets.UTF_8)?.take(160)?.ifBlank { "unknown" } ?: "jni_error"
}
