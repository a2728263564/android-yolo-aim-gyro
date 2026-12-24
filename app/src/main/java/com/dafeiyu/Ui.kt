package com.dafeiyu

import android.content.Context
import android.graphics.drawable.GradientDrawable

object Ui {
    fun dp(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    /** 暗色渐变背景 */
    fun bg(ctx: Context): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(0xFF070B1A.toInt(), 0xFF12102E.toInt(), 0xFF0A1C33.toInt())
    )

    /** 毛玻璃卡片 */
    fun card(ctx: Context): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(ctx, 22f).toFloat()
        setColor(0x14FFFFFF)
        setStroke(dp(ctx, 1f).coerceAtLeast(1), 0x26FFFFFF)
    }

    /** 带描边的圆角矩形（类别 chip 用） */
    fun roundRect(ctx: Context, fill: Int, stroke: Int, radiusPx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(fill)
            setStroke(dp(ctx, 1f).coerceAtLeast(1), stroke)
        }

    fun circle(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }
}
