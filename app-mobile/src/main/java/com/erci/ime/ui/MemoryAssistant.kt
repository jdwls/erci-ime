package com.erci.ime.ui

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.erci.ime.memory.MemoryRecord
import com.erci.ime.memory.MemoryVault
import com.erci.ime.ui.settings.MemoryManagerActivity

/**
 * M18 本地记忆助手：观察宿主输入框的选区变化→自动识别/保存高置信号码与字段 → 顶部记忆条 → 显式点选填充。
 * 仅在内存中短暂处理明文；不写日志、不联网。密码/账号提示出现在密码/账号字段；普通文本框输入关键词可检索。
 */
class MemoryAssistant(
    private val context: Context,
    private val bar: MemoryBar,
    private val connection: () -> InputConnection?,
    private val onFill: (value: String, replaceBefore: Int, password: Boolean) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val vault = MemoryVault(context)
    private val phone = Regex("^1[3-9]\\d{9}$")
    private val landline = Regex("^0\\d{2,3}-?\\d{7,8}$")
    private val id = Regex("^\\d{17}[0-9Xx]$")
    private val email = Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")
    private var editorInfo: EditorInfo? = null
    private var autoId: String? = null
    private var passwordField = false
    private var dismissed = false
    private var showingFieldFill = false
    private var replaceLenForPick = 0
    private var pendingText = ""
    private val run = Runnable { inspect() }

    init {
        bar.onDismiss = { dismissed = true }
        bar.onEdit = {
            dismissTimer()
            context.startActivity(Intent(context, MemoryManagerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        bar.onPick = { record ->
            val len = replaceLenForPick
            bar.visibility = android.view.View.GONE
            dismissTimer()
            onFill(record.value, len, record.kind == "password" || passwordField)
        }
    }

    fun onStartInput(info: EditorInfo?) {
        dismissTimer()
        editorInfo = info
        autoId = null
        dismissed = false
        pendingText = ""
        bar.visibility = android.view.View.GONE
        val i = info?.inputType ?: return
        passwordField = isPassword(i)
        schedule(secureAccount(i))
    }

    fun onHostChanged() {
        dismissed = false
        schedule(false)
    }

    fun onFinish() {
        dismissTimer()
        bar.visibility = android.view.View.GONE
        editorInfo = null
        autoId = null
        pendingText = ""
    }

    private fun schedule(fieldSuggestionSoon: Boolean) {
        dismissTimer()
        if (dismissed) return
        val info = editorInfo ?: return
        passwordField = isPassword(info.inputType)
        val account = hintOf(info).contains("账号") || hintOf(info).contains("账户") || hintOf(info).contains("帐号") || hintOf(info).contains("用户") || hintOf(info).contains("邮箱")
        val delay = when {
            passwordField -> 1100L
            account -> 700L
            fieldSuggestionSoon -> 350L
            else -> 600L
        }
        handler.postDelayed(run, delay)
    }

    private fun dismissTimer() { handler.removeCallbacks(run) }

    private fun inspect() {
        if (dismissed) return
        val info = editorInfo ?: return
        val ic = connection() ?: return
        val before = try { ic.getTextBeforeCursor(160, 0)?.toString() } catch (_: Throwable) { null } ?: return
        pendingText = before
        if (before.isBlank()) {
            if (passwordField) showSavedCandidates(0)
            else if (hintOf(info).isAccountHint()) showSavedCandidates(0)
            else hide()
            return
        }
        val trimmed = before.trimEnd()
        val hint = hintOf(info)
        // 密码字段：等待输入暂歇后自动保存；同一会话内继续输入只更新同一条，避免为每个中间态建记录。
        if (passwordField) {
            val value = trimmed.takeLast(128)
            if (value.length in 4..128) {
                val rec = vault.upsert("password", MemoryVault.kindName("password"), value, reuseId = autoId)
                if (rec != null) {
                    autoId = rec.id
                    bar.showSaved(rec)
                    return
                }
            }
            showSavedCandidates(trimmed.length)
            return
        }
        val token = trailingToken(trimmed)
        val kind = when {
            phone.matches(token) -> "phone"
            landline.matches(token) -> "landline"
            id.matches(token) -> "id"
            email.matches(token) && token == trimmed -> "account"
            hint.isAccountHint() && token == trimmed && token.length in 3..64 -> "account"
            else -> null
        }
        if (kind != null) {
            val rec = vault.upsert(kind, MemoryVault.kindName(kind), token, reuseId = autoId)
            if (rec != null) {
                autoId = rec.id
                bar.showSaved(rec)
                return
            }
        }
        if (hint.isPasswordHint()) {
            showSavedCandidates(trimmed.length)
            return
        }
        val query = token.takeLast(12)
        if (query.length >= 2) {
            val all = vault.load()
            // M38：高置信号码/账号既可按标签关键词，也可输入号码中连续片段（如 17342）直接唤起完整记录。
            // 前缀匹配优先，其次后缀/中间；密码永不参与数值片段回忆。
            val matches = all.filter { matches(it, query) }.sortedWith(compareByDescending<MemoryRecord> { matchScore(it, query) }.thenByDescending { it.id }).take(3)
            if (matches.isNotEmpty()) {
                showingFieldFill = false
                replaceLenForPick = matchedQueryLength(matches.first(), query)
                bar.showMatches(matches)
                return
            }
        }
        if (hint.isAccountHint() || hint.isPasswordHint()) showSavedCandidates(trimmed.length) else hide()
    }

    private fun showSavedCandidates(replaceWholeLen: Int) {
        val all = vault.load().filter { it.kind == "account" || it.kind == "password" }.takeLast(3).reversed()
        if (all.isEmpty()) { hide(); return }
        showingFieldFill = true
        replaceLenForPick = replaceWholeLen
        bar.showMatches(all)
    }

    private fun hide() { bar.visibility = android.view.View.GONE }

    private fun matches(r: MemoryRecord, q: String): Boolean {
        val label = r.label
        if (label.length >= 2 && (q.endsWith(label) || label.endsWith(q))) return true
        if (MemoryVault.kindName(r.kind).let { it != label && it.length >= 2 && (q.endsWith(it) || it.endsWith(q)) }) return true
        return numericMatch(r, q)
    }

    private fun numericMatch(r: MemoryRecord, q: String): Boolean {
        if (r.kind == "password" || r.kind !in RECALLABLE_DIGIT_KINDS) return false
        if (q.length !in 3..32 || !q.all { it.isDigit() }) return false
        val value = r.value.filter { it.isDigit() }
        return value.length >= q.length && value.contains(q)
    }

    private fun matchScore(r: MemoryRecord, q: String): Int {
        if (!numericMatch(r, q)) return if (q.endsWith(r.label) && r.label.length >= 2) 10 else 1
        val value = r.value.filter { it.isDigit() }
        return when {
            value.startsWith(q) -> 100 + q.length
            value.endsWith(q) -> 60 + q.length
            else -> 30 + q.length
        }
    }

    /** 关键词后缀替换关键词本身；数值片段回忆替换整个已输入数字串，随后上屏完整记忆值。 */
    private fun matchedQueryLength(r: MemoryRecord, q: String): Int {
        if (numericMatch(r, q)) return q.length
        val labels = listOf(r.label, MemoryVault.kindName(r.kind)).filter { it.length >= 2 }
        var best = q.length
        for (l in labels) if (q.endsWith(l)) best = maxOf(best, l.length)
        return minOf(best, q.length)
    }

    private fun trailingToken(text: String): String {
        var end = text.length
        while (end > 0 && text[end - 1].isWhitespace()) end--
        if (end == 0) return ""
        val ch = text[end - 1]
        var start = end - 1
        if (ch.isDigit() || ch in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ_@.-") {
            while (start > 0 && (text[start - 1].isDigit() || text[start - 1] in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ_@.-")) start--
        } else if (ch in '\u4e00'..'\u9fff') {
            while (start > 0 && text[start - 1] in '\u4e00'..'\u9fff') start--
        } else return ch.toString()
        return text.substring(start, end)
    }

    private fun hintOf(info: EditorInfo): String = info.hintText?.toString()?.lowercase() ?: ""
    private fun String.isAccountHint(): Boolean = contains("账号") || contains("帐号") || contains("账户") || contains("用户名") || contains("邮箱") || contains("account") || contains("user") || contains("email")
    private fun String.isPasswordHint(): Boolean = contains("密码") || contains("口令") || contains("password")
    private fun secureAccount(type: Int): Boolean = isPassword(type)
    private companion object {
        val RECALLABLE_DIGIT_KINDS = setOf("phone", "landline", "id", "account")
    }

    private fun isPassword(type: Int): Boolean {
        val cls = type and InputType.TYPE_MASK_CLASS
        val variation = type and InputType.TYPE_MASK_VARIATION
        return cls == InputType.TYPE_CLASS_TEXT && (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
    }
}
