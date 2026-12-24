package com.dafeiyu

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

/**
 * 专属版陀螺仪悬浮窗（大肥鱼悬浮窗改造）。
 *
 * - 只保留陀螺仪链路会改到的参数：注入总开关 / 增益 / 角度换算 / 死区 / 最大角速度 / 单步 / 平滑 /
 *   甩枪加速 / 甩枪倍率 / 轴反向 / 压枪三件套，外加识别与锁定、Kalman、HUD 显示开关
 * - 头部按住可拖动，可收起，× 关闭；所有改动写回 AimConfig 并保存 → 主页控件同步刷新
 * - 主页改动经 AimConfig 监听回刷悬浮窗（syncing 期间不回写，避免两边互相触发）
 */
class GyroPanel(private val ctx: Context) {
    companion object {
        @Volatile private var current: GyroPanel? = null

        fun isShowing(): Boolean = current != null

        fun show(context: Context): Boolean {
            if (current != null) return true
            val p = GyroPanel(context.applicationContext)
            if (!p.attach()) return false
            current = p
            AimConfig.notifyChanged()
            return true
        }

        fun hide() {
            val p = current ?: return
            current = null
            p.detach()
            AimConfig.notifyChanged()
        }

        fun toggle(context: Context): Boolean {
            if (current != null) {
                hide()
                return false
            }
            return show(context)
        }
    }

    private val d: Float = ctx.resources.displayMetrics.density
    private val wm: WindowManager? = ctx.getSystemService(WindowManager::class.java)
    private var root: LinearLayout? = null
    private var body: ScrollView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var collapsed = false
    private var syncing = false
    private val syncers = ArrayList<() -> Unit>()
    private val cfgListener: () -> Unit = { refreshFromConfig() }

    private fun dp(v: Int): Int = (v * d + 0.5f).toInt()

    /** 主页（或其它入口）改了 AimConfig 后，把悬浮窗控件刷成最新值；不回写 */
    private fun refreshFromConfig() {
        syncing = true
        try {
            for (s in syncers) {
                try { s() } catch (_: Throwable) {}
            }
        } finally {
            syncing = false
        }
    }

    /** 参数改动后如果共享区已映射，把命令行参数同步进 shim（与主页 pushGyroCfg 一致） */
    private fun pushGyroCfg() {
        val g = CaptureService.gyroRef ?: return
        if (!g.ready) return
        g.injectCommandLine(AimConfig.gyroMaxDegPerSec, AimConfig.gyroDeadbandDeg, AimConfig.gyroDegPerPx, AimConfig.gyroGain)
        g.setAxes(AimConfig.gyroYawAxis, AimConfig.gyroPitchAxis)
    }

    private fun round(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            setStroke(dp(1).coerceAtLeast(1), stroke)
        }

    private fun attach(): Boolean {
        val wmgr = wm ?: return false
        if (!Settings.canDrawOverlays(ctx)) return false

        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
            background = round(0xE60E1324.toInt(), 0x885EE1FF.toInt(), 18)
        }

        // 头部：标题 + 收起 + 关闭（按住可拖动）
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }
        val title = TextView(ctx).apply {
            text = "陀螺仪悬浮窗"
            textSize = 13f
            setTextColor(0xFF5EE1FF.toInt())
            typeface = Typeface.create("monospace", Typeface.BOLD)
            setPadding(0, dp(2), 0, dp(2))
        }
        val btnCollapse = TextView(ctx).apply {
            text = "收起"
            textSize = 11f
            setTextColor(0xFFB8C6E6.toInt())
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = round(0x22FFFFFF, 0x335EE1FF, 8)
        }
        val btnClose = TextView(ctx).apply {
            text = "×"
            textSize = 14f
            setTextColor(0xFFF87171.toInt())
            setPadding(dp(8), 0, dp(8), dp(2))
            background = round(0x22FFFFFF, 0x33F87171, 8)
        }
        head.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(btnCollapse)
        head.addView(btnClose)
        col.addView(head)

        val dm = ctx.resources.displayMetrics
        val maxH = (dm.heightPixels * 0.55f).toInt().coerceAtMost(dp(420))
        val sc = ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxH)
        }
        val bodyCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        sc.addView(bodyCol)
        col.addView(sc)
        buildControls(bodyCol)

        btnCollapse.setOnClickListener {
            collapsed = !collapsed
            sc.visibility = if (collapsed) View.GONE else View.VISIBLE
            btnCollapse.text = if (collapsed) "展开" else "收起"
        }
        btnClose.setOnClickListener { hide() }

        head.setOnTouchListener(object : View.OnTouchListener {
            private var downX = 0f
            private var downY = 0f
            private var originX = 0
            private var originY = 0
            override fun onTouch(v: View?, e: MotionEvent?): Boolean {
                if (e == null) return false
                val p = lp ?: return false
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX
                        downY = e.rawY
                        originX = p.x
                        originY = p.y
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        p.x = originX + (e.rawX - downX).toInt()
                        p.y = originY + (e.rawY - downY).toInt()
                        try { wmgr.updateViewLayout(col, p) } catch (_: Throwable) {}
                        return true
                    }
                }
                return false
            }
        })

        val w = minOf(dp(300), dm.widthPixels - dp(16))
        val params = WindowManager.LayoutParams(
            w,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        params.x = dp(8)
        params.y = dp(120)
        try {
            wmgr.addView(col, params)
        } catch (_: Throwable) {
            return false
        }
        lp = params
        root = col
        body = sc
        AimConfig.addListener(cfgListener)
        refreshFromConfig()
        return true
    }

    private fun detach() {
        AimConfig.removeListener(cfgListener)
        try { root?.let { wm?.removeView(it) } } catch (_: Throwable) {}
        root = null
        body = null
        lp = null
        syncers.clear()
    }

    // ---------------- 控件 ----------------

    private fun secTitle(parent: LinearLayout, title: String) {
        parent.addView(TextView(ctx).apply {
            text = title
            textSize = 10.5f
            setTextColor(0xFF8FA3C8.toInt())
            setPadding(0, dp(8), 0, dp(2))
        })
    }

    private fun addSlider(
        parent: LinearLayout, label: String, min: Float, max: Float, step: Float, value: Float,
        fmt: (Float) -> String, getValue: () -> Float, gyro: Boolean = false,
        onChange: (Float) -> Unit
    ) {
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, 0)
        }
        val name = TextView(ctx).apply { text = label; textSize = 11.5f; setTextColor(0xFFE8EEFF.toInt()) }
        val valTv = TextView(ctx).apply {
            text = fmt(value)
            textSize = 11.5f
            setTextColor(0xFF5EE1FF.toInt())
            typeface = Typeface.create("monospace", Typeface.BOLD)
        }
        head.addView(name, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(valTv)
        parent.addView(head)

        val steps = ((max - min) / step).toInt()
        val accent = ColorStateList.valueOf(0xFF5EE1FF.toInt())
        val sb = SeekBar(ctx).apply {
            this.max = steps
            progress = ((value - min) / step).toInt().coerceIn(0, steps)
            splitTrack = false
            progressTintList = accent
            thumbTintList = accent
            progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
        }
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, p: Int, fromUser: Boolean) {
                val v = min + p * step
                valTv.text = fmt(v)
                if (fromUser && !syncing) {
                    onChange(v)
                    if (gyro) pushGyroCfg()
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                if (syncing) return
                AimConfig.save(ctx)
                if (gyro) pushGyroCfg()
            }
        })
        parent.addView(sb, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        syncers.add {
            val v = try { getValue() } catch (_: Throwable) { value }
            val p = ((v - min) / step).toInt().coerceIn(0, steps)
            if (sb.progress != p) sb.progress = p
            valTv.text = fmt(v)
        }
    }

    private fun addSwitch(
        parent: LinearLayout, label: String, desc: String,
        getValue: () -> Boolean, onChange: (Boolean) -> Unit
    ) {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val left = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        left.addView(TextView(ctx).apply { text = label; textSize = 12f; setTextColor(0xFFE8EEFF.toInt()) })
        if (desc.isNotBlank()) left.addView(TextView(ctx).apply {
            text = desc
            textSize = 9.5f
            setTextColor(0xFF7E92B8.toInt())
        })
        val sw = Switch(ctx).apply {
            isChecked = getValue()
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(0xFF0B1026.toInt(), 0xFFB8C6E6.toInt())
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(0xFF5EE1FF.toInt(), 0x33FFFFFF)
            )
        }
        sw.setOnCheckedChangeListener { _, b ->
            if (syncing) return@setOnCheckedChangeListener
            onChange(b)
            AimConfig.save(ctx)
        }
        row.addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(sw)
        parent.addView(row)
        syncers.add {
            val v = try { getValue() } catch (_: Throwable) { false }
            if (sw.isChecked != v) sw.isChecked = v
        }
    }

    private fun buildControls(col: LinearLayout) {
        // ── 陀螺仪瞄准 ──
        secTitle(col, "陀螺仪瞄准 · 唯一执行通道")
        addSwitch(col, "陀螺仪注入总开关", "libgyro_shim.so hook 传感器，写角度增量", { AimConfig.gyroEnabled }) { AimConfig.gyroEnabled = it }
        addSlider(col, "增益 GAIN", 0.20f, 2.00f, 0.05f, AimConfig.gyroGain, { String.format("%.2f", it) }, { AimConfig.gyroGain }, gyro = true) { AimConfig.gyroGain = it }
        addSlider(col, "角度换算 DEG/PX", 0.05f, 1.00f, 0.01f, AimConfig.gyroDegPerPx, { String.format("%.2f °/px", it) }, { AimConfig.gyroDegPerPx }, gyro = true) { AimConfig.gyroDegPerPx = it }
        addSlider(col, "死区 DEADBAND", 0.00f, 0.50f, 0.01f, AimConfig.gyroDeadbandDeg, { String.format("%.2f °", it) }, { AimConfig.gyroDeadbandDeg }, gyro = true) { AimConfig.gyroDeadbandDeg = it }
        addSlider(col, "最大角速度 MAX DEG/S", 200f, 3600f, 100f, AimConfig.gyroMaxDegPerSec, { String.format("%.0f °/s", it) }, { AimConfig.gyroMaxDegPerSec }, gyro = true) { AimConfig.gyroMaxDegPerSec = it }
        addSlider(col, "单步上限 MAX STEP", 0.50f, 10.00f, 0.50f, AimConfig.gyroMaxStepDeg, { String.format("%.1f °", it) }, { AimConfig.gyroMaxStepDeg }) { AimConfig.gyroMaxStepDeg = it }
        addSlider(col, "平滑 SMOOTH", 0.00f, 0.90f, 0.05f, AimConfig.gyroSmooth, { String.format("%.2f", it) }, { AimConfig.gyroSmooth }) { AimConfig.gyroSmooth = it }
        addSwitch(col, "甩枪加速 FLICK BOOST", "大误差时放大增益 / 限速 / 单步并压低平滑", { AimConfig.flickBoost }) { AimConfig.flickBoost = it }
        addSlider(col, "甩枪倍率 FLICK MAX", 1.00f, 4.00f, 0.25f, AimConfig.flickBoostMax, { String.format("%.2f x", it) }, { AimConfig.flickBoostMax }) { AimConfig.flickBoostMax = it }
        addSwitch(col, "YAW 反向", "水平方向反了打开", { AimConfig.gyroInvertYaw }) { AimConfig.gyroInvertYaw = it }
        addSwitch(col, "PITCH 反向", "上下方向反了打开", { AimConfig.gyroInvertPitch }) { AimConfig.gyroInvertPitch = it }
        addSwitch(col, "陀螺仪压枪", "recoilStrength × gyroRecoilDegPerUnit，锁定后持续生效", { AimConfig.gyroRecoilEnabled }) { AimConfig.gyroRecoilEnabled = it }
        addSlider(col, "压枪强度 STRENGTH", 0.00f, 8.00f, 0.25f, AimConfig.recoilStrength, { String.format("%.2f x", it) }, { AimConfig.recoilStrength }) { AimConfig.recoilStrength = it }
        addSlider(col, "压枪角度 RECOIL °/帧", 0.00f, 0.30f, 0.01f, AimConfig.gyroRecoilDegPerUnit, { String.format("%.2f °", it) }, { AimConfig.gyroRecoilDegPerUnit }) { AimConfig.gyroRecoilDegPerUnit = it }

        // ── 识别与锁定 ──
        secTitle(col, "识别与锁定")
        addSlider(col, "置信度 CONFIDENCE", 0.10f, 0.90f, 0.05f, AimConfig.confidence, { String.format("%.2f", it) }, { AimConfig.confidence }) { AimConfig.confidence = it }
        addSlider(col, "锁敌范围 RANGE", 80f, 1600f, 40f, AimConfig.range.toFloat(), { String.format("%.0f px", it) }, { AimConfig.range.toFloat() }) { AimConfig.range = it.toInt() }
        addSlider(col, "截取范围 CACHED RANGE", 50f, 800f, 50f, AimConfig.captureRange.toFloat(), { String.format("%.0f px", it) }, { AimConfig.captureRange.toFloat() }) { AimConfig.captureRange = it.toInt() }
        addSlider(col, "预测倍率 PREDICT", 0.00f, 1.50f, 0.05f, AimConfig.aimPredictionMultiplier, { String.format("%.2f", it) }, { AimConfig.aimPredictionMultiplier }) { AimConfig.aimPredictionMultiplier = it }
        addSlider(col, "锁框阈值 LOCK", 0.10f, 1.00f, 0.05f, AimConfig.lockBoxThreshold, { String.format("%.2f", it) }, { AimConfig.lockBoxThreshold }) { AimConfig.lockBoxThreshold = it }
        addSlider(col, "丢失容忍 LOST FRAMES", 0f, 20f, 1f, AimConfig.targetLostTolerance.toFloat(), { String.format("%.0f 帧", it) }, { AimConfig.targetLostTolerance.toFloat() }) { AimConfig.targetLostTolerance = it.toInt() }

        // ── Kalman ──
        secTitle(col, "Kalman 追踪")
        addSwitch(col, "轨迹预测", "常速度卡尔曼 + 同类别 0.75·IoU+0.25·中心评分", { AimConfig.kalmanPredictEnabled }) { AimConfig.kalmanPredictEnabled = it }
        addSlider(col, "框平滑 BOX SMOOTH", 0.05f, 0.95f, 0.05f, AimConfig.kalmanBoxSmooth, { String.format("%.2f", it) }, { AimConfig.kalmanBoxSmooth }) { AimConfig.kalmanBoxSmooth = it }
        addSlider(col, "匹配阈值 IOU", 0.05f, 0.90f, 0.05f, AimConfig.kalmanIouThreshold, { String.format("%.2f", it) }, { AimConfig.kalmanIouThreshold }) { AimConfig.kalmanIouThreshold = it }
        addSlider(col, "最大漏检帧 MAX MISSED", 1f, 10f, 1f, AimConfig.kalmanMaxMissed.toFloat(), { String.format("%.0f 帧", it) }, { AimConfig.kalmanMaxMissed.toFloat() }) { AimConfig.kalmanMaxMissed = it.toInt() }

        // ── HUD 显示开关 ──
        secTitle(col, "HUD 显示")
        addSwitch(col, "显示状态栏", "", { AimConfig.showHudStatus }) { AimConfig.showHudStatus = it; CaptureService.invalidateHud() }
        addSwitch(col, "显示采集框", "", { AimConfig.showCaptureBox }) { AimConfig.showCaptureBox = it; CaptureService.invalidateHud() }
        addSwitch(col, "显示范围圈", "", { AimConfig.showCaptureRange }) { AimConfig.showCaptureRange = it; CaptureService.invalidateHud() }
        addSwitch(col, "显示检测框", "", { AimConfig.showDetectionBox }) { AimConfig.showDetectionBox = it; CaptureService.invalidateHud() }
        addSwitch(col, "显示中心准星", "", { AimConfig.showCenterDot }) { AimConfig.showCenterDot = it; CaptureService.invalidateHud() }

        parentFooter(col)
    }

    private fun parentFooter(col: LinearLayout) {
        col.addView(TextView(ctx).apply {
            text = "改动与主页双向同步 · 自动保存"
            textSize = 9.5f
            setTextColor(0xFF66779A.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(2))
        })
    }
}
