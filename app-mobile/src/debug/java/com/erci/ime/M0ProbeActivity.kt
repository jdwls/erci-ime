package com.erci.ime

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.erci.ime.voice.VoiceOverlayView

/**
 * 仅 debug 构建：提供普通输入框与密码框两个焦点，用于人工/自动化验证：
 *  - 普通框：键盘弹出、拼音上屏、工具条（全选/复制/粘贴/光标/按词删除）；
 *  - 多行框：只验证换行键确实提交换行，不用于单行输入测试；
 *  - 密码框：安全域下候选栏为空、工具条面板入口置灰。
 */
class M0ProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra("voice_preview", false)) {
            showVoicePreview()
            return
        }
        val voiceDirectPreview = intent.getBooleanExtra("voice_direct_preview", false)
        val normal = EditText(this).apply {
            hint = if (voiceDirectPreview) "语音直写调试：普通输入框" else "普通输入框"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            // M25：该调试宿主模拟搜索框，核对全屏手写底栏蓝键的“搜索”文案与真实 editor action。
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(24, 24, 24, 24)
        }
        val multiline = EditText(this).apply {
            hint = "多行输入框（换行验证）"
            isSingleLine = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            gravity = android.view.Gravity.TOP
            setPadding(24, 24, 24, 24)
        }
        val password = EditText(this).apply {
            hint = "密码框（安全域）"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(24, 24, 24, 24)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 96, 32, 32)
            addView(normal, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(
                multiline,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = 48
                },
            )
            addView(
                password,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = 48
                },
            )
        }
        setContentView(container)
        normal.requestFocus()
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        if (voiceDirectPreview) {
            // 仅 debug：用 Service 的真实语音回调下游（InputController.showVoicePartial / commitVoiceText）
            // 模拟两段识别预览与最终上屏，验证文字直接写入宿主 EditText；不启动 :asr、不录音、不代表真实识别。
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            handler.postDelayed({ ErciImeService.debugInstanceForTesting?.debugInjectVoicePartialForTesting("今天天气") }, 2500)
            handler.postDelayed({ ErciImeService.debugInstanceForTesting?.debugInjectVoicePartialForTesting("今天天气真好") }, 7000)
            handler.postDelayed({ ErciImeService.debugInstanceForTesting?.debugInjectVoiceFinalForTesting("今天天气真好") }, 13000)
        }
    }

    /**
     * 仅 debug：直接用真实的 VoiceOverlayView 画一遍“按住空格、正在聆听”的 UI，
     * 让没有可用语音模型/虚拟麦的模拟器也能核对面板版式与按钮。它不是实际识别结果，
     * 不启动 :asr、不录音；正式用户路径仍只有 Service 的语音回调能显示它。
     */
    private fun showVoicePreview() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.rgb(247, 248, 250))
        }
        val label = TextView(this).apply {
            text = "调试预览：语音聆听状态（非真实识别）"
            textSize = 13f
            setTextColor(android.graphics.Color.rgb(90, 100, 115))
            gravity = Gravity.CENTER
            setPadding(24, 64, 24, 0)
        }
        root.addView(label, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val overlay = VoiceOverlayView(this)
        overlay.onCancelRequested = { finish() }
        overlay.onTranslateRequested = { Toast.makeText(this, "预览：翻译需有真实识别字幕与已配置模型", Toast.LENGTH_SHORT).show() }
        overlay.onSearchRequested = { Toast.makeText(this, "预览：搜索需有真实识别字幕", Toast.LENGTH_SHORT).show() }
        overlay.showListening(releaseToStop = true)
        val sheetHeight = (276 * resources.displayMetrics.density + 0.5f).toInt()
        root.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, sheetHeight, Gravity.BOTTOM))
        setContentView(root)
    }
}
