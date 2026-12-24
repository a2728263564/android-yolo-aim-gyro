package com.dafeiyu

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

/** HUD 上显示的一条检测框（屏幕坐标） */
data class HudBox(val rect: RectF, val conf: Float, val cls: Int, val locked: Boolean)

/** 悬浮在游戏画面上的 HUD：全部检测框、锁定高亮框、锚点、准星、状态与错误提示 */
class HudView(ctx: Context) : View(ctx) {
    /** 捕获画面分辨率（capW/capH）；onDraw 时按 View 当前 width/height 实时换算，不依赖启动时缓存的屏幕尺寸 */
    @Volatile var srcW: Int = 0
    @Volatile var srcH: Int = 0
    @Volatile var target: RectF? = null
    @Volatile var conf: Float = 0f
    /** 当帧全部检测框；locked = true 的是当前锁定目标 */
    @Volatile var boxes: List<HudBox> = emptyList()

    private val d = resources.displayMetrics.density

    private val ringGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f * d
        color = 0x225EE1FF.toInt()
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * d
        color = 0x995EE1FF.toInt()
        pathEffect = DashPathEffect(floatArrayOf(8f * d, 8f * d), 0f)
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC5EE1FF.toInt() }
    private val box = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * d
        color = 0xFF5EE1FF.toInt()
    }

    // 普通检测框：按类别着色（7 类），以下为可复用 Paint
    private val detStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * d
    }
    private val detFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x146EE7B7.toInt() }
    private val detTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10f * d
        typeface = Typeface.create("monospace", Typeface.BOLD)
    }
    private val legendBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB0101628.toInt() }
    private val legendBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * d
        color = 0x665EE1FF.toInt()
    }
    /** 图例色块专用（填充），与卡片边框 legendBorder 分开，避免改写边框颜色 */
    private val legendSwatch = Paint(Paint.ANTI_ALIAS_FLAG)
    private val legendTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE6E8EEFF.toInt()
        textSize = 9.5f * d
        typeface = Typeface.create("monospace", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    // 锁定目标（亮红橙）
    private val lockGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 8f * d
        color = 0x33FF5A4E.toInt()
    }
    private val lockStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * d
        color = 0xFFFF5A4E.toInt()
    }
    private val lockFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x20FF5A4E.toInt() }
    private val lockTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFD6CC.toInt()
        textSize = 11f * d
        typeface = Typeface.create("monospace", Typeface.BOLD)
    }
    // 触摸锚点标记
    private val anchorRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * d
        color = 0xAAFFCC44.toInt()
    }
    private val anchorDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xDDFFCC44.toInt() }
    private val anchorTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFCC44.toInt()
        textSize = 10f * d
        typeface = Typeface.create("monospace", Typeface.BOLD)
    }

    // 采集框：实时显示 MediaProjection 采集到的画面，确认录屏是否出图
    private val capCard = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xB0101628.toInt() }
    private val capBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * d
        color = 0xCC5EE1FF.toInt()
    }
    private val capTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xEEBFF0FF.toInt()
        textSize = 10f * d
        typeface = Typeface.create("monospace", Typeface.BOLD)
    }
    private val capBadTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF87171.toInt()
        textSize = 10f * d
        typeface = Typeface.create("monospace", Typeface.BOLD)
    }


    private val stat = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCBFF0FF.toInt()
        textSize = 11f * d
        typeface = Typeface.create("monospace", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val errTxt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF87171.toInt()
        textSize = 13f * d
        typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    /** 捕获坐标 → 当前悬浮窗视图坐标（实时，按此刻的 width/height 等比换算并居中对齐） */
    private fun mapRect(r: RectF, s: Float, ox: Float, oy: Float): RectF =
        RectF(ox + r.left * s, oy + r.top * s, ox + r.right * s, oy + r.bottom * s)

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        // 实时换算：捕获分辨率 → 当前 View 实际尺寸（含系统裁剪/分屏/旋转后的真实宽高）
        // 等比缩放 + 居中，保证中心准星始终对应捕获画面中心，宽高比不一致时不拉伸变形
        val sw = srcW
        val sh = srcH
        // 捕获尺寸未知（首帧前）时不能走居中偏移：sw=0 会让 ox=width/2 把所有框整体推到屏幕外
        val valid = sw > 0 && sh > 0 && width > 0 && height > 0
        val s = if (valid) minOf(width.toFloat() / sw, height.toFloat() / sh) else 1f
        val ox = if (valid) (width - sw * s) / 2f else 0f
        val oy = if (valid) (height - sh * s) / 2f else 0f
        // range 是屏幕像素口径：按屏幕真实尺寸换算到 HUD View，不随采集分辨率变化
        val sScreen = minOf(
            width.toFloat() / CaptureService.displayW.coerceAtLeast(1),
            height.toFloat() / CaptureService.displayH.coerceAtLeast(1)
        )
        val r = AimConfig.range * sScreen

        if (AimConfig.showCaptureRange) {
            c.drawCircle(cx, cy, r, ringGlow)
            c.drawCircle(cx, cy, r, ring)
        }

        // 顶部状态：目标数（敌方/头部）/ FPS / 单帧耗时 / 推理后端 / GYRO / 黑帧
        val bf = CaptureService.blackFrame
        val counts = CaptureService.classCounts
        var enemyCnt = 0
        var headCnt = 0
        for (i in counts.indices) {
            if (DeltaClasses.isEnemy(i)) enemyCnt += counts[i]
            if (DeltaClasses.isHead(i)) headCnt += counts[i]
        }
        if (AimConfig.showHudStatus) c.drawText(
            String.format(
                java.util.Locale.US,
                "DET %d (敌 %d · 头 %d)  ·  CAP %.0f FPS  ·  INF %.0f FPS / %dms  ·  LAT %dms  ·  %s%s  ·  GYRO%s",
                CaptureService.dets, enemyCnt, headCnt, CaptureService.fps, CaptureService.inferFps, CaptureService.detectMs,
                CaptureService.frameLatencyMs, CaptureService.delegateName,
                if (CaptureService.autoRoiNote.isBlank()) "" else "  ·  " + CaptureService.autoRoiNote,
                if (bf) "  ·  黑帧" else ""
            ),
            cx, 28f * d, stat
        )

        // 第二行状态：陀螺仪链路（唯一执行通道）
        if (AimConfig.showHudStatus) c.drawText(
            String.format(
                java.util.Locale.US, "陀螺仪  ·  %s  ·  %s",
                if (CaptureService.gyroReady) "已注入" else "未就绪",
                CaptureService.gyroStats
            ),
            cx, 44f * d, legendTxt
        )

        // 右上角 7 类图例：色块 + 类别名 + 本帧数量，灰显表示当前未纳入可锁集合
        if (AimConfig.showHudStatus) drawLegend(c, counts)

        // 模型错误：直接在屏幕中央标红，避免"静默无反应"
        val err = CaptureService.modelError
        if (err != null) {
            c.drawText("模型不可用", cx, cy - 34f * d, errTxt)
            c.drawText(err, cx, cy - 10f * d, errTxt)
            c.drawText("请检查 assets/" + AimConfig.model, cx, cy + 16f * d, errTxt)
        } else if (bf) {
            c.drawText("录屏黑帧 · 检出 0 目标", cx, cy - 16f * d, errTxt)
            c.drawText("请用 LSPosed 去 FLAG_SECURE", cx, cy + 8f * d, errTxt)
        } else if (CaptureService.gyroError != null) {
            // 陀螺仪注入失败：目标照常识别，但不会产生任何转向 —— 直接在屏幕中央标红
            c.drawText("陀螺仪未就绪", cx, cy - 34f * d, errTxt)
            c.drawText(CaptureService.gyroError ?: "", cx, cy - 10f * d, errTxt)
            c.drawText("检查 目标包名 / hook 模式 / libgyro_shim.so", cx, cy + 16f * d, errTxt)
        }

        // 中心准星点（大肥鱼 showCenterDot）
        if (AimConfig.showCenterDot) {
            c.drawCircle(cx, cy, 8f * d, anchorRing)
            c.drawCircle(cx, cy, 2.5f * d, anchorDot)
            c.drawLine(cx - 14f * d, cy, cx - 10f * d, cy, anchorRing)
            c.drawLine(cx + 10f * d, cy, cx + 14f * d, cy, anchorRing)
            c.drawLine(cx, cy - 14f * d, cx, cy - 10f * d, anchorRing)
            c.drawLine(cx, cy + 10f * d, cx, cy + 14f * d, anchorRing)
            c.drawText("CENTER", cx + 13f * d, cy - 10f * d, anchorTxt)
        }

        // 采集框：实时画面缩略 + 采集尺寸/亮度，确认 MediaProjection 是否真的出图
        drawCaptureBox(c)

        // 所有识别到的框：按类别配色（敌方实心、排除类虚淡），锁定框最后覆盖高亮
        val all = boxes
        if (AimConfig.showDetectionBox) for (b in all) {
            if (!b.locked) {
                val col = DeltaClasses.color(b.cls)
                detStroke.color = if (DeltaClasses.isEnemy(b.cls)) col or 0x55000000.toInt()
                                  else col and 0x66FFFFFF
                detFill.color = (col and 0x00FFFFFF) or 0x14000000
                detTxt.color = col or 0x77000000.toInt()
                val br = mapRect(b.rect, s, ox, oy)
                drawBox(c, br, detStroke, detFill, false)
                drawTag(
                    c, br,
                    String.format(java.util.Locale.US, "%s %.2f", DeltaClasses.name(b.cls), b.conf),
                    detTxt
                )
            }
        }

        if (AimConfig.showDetectionBox) {
            // 锁定框：头部类亮红橙，身体类翠绿，四角括号 + 类别名
            val locked = all.firstOrNull { it.locked }
            if (locked != null) {
                val lc = if (DeltaClasses.isHead(locked.cls)) 0xFFFF5A4E.toInt() else DeltaClasses.color(locked.cls)
                lockGlow.color = (lc and 0x00FFFFFF) or 0x33000000
                lockStroke.color = lc or 0xFF000000.toInt()
                lockFill.color = (lc and 0x00FFFFFF) or 0x20000000
                lockTxt.color = lc or 0xFF000000.toInt()
                val lr = mapRect(locked.rect, s, ox, oy)
                c.drawRoundRect(lr, 6f * d, 6f * d, lockGlow)
                drawBox(c, lr, lockStroke, lockFill, true)
                drawTag(
                    c, lr,
                    String.format(java.util.Locale.US, "LOCK %.2f  %s", locked.conf, DeltaClasses.name(locked.cls)),
                    lockTxt
                )
            } else {
                val t = target
                if (t != null) {
                    val tr = mapRect(t, s, ox, oy)
                    c.drawRoundRect(tr, 6f * d, 6f * d, lockGlow)
                    drawBox(c, tr, lockStroke, lockFill, true)
                    drawTag(c, tr, String.format(java.util.Locale.US, "LOCK %.2f", conf), lockTxt)
                }
            }

        }
        // 中心准星也受 showCenterDot 控制（之前无条件画，关掉开关没反应）
        if (AimConfig.showCenterDot) {
            c.drawCircle(cx, cy, 3f * d, dot)
            val g = 6f * d
            val l = 14f * d
            c.drawLine(cx - l, cy, cx - g, cy, box)
            c.drawLine(cx + g, cy, cx + l, cy, box)
            c.drawLine(cx, cy - l, cx, cy - g, box)
            c.drawLine(cx, cy + g, cx, cy + l, box)
        }

    }

    /** 右上角 7 类图例：色块 + 类别名 + 本帧计数；未纳入可锁集合的类别灰显并带 × 标记 */
    private fun drawLegend(c: Canvas, counts: IntArray) {
        val rowH = 15f * d
        val w = 118f * d
        val h = (DeltaClasses.COUNT * rowH + 20f * d)
        val x = (width - w - 10f * d).coerceAtLeast(4f * d)
        val y = 12f * d
        val card = RectF(x, y, x + w, y + h)
        c.drawRoundRect(card, 6f * d, 6f * d, legendBg)
        c.drawRoundRect(card, 6f * d, 6f * d, legendBorder)
        legendTxt.textAlign = Paint.Align.LEFT
        legendTxt.color = 0xE6E8EEFF.toInt()
        c.drawText(String.format(java.util.Locale.US, "大碗三角洲 %d · 7 类", AimConfig.input), x + 7f * d, y + 13f * d, legendTxt)
        for (i in 0 until DeltaClasses.COUNT) {
            val ry = y + 20f * d + i * rowH
            val col = DeltaClasses.color(i)
            val on = DeltaClasses.isEnemy(i)
            // 色块用独立填充画笔：legendBorder 是 STROKE，且它的颜色同时用于卡片边框
            legendSwatch.color = if (on) col or 0xFF000000.toInt() else 0x44556699.toInt()
            c.drawRect(x + 7f * d, ry - 8f * d, x + 14f * d, ry - 1f * d, legendSwatch)
            legendTxt.color = if (on) 0xEEFFFFFF.toInt() else 0x668899AA.toInt()
            val flag = if (on) "" else " ×"
            c.drawText(
                String.format(java.util.Locale.US, "%-11s %d%s", DeltaClasses.name(i), counts[i], flag),
                x + 19f * d, ry, legendTxt
            )
        }
        // 还原居中：第二行状态文字复用 legendTxt，不还原就会从第二帧起左对齐溢出
        legendTxt.color = 0xE6E8EEFF.toInt()
        legendTxt.textAlign = Paint.Align.CENTER
    }

    /** 左上角实时采集框：显示 MediaProjection 缩略画面 + 采集尺寸与亮度 */
    private fun drawCaptureBox(c: Canvas) {
        if (!AimConfig.showCaptureBox) return
        val x = 12f * d
        val y = 52f * d
        val pw = 180f * d
        val ph = (pw * CaptureService.previewH / CaptureService.previewW.coerceAtLeast(1))
            .coerceIn(60f * d, 120f * d)
        val bar = 18f * d
        val card = RectF(x, y, x + pw + 8f * d, y + bar + ph + 8f * d)
        c.drawRoundRect(card, 6f * d, 6f * d, capCard)
        c.drawRoundRect(card, 6f * d, 6f * d, capBorder)
        val label = if (CaptureService.previewW > 0)
            String.format(
                java.util.Locale.US, "CAPTURE %dx%d · L %d",
                CaptureService.previewW, CaptureService.previewH, CaptureService.luma
            )
        else "CAPTURE 等待出帧..."
        c.drawText(label, x + 5f * d, y + 13f * d, if (CaptureService.blackFrame) capBadTxt else capTxt)
        val bmp = CaptureService.preview
        if (bmp != null) {
            c.drawBitmap(
                bmp,
                null,
                RectF(x + 4f * d, y + bar + 4f * d, x + 4f * d + pw, y + bar + 4f * d + ph),
                null
            )
        } else {
            c.drawText("无采集画面", x + 8f * d, y + bar + 28f * d, capBadTxt)
        }
        val k = 10f * d
        c.drawLine(card.left, card.top, card.left + k, card.top, capBorder)
        c.drawLine(card.left, card.top, card.left, card.top + k, capBorder)
        c.drawLine(card.right, card.top, card.right - k, card.top, capBorder)
        c.drawLine(card.right, card.top, card.right, card.top + k, capBorder)
        c.drawLine(card.left, card.bottom, card.left + k, card.bottom, capBorder)
        c.drawLine(card.left, card.bottom, card.left, card.bottom - k, capBorder)
        c.drawLine(card.right, card.bottom, card.right - k, card.bottom, capBorder)
        c.drawLine(card.right, card.bottom, card.right, card.bottom - k, capBorder)
    }

    private fun drawBox(
        c: Canvas, r: RectF, stroke: Paint, fill: Paint, brackets: Boolean
    ) {
        c.drawRoundRect(r, 5f * d, 5f * d, fill)
        c.drawRoundRect(r, 5f * d, 5f * d, stroke)
        if (!brackets) return
        val k = minOf(14f * d, (r.width().coerceAtMost(r.height())) / 3f)
        c.drawLine(r.left, r.top, r.left + k, r.top, stroke)
        c.drawLine(r.left, r.top, r.left, r.top + k, stroke)
        c.drawLine(r.right, r.top, r.right - k, r.top, stroke)
        c.drawLine(r.right, r.top, r.right, r.top + k, stroke)
        c.drawLine(r.left, r.bottom, r.left + k, r.bottom, stroke)
        c.drawLine(r.left, r.bottom, r.left, r.bottom - k, stroke)
        c.drawLine(r.right, r.bottom, r.right - k, r.bottom, stroke)
        c.drawLine(r.right, r.bottom, r.right, r.bottom - k, stroke)
    }

    private fun drawTag(c: Canvas, r: RectF, text: String, p: Paint) {
        val y = if (r.top > 20f * d) r.top - 5f * d else r.bottom + 13f * d
        val x = r.left.coerceIn(2f * d, (width - 120f * d).coerceAtLeast(2f * d))
        c.drawText(text, x, y, p)
    }
}
