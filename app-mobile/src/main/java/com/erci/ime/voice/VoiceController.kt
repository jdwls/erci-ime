package com.erci.ime.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import com.erci.asr.IAsrCallback
import com.erci.asr.IAsrService

/**
 * 语音会话客户端（M3）：显式绑定 :asr 进程的 [IAsrService]，把 oneway 回调切回主线程。
 *
 * 职责边界：
 *  - 主进程**不**加载 OfflineRecognizer、不碰 AudioRecord；录音与模型都在 :asr（契约 §2）。
 *  - 状态机只做「IDLE/LOADING/READY/LISTENING/FINALIZING/ERROR」的展示映射；
 *    真正的空闲释放、40ms 帧、VAD 全在服务端。
 *  - 安全域（密码框）在这里再拒绝一次 [start]，不依赖 UI 隐藏麦克风键这一层。
 *
 * 契约对齐（docs/m3/00-M3接口与语音契约.md）：
 *  - startListening 自身会先 prepare（asr-svc 确认），因此这里不需要先调 prepare；
 *  - stopListening → 服务回 FINALIZING，随后最后一段 onFinal 后回 READY；
 *  - cancel → 服务丢段、回 READY（无 onFinal）；
 *  - 重复 startListening 回 ERROR_BUSY(7006)。
 */
class VoiceController(
    context: Context,
    private val listener: Listener,
) : IAsrCallback.Stub() {

    interface Listener {
        fun onStateChanged(state: State, detail: String?)
        fun onPartial(text: String)
        fun onFinal(text: String)
        fun onError(code: Int, detail: String?)
        fun onDownloadProgress(done: Long, total: Long)
        fun onPermissionRequired()
        fun onServiceRestarting()
    }

    enum class State { IDLE, LOADING, READY, LISTENING, FINALIZING, ERROR }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var service: IAsrService? = null

    @Volatile
    var state: State = State.IDLE
        private set

    /** 仅本次本机词典上下文，经Binder传给:asr native偏置；不落盘、不写日志。 */
    @Volatile private var lexiconTitle: String? = null
    @Volatile private var lexiconDescription: String? = null
    @Volatile private var lexiconCaption: String? = null
    @Volatile private var lexiconScore: Float = 1.5f

    fun setLexiconContext(title: String?, description: String?, caption: String?, score: Float = 1.5f) {
        lexiconTitle = title?.takeIf { it.isNotBlank() }
        lexiconDescription = description?.takeIf { it.isNotBlank() }
        lexiconCaption = caption?.takeIf { it.isNotBlank() }
        lexiconScore = score
    }

    private fun startService(svc: IAsrService, callback: IAsrCallback) {
        svc.startListeningWithContext(callback, lexiconTitle, lexiconDescription, lexiconCaption, lexiconScore)
    }

    private var bound = false
    private var released = false
    private var pendingStart = false
    private var warmRequested = false
    private var secure = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (released || binder == null) return
            service = IAsrService.Stub.asInterface(binder)
            Log.i(TAG, "asr service connected")
            state = State.READY
            val pending = pendingStart
            if (pending) {
                pendingStart = false
                // startListening 自身会 prepare；这里直接开录，等待服务的 LISTENING 回调。
                runCatching { service?.let { startService(it, this@VoiceController) } }
                    .onFailure { Log.w(TAG, "startListening on connect failed (${it.javaClass.simpleName})") }
                setState(State.LOADING, null)
            } else {
                notifyState(State.READY, null)
                // 后台预热：只绑定并让 :asr 提前加载模型，不申请麦克风、不启动录音、不弹语音浮层。
                if (warmRequested) {
                    runCatching { service?.prepare() }
                        .onFailure { Log.w(TAG, "warm prepare on connect failed (${it.javaClass.simpleName})") }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "asr service disconnected")
            service = null
            pendingStart = false
            setState(State.IDLE, null)
            listener.onServiceRestarting()
        }
    }

    // ------------------------------------------------------------ 生命周期

    /** 绑定 :asr；进程被杀后系统会自动重连，这里只在首次真正 bind。 */
    fun connect(): Boolean {
        if (releaseGuard()) return false
        if (bound && service != null) return true
        val intent = Intent().setComponent(ComponentName(SERVICE_PACKAGE, SERVICE_CLASS))
        bound = try {
            appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            Log.w(TAG, "bindService denied (${e.javaClass.simpleName})")
            false
        }
        if (!bound) {
            Log.w(TAG, "asr service not bindable")
            listener.onServiceRestarting()
        }
        return true
    }

    /**
     * 键盘可见后的后台预热：绑定 :asr 并调用幂等 prepare() 提前载入模型。
     * 不触碰 AudioRecord、不改变前端状态、不要求当前处于安全输入页；失败时静默，真正点麦克风仍会重试并显示错误。
     */
    fun warmUp() {
        if (releaseGuard() || secure || !hasPermission()) return
        if (service != null && runCatching { service?.state }.getOrNull() == IAsrService.STATE_LISTENING) return
        warmRequested = true
        if (!connect()) return
        val svc = service ?: return // 连接后由 onServiceConnected 发起 prepare
        val svcState = runCatching { svc.state }.getOrDefault(IAsrService.STATE_IDLE)
        if (svcState == IAsrService.STATE_IDLE || svcState == IAsrService.STATE_ERROR) {
            runCatching { svc.prepare() }.onFailure { Log.w(TAG, "warm prepare failed (${it.javaClass.simpleName})") }
        }
    }

    /** 竞态兜底：绑定成功但 onServiceConnected 尚未到达时，先请求 start，连接后补发。 */
    fun start() {
        if (releaseGuard()) return
        if (secure) {
            listener.onError(IAsrService.ERROR_PERMISSION, "secure")
            return
        }
        if (!hasPermission()) {
            listener.onPermissionRequired()
            return
        }
        if (state == State.LISTENING || state == State.FINALIZING) return
        pendingStart = true
        if (!connect()) {
            pendingStart = false
            return
        }
        val svc = service ?: return // 等 onServiceConnected 补发
        val svcState = runCatching { svc.state }.getOrDefault(IAsrService.STATE_IDLE)
        when (svcState) {
            IAsrService.STATE_LISTENING -> {
                pendingStart = false
                setState(State.LISTENING, null)
            }

            IAsrService.STATE_FINALIZING -> {
                pendingStart = false
                setState(State.FINALIZING, null)
            }

            else -> {
                pendingStart = false
                setState(State.LOADING, null)
                runCatching { startService(svc, this) }
                    .onFailure {
                        Log.w(TAG, "startListening failed (${it.javaClass.simpleName})")
                        setState(State.ERROR, null)
                    }
            }
        }
    }

    fun stop() {
        if (state != State.LISTENING) return
        runCatching { service?.stopListening() }
            .onFailure { Log.w(TAG, "stopListening failed (${it.javaClass.simpleName})") }
        setState(State.FINALIZING, null)
    }

    fun cancel() {
        pendingStart = false
        runCatching { service?.cancel() }
            .onFailure { Log.w(TAG, "cancel failed (${it.javaClass.simpleName})") }
        if (state == State.LISTENING || state == State.FINALIZING || state == State.LOADING) {
            state = State.READY
        }
    }

    /** 错误后的“重试”：重新 startListening（服务会自行 prepare）。 */
    fun retry() {
        if (state == State.LOADING) return
        start()
    }

    fun release() {
        released = true
        pendingStart = false
        warmRequested = false
        runCatching { service?.cancel() }
        service = null
        if (bound) {
            runCatching { appContext.unbindService(connection) }
                .onFailure { Log.w(TAG, "unbind failed (${it.javaClass.simpleName})") }
            bound = false
        }
        state = State.IDLE
    }

    fun setSecure(value: Boolean) {
        secure = value
        if (value && (state == State.LISTENING || state == State.FINALIZING)) cancel()
    }

    fun hasPermission(): Boolean =
        appContext.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** 从 Service 启动系统设置页必须 FLAG_ACTIVITY_NEW_TASK。 */
    fun openPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", appContext.packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { appContext.startActivity(intent) }
            .onFailure { Log.w(TAG, "open settings failed (${it.javaClass.simpleName})") }
    }

    // ------------------------------------------------------------ IAsrCallback（Binder 线程）

    override fun onState(state: Int, detail: String?) {
        mainHandler.post {
            if (released) return@post
            val mapped = mapState(state)
            if (mapped == State.READY && pendingStart) {
                pendingStart = false
                runCatching { service?.let { startService(it, this) } }
                    .onFailure { Log.w(TAG, "deferred startListening failed (${it.javaClass.simpleName})") }
                setState(State.LISTENING, detail)
            } else {
                setState(mapped, detail)
            }
        }
    }

    override fun onPartial(text: String?) {
        val value = text ?: return
        mainHandler.post { if (!released) listener.onPartial(value) }
    }

    override fun onFinal(text: String?) {
        val value = text ?: return
        Log.i(TAG, "final chars=${value.length}")
        mainHandler.post { if (!released) listener.onFinal(value) }
    }

    override fun onError(code: Int, detail: String?) {
        mainHandler.post {
            if (released) return@post
            // 7001/7004/7006 都还能重试；7002/7003/7005/7007 视为模型/链路不可用。
            if (code == IAsrService.ERROR_PERMISSION ||
                code == IAsrService.ERROR_AUDIO ||
                code == IAsrService.ERROR_BUSY
            ) {
                if (state == State.LISTENING || state == State.FINALIZING) state = State.READY
            } else {
                state = State.ERROR
            }
            Log.w(TAG, "error code=$code")
            listener.onError(code, detail)
        }
    }

    override fun onDownloadProgress(done: Long, total: Long) {
        mainHandler.post { if (!released) listener.onDownloadProgress(done, total) }
    }

    // ------------------------------------------------------------ 内部

    /** 已 release 或绑定失败时不要再碰服务；绑定失败已在 connect() 内提示。 */
    private fun releaseGuard(): Boolean {
        if (released) return true
        return false
    }

    private fun setState(newState: State, detail: String?) {
        state = newState
        notifyState(newState, detail)
    }

    private fun notifyState(newState: State, detail: String?) {
        Log.i(TAG, "state=$newState detail=$detail")
        if (!released) listener.onStateChanged(newState, detail)
    }

    private fun mapState(state: Int): State = when (state) {
        IAsrService.STATE_MODEL_LOADING -> State.LOADING
        IAsrService.STATE_READY -> State.READY
        IAsrService.STATE_LISTENING -> State.LISTENING
        IAsrService.STATE_FINALIZING -> State.FINALIZING
        IAsrService.STATE_ERROR -> State.ERROR
        else -> State.IDLE
    }

    private companion object {
        const val TAG = "ErciVoice"
        const val SERVICE_PACKAGE = "com.erci.ime"
        const val SERVICE_CLASS = "com.erci.asr.AsrService"
    }
}
