package com.erci.asr

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioRecord
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import com.erci.asr.tiny.TinyAsrEngine
import com.erci.asr.tiny.TinyAsrProtocol
import com.erci.asr.tiny.TinyAsrSession
import com.erci.asr.tiny.TinyEvent
import com.erci.asr.tiny.TinyLexiconContext
import com.erci.engine.ContextNgramModel
import com.erci.engine.ContextTextRescorer
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.WaveReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * :asr 进程的语音识别服务（M3）。
 *
 * 线程模型：
 * - command 线程（单线程）：prepare/start/stop/cancel/release/decodeFile 串行执行，状态迁移只在这里发生；
 * - record 线程（每会话一个）：AudioRecord 采集 + Silero VAD 分段，段入队给 decode 线程；
 * - decode 线程（单线程）：OfflineRecognizer 解码；完整段回调 onFinal，听写中的滚动快照回调 onPartial。
 *
 * 隐私（C9）：日志只打状态/耗时/错误码，不打印音频样本与识别文本。
 */
class AsrService : Service() {

    private val stateAtomic = AtomicInteger(IAsrService.STATE_IDLE)

    private val commandExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { r -> Thread(r, "asr-command") }

    private val decodeExecutor: ExecutorService =
        Executors.newSingleThreadExecutor { r -> Thread(r, "asr-decode") }

    private val idleHandler = Handler(Looper.getMainLooper())
    private val idleRelease = Runnable {
        commandExecutor.execute {
            if (stateAtomic.get() == IAsrService.STATE_READY && session == null) {
                releaseInternal("idle")
            }
        }
    }

    @Volatile
    private var callback: IAsrCallback? = null

    @Volatile
    private var engine: AsrEngine? = null

    /** TinyASR中文流式引擎；与旧 Paraformer 互斥，用于快速回退。 */
    @Volatile
    private var tinyEngine: TinyAsrEngine? = null

    /** v0.1.69 可选共享80MB上下文模型：同盘只读映射，只用于语音终句保守同音重打分，部分字幕完全不跑。 */
    @Volatile
    private var contextModel: ContextNgramModel? = null
    @Volatile
    private var contextRescorer: ContextTextRescorer? = null

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var session: Session? = null

    @Volatile
    private var recordingThread: Thread? = null

    private var sessionSeq = 0
    private var foregroundStarted = false

    private class Session(val id: Int, val callback: IAsrCallback) {
        @Volatile
        var stopRequested = false

        @Volatile
        var cancelRequested = false

        @Volatile
        var ended = false

        @Volatile
        var errorCode = 0

        @Volatile
        var errorDetail = ""

        /** 每次 VAD 交出完整段就递增，让仍在解码的旧快照不再作为字幕显示。 */
        @Volatile
        var previewEpoch = 0

        /** 同一会话最多只有一个预览解码排队，避免慢设备上字幕任务越积越多。 */
        var previewInFlight = false
    }

    private val binder = object : IAsrService.Stub() {
        override fun prepare() {
            commandExecutor.execute { prepareInternal(callback) }
        }

        override fun getState(): Int = stateAtomic.get()

        override fun startListening(cb: IAsrCallback?) {
            if (cb == null) return
            commandExecutor.execute { startInternal(cb, TinyLexiconContext()) }
        }

        override fun startListeningWithContext(cb: IAsrCallback?, title: String?, description: String?, caption: String?, score: Float) {
            if (cb == null) return
            commandExecutor.execute { startInternal(cb, TinyLexiconContext(title, description, caption, score)) }
        }

        override fun stopListening() {
            commandExecutor.execute { stopInternal() }
        }

        override fun cancel() {
            commandExecutor.execute { cancelInternal() }
        }

        override fun release() {
            commandExecutor.execute { releaseInternal("release") }
        }

        override fun decodeFile(path: String?, cb: IAsrCallback?) {
            if (path == null || cb == null) return
            commandExecutor.execute { decodeFileInternal(path, cb) }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onUnbind(intent: Intent?): Boolean {
        commandExecutor.execute {
            if (session != null) cancelInternal()
            armIdle()
        }
        return super.onUnbind(intent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    /** 系统真正需要内存或输入法窗口已隐藏时再释放大模型，避免无谓的每次冷加载；录音中绝不打断。 */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level < android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) return
        try {
            commandExecutor.execute {
                if (stateAtomic.get() == IAsrService.STATE_READY && session == null) {
                    releaseInternal("memory_trim_" + level)
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    override fun onDestroy() {
        idleHandler.removeCallbacks(idleRelease)
        try {
            cancelInternal()
        } catch (t: Throwable) {
            Log.w(AsrConfig.TAG, "destroy cancel: " + t.javaClass.simpleName)
        }
        engine?.release()
        engine = null
        tinyEngine?.release()
        tinyEngine = null
        contextRescorer = null
        contextModel = null
        stopForegroundInternal()
        commandExecutor.shutdownNow()
        decodeExecutor.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ 状态机

    private fun prepareInternal(cb: IAsrCallback?) {
        when (stateAtomic.get()) {
            IAsrService.STATE_READY, IAsrService.STATE_LISTENING, IAsrService.STATE_FINALIZING -> return
            IAsrService.STATE_MODEL_LOADING -> return // 幂等：已在加载
        }
        cancelIdle()
        callback = cb
        stateAtomic.set(IAsrService.STATE_MODEL_LOADING)
        notifyState(cb, IAsrService.STATE_MODEL_LOADING, "prepare")

        val t0 = SystemClock.elapsedRealtime()
        val useTiny = useTinyEngine()
        if (useTiny) ensureContextRescorer()
        try {
            if (useTiny) {
                tinyEngine = TinyAsrEngine.create(this)
                engine = null
            } else {
                engine = AsrEngine.create(this) { done, total -> notifyProgress(cb, done, total) }
                tinyEngine = null
            }
        } catch (e: AsrError) {
            handleLoadFailure(cb, e.code, e.detail)
            return
        } catch (t: Throwable) {
            handleLoadFailure(cb, IAsrService.ERROR_MODEL_LOAD, "load:" + t.javaClass.simpleName)
            return
        }
        stateAtomic.set(IAsrService.STATE_READY)
        Log.i(AsrConfig.TAG, "state READY load=" + (SystemClock.elapsedRealtime() - t0) + "ms")
        notifyState(cb, IAsrService.STATE_READY, "ready")
        armIdle()
    }

    private fun handleLoadFailure(cb: IAsrCallback?, code: Int, detail: String) {
        engine = null
        tinyEngine = null
        stateAtomic.set(IAsrService.STATE_ERROR)
        Log.w(AsrConfig.TAG, "load failed code=" + code + " detail=" + detail)
        notifyState(cb, IAsrService.STATE_ERROR, detail)
        notifyError(cb, code, detail)
    }

    /** startListening 前置：权限 → 模型就绪。返回 false 表示已回调错误。 */
    private fun ensureReadyFor(cb: IAsrCallback): Boolean {
        if (!hasAudioPermission()) {
            notifyError(cb, IAsrService.ERROR_PERMISSION, "permission")
            return false
        }
        return when (stateAtomic.get()) {
            IAsrService.STATE_READY -> true
            IAsrService.STATE_LISTENING, IAsrService.STATE_FINALIZING -> {
                notifyError(cb, IAsrService.ERROR_BUSY, "busy")
                false
            }

            IAsrService.STATE_MODEL_LOADING -> {
                notifyError(cb, IAsrService.ERROR_BUSY, "loading")
                false
            }

            else -> {
                // IDLE/ERROR：先加载（命令线程阻塞，加载完自动进入 READY）。
                prepareInternal(cb)
                stateAtomic.get() == IAsrService.STATE_READY
            }
        }
    }

    private fun startInternal(cb: IAsrCallback, lexicon: TinyLexiconContext) {
        callback = cb
        if (!hasAudioPermission()) {
            notifyError(cb, IAsrService.ERROR_PERMISSION, "permission")
            return
        }
        if (stateAtomic.get() == IAsrService.STATE_LISTENING ||
            stateAtomic.get() == IAsrService.STATE_FINALIZING
        ) {
            notifyError(cb, IAsrService.ERROR_BUSY, "busy")
            return
        }
        if (!ensureReadyFor(cb)) return

        val useTiny = useTinyEngine()
        val old = if (useTiny) null else engine
        val tiny = if (useTiny) tinyEngine else null
        if ((useTiny && tiny == null) || (!useTiny && old == null)) {
            notifyError(cb, IAsrService.ERROR_MODEL_MISSING, "model_missing")
            return
        }
        cancelIdle()
        val s = Session(++sessionSeq, cb)
        session = s
        stateAtomic.set(IAsrService.STATE_LISTENING)
        Log.i(AsrConfig.TAG, "state LISTENING session=" + s.id + " engine=" + if (useTiny) "tinyasr" else "paraformer")
        notifyState(cb, IAsrService.STATE_LISTENING, "listening")
        startForegroundInternal()
        val thread = Thread({
            if (tiny != null) recordLoopTiny(s, tiny, lexicon) else recordLoop(s, old!!)
        }, "asr-record-" + s.id)
        recordingThread = thread
        thread.start()
    }

    private fun stopInternal() {
        val s = session ?: return
        when (stateAtomic.get()) {
            IAsrService.STATE_LISTENING -> {
                stateAtomic.set(IAsrService.STATE_FINALIZING)
                s.stopRequested = true
                notifyState(s.callback, IAsrService.STATE_FINALIZING, "finalizing")
                // 让阻塞的 AudioRecord.read 立刻返回，最多丢 20ms 未读样本。
                try {
                    audioRecord?.stop()
                } catch (t: Throwable) {
                    Log.w(AsrConfig.TAG, "stop record: " + t.javaClass.simpleName)
                }
            }

            IAsrService.STATE_FINALIZING -> {
                s.stopRequested = true
                try {
                    audioRecord?.stop()
                } catch (_: Throwable) {
                }
            }

            else -> Unit
        }
    }

    private fun cancelInternal() {
        val s = session ?: return
        s.cancelRequested = true
        s.stopRequested = true
        try {
            audioRecord?.stop()
        } catch (t: Throwable) {
            Log.w(AsrConfig.TAG, "cancel record: " + t.javaClass.simpleName)
        }
        // TinyASR 的push可能正在做一次完整上下文重解码；取消仍只等当前调用返回，不调用finish做收尾解码。
        joinRecording(10_000)
        if (session === s) {
            s.ended = true
            session = null
            recordingThread = null
            if (stateAtomic.get() != IAsrService.STATE_READY) {
                stateAtomic.set(IAsrService.STATE_READY)
                Log.i(AsrConfig.TAG, "state READY (cancelled)")
                notifyState(s.callback, IAsrService.STATE_READY, "cancelled")
            }
            stopForegroundInternal()
            armIdle()
        }
    }

    private fun releaseInternal(reason: String) {
        cancelIdle()
        val s = session
        if (s != null) {
            s.cancelRequested = true
            s.stopRequested = true
            try {
                audioRecord?.stop()
            } catch (_: Throwable) {
            }
            joinRecording(10_000)
            s.ended = true
            session = null
            recordingThread = null
        }
        // 等 decode 队列排空（取消中的任务只会跳过回调），再释放 native 模型。
        drainDecodeQueue()
        engine?.release()
        engine = null
        tinyEngine?.release()
        tinyEngine = null
        stopForegroundInternal()
        if (stateAtomic.get() != IAsrService.STATE_IDLE) {
            stateAtomic.set(IAsrService.STATE_IDLE)
            Log.i(AsrConfig.TAG, "state IDLE reason=" + reason)
            notifyState(callback, IAsrService.STATE_IDLE, reason)
        }
        callback = null
    }

    private fun joinRecording(timeoutMs: Long) {
        val t = recordingThread
        if (t == null || t === Thread.currentThread()) return
        try {
            t.join(timeoutMs)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun drainDecodeQueue() {
        try {
            val latch = CountDownLatch(1)
            decodeExecutor.execute { latch.countDown() }
            if (!latch.await(2, TimeUnit.SECONDS)) {
                Log.w(AsrConfig.TAG, "decode drain timeout")
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (t: Throwable) {
            Log.w(AsrConfig.TAG, "decode drain: " + t.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------ 录音 + VAD

    private fun recordLoop(s: Session, e: AsrEngine) {
        val startedAt = SystemClock.elapsedRealtime()
        val window = FloatArray(AsrConfig.VAD_WINDOW_SIZE)
        val chunk = FloatArray(AsrConfig.CHUNK_SAMPLES)
        var filled = 0
        var frames = 0L
        var record: AudioRecord? = null
        try {
            record = AudioRecord(
                AsrConfig.AUDIO_SOURCE,
                AsrConfig.SAMPLE_RATE,
                AsrConfig.AUDIO_CHANNEL,
                AsrConfig.AUDIO_ENCODING,
                AsrConfig.audioBufferBytes(),
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                throw AsrError(IAsrService.ERROR_AUDIO, "audio_init")
            }
            audioRecord = record
            record.startRecording()
            Log.i(AsrConfig.TAG, "record started session=" + s.id)

            val shorts = ShortArray(AsrConfig.CHUNK_SAMPLES)
            // 离线模型也是真正的边说边出字幕：保留当前尚未切段的一段时间窗，周期性交给
            // 同一个解码线程做只读快照识别，经 onPartial 更新浮层；完整段仍由 onFinal 落字。
            val preview = FloatArray(PREVIEW_CAPACITY_SAMPLES)
            var previewLength = 0
            var heardSpeech = false
            var lastPreviewAt = 0L
            while (!s.stopRequested && !s.cancelRequested) {
                val n = record.read(shorts, 0, AsrConfig.CHUNK_SAMPLES)
                if (n < 0) {
                    if (s.stopRequested || s.cancelRequested) break
                    throw AsrError(IAsrService.ERROR_AUDIO, "audio_read:" + n)
                }
                if (n == 0) continue
                for (i in 0 until n) {
                    chunk[i] = shorts[i] / 32768.0f
                }
                frames += n.toLong()
                for (i in 0 until n) {
                    window[filled++] = chunk[i]
                    if (filled == AsrConfig.VAD_WINDOW_SIZE) {
                        e.vad.acceptWaveform(window)
                        filled = 0
                        val emitted = drainSegments(e.vad, s)
                        if (emitted) {
                            // 该段已经交给 onFinal，字幕从下一段重新积累，避免重复显示。
                            previewLength = 0
                            heardSpeech = false
                        } else if (!s.cancelRequested) {
                            if (e.vad.isSpeechDetected()) heardSpeech = true
                            if (previewLength + window.size > preview.size) {
                                // 极端长句下保留最近的音频，而不是丢弃新尾音。
                                val keep = preview.size - window.size
                                System.arraycopy(preview, previewLength - keep, preview, 0, keep)
                                previewLength = keep
                            }
                            System.arraycopy(window, 0, preview, previewLength, window.size)
                            previewLength += window.size
                            val now = SystemClock.elapsedRealtime()
                            if (heardSpeech && !s.stopRequested &&
                                previewLength >= PREVIEW_MIN_SAMPLES &&
                                now - lastPreviewAt >= PREVIEW_INTERVAL_MS
                            ) {
                                if (enqueuePreview(s, e, preview, previewLength)) lastPreviewAt = now
                            }
                        }
                    }
                }
            }

            if (s.cancelRequested) {
                // 丢弃未完成段，不回调 onFinal。
                e.vad.clear()
                filled = 0
            } else {
                // 尾部不足一窗的残余补零成整窗喂入，再 flush 出最后一段。
                if (filled > 0) {
                    java.util.Arrays.fill(window, filled, AsrConfig.VAD_WINDOW_SIZE, 0f)
                    e.vad.acceptWaveform(window)
                    filled = 0
                }
                e.vad.flush()
                drainSegments(e.vad, s)
            }
            Log.i(
                AsrConfig.TAG,
                "record ended session=" + s.id +
                    " ms=" + (SystemClock.elapsedRealtime() - startedAt) +
                    " samples=" + frames,
            )
        } catch (err: AsrError) {
            s.errorCode = err.code
            s.errorDetail = err.detail
            Log.w(AsrConfig.TAG, "record error code=" + err.code + " detail=" + err.detail)
        } catch (t: Throwable) {
            s.errorCode = IAsrService.ERROR_AUDIO
            s.errorDetail = "audio:" + t.javaClass.simpleName
            Log.w(AsrConfig.TAG, "record error " + t.javaClass.simpleName)
        } finally {
            try {
                record?.stop()
            } catch (_: Throwable) {
            }
            try {
                record?.release()
            } catch (_: Throwable) {
            }
            audioRecord = null
            submitEnd(s)
        }
    }

    /**
     * TinyASR 原生流式路径：内部 Silero VAD/eou/二遍修正都在原生库中。
     * commit → 已定稿整句 onFinal；partial(open+tail) → composing onPartial；finish 时只取最终 commit，忽略其后残余 partial。
     * session只在本录音线程 push/finish/cancel，不与其他线程并发访问 native。
     */
    private fun recordLoopTiny(s: Session, e: TinyAsrEngine, lexicon: TinyLexiconContext) {
        val startedAt = SystemClock.elapsedRealtime()
        val chunk = FloatArray(AsrConfig.CHUNK_SAMPLES)
        val shorts = ShortArray(AsrConfig.CHUNK_SAMPLES)
        var frames = 0L
        var record: AudioRecord? = null
        var nativeSession: TinyAsrSession? = null
        try {
            nativeSession = e.newSession(lexicon)
            record = AudioRecord(
                AsrConfig.AUDIO_SOURCE,
                AsrConfig.SAMPLE_RATE,
                AsrConfig.AUDIO_CHANNEL,
                AsrConfig.AUDIO_ENCODING,
                AsrConfig.audioBufferBytes(),
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) throw AsrError(IAsrService.ERROR_AUDIO, "audio_init")
            audioRecord = record
            record.startRecording()
            Log.i(AsrConfig.TAG, "record started session=" + s.id + " tiny=true")
            while (!s.stopRequested && !s.cancelRequested) {
                val n = record.read(shorts, 0, AsrConfig.CHUNK_SAMPLES)
                if (n < 0) {
                    if (s.stopRequested || s.cancelRequested) break
                    throw AsrError(IAsrService.ERROR_AUDIO, "audio_read:" + n)
                }
                if (n == 0) continue
                for (i in 0 until n) chunk[i] = shorts[i] / 32768.0f
                frames += n
                val events = nativeSession.push(chunk, 0, n)
                publishTinyEvents(s, events, includePartial = !s.stopRequested && !s.cancelRequested)
            }
            if (s.cancelRequested) {
                nativeSession.cancel()
                nativeSession = null
            } else {
                // finish会补喂最后不足40ms的样本、final redecode并冻结最终Commit；最终回调不携带尾部partial。
                val tail = nativeSession.finish()
                publishTinyEvents(s, tail, includePartial = false)
                nativeSession.cancel()
                nativeSession = null
            }
            Log.i(AsrConfig.TAG, "record ended session=" + s.id + " tiny=true ms=" + (SystemClock.elapsedRealtime() - startedAt) + " samples=" + frames)
        } catch (err: AsrError) {
            s.errorCode = err.code
            s.errorDetail = err.detail
            Log.w(AsrConfig.TAG, "record error code=" + err.code + " detail=" + err.detail)
        } catch (t: Throwable) {
            s.errorCode = IAsrService.ERROR_AUDIO
            s.errorDetail = "audio:" + t.javaClass.simpleName
            Log.w(AsrConfig.TAG, "record error " + t.javaClass.simpleName)
        } finally {
            try { nativeSession?.cancel() } catch (_: Throwable) {}
            try { record?.stop() } catch (_: Throwable) {}
            try { record?.release() } catch (_: Throwable) {}
            audioRecord = null
            submitEnd(s)
        }
    }

    /** 不打印识别正文；每句提交时只记录字符数，词典可在后续稳定句上继续处理。 */
    private fun publishTinyEvents(s: Session, events: List<TinyEvent>, includePartial: Boolean) {
        for (event in events) {
            if (s.cancelRequested || s.ended) return
            when (event) {
                is TinyEvent.Commit -> {
                    // 外部n-gram只在原生冻结的终句生效；partial从未经过这里，不增加实时字幕延迟。
                    val rescoreActive = java.io.File(filesDir, "models/context/context-zh.erng").isFile
                    val rescored = if (rescoreActive) contextRescorer?.rescore(event.words.map { it.text }) else null
                    val finalWords = if (rescored != null && rescored.changes.isNotEmpty()) {
                        val replacements = rescored.changes.associate { it.index to it.to }
                        event.words.mapIndexed { index, word -> replacements[index]?.let { word.copy(text = it) } ?: word }
                    } else event.words
                    val text = TinyAsrProtocol.render(finalWords)
                    if (text.isNotEmpty()) {
                        try { s.callback.onFinal(text) } catch (t: RemoteException) { Log.w(AsrConfig.TAG, "onFinal remote: " + t.javaClass.simpleName) }
                        val rescoreNote = if (rescored == null) "context=off" else ContextTextRescorer.summarize(rescored)
                        Log.i(AsrConfig.TAG, "tiny commit session=" + s.id + " chars=" + text.length + " " + rescoreNote)
                    }
                }
                is TinyEvent.Partial -> if (includePartial) {
                    val text = TinyAsrProtocol.render(event.open, event.tail)
                    if (text.isNotEmpty()) {
                        try { s.callback.onPartial(text) } catch (t: RemoteException) { Log.w(AsrConfig.TAG, "onPartial remote: " + t.javaClass.simpleName) }
                    }
                }
                is TinyEvent.Eou -> Log.d(AsrConfig.TAG, "tiny eou p=" + event.probability)
                is TinyEvent.Replace -> Log.w(AsrConfig.TAG, "tiny replace ignored: tinypar not enabled")
            }
        }
    }

    /** @return 是否产生了完整段（调用方据此重置预览字幕）。 */
    private fun drainSegments(vad: Vad, s: Session): Boolean {
        var emitted = false
        while (!vad.empty()) {
            val segment = vad.front()
            vad.pop()
            if (s.cancelRequested) continue
            if (segment.samples.isEmpty()) continue
            emitted = true
            enqueueDecode(s, segment.samples)
        }
        if (emitted) synchronized(s) { s.previewEpoch++ }
        return emitted
    }

    /**
     * 真实麦克风音频的滚动快照解码（不是伪造的逐字计时）。和 onFinal 共用单线程解码器，
     * 串行占用同一 OfflineRecognizer；结果只用于 LISTENING 字幕，不写入输入框。
     * @return 已接受本次任务；仍有快照在解码时丢弃本次机会，由下一窗自然追上。
     */
    private fun enqueuePreview(s: Session, e: AsrEngine, source: FloatArray, length: Int): Boolean {
        val epoch: Int
        synchronized(s) {
            if (s.previewInFlight || s.cancelRequested || s.ended || session !== s) return false
            s.previewInFlight = true
            epoch = s.previewEpoch
        }
        val snapshot = source.copyOf(length)
        try {
            decodeExecutor.execute {
                var publish: String? = null
                val t0 = SystemClock.elapsedRealtime()
                try {
                    if (!s.cancelRequested && !s.stopRequested && session === s && s.previewEpoch == epoch) {
                        val text = e.decode(snapshot).trim()
                        if (text.isNotEmpty() && !s.cancelRequested && !s.stopRequested &&
                            session === s && s.previewEpoch == epoch
                        ) {
                            publish = text
                        }
                    }
                } catch (t: Throwable) {
                    // 单次预览失败不终止整轮听写；完整段的解码仍会走既有的错误通知。
                    Log.w(AsrConfig.TAG, "preview error session=" + s.id + " " + t.javaClass.simpleName)
                } finally {
                    synchronized(s) { s.previewInFlight = false }
                }
                if (publish != null) {
                    try {
                        s.callback.onPartial(publish)
                        Log.d(AsrConfig.TAG, "preview published session=${s.id} chars=${publish.length} ms=${SystemClock.elapsedRealtime() - t0}")
                    } catch (t: RemoteException) {
                        Log.w(AsrConfig.TAG, "onPartial remote: " + t.javaClass.simpleName)
                    }
                }
            }
            return true
        } catch (t: RejectedExecutionException) {
            synchronized(s) { s.previewInFlight = false }
            return false
        }
    }

    private fun enqueueDecode(s: Session, samples: FloatArray) {
        val e = engine ?: return
        val sid = s.id
        decodeExecutor.execute {
            if (s.cancelRequested || session !== s) return@execute
            val t0 = SystemClock.elapsedRealtime()
            try {
                val text = e.decode(samples)
                if (s.cancelRequested || session !== s) return@execute
                val cost = SystemClock.elapsedRealtime() - t0
                Log.i(
                    AsrConfig.TAG,
                    "seg decoded session=" + sid +
                        " samples=" + samples.size +
                        " ms=" + cost +
                        " chars=" + text.length,
                )
                try {
                    s.callback.onFinal(text)
                } catch (t: RemoteException) {
                    Log.w(AsrConfig.TAG, "onFinal remote: " + t.javaClass.simpleName)
                }
            } catch (t: Throwable) {
                Log.w(AsrConfig.TAG, "decode error session=" + sid + " " + t.javaClass.simpleName)
                notifyError(s.callback, IAsrService.ERROR_DECODE, "decode:" + t.javaClass.simpleName)
            }
        }
    }

    /** 录音线程的终点：排在所有段解码之后，回 READY（若已 cancel 则被 endSession 忽略）。 */
    private fun submitEnd(s: Session) {
        decodeExecutor.execute {
            commandExecutor.execute { endSession(s) }
        }
    }

    private fun endSession(s: Session) {
        if (session !== s || s.ended) return
        s.ended = true
        session = null
        recordingThread = null
        if (s.errorCode != 0) {
            notifyError(s.callback, s.errorCode, s.errorDetail)
        }
        if (stateAtomic.get() == IAsrService.STATE_LISTENING ||
            stateAtomic.get() == IAsrService.STATE_FINALIZING
        ) {
            stateAtomic.set(IAsrService.STATE_READY)
            Log.i(
                AsrConfig.TAG,
                "state READY session=" + s.id + " error=" + s.errorCode,
            )
            notifyState(
                s.callback,
                IAsrService.STATE_READY,
                if (s.errorCode != 0) "error_recovered" else "finalized",
            )
        }
        stopForegroundInternal()
        armIdle()
    }

    // ------------------------------------------------------------------ decodeFile

    private fun decodeFileInternal(path: String, cb: IAsrCallback) {
        callback = cb
        val s = stateAtomic.get()
        if (s == IAsrService.STATE_LISTENING || s == IAsrService.STATE_FINALIZING) {
            notifyError(cb, IAsrService.ERROR_BUSY, "busy")
            return
        }
        if (!ensureReadyFor(cb)) return
        val e = engine
        if (e == null) {
            notifyError(cb, IAsrService.ERROR_MODEL_MISSING, "model_missing")
            return
        }
        cancelIdle()
        decodeExecutor.execute {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val wave = WaveReader.readWave(path)
                if (wave.sampleRate != AsrConfig.SAMPLE_RATE) {
                    notifyError(cb, IAsrService.ERROR_AUDIO, "wav_sample_rate:" + wave.sampleRate)
                    return@execute
                }
                val text = e.decode(wave.samples)
                Log.i(
                    AsrConfig.TAG,
                    "decodeFile ms=" + (SystemClock.elapsedRealtime() - t0) +
                        " samples=" + wave.samples.size +
                        " chars=" + text.length,
                )
                try {
                    cb.onFinal(text)
                } catch (t: RemoteException) {
                    Log.w(AsrConfig.TAG, "decodeFile remote: " + t.javaClass.simpleName)
                }
            } catch (t: Throwable) {
                Log.w(AsrConfig.TAG, "decodeFile error " + t.javaClass.simpleName)
                notifyError(cb, IAsrService.ERROR_IO, "wav:" + t.javaClass.simpleName)
            } finally {
                armIdle()
            }
        }
    }

    // ------------------------------------------------------------------ 前台服务

    private fun startForegroundInternal() {
        try {
            ensureChannel()
            val builder = Notification.Builder(this, AsrConfig.CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("正在听写")
                .setContentText("语音只在本机识别，不上传")
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
            val notification: Notification = builder.build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    AsrConfig.NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                )
            } else {
                startForeground(AsrConfig.NOTIFICATION_ID, notification)
            }
            foregroundStarted = true
        } catch (t: Throwable) {
            // 34+ 权限缺失/后台启动限制：不崩，录音继续，由 UI 负责提示（ADR §11.3 E1002）。
            Log.w(AsrConfig.TAG, "foreground failed: " + t.javaClass.simpleName)
        }
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(AsrConfig.CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            AsrConfig.CHANNEL_ID,
            AsrConfig.CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            description = "语音听写进行中"
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        manager.createNotificationChannel(channel)
    }

    private fun stopForegroundInternal() {
        if (!foregroundStarted) return
        foregroundStarted = false
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (t: Throwable) {
            Log.w(AsrConfig.TAG, "stopForeground: " + t.javaClass.simpleName)
        }
    }

    // ------------------------------------------------------------------ 空闲释放

    private fun armIdle() {
        idleHandler.removeCallbacks(idleRelease)
        if (stateAtomic.get() == IAsrService.STATE_READY) {
            idleHandler.postDelayed(idleRelease, AsrConfig.IDLE_RELEASE_MS)
        }
    }

    private fun cancelIdle() {
        idleHandler.removeCallbacks(idleRelease)
    }

    // ------------------------------------------------------------------ 回调

    private fun hasAudioPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** 与键盘共用 models/context/context-zh.erng：缺失/损坏自动禁用，绝不影响听写可用性。 */
    private fun ensureContextRescorer() {
        if (contextRescorer != null) return
        try {
            val file = java.io.File(filesDir, "models/context/context-zh.erng")
            if (!file.isFile) return
            val t0 = SystemClock.elapsedRealtime()
            val model = ContextNgramModel.open(file.toPath())
            contextModel = model
            contextRescorer = ContextTextRescorer(model)
            Log.i(AsrConfig.TAG, "context voice rescorer ready: ${ContextNgramModel.describe(model)} in ${SystemClock.elapsedRealtime() - t0} ms")
        } catch (t: Throwable) {
            contextModel = null; contextRescorer = null
            Log.w(AsrConfig.TAG, "context voice unavailable: " + t.javaClass.simpleName)
        }
    }

    /** 默认 TinyASR 中文；rollback 用 SharedPreferences("erci_asr_engine").engine="paraformer"（:asr 同应用私有存储）。 */
    private fun useTinyEngine(): Boolean =
        getSharedPreferences("erci_asr_engine", MODE_PRIVATE).getString("engine", "tinyasr") != "paraformer"

    private fun notifyState(cb: IAsrCallback?, newState: Int, detail: String) {
        if (cb == null) return
        try {
            cb.onState(newState, detail)
        } catch (t: Throwable) {
            Log.w(AsrConfig.TAG, "onState remote: " + t.javaClass.simpleName)
        }
    }

    private fun notifyError(cb: IAsrCallback?, code: Int, detail: String) {
        if (cb == null) return
        try {
            cb.onError(code, detail)
        } catch (t: Throwable) {
            Log.w(AsrConfig.TAG, "onError remote: " + t.javaClass.simpleName)
        }
    }

    private fun notifyProgress(cb: IAsrCallback?, done: Long, total: Long) {
        if (cb == null) return
        try {
            cb.onDownloadProgress(done, total)
        } catch (t: Throwable) {
            Log.w(AsrConfig.TAG, "onDownloadProgress remote: " + t.javaClass.simpleName)
        }
    }

    private companion object {
        /** 至少积累约 0.48 秒语音才开始第一张字幕快照，避免过短音频识别噪声。 */
        const val PREVIEW_MIN_SAMPLES = AsrConfig.SAMPLE_RATE * 480 / 1000

        /** 极端情况下保留最近 8 秒；正常由 Silero VAD 最大语音时长切成完整段并清空。 */
        const val PREVIEW_CAPACITY_SAMPLES = AsrConfig.SAMPLE_RATE * 8

        /** 两次预览提交的最小间隔；实际节拍受设备解码耗时与单任务背压控制。 */
        const val PREVIEW_INTERVAL_MS = 420L
    }
}
