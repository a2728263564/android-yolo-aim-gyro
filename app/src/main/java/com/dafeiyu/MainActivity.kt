package com.dafeiyu

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * 主界面（陀螺仪专版）。
 * 只保留陀螺仪链路需要的界面：初始化状态、陀螺仪注入参数、识别/锁定参数、Kalman、模型、HUD 开关、类别。
 * 已删除：瞄准模式三选（PID/贝塞尔/陀螺仪）、开火触发、手指分区与分区编辑器、自动调参、触摸相关滑杆。
 */
class MainActivity : Activity() {
    private val REQ_CAPTURE = 1001
    private val REQ_NOTIF = 1002

    private lateinit var btn: GlowButton
    private lateinit var dotRoot: View
    private lateinit var dotRun: View
    private lateinit var dotHud: View
    private lateinit var dotModel: View
    private lateinit var tvRoot: TextView
    private lateinit var tvRun: TextView
    private lateinit var tvHud: TextView
    private lateinit var tvModel: TextView
    private lateinit var bootRows: LinearLayout
    private lateinit var bootBar: BootProgressView
    private lateinit var tvBootSummary: TextView
    private lateinit var tvSub: TextView
    private lateinit var tvBootReinit: TextView
    private val bootViews = ArrayList<Pair<View, TextView>>()
    private var lastErr: String? = null
    private var swCaptureBox: Switch? = null
    private var btnCaptureBox: TextView? = null

    // 主页 ↔ 悬浮窗同步：syncers 负责把控件刷成 AimConfig 最新值，syncing 期间不回写
    private val syncers = ArrayList<() -> Unit>()
    private var syncing = false
    private val cfgListener: () -> Unit = { if (!syncing) refreshAllFromConfig() }

    private val h = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            syncState()
            h.postDelayed(this, 400)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AimConfig.load(this)
        window.statusBarColor = 0xFF070B1A.toInt()
        window.navigationBarColor = 0xFF070B1A.toInt()
        buildUi()
        AimConfig.addListener(cfgListener)
        BootInit.onUpdate = { refreshBootCard() }
        BootInit.start(this)
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAllFromConfig()
        h.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        h.removeCallbacks(ticker)
    }

    override fun onDestroy() {
        AimConfig.removeListener(cfgListener)
        super.onDestroy()
    }

    /** 悬浮窗（或其它入口）改了 AimConfig 后，把主页控件刷成最新值；不触发回写 */
    private fun refreshAllFromConfig() {
        syncing = true
        try {
            for (s in syncers) {
                try { s() } catch (_: Throwable) {}
            }
        } finally {
            syncing = false
        }
    }

    // ---------------- UI ----------------

    private fun buildUi() {
        val sc = ScrollView(this).apply {
            background = Ui.bg(this@MainActivity)
            isFillViewport = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(30), dp(22), dp(36))
        }
        sc.addView(col)

        col.addView(TextView(this).apply {
            text = "YOLO · GYRO"
            textSize = 30f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
            letterSpacing = 0.16f
        })
        col.addView(TextView(this).apply {
            text = "视觉锁敌 · 陀螺仪注入引擎 · v4.0 · 大碗三角洲 ${AimConfig.input} · Root"
            textSize = 12f
            setTextColor(0xFF8FA3C8.toInt())
            letterSpacing = 0.08f
            setPadding(0, dp(2), 0, dp(22))
            tvSub = this
        })

        // 状态卡片
        val status = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.card(this@MainActivity)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            setOnClickListener { onRootTap() }
        }
        dotRoot = View(this).apply { background = Ui.circle(0xFFFFC857.toInt()) }
        tvRoot = statusText()
        status.addView(statusRow(dotRoot, tvRoot))

        dotRun = View(this).apply { background = Ui.circle(0xFF5C6C8C.toInt()) }
        tvRun = statusText()
        status.addView(statusRow(dotRun, tvRun))

        dotHud = View(this).apply { background = Ui.circle(0xFF5C6C8C.toInt()) }
        tvHud = statusText()
        status.addView(statusRow(dotHud, tvHud).apply {
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    startActivity(Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    ))
                }
            }
        })
        dotModel = View(this).apply { background = Ui.circle(0xFF5C6C8C.toInt()) }
        tvModel = statusText()
        status.addView(statusRow(dotModel, tvModel).apply {
            setOnClickListener {
                val e = CaptureService.modelError
                Toast.makeText(
                    this@MainActivity,
                    e ?: "模型正常：assets/${AimConfig.model}",
                    Toast.LENGTH_LONG
                ).show()
            }
        })
        col.addView(status, lp(dp(18)))

        // Root 方案初始化 · 7 步静态自检 + 加载条（通过才能用）
        val bootCard = section("Root 方案初始化（静态自检 ${BootInit.steps.size} 步）")
        bootBar = BootProgressView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(10)
            ).apply { bottomMargin = dp(8) }
        }
        bootCard.addView(bootBar)
        tvBootSummary = TextView(this).apply {
            text = "Root 初始化中…"
            textSize = 12f
            setTextColor(0xFF5EE1FF.toInt())
            setPadding(0, 0, 0, dp(6))
        }
        bootCard.addView(tvBootSummary)
        bootRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (s in BootInit.steps) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(3), 0, dp(3))
            }
            val dot = View(this).apply { background = Ui.circle(0xFF5C6C8C.toInt()) }
            val tv = TextView(this).apply {
                text = "${bootViews.size + 1}/${BootInit.steps.size}  ${s.name} · 等待"
                textSize = 11f
                setTextColor(0xFF8FA3C8.toInt())
                setPadding(dp(8), 0, 0, 0)
            }
            row.addView(dot, LinearLayout.LayoutParams(dp(7), dp(7)))
            row.addView(tv)
            bootViews.add(dot to tv)
            bootRows.addView(row)
        }
        bootCard.addView(bootRows)
        bootCard.addView(TextView(this).apply {
            text = "重新初始化 · 已通过 0/${BootInit.steps.size}"
            textSize = 11.5f
            typeface = Typeface.create("monospace", Typeface.BOLD)
            setTextColor(0xFF5EE1FF.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(9), dp(8), dp(9))
            background = Ui.roundRect(this@MainActivity, 0x225EE1FF, 0x885EE1FF.toInt(), dp(8))
            setOnClickListener {
                BootInit.restart(this@MainActivity)
                refreshBootCard()
            }
            tvBootReinit = this
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        col.addView(bootCard, lp(dp(16)))
        refreshBootCard()

        // 发光主按钮
        btn = GlowButton(this).apply { setOnClickListener { onMainClick() } }
        col.addView(btn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(250)
        ).apply { bottomMargin = dp(8) })

        // ── 陀螺仪瞄准（唯一执行通道）──
        val gyro = section("陀螺仪瞄准 · 唯一执行通道")
        addSwitch(gyro, "陀螺仪注入总开关", "libgyro_shim.so hook 传感器 poll/read，写角度增量，不产生任何触摸事件", AimConfig.gyroEnabled, getValue = { AimConfig.gyroEnabled }) {
            AimConfig.gyroEnabled = it
            AimConfig.save(this)
        }
        addSlider(gyro, "增益 GAIN", 0.20f, 2.00f, 0.05f, AimConfig.gyroGain, { String.format("%.2f", it) },
            onStop = { pushGyroCfg() }, getValue = { AimConfig.gyroGain }) { AimConfig.gyroGain = it }
        addSlider(gyro, "角度换算 DEG/PX", 0.05f, 1.00f, 0.01f, AimConfig.gyroDegPerPx, { String.format("%.2f °/px", it) },
            onStop = { pushGyroCfg() }, getValue = { AimConfig.gyroDegPerPx }) { AimConfig.gyroDegPerPx = it }
        addSlider(gyro, "死区 DEADBAND", 0.00f, 0.50f, 0.01f, AimConfig.gyroDeadbandDeg, { String.format("%.2f °", it) },
            onStop = { pushGyroCfg() }, getValue = { AimConfig.gyroDeadbandDeg }) { AimConfig.gyroDeadbandDeg = it }
        addSlider(gyro, "最大角速度 MAX DEG/S", 200f, 3600f, 100f, AimConfig.gyroMaxDegPerSec, { String.format("%.0f °/s", it) },
            onStop = { pushGyroCfg() }, getValue = { AimConfig.gyroMaxDegPerSec }) { AimConfig.gyroMaxDegPerSec = it }
        addSwitch(gyro, "甩枪加速 FLICK BOOST", "手动快速转视角时，按误差分段放大增益/限速/单步并压低平滑滞后，防止跟不上锁敌", AimConfig.flickBoost, getValue = { AimConfig.flickBoost }) {
            AimConfig.flickBoost = it; AimConfig.save(this)
        }
        addSlider(gyro, "甩枪倍率 FLICK MAX", 1.00f, 4.00f, 0.25f, AimConfig.flickBoostMax, { String.format("%.2f x", it) }, getValue = { AimConfig.flickBoostMax }) {
            AimConfig.flickBoostMax = it
        }
        addSlider(gyro, "单步上限 MAX STEP", 0.50f, 10.00f, 0.50f, AimConfig.gyroMaxStepDeg, { String.format("%.1f °", it) }, getValue = { AimConfig.gyroMaxStepDeg }) { AimConfig.gyroMaxStepDeg = it }
        addSlider(gyro, "平滑 SMOOTH", 0.00f, 0.90f, 0.05f, AimConfig.gyroSmooth, { String.format("%.2f", it) }, getValue = { AimConfig.gyroSmooth }) { AimConfig.gyroSmooth = it }

        gyro.addView(TextView(this).apply {
            text = "注入目标"
            textSize = 11f; setTextColor(0xFF8FA3C8.toInt())
            setPadding(0, dp(10), 0, dp(2))
        })
        choiceRow(gyro, listOf("目标进程", "system_server"), AimConfig.gyroHookMode, getCurrent = { AimConfig.gyroHookMode }) {
            AimConfig.gyroHookMode = it
            AimConfig.save(this)
            recreate()
        }
        gyro.addView(TextView(this).apply {
            text = "目标包名（hook 模式=目标进程时生效）"
            textSize = 11f; setTextColor(0xFF8FA3C8.toInt())
            setPadding(0, dp(10), 0, dp(4))
        })
        val pkgEdit = EditText(this).apply {
            setText(AimConfig.gyroTargetPackage)
            setTextColor(0xFFE8EEFF.toInt())
            textSize = 13f
            typeface = Typeface.create("monospace", Typeface.NORMAL)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setPadding(dp(10), dp(9), dp(10), dp(9))
            background = Ui.roundRect(this@MainActivity, 0x1AFFFFFF, 0x335EE1FF, dp(8))
        }
        gyro.addView(pkgEdit, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        gyro.addView(TextView(this).apply {
            text = "保存包名并重新注入"
            textSize = 11.5f
            typeface = Typeface.create("monospace", Typeface.BOLD)
            setTextColor(0xFF5EE1FF.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(9), dp(8), dp(9))
            background = Ui.roundRect(this@MainActivity, 0x225EE1FF, 0x885EE1FF.toInt(), dp(8))
            setOnClickListener {
                val v = pkgEdit.text.toString().trim()
                if (v.isEmpty() || !v.contains(".")) {
                    Toast.makeText(this@MainActivity, "包名格式不对：com.xxx.yyy", Toast.LENGTH_SHORT).show()
                } else {
                    AimConfig.gyroTargetPackage = v
                    AimConfig.save(this@MainActivity)
                    Toast.makeText(this@MainActivity, "已保存：$v", Toast.LENGTH_SHORT).show()
                }
            }
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })

        gyro.addView(TextView(this).apply {
            text = "轴映射（-1 = 交给 shim 自动判定）"
            textSize = 11f; setTextColor(0xFF8FA3C8.toInt())
            setPadding(0, dp(12), 0, dp(2))
        })
        gyro.addView(TextView(this).apply {
            text = "YAW 轴"
            textSize = 10.5f; setTextColor(0xFF66779A.toInt())
            setPadding(0, dp(2), 0, dp(2))
        })
        choiceRow(gyro, listOf("自动", "X", "Y", "Z"), AimConfig.gyroYawAxis + 1, getCurrent = { AimConfig.gyroYawAxis + 1 }) {
            AimConfig.gyroYawAxis = it - 1
            AimConfig.save(this)
            pushGyroCfg()
        }
        gyro.addView(TextView(this).apply {
            text = "PITCH 轴"
            textSize = 10.5f; setTextColor(0xFF66779A.toInt())
            setPadding(0, dp(6), 0, dp(2))
        })
        choiceRow(gyro, listOf("自动", "X", "Y", "Z"), AimConfig.gyroPitchAxis + 1, getCurrent = { AimConfig.gyroPitchAxis + 1 }) {
            AimConfig.gyroPitchAxis = it - 1
            AimConfig.save(this)
            pushGyroCfg()
        }
        addSwitch(gyro, "YAW 反向", "gyroInvertYaw：水平方向反了就把这个打开", AimConfig.gyroInvertYaw, getValue = { AimConfig.gyroInvertYaw }) {
            AimConfig.gyroInvertYaw = it; AimConfig.save(this)
        }
        addSwitch(gyro, "PITCH 反向", "gyroInvertPitch：上下方向反了就把这个打开", AimConfig.gyroInvertPitch, getValue = { AimConfig.gyroInvertPitch }) {
            AimConfig.gyroInvertPitch = it; AimConfig.save(this)
        }
        addSwitch(gyro, "陀螺仪压枪", "recoilEnabled：大肥鱼口径，每帧抬枪 = 压枪强度 × 压枪角度，锁定后持续生效（只走陀螺仪）", AimConfig.gyroRecoilEnabled, getValue = { AimConfig.gyroRecoilEnabled }) {
            AimConfig.gyroRecoilEnabled = it; AimConfig.save(this)
        }
        addSlider(gyro, "压枪强度 STRENGTH", 0.00f, 8.00f, 0.25f, AimConfig.recoilStrength, { String.format("%.2f x", it) }, getValue = { AimConfig.recoilStrength }) {
            AimConfig.recoilStrength = it; AimConfig.save(this)
        }
        addSlider(gyro, "压枪角度 RECOIL °/帧", 0.00f, 0.30f, 0.01f, AimConfig.gyroRecoilDegPerUnit, { String.format("%.2f °", it) }, getValue = { AimConfig.gyroRecoilDegPerUnit }) {
            AimConfig.gyroRecoilDegPerUnit = it
        }
        col.addView(gyro, lp(dp(16)))

        // ── 识别与锁定 ──
        val lock = section("识别与锁定 · 目标 → 误差")
        addSlider(lock, "置信度 CONFIDENCE", 0.10f, 0.90f, 0.05f, AimConfig.confidence, { String.format("%.2f", it) }, getValue = { AimConfig.confidence }) { AimConfig.confidence = it }
        addSlider(lock, "锁敌范围 RANGE", 80f, 1600f, 40f, AimConfig.range.toFloat(), { String.format("%.0f px", it) }, getValue = { AimConfig.range.toFloat() }) { AimConfig.range = it.toInt() }
        addSlider(lock, "截取范围 CACHED RANGE", 50f, 800f, 50f, AimConfig.captureRange.toFloat(), { String.format("%.0f px", it) }, getValue = { AimConfig.captureRange.toFloat() }) {
            AimConfig.captureRange = it.toInt()
        }
        lock.addView(TextView(this).apply {
            text = "大肥鱼 cachedRangePx（50~800）：只送中心 2×截取范围给模型（默认 240 → 480×480 ROI）；调小显著提速，与锁敌范围圈独立"
            textSize = 10f
            setTextColor(0xFF66779A.toInt())
            setPadding(0, dp(2), 0, dp(4))
        })
        addSlider(lock, "框内瞄准 BOX RATIO", 0.00f, 1.00f, 0.05f, AimConfig.boxAimRatio, { String.format("%.2f", it) }, getValue = { AimConfig.boxAimRatio }) { AimConfig.boxAimRatio = it }
        addSlider(lock, "纵向偏移 OFFSET Y", 0.00f, 1.00f, 0.05f, AimConfig.aimOffsetYRatio, { String.format("%.2f", it) }, getValue = { AimConfig.aimOffsetYRatio }) { AimConfig.aimOffsetYRatio = it }
        addSlider(lock, "预测倍率 PREDICT", 0.00f, 1.50f, 0.05f, AimConfig.aimPredictionMultiplier, { String.format("%.2f", it) }, getValue = { AimConfig.aimPredictionMultiplier }) { AimConfig.aimPredictionMultiplier = it }
        addSlider(lock, "锁框阈值 LOCK", 0.10f, 1.00f, 0.05f, AimConfig.lockBoxThreshold, { String.format("%.2f", it) }, getValue = { AimConfig.lockBoxThreshold }) { AimConfig.lockBoxThreshold = it }
        addSlider(lock, "中心权重 CENTER", 0.00f, 1.00f, 0.05f, AimConfig.lockCenterWeight, { String.format("%.2f", it) }, getValue = { AimConfig.lockCenterWeight }) { AimConfig.lockCenterWeight = it }
        addSlider(lock, "丢失容忍 LOST FRAMES", 0f, 20f, 1f, AimConfig.targetLostTolerance.toFloat(), { String.format("%.0f 帧", it) }, getValue = { AimConfig.targetLostTolerance.toFloat() }) { AimConfig.targetLostTolerance = it.toInt() }
        addSlider(lock, "收敛阈值 CONVERGE", 1f, 40f, 1f, AimConfig.convergeThresh, { String.format("%.0f px", it) }, getValue = { AimConfig.convergeThresh }) { AimConfig.convergeThresh = it }
        addSlider(lock, "死区保持 DEADZONE HOLD", 1f, 10f, 1f, AimConfig.deadzoneHoldFrames.toFloat(), { String.format("%.0f 帧", it) }, getValue = { AimConfig.deadzoneHoldFrames.toFloat() }) { AimConfig.deadzoneHoldFrames = it.toInt() }
        col.addView(lock, lp(dp(16)))

        // ── Kalman 追踪 ──
        val kal = section("Kalman 追踪")
        addSwitch(kal, "轨迹预测", "常速度卡尔曼 + 同类别 0.75·IoU+0.25·中心评分 匹配（对齐大肥鱼），漏检帧只做短时外推", AimConfig.kalmanPredictEnabled, getValue = { AimConfig.kalmanPredictEnabled }) {
            AimConfig.kalmanPredictEnabled = it; AimConfig.save(this)
        }
        addSlider(kal, "框平滑 BOX SMOOTH", 0.05f, 0.95f, 0.05f, AimConfig.kalmanBoxSmooth, { String.format("%.2f", it) }, getValue = { AimConfig.kalmanBoxSmooth }) { AimConfig.kalmanBoxSmooth = it }
        addSlider(kal, "匹配阈值 IOU", 0.05f, 0.90f, 0.05f, AimConfig.kalmanIouThreshold, { String.format("%.2f", it) }, getValue = { AimConfig.kalmanIouThreshold }) { AimConfig.kalmanIouThreshold = it }
        addSlider(kal, "最大漏检帧 MAX MISSED", 1f, 10f, 1f, AimConfig.kalmanMaxMissed.toFloat(), { String.format("%.0f 帧", it) }, getValue = { AimConfig.kalmanMaxMissed.toFloat() }) { AimConfig.kalmanMaxMissed = it.toInt() }
        col.addView(kal, lp(dp(16)))

        // ── 模型与后端 ──
        val mdl = section("模型与推理后端")
        mdl.addView(TextView(this).apply {
            text = "推理模型"
            textSize = 11f; setTextColor(0xFF8FA3C8.toInt())
            setPadding(0, dp(4), 0, dp(2))
        })
        choiceRow(mdl, listOf("大碗三角洲 320", "大碗三角洲 256"), AimConfig.modelIndex, getCurrent = { AimConfig.modelIndex }) { idx ->
            AimConfig.modelIndex = idx
            AimConfig.model = if (idx == 1) AimConfig.MODEL_256 else AimConfig.MODEL_320
            AimConfig.input = if (idx == 1) 256 else 320
            AimConfig.save(this)
            // 模型 init / release 是同步 native 调用，放后台线程做，避免卡 UI；JniCallBack 已全局串行化
            Toast.makeText(this, "正在切换 ${AimConfig.input} 模型…", Toast.LENGTH_SHORT).show()
            Thread({
                val ok = BootInit.ensureModel(applicationContext)
                runOnUiThread {
                    CaptureService.modelReady = ok
                    CaptureService.delegateName = BootInit.backend
                    CaptureService.modelError = if (ok) null else "模型切换失败：${BootInit.backend}"
                    BootInit.steps[0].detail = AimConfig.model
                    tvSub.text = "视觉锁敌 · 陀螺仪注入引擎 · v4.0 · 大碗三角洲 ${AimConfig.input} · Root"
                    syncState()
                    refreshBootCard()
                    CaptureService.invalidateHud()
                    Toast.makeText(
                        this@MainActivity,
                        if (ok) "已切到 ${AimConfig.input} · ${BootInit.backend}" else "切换失败：${BootInit.backend}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }, "switch-model").apply { isDaemon = true; start() }
        }
        addSwitch(mdl, "强制 CPU 推理", "useCpuInference：关掉 QNN/GPU，走 CPU（更慢但兼容）", AimConfig.useCpuInference, getValue = { AimConfig.useCpuInference }) {
            AimConfig.useCpuInference = it; AimConfig.save(this)
            Thread({
                val ok = BootInit.ensureModel(applicationContext)
                runOnUiThread {
                    CaptureService.modelReady = ok
                    CaptureService.delegateName = BootInit.backend
                    CaptureService.modelError = if (ok) null else "模型重载失败：${BootInit.backend}"
                    syncState(); refreshBootCard(); CaptureService.invalidateHud()
                }
            }, "switch-backend").apply { isDaemon = true; start() }
        }
        mdl.addView(TextView(this).apply {
            text = "CPU 推理线程数（实测 4 通常快于 8）"
            textSize = 11f; setTextColor(0xFF8FA3C8.toInt())
            setPadding(0, dp(6), 0, dp(2))
        })
        val threadVals = listOf(2, 4, 6, 8)
        choiceRow(mdl, threadVals.map { "$it 线程" }, (threadVals.indexOf(AimConfig.cpuThreadCount)).coerceAtLeast(0), getCurrent = { (threadVals.indexOf(AimConfig.cpuThreadCount)).coerceAtLeast(0) }) { idx ->
            AimConfig.cpuThreadCount = threadVals[idx]; AimConfig.save(this)
            Toast.makeText(this, "重载线程数 ${AimConfig.cpuThreadCount}…", Toast.LENGTH_SHORT).show()
            Thread({
                val ok = BootInit.ensureModel(applicationContext)
                runOnUiThread {
                    CaptureService.modelReady = ok
                    CaptureService.delegateName = BootInit.backend
                    CaptureService.modelError = if (ok) null else "模型重载失败：${BootInit.backend}"
                    syncState(); refreshBootCard(); CaptureService.invalidateHud()
                }
            }, "switch-threads").apply { isDaemon = true; start() }
        }
        addSwitch(mdl, "自适应提速", "autoSpeed：40ms 延迟预算闭环，按 sqrt(40/EMA) 直接算送检半径，滞回死区 + 单帧熔断，最低 80×80（默认开）", AimConfig.autoSpeed, getValue = { AimConfig.autoSpeed }) {
            AimConfig.autoSpeed = it; AimConfig.save(this)
        }
        addSwitch(mdl, "极速模式", "fastMode：推理余量调度——可选工作按余量 2~15Hz 自适应，无几何显示时不构造检测框（默认开）", AimConfig.fastMode, getValue = { AimConfig.fastMode }) {
            AimConfig.fastMode = it; AimConfig.save(this)
            if (it) CaptureService.preview = null
            CaptureService.invalidateHud()
        }
        col.addView(mdl, lp(dp(16)))

        // ── HUD 显示开关 ──
        val sw = section("HUD 显示（大肥鱼默认全关）")
        sw.addView(TextView(this).apply {
            text = "悬浮窗绘制会被 MediaProjection 采进画面，反过来干扰模型造成闪框；大肥鱼默认全关，调试时再打开"
            textSize = 10f
            setTextColor(0xFFF87171.toInt())
            setPadding(0, dp(2), 0, dp(6))
        })
        addSwitch(sw, "显示状态栏", "showHudStatus：FPS / 推理耗时 / 陀螺仪错误 + 7 类图例", AimConfig.showHudStatus, getValue = { AimConfig.showHudStatus }) {
            AimConfig.showHudStatus = it; AimConfig.save(this); CaptureService.invalidateHud()
        }
        fun applyCaptureBox(on: Boolean) {
            AimConfig.showCaptureBox = on
            AimConfig.save(this)
            swCaptureBox?.isChecked = on
            btnCaptureBox?.text = if (on) "关闭采集框显示" else "显示采集框"
            CaptureService.invalidateHud()
        }
        swCaptureBox = addSwitch(sw, "显示采集框", "showCaptureBox：左上角缩略画面 + 采集尺寸/亮度（会被录屏采集）", AimConfig.showCaptureBox, getValue = { AimConfig.showCaptureBox }) {
            applyCaptureBox(it)
        }
        btnCaptureBox = TextView(this).apply {
            text = if (AimConfig.showCaptureBox) "关闭采集框显示" else "显示采集框"
            textSize = 13f
            typeface = Typeface.create("monospace", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = Ui.roundRect(
                this@MainActivity,
                if (AimConfig.showCaptureBox) 0x332E5EA8 else 0x335EE1FF,
                0xCC5EE1FF.toInt(), dp(10)
            )
            setTextColor(0xFFFFFFFF.toInt())
            setOnClickListener { applyCaptureBox(!AimConfig.showCaptureBox) }
        }
        sw.addView(btnCaptureBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        addSwitch(sw, "显示范围圈", "showCaptureRange：锁敌范围圆环", AimConfig.showCaptureRange, getValue = { AimConfig.showCaptureRange }) {
            AimConfig.showCaptureRange = it; AimConfig.save(this); CaptureService.invalidateHud()
        }
        addSwitch(sw, "显示检测框", "showDetectionBox：全部检测框与类别标签", AimConfig.showDetectionBox, getValue = { AimConfig.showDetectionBox }) {
            AimConfig.showDetectionBox = it; AimConfig.save(this); CaptureService.invalidateHud()
        }
        addSwitch(sw, "显示中心准星", "showCenterDot：屏幕中心点与十字", AimConfig.showCenterDot, getValue = { AimConfig.showCenterDot }) {
            AimConfig.showCenterDot = it; AimConfig.save(this); CaptureService.invalidateHud()
        }
        col.addView(sw, lp(dp(16)))

        // ── 专属版陀螺仪悬浮窗（大肥鱼悬浮窗改造）──
        val fl = section("陀螺仪悬浮窗 · 专属版")
        fl.addView(TextView(this).apply {
            text = "大肥鱼悬浮窗改造：只保留陀螺仪链路参数，可拖动 / 收起；悬浮窗改的数值会同步到这里，这里改的也会同步到悬浮窗"
            textSize = 10f
            setTextColor(0xFF66779A.toInt())
            setPadding(0, dp(2), 0, dp(4))
        })
        addSwitch(fl, "显示陀螺仪悬浮窗", "需要悬浮窗权限；打开后悬浮在屏幕左上，按住标题栏可拖动", GyroPanel.isShowing(),
            getValue = { GyroPanel.isShowing() }) { on ->
            if (on) {
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
                    try {
                        startActivity(Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        ))
                    } catch (_: Throwable) {}
                    GyroPanel.hide()
                } else if (!GyroPanel.show(this)) {
                    Toast.makeText(this, "悬浮窗打开失败", Toast.LENGTH_SHORT).show()
                }
            } else {
                GyroPanel.hide()
            }
            refreshAllFromConfig()
        }
        col.addView(fl, lp(dp(16)))

        // 7 类目标筛选：两行色块，点一下切换是否纳入可锁集合
        val clsCard = section("锁敌类别 · 点击开关")
        val chipRows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val chipViews = ArrayList<TextView>()
        val rowOrder = listOf(
            listOf(DeltaClasses.BODY, DeltaClasses.HEAD, DeltaClasses.RANGE_BODY, DeltaClasses.RANGE_HEAD),
            listOf(DeltaClasses.FRIENDLY, DeltaClasses.ITEM, DeltaClasses.INFRARED)
        )
        for (row in rowOrder) {
            val chips = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(4))
            }
            for (i in row) {
                val chip = TextView(this).apply {
                    tag = i
                    text = DeltaClasses.name(i)
                    textSize = 10.5f
                    typeface = Typeface.create("monospace", Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setPadding(dp(4), dp(7), dp(4), dp(7))
                    val on = DeltaClasses.isEnemy(i)
                    val col = DeltaClasses.color(i)
                    background = Ui.roundRect(
                        this@MainActivity,
                        if (on) (col and 0x00FFFFFF) or 0x33000000 else 0x181F33,
                        if (on) (col and 0x00FFFFFF) or 0xCC000000.toInt() else 0x303C57,
                        dp(8)
                    )
                    setTextColor(if (on) col or 0xFF000000.toInt() else 0x66779A.toInt())
                    setOnClickListener {
                        AimConfig.enemyMask = AimConfig.enemyMask xor (1 shl i)
                        AimConfig.save(this@MainActivity)
                        refreshChips(chipViews)
                    }
                }
                chipViews.add(chip)
                chips.addView(chip, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(3)
                })
            }
            chipRows.addView(chips)
        }
        clsCard.addView(chipRows)
        syncers.add { refreshChips(chipViews) }
        clsCard.addView(TextView(this).apply {
            text = "敌方 body/head/range_* 可锁；friendly/item/infrared 默认排除"
            textSize = 10f
            setTextColor(0xFF66779A.toInt())
            setPadding(0, dp(6), 0, 0)
        })
        col.addView(clsCard, lp(dp(16)))

        // 三角洲预设
        col.addView(TextView(this).apply {
            text = "▲ 三角洲行动 · 推荐起点（点一下套用整套陀螺仪参数）"
            textSize = 13f
            setTextColor(0xFF5EE1FF.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, dp(14))
            background = Ui.card(this@MainActivity)
            setOnClickListener { applyDeltaPreset() }
        }, lp(dp(16)))

        col.addView(TextView(this).apply {
            text = "调参实时生效 · 自动保存\n初始化 7 步只做静态自检；libgyro_shim.so 的注入在点「启动」后执行，注入失败会在 HUD 上标红\n不产生任何触摸事件：没有 PID 拖动、没有贝塞尔、没有扳机、没有分区"
            textSize = 11f
            setTextColor(0xFF66779A.toInt())
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        })

        setContentView(sc)
    }

    /** 陀螺仪参数改动后，如果共享区已经映射，就把命令行参数同步进去 */
    private fun pushGyroCfg() {
        AimConfig.save(this)
        val g = CaptureService.gyroRef ?: return
        if (!g.ready) return
        g.injectCommandLine(AimConfig.gyroMaxDegPerSec, AimConfig.gyroDeadbandDeg, AimConfig.gyroDegPerPx, AimConfig.gyroGain)
        g.setAxes(AimConfig.gyroYawAxis, AimConfig.gyroPitchAxis)
    }

    /** 按 BootInit 真实检测结果刷新加载条、自检行与主按钮门槛 */
    private fun refreshBootCard() {
        if (!::bootRows.isInitialized) return
        val steps = BootInit.steps
        for (i in bootViews.indices) {
            if (i >= steps.size) break
            val s = steps[i]
            val (dot, tv) = bootViews[i]
            dot.background = Ui.circle(
                when {
                    s.status == "等待" -> 0xFF5C6C8C.toInt()
                    s.ok -> 0xFF4ADE80.toInt()
                    else -> 0xFFF87171.toInt()
                }
            )
            tv.text = "${i + 1}/${steps.size}  ${s.name} · ${s.status}" +
                (if (s.detail.isNotBlank()) "  ${s.detail}" else "")
            tv.setTextColor(if (s.ok) 0xFFE8EEFF.toInt() else 0xFFF87171.toInt())
            tv.setTypeface(null, if (s.status == "等待") Typeface.NORMAL else Typeface.BOLD)
        }
        bootBar.progress = BootInit.progress
        bootBar.state = when {
            BootInit.passed -> BootProgressView.State.PASSED
            BootInit.running -> BootProgressView.State.RUNNING
            BootInit.finished -> BootProgressView.State.FAILED
            else -> BootProgressView.State.IDLE
        }
        tvBootSummary.text = BootInit.summary()
        tvBootReinit.text = "重新初始化 · 已通过 ${BootInit.okCount()}/${steps.size}"
        tvSub.text = "视觉锁敌 · 陀螺仪注入引擎 · v4.0 · 大碗三角洲 ${AimConfig.input} · Root"
        tvBootSummary.setTextColor(when {
            BootInit.passed -> 0xFF4ADE80.toInt()
            BootInit.running -> 0xFF5EE1FF.toInt()
            else -> 0xFFF87171.toInt()
        })
        if (::btn.isInitialized) {
            btn.locked = !BootInit.passed && !CaptureService.running
            btn.lockText = if (BootInit.running) "初始化中…" else "初始化未通过"
            btn.lockSub = if (BootInit.running)
                "${Math.round(BootInit.progress * 100)}% · ${BootInit.currentStage}"
            else "TAP TO REINIT ROOT"
        }
    }

    /** 点击类别 chip 后刷新全部 7 个色块的高亮/灰显状态 */
    private fun refreshChips(chips: List<TextView>) {
        for (chip in chips) {
            val i = chip.tag as? Int ?: continue
            val on = DeltaClasses.isEnemy(i)
            val col = DeltaClasses.color(i)
            chip.background = Ui.roundRect(
                this,
                if (on) (col and 0x00FFFFFF) or 0x33000000 else 0x181F33,
                if (on) (col and 0x00FFFFFF) or 0xCC000000.toInt() else 0x303C57,
                dp(8)
            )
            chip.setTextColor(if (on) col or 0xFF000000.toInt() else 0x66779A.toInt())
        }
    }

    private fun statusText() = TextView(this).apply {
        textSize = 14f
        setTextColor(0xFFE8EEFF.toInt())
        setPadding(dp(10), 0, 0, 0)
    }

    private fun statusRow(dot: View, tv: TextView) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(7), dp(4), dp(7))
        addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)))
        addView(tv)
    }

    private fun lp(bottom: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = bottom }

    private fun section(title: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = Ui.card(this@MainActivity)
        setPadding(dp(18), dp(14), dp(18), dp(14))
        addView(TextView(this@MainActivity).apply {
            text = title
            textSize = 11f
            setTextColor(0xFF8FA3C8.toInt())
            letterSpacing = 0.12f
            setPadding(0, 0, 0, dp(4))
        })
    }

    /** 分段单选（等宽一排）；点选后立刻刷新自身高亮，再回调 onPick */
    private fun choiceRow(parent: LinearLayout, labels: List<String>, current: Int,
                          getCurrent: (() -> Int)? = null,
                          onPick: (Int) -> Unit) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btns = ArrayList<TextView>(labels.size)
        fun highlight(sel: Int) {
            btns.forEachIndexed { idx, b ->
                val on = sel == idx
                b.background = Ui.roundRect(
                    this@MainActivity,
                    if (on) 0x335EE1FF else 0x181F33,
                    if (on) 0xCC5EE1FF.toInt() else 0x303C57, dp(8)
                )
                b.setTextColor(if (on) 0xFFFFFFFF.toInt() else 0xFF8899AA.toInt())
            }
        }
        labels.forEachIndexed { idx, lab ->
            val b = TextView(this).apply {
                text = lab
                textSize = 11f
                typeface = Typeface.create("monospace", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(7), dp(4), dp(7))
                setOnClickListener {
                    highlight(idx)
                    onPick(idx)
                }
            }
            btns.add(b)
            row.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(3)
            })
        }
        highlight(current)
        parent.addView(row)
        syncers.add {
            val sel = try { (getCurrent ?: { current })() } catch (_: Throwable) { current }
            highlight(sel.coerceIn(0, labels.size - 1))
        }
    }

    private fun addSlider(
        parent: LinearLayout, label: String,
        min: Float, max: Float, step: Float, value: Float,
        fmt: (Float) -> String,
        getValue: (() -> Float)? = null,
        onStop: (() -> Unit)? = null,
        onChange: (Float) -> Unit
    ) {
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val name = TextView(this).apply { text = label; textSize = 15f; setTextColor(0xFFE8EEFF.toInt()) }
        val valTv = TextView(this).apply {
            text = fmt(value)
            textSize = 14f
            setTextColor(0xFF5EE1FF.toInt())
            typeface = Typeface.create("monospace", Typeface.BOLD)
        }
        head.addView(name, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(valTv)
        parent.addView(head)

        val steps = ((max - min) / step).toInt()
        val accent = ColorStateList.valueOf(0xFF5EE1FF.toInt())
        val sb = SeekBar(this).apply {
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
                if (fromUser && !syncing) onChange(v)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                if (syncing) return
                if (onStop != null) onStop() else AimConfig.save(this@MainActivity)
            }
        })
        parent.addView(sb, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        syncers.add {
            val v = try { (getValue ?: { value })() } catch (_: Throwable) { value }
            val p = ((v - min) / step).toInt().coerceIn(0, steps)
            if (sb.progress != p) sb.progress = p
            valTv.text = fmt(v)
        }
    }

    private fun addSwitch(
        parent: LinearLayout, label: String, desc: String,
        value: Boolean,
        getValue: (() -> Boolean)? = null,
        onChange: (Boolean) -> Unit
    ): Switch {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(TextView(this).apply { text = label; textSize = 15f; setTextColor(0xFFE8EEFF.toInt()) })
        left.addView(TextView(this).apply {
            text = desc
            textSize = 11f
            setTextColor(0xFF7E92B8.toInt())
            setPadding(0, dp(2), 0, 0)
        })
        val sw = Switch(this).apply {
            isChecked = value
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
            AimConfig.save(this@MainActivity)
        }
        row.addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(sw)
        parent.addView(row)
        syncers.add {
            val v = try { (getValue ?: { value })() } catch (_: Throwable) { value }
            if (sw.isChecked != v) sw.isChecked = v
        }
        return sw
    }

    /** 三角洲行动手游推荐起点：一整套陀螺仪参数写进 AimConfig，recreate 让滑杆/开关跟着刷 */
    private fun applyDeltaPreset() {
        AimConfig.confidence = 0.35f
        AimConfig.range = 1600
        AimConfig.captureRange = 240
        AimConfig.boxAimRatio = 0.35f
        AimConfig.aimOffsetYRatio = 0.50f
        AimConfig.aimPredictionMultiplier = 0.70f
        AimConfig.priorityClass = -1
        AimConfig.enemyMask = DeltaClasses.DEFAULT_MASK
        AimConfig.targetLostTolerance = 12
        AimConfig.lockBoxThreshold = 0.40f
        AimConfig.lockCenterWeight = 0.45f
        AimConfig.convergeThresh = 3f
        AimConfig.deadzoneHoldFrames = 2
        AimConfig.kalmanPredictEnabled = true
        AimConfig.kalmanBoxSmooth = 0.60f
        AimConfig.kalmanIouThreshold = 0.20f
        AimConfig.kalmanMaxMissed = 5
        AimConfig.kalmanProcessNoise = 70f
        AimConfig.kalmanMeasureNoise = 110f
        AimConfig.gyroEnabled = true
        AimConfig.gyroHookMode = 0
        AimConfig.gyroGain = 1.0f
        AimConfig.gyroDegPerPx = 0.30f
        AimConfig.gyroDeadbandDeg = 0.05f
        AimConfig.gyroMaxDegPerSec = 3200f
        AimConfig.gyroMaxStepDeg = 6.0f
        AimConfig.gyroSmooth = 0.20f
        AimConfig.flickBoost = true
        AimConfig.flickBoostMax = 2.5f
        AimConfig.gyroPitchAxis = -1
        AimConfig.gyroYawAxis = -1
        AimConfig.gyroInvertPitch = false
        AimConfig.gyroInvertYaw = false
        AimConfig.gyroRecoilEnabled = true
        AimConfig.recoilStrength = 2.5f
        AimConfig.gyroRecoilDegPerUnit = 0.05f
        AimConfig.showCaptureRange = false; AimConfig.showDetectionBox = false
        AimConfig.showCenterDot = false
        AimConfig.save(this)
        Toast.makeText(this, "已套用三角洲陀螺仪预设", Toast.LENGTH_SHORT).show()
        recreate()
    }

    // ---------------- 状态 ----------------

    private fun onRootTap() {
        if (!BootInit.passed) {
            Toast.makeText(this, "Root 初始化未通过：正在重新初始化…", Toast.LENGTH_SHORT).show()
            BootInit.restart(this)
            refreshBootCard()
            return
        }
        if (RootBridge.connected) {
            Toast.makeText(
                this,
                RootBridge.detail.ifBlank { "root 注入已连接" },
                Toast.LENGTH_LONG
            ).show()
        } else {
            Toast.makeText(this, "正在请求 root 授权（su）…", Toast.LENGTH_SHORT).show()
            RootBridge.start(this)
        }
    }

    private fun syncState() {
        val rerr = RootBridge.lastError
        val be = RootBridge.activeBackend()
        if (!BootInit.passed) {
            when {
                BootInit.running -> {
                    dotRoot.background = Ui.circle(0xFFFFC857.toInt())
                    tvRoot.setTextColor(0xFFE8EEFF.toInt())
                    tvRoot.text = "Root 注入 · 初始化中 ${Math.round(BootInit.progress * 100)}% · ${BootInit.currentStage}"
                }
                BootInit.finished -> {
                    dotRoot.background = Ui.circle(0xFFF87171.toInt())
                    tvRoot.setTextColor(0xFFF87171.toInt())
                    tvRoot.text = "Root 注入 · 初始化未通过 · ${BootInit.failedStep.ifBlank { "未知步骤" }}（点此重跑）"
                }
                else -> {
                    dotRoot.background = Ui.circle(0xFFFFC857.toInt())
                    tvRoot.setTextColor(0xFFE8EEFF.toInt())
                    tvRoot.text = "Root 注入 · 等待初始化"
                }
            }
        } else if (RootBridge.connected) {
            dotRoot.background = Ui.circle(if (rerr != null) 0xFFFFC857.toInt() else 0xFF4ADE80.toInt())
            tvRoot.setTextColor(0xFFE8EEFF.toInt())
            val lockCnt = Integer.bitCount(AimConfig.enemyMask)
            val extras = ArrayList<String>()
            extras.add(if (AimConfig.gyroEnabled) CaptureService.gyroStats else "陀螺仪关")
            tvRoot.text = "Root 注入 · 已连接 [$be] · 锁 $lockCnt/7 类 · " + extras.joinToString(" · ") +
                (if (rerr != null) " · $rerr" else "")
        } else {
            val bad = rerr != null || RootBridge.state.startsWith("未连接")
            dotRoot.background = Ui.circle(if (bad) 0xFFF87171.toInt() else 0xFFFFC857.toInt())
            tvRoot.setTextColor(if (bad) 0xFFF87171.toInt() else 0xFFE8EEFF.toInt())
            tvRoot.text = "Root 注入 · ${RootBridge.state}"
        }

        val run = CaptureService.running
        dotRun.background = Ui.circle(if (run) 0xFF5EE1FF.toInt() else 0xFF5C6C8C.toInt())
        tvRun.text = if (run) String.format(
            "采集 %.0f FPS · 后台推理 %.0f FPS (%dms) · 目标 %d",
            CaptureService.fps, CaptureService.inferFps, CaptureService.detectMs, CaptureService.dets
        ) + (if (CaptureService.blackFrame) " · 黑帧" else "")
        else "录屏推理 · 待机"

        val err = CaptureService.modelError
        if (err != null) {
            dotModel.background = Ui.circle(0xFFF87171.toInt())
            tvModel.setTextColor(0xFFF87171.toInt())
            tvModel.text = "模型 · 失败：$err"
            if (err != lastErr) {
                lastErr = err
                Toast.makeText(this, "模型错误：$err", Toast.LENGTH_LONG).show()
            }
        } else if (run && CaptureService.modelReady) {
            dotModel.background = Ui.circle(0xFF4ADE80.toInt())
            tvModel.setTextColor(0xFFE8EEFF.toInt())
            tvModel.text = "模型 · 大碗三角洲 ${AimConfig.input} · [${CaptureService.delegateName}] · 本帧 ${CaptureService.dets} 个目标"
        } else {
            dotModel.background = Ui.circle(0xFF5C6C8C.toInt())
            tvModel.setTextColor(0xFFE8EEFF.toInt())
            tvModel.text = "模型 · 大碗三角洲 ${AimConfig.input}（7 类 · 大肥鱼 native 引擎）"
        }

        val hud = Settings.canDrawOverlays(this)
        dotHud.background = Ui.circle(if (hud) 0xFF4ADE80.toInt() else 0xFFFFC857.toInt())
        tvHud.text = if (hud) "悬浮窗 HUD · 已授权" else "悬浮窗 HUD · 未授权（点此授权）"

        btn.running = run
        refreshBootCard()
    }

    private fun onMainClick() {
        if (CaptureService.running) {
            stopService(Intent(this, CaptureService::class.java))
            h.postDelayed({ syncState() }, 300)
            return
        }
        if (!BootInit.passed) {
            val msg = BootInit.lastError?.let { "Root 初始化未通过：$it，正在重新初始化…" }
                ?: "Root 初始化中 ${(BootInit.progress * 100).toInt()}%，请等加载条通过…"
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            BootInit.restart(this)
            refreshBootCard()
            return
        }
        if (!AimConfig.gyroEnabled) {
            Toast.makeText(this, "陀螺仪注入总开关没开，先把开关打开（不看屏幕也能锁敌，但没有执行通道）", Toast.LENGTH_LONG).show()
        }
        if (!RootBridge.connected) RootBridge.start(this)
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
            try {
                startActivity(Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                ))
            } catch (_: Throwable) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            }
            return
        }
        requestProjection()
    }

    /** 弹系统录屏授权框 */
    private fun requestProjection() {
        val m = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(m.createScreenCaptureIntent(), REQ_CAPTURE)
    }

    private fun startCapture(code: Int, data: Intent?) {
        val i = Intent(this, CaptureService::class.java)
            .setAction(CaptureService.ACTION_START)
            .putExtra(CaptureService.EXTRA_RESULT, code)
        if (data != null) i.putExtra(CaptureService.EXTRA_DATA, data)
        startForegroundService(i)
        h.postDelayed({ syncState() }, 400)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        if (resultCode == RESULT_OK && data != null) {
            ProjectionHolder.grant(resultCode, data)
            startCapture(resultCode, data)
        } else {
            ProjectionHolder.clear()
            Toast.makeText(this, "未授权录屏，无法开始锁敌", Toast.LENGTH_LONG).show()
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()
}
