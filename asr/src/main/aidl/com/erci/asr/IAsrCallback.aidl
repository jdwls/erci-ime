package com.erci.asr;

/** 语音识别回调。所有回调都在 Binder 线程池线程，客户端需自行切主线程。 */
oneway interface IAsrCallback {
    /** state 见 IAsrService.STATE_*；detail 只放错误类名/阶段名，不含用户语音内容（C9）。 */
    void onState(int state, String detail);

    /** 当前段的临时结果（可覆盖显示，可空）。 */
    void onPartial(String text);

    /** 一段说完后的最终文本（已做去尾空白）；空串表示该段无内容。 */
    void onFinal(String text);

    /** code 见 IAsrService.ERROR_*；detail 不含音频/文本内容。 */
    void onError(int code, String detail);

    /** 主模型下载进度；total<=0 表示未知。 */
    void onDownloadProgress(long done, long total);
}
