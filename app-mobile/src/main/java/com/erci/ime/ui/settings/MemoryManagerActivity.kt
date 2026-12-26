package com.erci.ime.ui.settings

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.erci.ime.R
import com.erci.ime.memory.MemoryRecord
import com.erci.ime.memory.MemoryVault
import com.erci.ime.memory.UserWordStore

/** M18 本地记忆管理：掩码列表、重命名、逐条删除、清空；不显示明文密码，不导出/不上传。 */
class MemoryManagerActivity : Activity() {
    private val vault by lazy { MemoryVault(this) }
    private val words by lazy { UserWordStore(this) }
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d + 0.5f).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            setBackgroundColor(0xFFF7F7FA.toInt())
        }
        root.addView(TextView(this).apply {
            text = getString(R.string.memory_manager_title)
            textSize = 23f; setTextColor(0xFF15171A.toInt()); setPadding(0, dp(12), 0, dp(6))
        })
        root.addView(TextView(this).apply {
            text = getString(R.string.memory_manager_desc)
            textSize = 13f; setTextColor(0xFF656A73.toInt()); setPadding(0, 0, 0, dp(14))
        })
        val scroll = ScrollView(this)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val footer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        footer.addView(actionButton(getString(R.string.memory_clear_words)) {
            words.clear(); Toast.makeText(this, R.string.memory_done, Toast.LENGTH_SHORT).show(); render()
        }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        footer.addView(actionButton(getString(R.string.memory_clear_all)) { confirmClear() }, LinearLayout.LayoutParams(0, dp(48), 1f))
        root.addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(60)).apply { topMargin = dp(8) })
        setContentView(root)
        render()
    }

    override fun onResume() { super.onResume(); if (::list.isInitialized) render() }

    private fun render() {
        list.removeAllViews()
        val records = vault.load().reversed()
        list.addView(TextView(this).apply {
            text = getString(R.string.memory_learned_words, words.size()); textSize = 13f; setTextColor(0xFF656A73.toInt()); setPadding(0, 0, 0, dp(10))
        })
        if (records.isEmpty()) {
            list.addView(TextView(this).apply { text = getString(R.string.memory_empty); textSize = 15f; setTextColor(0xFF656A73.toInt()); setPadding(0, dp(18), 0, dp(18)) })
            return
        }
        for (r in records) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(10))
                background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = 14f * resources.displayMetrics.density; setColor(0xFFFFFFFF.toInt()); setStroke(dp(1), 0xFFE8E9ED.toInt()) }
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) }
            }
            val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            top.addView(TextView(this).apply { text = r.label + "  ·  " + MemoryVault.kindName(r.kind); textSize = 16f; setTextColor(0xFF15171A.toInt()) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            top.addView(Button(this).apply { text = getString(R.string.memory_edit); textSize = 13f; setOnClickListener { rename(r) } }, LinearLayout.LayoutParams(dp(64), dp(40)))
            top.addView(Button(this).apply { text = getString(R.string.memory_delete); textSize = 13f; setOnClickListener { vault.delete(r.id); render() } }, LinearLayout.LayoutParams(dp(64), dp(40)))
            card.addView(top)
            card.addView(TextView(this).apply { text = masked(r); textSize = 15f; setTextColor(0xFF484D57.toInt()); setPadding(0, dp(2), 0, dp(2)) })
            list.addView(card)
        }
    }

    private fun masked(r: MemoryRecord): String {
        val v = r.value
        return when (r.kind) {
            "password" -> "••••••••"
            "phone", "landline" -> "•••• " + v.takeLast(4)
            "id" -> v.take(3) + "••••••••••" + v.takeLast(2)
            else -> if (v.length <= 4) "••••" else v.take(2) + "••••" + v.takeLast(2)
        }
    }

    private fun rename(r: MemoryRecord) {
        val edit = EditText(this).apply { setText(r.label); setSelection(text.length); hint = getString(R.string.memory_label_hint) }
        AlertDialog.Builder(this).setTitle(R.string.memory_rename_title).setView(edit)
            .setPositiveButton(R.string.memory_save) { _, _ -> vault.rename(r.id, edit.text.toString().trim()); render() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun confirmClear() {
        AlertDialog.Builder(this).setTitle(R.string.memory_clear_all).setMessage(R.string.memory_clear_confirm)
            .setPositiveButton(R.string.memory_delete) { _, _ -> vault.clear(); render() }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun actionButton(label: String, click: () -> Unit): Button = Button(this).apply {
        text = label; textSize = 14f; setOnClickListener { click() }
    }
}
