package com.dafeiyu

/**
 * 极速模式调度器（重写版 · 推理余量驱动）
 *
 * 旧方案只是把「纯状态栏」HUD 重绘固定降到 4Hz，其余可选工作照旧每帧执行，和推理快慢无关。
 *
 * 新方案把推理之外的工作统一交给「余量预算」决定节拍：
 *   预算 TARGET_MS = 40ms，EMA 跟踪 detectMs → 余量 h = clamp((TARGET - ema) / TARGET, 0, 1)
 *   可选工作频率 = 2Hz + 13Hz × h
 *     · h = 0（推理吃满预算）→ 2Hz 兜底，几乎不占推理线程
 *     · h = 0.5（20ms 一帧）→ 8.5Hz
 *     · h = 1（推理很快）  → 15Hz 全速刷新
 *   采集缩略图比状态刷新重，按 3 倍成本计算周期（最长 1.5s，最短约 200ms）。
 * 推理变慢时可选工作自动让路，推理变快时立刻恢复刷新，不需要人工调参。
 *
 * 非极速模式不走这里：缩略图固定 250ms、状态栏每帧刷新（完整调试信息）。
 */
class HeadroomScheduler {

    companion object {
        const val TARGET_MS = 40.0
        const val BASE_HZ = 2.0
        const val SPAN_HZ = 13.0
        const val PREVIEW_COST = 3.0
        const val EMA_ALPHA = 0.25
        const val MIN_PERIOD_MS = 50L
    }

    private var emaMs = TARGET_MS
    private var lastStatusAt = 0L
    private var lastPreviewAt = 0L

    /** 当前推理余量比例 0..1 */
    val headroom: Float
        get() = ((TARGET_MS - emaMs) / TARGET_MS).coerceIn(0.0, 1.0).toFloat()

    fun reset() {
        emaMs = TARGET_MS
        lastStatusAt = 0L
        lastPreviewAt = 0L
    }

    /** 每帧推理结束后喂入 detectMs */
    fun onInfer(ms: Long) {
        val m = ms.coerceAtLeast(1L).toDouble()
        emaMs += (m - emaMs) * EMA_ALPHA
    }

    /** 可选工作周期（ms）：余量越小周期越长 */
    private fun periodMs(cost: Double): Long {
        val hz = BASE_HZ + SPAN_HZ * headroom
        return (1000.0 * cost / hz).toLong().coerceAtLeast(MIN_PERIOD_MS)
    }

    /** 纯状态栏 HUD 刷新是否到点（fastMode 开启时调用） */
    fun allowStatus(now: Long): Boolean {
        if (now - lastStatusAt < periodMs(1.0)) return false
        lastStatusAt = now
        return true
    }

    /** 采集缩略图抽样是否到点（fastMode 开启时调用） */
    fun allowPreview(now: Long): Boolean {
        if (now - lastPreviewAt < periodMs(PREVIEW_COST)) return false
        lastPreviewAt = now
        return true
    }
}
