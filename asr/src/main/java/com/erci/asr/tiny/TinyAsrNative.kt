package com.erci.asr.tiny

/** Thin JNI surface around official tinyasr C API. All calls except version/error are blocking; use from :asr worker threads. */
internal object TinyAsrNative {
    init { System.loadLibrary("tinyasr_jni") }

    @JvmStatic external fun nativeVersion(): Int
    @JvmStatic external fun nativeLastError(): ByteArray?
    @JvmStatic external fun nativeCreate(modelPath: String, vadPath: String, threads: Int): Long
    @JvmStatic external fun nativeDestroy(handle: Long)
    @JvmStatic external fun nativeNewSession(handle: Long, lang: String, title: String?, description: String?, caption: String?, score: Float): Long
    @JvmStatic external fun nativePush(session: Long, pcm: FloatArray, offset: Int, count: Int): ByteArray?
    @JvmStatic external fun nativeFinish(session: Long): ByteArray?
    @JvmStatic external fun nativeFreeSession(session: Long)

    fun lastErrorBytes(): ByteArray? = runCatching { nativeLastError() }.getOrNull()
}
