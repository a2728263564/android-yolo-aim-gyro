package com.dafeiyu

import kotlin.math.sqrt

/**
 * 自适应送检半径控制器（重写版 · 延迟预算 + 平方根比例控制）
 *
 * 旧方案是「3 帧平均 + 固定 0.8x / 1.15x 步进」的锯齿式试探：步长和真实耗时无关，
 * 慢的时候要缩好几轮才跟上，快的时候又容易来回过冲。
 *
 * 新方案把推理耗时建模为 ROI 半径的平方关系（送检像素量 ∝ r²，t(r) ≈ k·r² + 固定开销）：
 *   1. 目标预算 TARGET_MS = 40ms（≈25 FPS）；用非对称 EMA 跟踪实测耗时
 *      （变慢 α=0.5 立即跟上，变快 α=0.15 缓慢回落，避免单帧抖动误判）。
 *   2. 按平方根比例直接解出「命中预算所需的半径」：r' = r · sqrt(TARGET / ema)，
 *      一次调整就落到目标附近，不再用固定比例试探；单步仍限幅（缩 ≤28% / 涨 ≤10%）。
 *   3. 滞回死区：ema 落在 [0.70T, 1.25T] 区间不动，杜绝来回震荡。
 *   4. 单帧熔断：单帧 > 3×TARGET（120ms）跳过 EMA 立即按平方根缩一档，避免长时间卡顿。
 *   5. 回升门槛：连续 5 帧低于 0.70T 才允许回升，且每次最多 1.10x。
 *   6. 半径按 8px 量化；范围 [MIN_R=40, 用户 captureRange]。
 *
 * 只调送检 ROI 半径（少拷贝/少缩放），不碰强制 CPU 和线程数，不会触发 native 重载闪退。
 */
class AdaptiveRoi {

    companion object {
        const val MIN_R = 40
        const val MAX_R = 800
        const val TARGET_MS = 40.0
        const val SPIKE_MS = 120.0
        const val COOLDOWN_FRAMES = 4
        const val SPIKE_COOLDOWN = 2
        const val SHRINK_RATIO = 1.25
        const val GROW_RATIO = 0.70
        const val GROW_STREAK = 5
        const val ALPHA_UP = 0.5
        const val ALPHA_DOWN = 0.15
        private const val QUANT = 8
    }

    /** 当前送检半径（屏幕像素，ROI 边长 = 2×radius） */
    var radius = 240
        private set

    /** 实测耗时 EMA（ms） */
    var emaMs = 0.0
        private set

    /** HUD 状态行显示：AUTO ROI xxx (ema xxms)，未收缩时为空串 */
    var note = ""
        private set

    private var primed = false
    private var sinceAdjust = 99
    private var goodStreak = 0

    fun reset(base: Int) {
        radius = base.coerceIn(MIN_R, MAX_R)
        emaMs = 0.0
        note = ""
        primed = false
        sinceAdjust = 99
        goodStreak = 0
    }

    /**
     * 每帧推理结束后调用。
     * @param ms 本帧 detect 耗时
     * @param base 用户设定 captureRange（上限）
     * @param enabled autoSpeed 开关；关掉时直接回到 base
     * @return 下一帧使用的送检半径
     */
    fun update(ms: Long, base: Int, enabled: Boolean): Int {
        val b = base.coerceIn(MIN_R, MAX_R)
        if (!enabled) {
            reset(b)
            return radius
        }
        // 用户把范围调小：立即跟随，不等待控制器
        if (radius > b) radius = b
        if (radius < MIN_R) radius = MIN_R

        val m = ms.coerceAtLeast(1L).toDouble()
        emaMs = if (!primed) {
            primed = true
            m
        } else if (m > emaMs) {
            emaMs + (m - emaMs) * ALPHA_UP
        } else {
            emaMs + (m - emaMs) * ALPHA_DOWN
        }
        sinceAdjust++

        // 1) 单帧熔断：单帧 > 120ms 立即按平方根比例缩一档（单次最多缩 40%）
        if (m > SPIKE_MS && sinceAdjust >= SPIKE_COOLDOWN && radius > MIN_R) {
            val ideal = radius * sqrt(TARGET_MS / m)
            val lo = maxOf(MIN_R.toDouble(), radius * 0.60)
            val hi = radius - QUANT.toDouble()
            val nr = quantize(ideal.coerceIn(lo, hi).toInt()).coerceIn(MIN_R, radius)
            if (nr < radius) {
                radius = nr
                sinceAdjust = 0
                goodStreak = 0
            }
            return finish(b)
        }

        if (sinceAdjust < COOLDOWN_FRAMES) return finish(b)

        val ratio = emaMs / TARGET_MS
        when {
            ratio > SHRINK_RATIO && radius > MIN_R -> {
                goodStreak = 0
                val ideal = radius * sqrt(TARGET_MS / emaMs)
                val lo = maxOf(MIN_R.toDouble(), radius * 0.72)
                val hi = radius * 0.94
                val nr = quantize(ideal.coerceIn(lo, hi).toInt()).coerceIn(MIN_R, radius)
                if (nr < radius) {
                    radius = nr
                    sinceAdjust = 0
                }
            }
            ratio < GROW_RATIO && radius < b -> {
                goodStreak++
                if (goodStreak >= GROW_STREAK) {
                    goodStreak = 0
                    val ideal = radius * sqrt(TARGET_MS / emaMs)
                    val lo = radius * 1.03
                    val hi = radius * 1.10
                    val nr = quantize(ideal.coerceIn(lo, hi).toInt()).coerceAtMost(b)
                    if (nr > radius) {
                        radius = nr
                        sinceAdjust = 0
                    }
                }
            }
            else -> goodStreak = 0
        }
        return finish(b)
    }

    private fun finish(base: Int): Int {
        note = if (radius < base) "AUTO ROI $radius (ema ${emaMs.toInt()}ms)" else ""
        return radius
    }

    private fun quantize(r: Int): Int {
        val q = ((r + QUANT / 2) / QUANT) * QUANT
        return q.coerceAtLeast(MIN_R)
    }
}
