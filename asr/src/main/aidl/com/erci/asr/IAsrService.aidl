package com.erci.asr;

import com.erci.asr.IAsrCallback;

/**
 * :asr 进程的语音识别服务（M3）。
 *
 * 进程内约定：模型只在 :asr 加载，主进程 PSS 不因 ASR 上涨；空闲保活 10 分钟，窗口隐藏或系统内存紧张时提前释放，下次键盘可见再后台预热。
 * 音频链路：本服务内 AudioRecord 16kHz/mono/PCM16 → Silero VAD 分段 → FunASR Paraformer-zh int8（ORT）解码。
 * 每个 VAD 段结束后回调一次 onFinal（分段说完即上屏，非逐字流式）。
 */
interface IAsrService {
    /** 模型加载：异步；结束后 onState(STATE_READY) 或 onError。重复调用幂等。 */
    void prepare();

    /** 当前状态 STATE_*。 */
    int getState();

    /** 开始录音监听；同一次绑定内重复调用返回 ERROR_BUSY。 */
    void startListening(IAsrCallback callback);

    /** TinyASR：为本次听写附带本地词典上下文（仅标题/描述/提示，最高优先级标题；空串表示无）。 */
    void startListeningWithContext(IAsrCallback callback, String title, String description, String caption, float score);

    /** 停止录音：把最后一个未完成段送识别，随后回 onFinal 并回 STATE_READY。 */
    void stopListening();

    /** 立即取消：丢弃未完成段，已回调过的 onFinal 不回滚。 */
    void cancel();

    /** 主动释放模型与录音（空闲计时器也调用它）。 */
    void release();

    /** 调试专用：解码一个 16kHz/mono/WAV 文件（不走麦克风），用于模拟器验收。 */
    void decodeFile(String path, IAsrCallback callback);

    const int STATE_IDLE = 0;
    const int STATE_MODEL_LOADING = 1;
    const int STATE_READY = 2;
    const int STATE_LISTENING = 3;
    const int STATE_FINALIZING = 4;
    const int STATE_ERROR = 5;

    const int ERROR_PERMISSION = 7001;
    const int ERROR_MODEL_MISSING = 7002;
    const int ERROR_MODEL_LOAD = 7003;
    const int ERROR_AUDIO = 7004;
    const int ERROR_DECODE = 7005;
    const int ERROR_BUSY = 7006;
    const int ERROR_IO = 7007;
}
