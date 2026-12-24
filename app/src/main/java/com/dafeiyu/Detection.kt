package com.dafeiyu

/**
 * 单个检测目标（捕获画面像素坐标）。
 *  cx/cy：框中心；w/h：框宽高；conf：置信度；cls：类别下标（见 DeltaClasses）；
 *  trackId：KalmanTracker 分配的稳定轨迹号，未启用跟踪（kalmanPredictEnabled=false）时为 -1；
 *  missed：该轨迹连续漏检帧数（0 = 本帧有真实检测；>0 = 漏检外推框，对齐大肥鱼 DetectionInfo.missedFrames，
 *          选目标时跳过，避免锁到幽灵框）。
 */
data class Detection(
    val cx: Float,
    val cy: Float,
    val w: Float,
    val h: Float,
    val conf: Float,
    val cls: Int,
    val trackId: Int = -1,
    val missed: Int = 0
) {
    val left: Float get() = cx - w / 2f
    val top: Float get() = cy - h / 2f
    val right: Float get() = cx + w / 2f
    val bottom: Float get() = cy + h / 2f
}
