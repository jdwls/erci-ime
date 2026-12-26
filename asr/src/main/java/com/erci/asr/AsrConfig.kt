package com.erci.asr

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

/**
 * M3 语音链路的固定参数（见 docs/m3/00-M3接口与语音契约.md §2/§4）。
 * 只放常量，不放可变状态。
 */
object AsrConfig {
    const val TAG = "AsrService"

    // 音频：16kHz / mono / PCM16，每次读 20ms。
    const val SAMPLE_RATE = 16_000
    const val CHUNK_SAMPLES = 320
    // Silero VAD 要求整窗推理；20ms 块在录音线程内按 windowSize 聚合后再喂。
    const val VAD_WINDOW_SIZE = 512
    const val AUDIO_SOURCE = MediaRecorder.AudioSource.VOICE_RECOGNITION
    const val AUDIO_CHANNEL = AudioFormat.CHANNEL_IN_MONO
    const val AUDIO_ENCODING = AudioFormat.ENCODING_PCM_16BIT

    // 运行期模型目录（应用私有）。
    const val MODEL_DIR = "models/sensevoice"
    const val MODEL_FILE = "model.int8.onnx"
    const val TOKENS_FILE = "tokens.txt"
    const val VAD_DIR = "models/vad"
    const val VAD_FILE = "silero_vad.onnx"
    const val VAD_ASSET = "silero_vad.onnx"
    const val VAD_BYTES = 1_807_522L

    // 空闲 30s 释放模型与录音。
    const val IDLE_RELEASE_MS = 30_000L

    // 前台服务通知。
    const val CHANNEL_ID = "erci_voice"
    const val CHANNEL_NAME = "语音输入"
    const val NOTIFICATION_ID = 1001

    /** AudioRecord 缓冲区：至少 2×20ms，同时保证 VAD 整窗有余量。 */
    fun audioBufferBytes(): Int {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AUDIO_CHANNEL, AUDIO_ENCODING)
        val wanted = CHUNK_SAMPLES * 2 * 4 // 2×20ms 的 16bit 样本
        return maxOf(minBuf, wanted, VAD_WINDOW_SIZE * 2 * 2)
    }
}
