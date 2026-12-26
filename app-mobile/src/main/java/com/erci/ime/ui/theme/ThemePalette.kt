package com.erci.ime.ui.theme

/**
 * 用户可选的主题模式（持久化取值见 [key]）。
 *
 * M9「柔光玻璃」沿用三套主题与持久化 key。`glass* / ambient*` 描述整块键盘背后的
 * 半透明磨砂薄板与双色柔光；键帽、候选胶囊改用带透明度的中性白/暗叠层，
 * 不再用高对比描边和投影表现层级。不支持的设备直接叠在原有窗口之后仍可读。
 */
enum class ThemeMode(val key: String) {
    SYSTEM("system"),
    PAPER("paper"),
    NIGHT("night"),
    CELADON("celadon");

    companion object {
        /** 稳定 key 解析；未知/空值一律回到默认“跟随系统”。 */
        fun fromKey(key: String?): ThemeMode =
            entries.firstOrNull { it.key == key } ?: SYSTEM
    }
}

/**
 * 主题 token 全集。所有颜色集中在这里，各 View 只读 palette 字段。
 *
 * - `glass*` 是键盘根部的磨砂玻璃：顶/底渐变色可用半透明；`ambientWarm/ambientCool`
 *   是两团低饱和光晕；`glassSheen/glassEdge` 是上缘的柔光和极细高光。
 * - `key/functionKey/candidateItem/panelCard` 等带 alpha 的 token 会直接叠在下层之上，
 *   `*Bottom` 是下缘色，`*Stroke` 只是克制的边缘高光而非硬边框。
 * - `keyboardBg/panelBg` 等不透明底仅用于独立窗口（设置页）和无玻璃时的兼容底色。
 * - 纸墨：冷雾蓝白、透明乳白键帽、亮蓝主操作键。
 * - 夜墨：深墨蓝黑、烟灰半透明键帽、亮冷蓝主操作键。
 * - 青瓷：雾青底、微透白键帽、青绿主色。
 */
data class ThemePalette(
    val id: ThemeMode,
    val isDark: Boolean,

    // ---- 整块键盘的磨砂玻璃底
    val glassTop: Int,
    val glassBottom: Int,
    val ambientWarm: Int,
    val ambientCool: Int,
    val glassSheen: Int,
    val glassEdge: Int,

    // ---- 键盘
    val keyboardBg: Int,
    val key: Int,
    val keyBottom: Int,
    val keyStroke: Int,
    val keyPressed: Int,
    val functionKey: Int,
    val functionBottom: Int,
    val functionStroke: Int,
    val functionPressed: Int,
    /** 主操作键渐变的顶色；下缘色为 [enterBottom]。 */
    val enterBg: Int,
    val enterBottom: Int,
    val enterPressed: Int,
    val enterText: Int,
    val keyText: Int,
    val hintText: Int,

    // ---- 候选栏 / 顶部工具条
    val candidateBg: Int,
    /** 选中候选胶囊的顶色；下缘色为 [candidateItemBottom]。 */
    val candidateItem: Int,
    val candidateItemBottom: Int,
    val candidateItemStroke: Int,
    val candidateText: Int,
    val candidateSecondary: Int,
    val candidatePressed: Int,

    // ---- accent 系 token
    val accent: Int,
    val accentText: Int,
    val accentBright: Int,
    val wave: Int,

    // ---- 面板 / 设置 / 剪贴板 / 表情
    val panelBg: Int,
    val panelHeader: Int,
    val panelCard: Int,
    val panelCardBottom: Int,
    val panelCardStroke: Int,
    val panelText: Int,
    val panelSecondary: Int,
    val panelPressed: Int,
    val panelDivider: Int,
    val pinnedBg: Int,
    val tabSelectedBg: Int,
    val tabSelectedText: Int,

    // ---- 语音浮层
    val voiceCard: Int,
    val voiceStroke: Int,
    val voiceText: Int,
    val voiceHint: Int,
    val voiceWaveActive: Int,
    val voiceWaveIdle: Int,
    val voiceActionText: Int,
    val voiceActionBg: Int,

    // ---- 语义色
    val danger: Int,
    val warning: Int,
    val success: Int,
    val info: Int,

    // ---- 设置页按钮与系统栏
    val primaryButtonBg: Int,
    val primaryButtonText: Int,
    val statusBar: Int,
    val navigationBar: Int,
) {
    companion object {
        /** 纸墨：冷雾蓝白，乳白半透明键帽 + 双色柔光。 */
        val Paper: ThemePalette = ThemePalette(
            id = ThemeMode.PAPER,
            isDark = false,
            glassTop = 0xCCF2F5FB.toInt(),
            glassBottom = 0xE0E7ECF4.toInt(),
            ambientWarm = 0x2EFFB399.toInt(),
            ambientCool = 0x263E8DFF.toInt(),
            glassSheen = 0x70FFFFFF.toInt(),
            glassEdge = 0xA6FFFFFF.toInt(),
            keyboardBg = 0xFFE7ECF4.toInt(),
            key = 0xCCFFFFFF.toInt(),
            keyBottom = 0x9EFFFFFF.toInt(),
            keyStroke = 0x8CFFFFFF.toInt(),
            keyPressed = 0x26203350.toInt(),
            functionKey = 0x66D8E2F0.toInt(),
            functionBottom = 0x52C8D5E6.toInt(),
            functionStroke = 0x52FFFFFF.toInt(),
            functionPressed = 0x2E203350.toInt(),
            enterBg = 0xFF228BFF.toInt(),
            enterBottom = 0xFF0F70F2.toInt(),
            enterPressed = 0xFF0A5FD5.toInt(),
            enterText = 0xFFFFFFFF.toInt(),
            keyText = 0xFF142033.toInt(),
            hintText = 0xFF5C687A.toInt(),
            candidateBg = 0x00000000,
            candidateItem = 0xCCFFFFFF.toInt(),
            candidateItemBottom = 0x99FFFFFF.toInt(),
            candidateItemStroke = 0xB8FFFFFF.toInt(),
            candidateText = 0xFF17243A.toInt(),
            candidateSecondary = 0xFF556579.toInt(),
            candidatePressed = 0x1F203350.toInt(),
            accent = 0xFF0A74E8.toInt(),
            accentText = 0xFF0066D6.toInt(),
            accentBright = 0xFF3D9BFF.toInt(),
            wave = 0xFF0A74E8.toInt(),
            panelBg = 0xFFE8EEF6.toInt(),
            panelHeader = 0xFFE9EEF7.toInt(),
            panelCard = 0xCCFFFFFF.toInt(),
            panelCardBottom = 0x99FFFFFF.toInt(),
            panelCardStroke = 0x99FFFFFF.toInt(),
            panelText = 0xFF142033.toInt(),
            panelSecondary = 0xFF556478.toInt(),
            panelPressed = 0x1F203350.toInt(),
            panelDivider = 0x1F203350.toInt(),
            pinnedBg = 0xFFD9E8FF.toInt(),
            tabSelectedBg = 0xCCFFFFFF.toInt(),
            tabSelectedText = 0xFF142033.toInt(),
            voiceCard = 0xFFF8FAFD.toInt(),
            voiceStroke = 0x99FFFFFF.toInt(),
            voiceText = 0xFF142033.toInt(),
            voiceHint = 0xFF556478.toInt(),
            voiceWaveActive = 0xFF0A74E8.toInt(),
            voiceWaveIdle = 0xFFB4BFCC.toInt(),
            voiceActionText = 0xFFC0261B.toInt(),
            voiceActionBg = 0xFFFDECEA.toInt(),
            danger = 0xFFC0261B.toInt(),
            warning = 0xFF995B00.toInt(),
            success = 0xFF1F7A4D.toInt(),
            info = 0xFF0062C4.toInt(),
            primaryButtonBg = 0xFF0A74E8.toInt(),
            primaryButtonText = 0xFFFFFFFF.toInt(),
            statusBar = 0xFFE7ECF4.toInt(),
            navigationBar = 0xFFE4EAF2.toInt(),
        )

        /** 夜墨：深墨蓝黑上叠烟灰半透明键帽，亮冷蓝作唯一强锚点。 */
        val Night: ThemePalette = ThemePalette(
            id = ThemeMode.NIGHT,
            isDark = true,
            glassTop = 0xE01A1C25.toInt(),
            glassBottom = 0xEB0D0E13.toInt(),
            ambientWarm = 0x38E362A6.toInt(),
            ambientCool = 0x30388FFF.toInt(),
            glassSheen = 0x18FFFFFF.toInt(),
            glassEdge = 0x30FFFFFF.toInt(),
            keyboardBg = 0xFF0E1016.toInt(),
            key = 0x2BFFFFFF.toInt(),
            keyBottom = 0x1AFFFFFF.toInt(),
            keyStroke = 0x14FFFFFF.toInt(),
            keyPressed = 0x40FFFFFF.toInt(),
            functionKey = 0x16FFFFFF.toInt(),
            functionBottom = 0x0DFFFFFF.toInt(),
            functionStroke = 0x0DFFFFFF.toInt(),
            functionPressed = 0x33FFFFFF.toInt(),
            enterBg = 0xFF1D8CFF.toInt(),
            enterBottom = 0xFF0B6EF2.toInt(),
            enterPressed = 0xFF075DCB.toInt(),
            enterText = 0xFFFFFFFF.toInt(),
            keyText = 0xFFF8FAFD.toInt(),
            hintText = 0x99D4DBE8.toInt(),
            candidateBg = 0x00000000,
            candidateItem = 0x24FFFFFF.toInt(),
            candidateItemBottom = 0x15FFFFFF.toInt(),
            candidateItemStroke = 0x2EFFFFFF.toInt(),
            candidateText = 0xFFF7F9FD.toInt(),
            candidateSecondary = 0xC0CBD3DF.toInt(),
            candidatePressed = 0x2EFFFFFF.toInt(),
            accent = 0xFF61ADFF.toInt(),
            accentText = 0xFF7CC2FF.toInt(),
            accentBright = 0xFF93D0FF.toInt(),
            wave = 0xFF61ADFF.toInt(),
            panelBg = 0xFF12151C.toInt(),
            panelHeader = 0xFF171B24.toInt(),
            panelCard = 0x26FFFFFF.toInt(),
            panelCardBottom = 0x1AFFFFFF.toInt(),
            panelCardStroke = 0x1CFFFFFF.toInt(),
            panelText = 0xFFF5F7FB.toInt(),
            panelSecondary = 0xFFB4C0CF.toInt(),
            panelPressed = 0x33FFFFFF.toInt(),
            panelDivider = 0x14FFFFFF.toInt(),
            pinnedBg = 0x33328CFF.toInt(),
            tabSelectedBg = 0x33FFFFFF.toInt(),
            tabSelectedText = 0xFFFFFFFF.toInt(),
            voiceCard = 0xFF1B1E26.toInt(),
            voiceStroke = 0x26FFFFFF.toInt(),
            voiceText = 0xFFF5F7FB.toInt(),
            voiceHint = 0xFFB4C0CF.toInt(),
            voiceWaveActive = 0xFF61ADFF.toInt(),
            voiceWaveIdle = 0xFF778294.toInt(),
            voiceActionText = 0xFFFF9A8F.toInt(),
            voiceActionBg = 0x3DD95858.toInt(),
            danger = 0xFFFF8B82.toInt(),
            warning = 0xFFF4B860.toInt(),
            success = 0xFF61D095.toInt(),
            info = 0xFF79C8FF.toInt(),
            primaryButtonBg = 0xFF2F8FFF.toInt(),
            primaryButtonText = 0xFFFFFFFF.toInt(),
            statusBar = 0xFF0E1016.toInt(),
            navigationBar = 0xFF0F1117.toInt(),
        )

        /** 青瓷：雾青玻璃与微透白键帽，柔光偏暖桃与青绿，主色沉静但不发灰。 */
        val Celadon: ThemePalette = Paper.copy(
            id = ThemeMode.CELADON,
            glassTop = 0xC7E4F0EB.toInt(),
            glassBottom = 0xDEDCEBE4.toInt(),
            ambientWarm = 0x2AFFB48A.toInt(),
            ambientCool = 0x2840C6B6.toInt(),
            keyboardBg = 0xFFE2EEE9.toInt(),
            key = 0xC8FFFFFF.toInt(),
            keyBottom = 0x99FFFFFF.toInt(),
            keyStroke = 0x99FFFFFF.toInt(),
            keyPressed = 0x26113B36.toInt(),
            functionKey = 0x66C0DCD5.toInt(),
            functionBottom = 0x59B1D1C8.toInt(),
            functionStroke = 0x52FFFFFF.toInt(),
            functionPressed = 0x2E113B36.toInt(),
            enterBg = 0xFF12ABA2.toInt(),
            enterBottom = 0xFF07847C.toInt(),
            enterPressed = 0xFF066F69.toInt(),
            keyText = 0xFF112C28.toInt(),
            hintText = 0xFF5E7771.toInt(),
            candidateItem = 0xCCFFFFFF.toInt(),
            candidateItemBottom = 0x99FFFFFF.toInt(),
            candidateItemStroke = 0xB8FFFFFF.toInt(),
            candidateText = 0xFF162D29.toInt(),
            candidateSecondary = 0xFF4C6862.toInt(),
            candidatePressed = 0x1F113B36.toInt(),
            accent = 0xFF0C9086.toInt(),
            accentText = 0xFF08756C.toInt(),
            accentBright = 0xFF42C7BB.toInt(),
            wave = 0xFF0C9086.toInt(),
            panelBg = 0xFFE3EFEB.toInt(),
            panelHeader = 0xFFE5F0EC.toInt(),
            panelCard = 0xCCFFFFFF.toInt(),
            panelCardBottom = 0x99FFFFFF.toInt(),
            panelCardStroke = 0x99FFFFFF.toInt(),
            panelText = 0xFF112825.toInt(),
            panelSecondary = 0xFF4C6862.toInt(),
            panelPressed = 0x1F113B36.toInt(),
            panelDivider = 0x1F113B36.toInt(),
            pinnedBg = 0xFFD6ECE6.toInt(),
            tabSelectedBg = 0xCCFFFFFF.toInt(),
            tabSelectedText = 0xFF112825.toInt(),
            voiceCard = 0xFFF5FAF8.toInt(),
            voiceStroke = 0x99FFFFFF.toInt(),
            voiceText = 0xFF112825.toInt(),
            voiceHint = 0xFF4C6862.toInt(),
            voiceWaveActive = 0xFF0C9086.toInt(),
            voiceWaveIdle = 0xFFAAC3BC.toInt(),
            info = 0xFF08756C.toInt(),
            primaryButtonBg = 0xFF0C9086.toInt(),
            statusBar = 0xFFE2EEE9.toInt(),
            navigationBar = 0xFFDFEAE5.toInt(),
        )
    }
}
