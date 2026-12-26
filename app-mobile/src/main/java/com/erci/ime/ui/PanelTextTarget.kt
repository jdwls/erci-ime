package com.erci.ime.ui

/**
 * 面板内文本框的输入目标。
 *
 * IME 自身窗口里的 EditText 拿不到正常的 InputConnection（输入会被送给宿主应用），
 * 所以搜索剪贴板、输入常用语时先收起面板，由键盘把候选/字母/退格交给这个目标，
 * 回车完成后再把面板带回来。目标只持有面板自己持有的文本，不触碰宿主编辑器。
 */
interface PanelTextTarget {
    val label: String
    val tabIndex: Int

    fun append(text: String)

    fun deleteBackward()

    /** 输入结束：键盘侧恢复候选栏工具条并重新打开面板。 */
    fun finish()
}
