package com.erci.ime.handwriting

/** 手写画布坐标系里的一个采样点（像素）；归一化在识别器内完成，不依赖屏幕密度。 */
data class InkPoint(val x: Float, val y: Float)

/** 一次落笔到抬笔的连续轨迹。多个 [HandwritingStroke] 组成一个字。 */
data class HandwritingStroke(val points: List<InkPoint>)
