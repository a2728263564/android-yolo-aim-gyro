package com.dafeiyu

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator

/** 中央发光圆钮：待机青紫渐变 + 呼吸脉冲环，运行时切换为橙红「停止」 */
class GlowButton(ctx: Context) : View(ctx) {
    var running = false
        set(v) { field = v; invalidate() }

    /** Root 初始化未通过时锁定：灰蓝静态态，仅显示真实原因，不进入锁敌 */
    var locked = false
        set(v) { field = v; invalidate() }
    var lockText = "初始化中…"
        set(v) { field = v; invalidate() }
    var lockSub = "WAIT ROOT INIT"
        set(v) { field = v; invalidate() }

    private var phase = 0f
    private var pressed = false
    private val dp = resources.displayMetrics.density

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = 0xCCFFFFFF.toInt()
    }
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1800
        repeatCount = ValueAnimator.INFINITE
        interpolator = DecelerateInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    init { isClickable = true }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!anim.isStarted) anim.start()
    }

    override fun onDetachedFromWindow() {
        anim.cancel()
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.action) {
            MotionEvent.ACTION_DOWN -> { pressed = true; invalidate(); return true }
            MotionEvent.ACTION_UP -> { pressed = false; invalidate(); performClick(); return true }
            MotionEvent.ACTION_CANCEL -> { pressed = false; invalidate() }
        }
        return super.onTouchEvent(e)
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = (minOf(width, height) * 0.30f) * (if (pressed) 0.95f else 1f)

        val c1 = when {
            locked -> 0xFF4A5B7A.toInt()
            running -> 0xFFFF6B8B.toInt()
            else -> 0xFF5EE1FF.toInt()
        }
        val c2 = when {
            locked -> 0xFF2F3B54.toInt()
            running -> 0xFFFF9A5B.toInt()
            else -> 0xFF8B7BFF.toInt()
        }

        // 呼吸脉冲环（锁定时静态暗环）
        val ringR = r * (1f + if (locked) 0.10f else 0.32f * phase)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.6f * dp
        paint.color = withAlpha(c1, if (locked) 55 else (120 * (1f - phase)).toInt())
        c.drawCircle(cx, cy, ringR, paint)

        // 光晕（锁定时不发光）
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            cx, cy, r * 1.55f,
            intArrayOf(withAlpha(c1, if (locked) 18 else 70), Color.TRANSPARENT), null, Shader.TileMode.CLAMP
        )
        c.drawCircle(cx, cy, r * 1.55f, paint)

        // 按钮主体：paint 的 alpha 会乘到 shader 上，光晕那步把 color 设成半透明了，这里必须先还原成不透明
        paint.color = Color.WHITE
        paint.shader = RadialGradient(
            cx - r * 0.35f, cy - r * 0.45f, r * 1.7f,
            intArrayOf(c1, c2), null, Shader.TileMode.CLAMP
        )
        c.drawCircle(cx, cy, r, paint)
        paint.shader = null

        // 内描边
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.2f * dp
        paint.color = 0x55FFFFFF
        c.drawCircle(cx, cy, r - 0.8f * dp, paint)
        paint.style = Paint.Style.FILL

        // 文案
        textPaint.textSize = r * 0.34f
        textPaint.color = Color.WHITE
        textPaint.setShadowLayer(6f * dp, 0f, 2f * dp, 0x55000000)
        val mainTxt = when {
            locked -> lockText
            running -> "停 止"
            else -> "开始锁敌"
        }
        val subTxt = when {
            locked -> lockSub
            running -> "TAP TO STOP"
            else -> "TAP TO LOCK"
        }
        textPaint.textSize = (if (locked) r * 0.26f else r * 0.34f)
        c.drawText(mainTxt, cx, cy + r * 0.12f, textPaint)
        textPaint.clearShadowLayer()
        subPaint.textSize = r * 0.15f
        c.drawText(subTxt, cx, cy + r * 0.48f, subPaint)
    }

    private fun withAlpha(color: Int, a: Int): Int =
        Color.argb(a.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
}
