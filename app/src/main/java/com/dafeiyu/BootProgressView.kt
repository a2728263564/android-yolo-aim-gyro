package com.dafeiyu

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.max

/**
 * 大肥鱼 Root 方案初始化加载条：
 *  - 运行中青紫渐变 + 流光扫过
 *  - 全部通过变翠绿，失败变红
 *  - 进度只由 BootInit 真实自检步骤驱动，不做假进度
 */
class BootProgressView(ctx: Context) : View(ctx) {
    enum class State { IDLE, RUNNING, PASSED, FAILED }

    var state: State = State.IDLE
        set(v) { field = v; invalidate() }
    var progress: Float = 0f
        set(v) { field = v.coerceIn(0f, 1f); invalidate() }

    private var shimmer = 0f
    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1400L
        repeatCount = ValueAnimator.INFINITE
        interpolator = DecelerateInterpolator()
        addUpdateListener {
            shimmer = it.animatedValue as Float
            invalidate()
        }
    }

    init { isClickable = false }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!anim.isStarted) anim.start()
    }

    override fun onDetachedFromWindow() {
        anim.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        val h = height.toFloat()
        val r = h / 2f
        val w = width.toFloat()
        val colors = when (state) {
            State.PASSED -> intArrayOf(0xFF34D399.toInt(), 0xFF4ADE80.toInt())
            State.FAILED -> intArrayOf(0xFFFF6B6B.toInt(), 0xFFF87171.toInt())
            State.RUNNING -> intArrayOf(0xFF5EE1FF.toInt(), 0xFF8B7BFF.toInt())
            State.IDLE -> intArrayOf(0xFF3D4C6B.toInt(), 0xFF4E5D80.toInt())
        }

        // 轨道
        paint.shader = null
        paint.color = 0xFF1B2338.toInt()
        c.drawRoundRect(0f, 0f, w, h, r, r, paint)

        // 填充（真实进度）
        val fillW = max(h, w * progress)
        paint.shader = LinearGradient(0f, 0f, fillW, 0f, colors[0], colors[1], Shader.TileMode.CLAMP)
        c.drawRoundRect(0f, 0f, fillW, h, r, r, paint)

        // 流光扫过（仅运行中）
        if (state == State.RUNNING && progress > 0f) {
            val sx = fillW * shimmer
            val sw = h * 1.8f
            paint.shader = LinearGradient(
                sx - sw, 0f, sx + sw, 0f,
                intArrayOf(0x00000000, 0x88FFFFFF.toInt(), 0x00000000),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
            )
            c.save()
            c.clipRect(0f, 0f, fillW, h)
            c.drawRect(0f, 0f, fillW, h, paint)
            c.restore()
        }

        // 末端亮点
        paint.shader = null
        if (progress > 0.01f && progress < 0.999f) {
            paint.color = 0xCCFFFFFF.toInt()
            c.drawCircle(fillW - r * 0.5f, r, r * 0.42f, paint)
        }
    }
}
