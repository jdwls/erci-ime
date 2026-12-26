package com.erci.ime.ai

import android.content.Context
import com.erci.engine.ai.AiConfig

/**
 * 自定义语言模型的本地配置。独立于主题、触感设置；不上传、不记录、不在日志中输出密钥。
 * 说明：保存在应用私有 SharedPreferences 中，未额外加密。
 */
object AiSettings {
    const val DEFAULT_ENDPOINT = "https://api.openai.com/v1/chat/completions"
    const val UNCONFIGURED_LABEL = "未配置模型"
    private const val PREFS = "erci_ai_settings"
    private const val KEY_ENDPOINT = "endpoint"
    private const val KEY_MODEL = "model"
    private const val KEY_API_KEY = "api_key"

    fun load(context: Context): AiConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return AiConfig(
            endpoint = prefs.getString(KEY_ENDPOINT, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_ENDPOINT,
            model = prefs.getString(KEY_MODEL, "") ?: "",
            apiKey = prefs.getString(KEY_API_KEY, "") ?: "",
        )
    }

    fun save(context: Context, endpoint: String, model: String, apiKey: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ENDPOINT, endpoint.trim().ifEmpty { DEFAULT_ENDPOINT })
            .putString(KEY_MODEL, model.trim())
            .putString(KEY_API_KEY, apiKey.trim())
            .apply()
    }

    fun isConfigured(config: AiConfig): Boolean = config.model.isNotBlank() && config.endpoint.isNotBlank()
    fun displayName(config: AiConfig): String = config.model.trim().ifEmpty { UNCONFIGURED_LABEL }
}
