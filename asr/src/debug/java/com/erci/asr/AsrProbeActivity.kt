package com.erci.asr

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 调试用 Probe（仅 debug 变体，见 asr/src/debug/AndroidManifest.xml）。
 *
 * 1) WAV 解码：`adb shell am start -n com.erci.ime/com.erci.asr.AsrProbeActivity --es wav /path/zh.wav`
 *    直接 new 本地 [AsrEngine]（不绑定服务）整段解码，文本写 TextView + logcat（tag AsrProbe）。
 * 2) 状态机：绑定 [AsrService]，按按钮走 start/stop/cancel/release，校验 LISTENING→READY 与错误码。
 *
 * 仅调试构建存在；release 不含本 Activity。识别文本只在此处落 logcat，服务端不打印（C9）。
 */
class AsrProbeActivity : Activity() {

    private lateinit var output: TextView
    private var service: IAsrService? = null
    private var bound = false
    private var startAtMs = 0L

    private val callback = object : IAsrCallback.Stub() {
        override fun onState(state: Int, detail: String?) {
            appendLine("onState " + stateName(state) + " (" + detail + ")")
        }

        override fun onPartial(text: String?) = Unit

        override fun onFinal(text: String?) {
            appendLine("onFinal: " + text)
            Log.i(TAG, "onFinal: " + text)
        }

        override fun onError(code: Int, detail: String?) {
            appendLine("onError " + code + " (" + detail + ")")
        }

        override fun onDownloadProgress(done: Long, total: Long) {
            appendLine("download " + done + "/" + total)
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = IAsrService.Stub.asInterface(binder)
            bound = true
            appendLine("service connected state=" + stateName(safeState()))
            buttonsReady(true)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
            appendLine("service disconnected")
            buttonsReady(false)
        }
    }

    private var startButton: Button? = null
    private var stopButton: Button? = null
    private var cancelButton: Button? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        val title = TextView(this).apply {
            text = "ASR Probe（debug）"
            textSize = 20f
        }
        root.addView(title)

        val scroll = ScrollView(this)
        output = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.parseColor("#F6F3EC"))
            gravity = Gravity.START
            setPadding(16, 16, 16, 16)
        }
        scroll.addView(
            output,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        root.addView(
            scroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f),
        )

        root.addView(button("绑定服务") { bindService() })
        startButton = button("startListening") {
            val s = service
            if (s == null) {
                appendLine("未绑定服务")
            } else {
                startAtMs = SystemClock.elapsedRealtime()
                s.startListening(callback)
                // 4s 后自动 stop，覆盖 LISTENING→FINALIZING→READY。
                output.postDelayed({ service?.stopListening(); appendLine("auto stopListening") }, 4000)
            }
        }
        stopButton = button("stopListening") { service?.stopListening() }
        cancelButton = button("cancel") { service?.cancel() }
        root.addView(startButton)
        root.addView(stopButton)
        root.addView(cancelButton)
        root.addView(
            button("release") {
                service?.release()
            },
        )
        root.addView(
            button("getState") {
                appendLine("getState=" + stateName(safeState()))
            },
        )

        buttonsReady(false)
        setContentView(root)

        val wav = intent?.getStringExtra(EXTRA_WAV)
        if (wav != null && wav.isNotEmpty()) {
            decodeWav(wav)
        }
    }

    override fun onDestroy() {
        if (bound) {
            try {
                unbindService(connection)
            } catch (_: Throwable) {
            }
            bound = false
        }
        service = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- WAV 解码（不绑定服务）

    private fun decodeWav(path: String) {
        appendLine("wav=" + path)
        Thread {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val engine = AsrEngine.create(this) { done, total ->
                    runOnUiThread { appendLine("download " + done + "/" + total) }
                }
                val wave = com.k2fsa.sherpa.onnx.WaveReader.readWave(path)
                if (wave.sampleRate != AsrConfig.SAMPLE_RATE) {
                    runOnUiThread { appendLine("wav sampleRate=" + wave.sampleRate + " 需 16000") }
                    engine.release()
                    return@Thread
                }
                val text = engine.decode(wave.samples)
                engine.release()
                Log.i(TAG, text)
                runOnUiThread {
                    appendLine("cost=" + (SystemClock.elapsedRealtime() - t0) + "ms")
                    appendLine("RESULT: " + text)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "decodeWav failed: " + t.javaClass.simpleName)
                runOnUiThread { appendLine("decodeWav 失败: " + t.javaClass.simpleName + " / " + t.message) }
            }
        }.start()
    }

    // ---------------------------------------------------------------- 服务绑定（同进程绑定）

    private fun bindService() {
        if (bound) {
            appendLine("已绑定")
            return
        }
        val intent = Intent(this, AsrService::class.java)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
        appendLine("bindService ...")
    }

    private fun safeState(): Int = try {
        service?.getState() ?: IAsrService.STATE_IDLE
    } catch (t: Throwable) {
        Log.w(TAG, "getState: " + t.javaClass.simpleName)
        IAsrService.STATE_ERROR
    }

    private fun buttonsReady(ready: Boolean) {
        startButton?.isEnabled = ready
        stopButton?.isEnabled = ready
        cancelButton?.isEnabled = ready
    }

    private fun button(label: String, action: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { action() }
        }

    private fun appendLine(line: String) {
        runOnUiThread {
            output.append(line + "\n")
            Log.i(TAG, line)
        }
    }

    private companion object {
        const val TAG = "AsrProbe"
        const val EXTRA_WAV = "wav"

        fun stateName(state: Int): String = when (state) {
            IAsrService.STATE_IDLE -> "IDLE(0)"
            IAsrService.STATE_MODEL_LOADING -> "MODEL_LOADING(1)"
            IAsrService.STATE_READY -> "READY(2)"
            IAsrService.STATE_LISTENING -> "LISTENING(3)"
            IAsrService.STATE_FINALIZING -> "FINALIZING(4)"
            IAsrService.STATE_ERROR -> "ERROR(5)"
            else -> "UNKNOWN(" + state + ")"
        }
    }
}
