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

    // M28：FunASR Paraformer-zh 的 ORT 封装；最小运行时只接受 ORT 格式。
    // 独立 models/paraformer 目录与旧 SenseVoice 文件隔离，不需要篡改或复用旧权重。
    const val MODEL_DIR = "models/paraformer"
    // 与发布归档内经过校验的文件名保持一致，安装器按 basename 原子落盘。
    const val MODEL_FILE = "model_quant_sherpa.with_runtime_opt.ort"
    const val TOKENS_FILE = "tokens.txt"
    const val VAD_DIR = "models/vad"
    const val VAD_FILE = "silero_vad.ort"
    const val VAD_ASSET = "silero_vad.ort"
    const val VAD_BYTES = 1_921_816L

    // 空闲保活 10 分钟：离线 Paraformer 约 238MB，30 秒就卸载会导致隔一会儿使用就重新冷加载。
    // 键盘隐藏/系统内存紧张仍会提前释放，下次键盘显示后再后台预热。
    const val IDLE_RELEASE_MS = 10 * 60_000L
    // 识别线程按 CPU 动态取 2..4；现代多核手机加载/解码更快，低核设备保持保守。
    fun decodeThreads(): Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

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
