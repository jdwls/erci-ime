package com.erci.engine

import java.util.Locale

/**
 * 本地语音词典条目。canonical 是最终要保留的写法；aliases 是用户明确登记的误识别写法。
 * autoHomophone 默认关闭，只有置顶且明确开启的条目才允许无声调同音字等长替换。
 */
data class VoiceLexiconEntry(
    val id: String,
    val canonical: String,
    val aliases: List<String> = emptyList(),
    val reading: String? = null,
    val category: String = "other",
    val weight: Int = 3,
    val autoHomophone: Boolean = false,
    val enabled: Boolean = true,
    val lastUsedAt: Long = 0L,
)

data class LexiconChange(
    val start: Int,
    val end: Int,
    val observed: String,
    val replacement: String,
    val entryId: String,
    val rule: String,
)

data class LexiconCorrectionResult(
    val raw: String,
    val text: String,
    val changes: List<LexiconChange>,
    /** 命中数超过单句保护上限时整句不改，保留声学原文。 */
    val blockedByEditBudget: Boolean = false,
)

/**
 * TinyASR + 本地词典的确定性纠错器，不含任何生成式模型。
 * 1) 显式 alias：最长匹配优先，一次扫描不重叠；2) 可选高置信等长同音：仅置顶(auto)条目且逐字存在合法相同读音。
 * 不处理数字/英文/符号编辑距离，不做同义扩写。词典正文只在内存使用，不写日志。
 */
class VoiceLexiconCorrector(entries: List<VoiceLexiconEntry>) {
    private data class AutoEntry(val canonical: String, val entryId: String, val explicit: List<String>?)

    private val aliases: List<Pair<String, VoiceLexiconEntry>> = entries.asSequence()
        .filter { it.enabled && !it.canonical.isBlank() }
        .flatMap { entry -> entry.aliases.asSequence().filter { it.isNotBlank() && it != entry.canonical }.map { it to entry } }
        .distinctBy { it.first }
        .sortedByDescending { it.first.length }
        .toList()

    private val auto: List<AutoEntry> = entries.asSequence()
        .filter { it.enabled && it.autoHomophone && it.weight >= 5 && it.canonical.codePointCount(0, it.canonical.length) >= 2 }
        .map { entry ->
            val explicit = HanziReadings.normalizedExplicitReading(entry.reading)
            AutoEntry(entry.canonical, entry.id, explicit.takeIf { it.size == entry.canonical.length })
        }
        .sortedByDescending { it.canonical.length }
        .toList()

    private val protectedOutputs: Set<String> = entries.asSequence().filter { it.enabled }.map { it.canonical }.toSet()

    /** 纯预览路径只允许用户显式登记的别名（最高权重>=4），不做同音猜测，减少字幕闪烁。 */
    fun correctPreview(raw: String): LexiconCorrectionResult = correct(raw, allowHomophone = false, minAliasWeight = 4)

    fun correctFinal(raw: String): LexiconCorrectionResult = correct(raw, allowHomophone = true, minAliasWeight = 1)

    private fun correct(raw: String, allowHomophone: Boolean, minAliasWeight: Int): LexiconCorrectionResult {
        if (raw.isEmpty() || (aliases.isEmpty() && auto.isEmpty())) return LexiconCorrectionResult(raw, raw, emptyList())
        val changes = ArrayList<LexiconChange>()
        var index = 0
        while (index < raw.length) {
            val alias = aliases.firstOrNull { (observed, entry) -> entry.weight >= minAliasWeight && raw.startsWith(observed, index) && safeBoundary(raw, index, observed) }
            if (alias != null) {
                val (observed, entry) = alias
                changes += LexiconChange(index, index + observed.length, observed, entry.canonical, entry.id, "alias")
                index += observed.length
                continue
            }
            if (allowHomophone) {
                val matched = auto.firstOrNull { candidate ->
                    val end = index + candidate.canonical.length
                    end <= raw.length && isHanSpan(candidate.canonical) && isHanSpan(raw.substring(index, end)) &&
                        raw.substring(index, end) != candidate.canonical &&
                        raw.substring(index, end) !in protectedOutputs &&
                        raw.substring(index, end) !in COMMON_PROTECTED &&
                        sharesEveryReading(raw.substring(index, end), candidate)
                }
                if (matched != null) {
                    val observed = raw.substring(index, index + matched.canonical.length)
                    changes += LexiconChange(index, index + observed.length, observed, matched.canonical, matched.entryId, "homophone")
                    index += observed.length
                    continue
                }
            }
            index += 1
        }
        if (changes.isEmpty()) return LexiconCorrectionResult(raw, raw, emptyList())
        val hanCount = raw.count { it in '\u3400'..'\u9fff' || it in '\uf900'..'\ufaff' }
        // 显式别名是用户明确登记的替换，始终可信；预算只保护可选的同音猜测，至少容许一个常见三字姓名。
        val changed = changes.filter { it.rule == "homophone" }.sumOf { maxOf(it.observed.length, it.replacement.length) }
        val budget = maxOf(3, minOf(8, Math.ceil(hanCount * 0.2).toInt()))
        if (changed > budget) return LexiconCorrectionResult(raw, raw, emptyList(), blockedByEditBudget = true)
        val out = StringBuilder(raw.length)
        var cursor = 0
        for (change in changes) {
            out.append(raw, cursor, change.start)
            out.append(change.replacement)
            cursor = change.end
        }
        out.append(raw, cursor, raw.length)
        return LexiconCorrectionResult(raw, out.toString(), changes)
    }

    private fun safeBoundary(raw: String, start: Int, observed: String): Boolean {
        val end = start + observed.length
        // 别名若以字母数字开头/结尾，不能切进另一个英文数字 token 的中间。
        fun asciiWord(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'
        if (asciiWord(observed.first())) {
            if (start > 0 && asciiWord(raw[start - 1])) return false
            if (end < raw.length && asciiWord(raw[end])) return false
        }
        return true
    }

    private fun isHanSpan(text: String): Boolean = text.isNotEmpty() && text.all { it in '\u3400'..'\u9fff' || it in '\uf900'..'\ufaff' }

    private fun sharesEveryReading(observed: String, candidate: AutoEntry): Boolean {
        if (observed.length != candidate.canonical.length) return false
        val explicit = candidate.explicit
        for (i in observed.indices) {
            val observedOptions = HanziReadings.of(observed[i])
            if (observedOptions.isEmpty()) return false
            val canonicalOptions = if (explicit != null && explicit.size == candidate.canonical.length) listOf(explicit[i]) else HanziReadings.of(candidate.canonical[i])
            if (canonicalOptions.isEmpty() || observedOptions.none { it in canonicalOptions }) return false
        }
        return true
    }

    companion object {
        // 自动同音只对置顶且显式开启的条目生效；这些常见词保守保护，避免把原本正确的通用表达改成人名。
        // 未覆盖的通用词仍可能碰巧同音，因此默认关闭 autoHomophone；用户置顶开启即表示接受该条目的同音风险。
        private val COMMON_PROTECTED: Set<String> = setOf(
            "时间", "时候", "事件", "世界", "实际", "实践", "身边", "输入", "输出", "数据", "处理", "里面", "理由",
            "权力", "权利", "全部", "全部", "计划", "计算", "机关", "机会", "会议", "会员", "公司", "公式", "名字", "明天",
            "现在", "先生", "先手", "线路", "线上", "银行", "因为", "应用", "硬件", "软件", "文件", "文本", "语音", "语言",
            "智能", "只能", "知识", "直到", "知道", "频道", "品牌", "评价", "平常", "平台", "天气", "添加", "条件", "条款",
        )
    }
}
