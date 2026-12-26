package com.erci.ime.ui

import com.erci.ime.R

/** 键盘可打开的面板类型（M6 起含符号、工具、编辑工具；M12 数字独立为 NUMBERS；M13 增独立手写与工具编辑）。 */
enum class PanelKind { EMOJI, CLIPBOARD, SYMBOLS, NUMBERS, TOOLS, EDIT, HANDWRITING_HALF, HANDWRITING_FULL, TOOL_EDIT, KEYBOARD_PICKER }

/**
 * M14：编辑动作契约与宿主回调。实际界面已从横向滚动小胶囊改为讯飞风格的大按钮面板
 * （见 [EditPanelView]）；这里只保留动作枚举和监听器，避免触碰 InputController 的编辑语义。
 */
class EditToolbar private constructor() {

    /** 工具面板上的全部真实编辑动作；顺序不代表界面排列（界面按大按钮分组呈现）。 */
    enum class Action(val labelRes: Int) {
        DELETE_WORD(R.string.toolbar_delete_word),
        DELETE_CHAR(R.string.toolbar_delete_char),
        UNDO(R.string.toolbar_undo),
        COPY(R.string.toolbar_copy),
        PASTE(R.string.toolbar_paste),
        SELECT_ALL(R.string.toolbar_select_all),
        CUT(R.string.toolbar_cut),
        CURSOR_LEFT(R.string.toolbar_cursor_left),
        CURSOR_RIGHT(R.string.toolbar_cursor_right),
        EMOJI(R.string.toolbar_emoji),
        CLIPBOARD(R.string.toolbar_clipboard),
    }

    /** 宿主回调：只负责把动作交给 InputController，本界面不持有 InputConnection。 */
    interface Listener {
        fun onDeleteWord()
        fun onDeleteChar()
        fun onUndo()
        fun onCopy()
        fun onPaste()
        fun onSelectAll()
        fun onCut()
        fun onMoveCursor(delta: Int)
        fun onOpenPanel(kind: PanelKind)
    }
}
