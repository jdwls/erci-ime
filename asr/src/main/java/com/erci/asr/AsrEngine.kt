package com.erci.asr

import android.content.Context
import android.util.Log
import com.erci.asr.model.InstallResult
import com.erci.asr.model.ModelInstaller
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.io.FileOutputStream

/** 服务内部错误：code 用 IAsrService.ERROR_*，detail 只放阶段名/原因码（C9）。 */
internal class AsrError(
    val code: Int,
    val detail: String,
    cause: Throwable? = null,
) : Exception(detail, cause)

/**
 * 模型与解码器持有者：只负责「VAD 资产落盘 + 模型就绪 + 单段解码」。
 *
 * 线程约定：create/decode/release 由 :asr 的 command/decode 执行线程调用，互不加锁；
 * [vad] 仅由录音线程使用，本类不碰。
 */
class AsrEngine private constructor(
    private val recognizer: OfflineRecognizer,
    val vad: Vad,
) {

    /** 单段 PCM float(-1..1) → 文本（已做去空白/去标签后处理）。 */
    fun decode(samples: FloatArray): String {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(samples, AsrConfig.SAMPLE_RATE)
            recognizer.decode(stream)
            return TextPostProcess.normalize(recognizer.getResult(stream).text)
        } finally {
            stream.release()
        }
    }

    fun release() {
        try {
            recognizer.release()
        } catch (t: Throwable) {
            Log.w(AsrConfig.TAG, "recognizer release: " + t.javaClass.simpleName)
        }
        try {
            vad.release()
        } catch (t: Throwable) {
            Log.w(AsrConfig.TAG, "vad release: " + t.javaClass.simpleName)
        }
    }

    companion object {
        /**
         * 确保 VAD/主模型就绪并构造 recognizer + vad。
         * 阻塞：模型缺失时会同步下载（必须从工作线程调用）。
         */
        fun create(context: Context, onProgress: (Long, Long) -> Unit): AsrEngine {
            val vadPath = ensureVadAsset(context)
            ensureModels(context, onProgress)

            val modelDir = File(context.filesDir, AsrConfig.MODEL_DIR)
            val modelPath = File(modelDir, AsrConfig.MODEL_FILE)
            val tokensPath = File(modelDir, AsrConfig.TOKENS_FILE)
            if (!modelPath.isFile || modelPath.length() == 0L || !tokensPath.isFile) {
                throw AsrError(IAsrService.ERROR_MODEL_MISSING, "model_missing")
            }

            val t0 = android.os.SystemClock.elapsedRealtime()
            val recognizer = try {
                OfflineRecognizer(
                    config = OfflineRecognizerConfig(
                        featConfig = FeatureConfig(AsrConfig.SAMPLE_RATE, 80),
                        modelConfig = OfflineModelConfig(
                            senseVoice = OfflineSenseVoiceModelConfig(
                                model = modelPath.absolutePath,
                                language = "auto",
                                useInverseTextNormalization = true,
                            ),
                            tokens = tokensPath.absolutePath,
                            numThreads = 2,
                            provider = "cpu",
                        ),
                    ),
                )
            } catch (t: Throwable) {
                throw AsrError(IAsrService.ERROR_MODEL_LOAD, "recognizer", t)
            }

            val vad = try {
                Vad(
                    config = VadModelConfig(
                        sileroVadModelConfig = SileroVadModelConfig(
                            model = vadPath.absolutePath,
                            threshold = 0.5f,
                            minSilenceDuration = 0.5f,
                            minSpeechDuration = 0.25f,
                            windowSize = AsrConfig.VAD_WINDOW_SIZE,
                            maxSpeechDuration = 30f,
                        ),
                        sampleRate = AsrConfig.SAMPLE_RATE,
                        numThreads = 1,
                        provider = "cpu",
                    ),
                )
            } catch (t: Throwable) {
                try {
                    recognizer.release()
                } catch (_: Throwable) {
                }
                throw AsrError(IAsrService.ERROR_MODEL_LOAD, "vad", t)
            }

            Log.i(
                AsrConfig.TAG,
                "engine loaded in " + (android.os.SystemClock.elapsedRealtime() - t0) + "ms",
            )
            return AsrEngine(recognizer, vad)
        }

        /** 缺失/损坏时把 assets/silero_vad.onnx 拷到 files/models/vad/。 */
        private fun ensureVadAsset(context: Context): File {
            val vadDir = File(context.filesDir, AsrConfig.VAD_DIR)
            val vadFile = File(vadDir, AsrConfig.VAD_FILE)
            if (vadFile.isFile && vadFile.length() == AsrConfig.VAD_BYTES) return vadFile
            if (!vadDir.isDirectory && !vadDir.mkdirs()) {
                throw AsrError(IAsrService.ERROR_IO, "vad_mkdirs")
            }
            val tmp = File(vadDir, AsrConfig.VAD_FILE + ".tmp")
            try {
                context.assets.open(AsrConfig.VAD_ASSET).use { input ->
                    FileOutputStream(tmp).use { output ->
                        input.copyTo(output)
                    }
                }
                if (tmp.length() != AsrConfig.VAD_BYTES) {
                    throw AsrError(IAsrService.ERROR_IO, "vad_asset_size")
                }
                if (vadFile.exists() && !vadFile.delete()) {
                    throw AsrError(IAsrService.ERROR_IO, "vad_replace")
                }
                if (!tmp.renameTo(vadFile)) {
                    throw AsrError(IAsrService.ERROR_IO, "vad_rename")
                }
                Log.i(AsrConfig.TAG, "vad asset copied")
                return vadFile
            } catch (e: AsrError) {
                tmp.delete()
                throw e
            } catch (t: Throwable) {
                tmp.delete()
                throw AsrError(IAsrService.ERROR_IO, "vad_copy", t)
            }
        }

        /** 主模型缺失时交给 model-pack 的 ModelInstaller（下载/校验/解压）。 */
        private fun ensureModels(context: Context, onProgress: (Long, Long) -> Unit) {
            val modelDir = File(context.filesDir, AsrConfig.MODEL_DIR)
            val modelPath = File(modelDir, AsrConfig.MODEL_FILE)
            val tokensPath = File(modelDir, AsrConfig.TOKENS_FILE)
            if (modelPath.isFile && modelPath.length() > 0L && tokensPath.isFile) return

            val t0 = android.os.SystemClock.elapsedRealtime()
            val result = try {
                ModelInstaller.ensureModel(context, onProgress)
            } catch (t: Throwable) {
                // ensureModel 约定不抛异常；这里只是兜底。
                throw AsrError(IAsrService.ERROR_MODEL_LOAD, "installer:" + t.javaClass.simpleName, t)
            }
            when (result) {
                is InstallResult.Ready, is InstallResult.Downloaded ->
                    Log.i(
                        AsrConfig.TAG,
                        "model ready in " + (android.os.SystemClock.elapsedRealtime() - t0) + "ms",
                    )

                is InstallResult.Failed ->
                    throw AsrError(IAsrService.ERROR_MODEL_LOAD, "install:" + result.reason)
            }
        }
    }
}

/** 文本后处理：去 SenseVoice 特殊标签、压空白、去首尾空白；空串不上屏由调用方判断。 */
internal object TextPostProcess {
    private val TAG_PATTERN = Regex("<\\|[^|]*\\|>")
    private val SPACE_PATTERN = Regex("[ \\t\\r\\n\\u3000]+")

    fun normalize(raw: String): String {
        if (raw.isEmpty()) return ""
        var text = TAG_PATTERN.replace(raw, "")
        text = SPACE_PATTERN.replace(text, " ")
        return text.trim()
    }
}
