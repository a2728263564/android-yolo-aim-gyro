package com.dafeiyu

import android.content.Context

/**
 * 运行配置（陀螺仪专版）。
 * 只保留陀螺仪链路真正会用到的字段：目标识别 / 锁定 / 轨迹预测 / 陀螺仪注入 / HUD / 推理后端。
 * 触摸注入所需的 PID、贝塞尔、手指分区、扳机、贴边回锚、晃动、跟枪速度等字段全部删除；
 * 键名仍与大肥鱼 AppConfig 对齐，方便沿用旧配置。
 */
object AimConfig {
    const val MODEL_320 = "Dawan_0121_v11s_320_float32.tflite"
    const val MODEL_256 = "Dawan_0121_v11s_256_float32.tflite"

    // ── 模型与识别 ──
    @Volatile var model = MODEL_320
    @Volatile var modelIndex = 0
    @Volatile var input = 320
    @Volatile var enemyMask = DeltaClasses.DEFAULT_MASK
    @Volatile var confidence = 0.35f

    // ── 锁定与瞄准点 ──
    @Volatile var range = 1600                    // 锁敌范围圈半径 px（屏幕像素，与送检 ROI 独立）
    @Volatile var captureRange = 240              // 大肥鱼 cachedRangePx：送模型的中心截取半径 px（默认 240 → 480×480 ROI）
    @Volatile var boxAimRatio = 0.35f             // 框内瞄准比例
    @Volatile var aimOffsetYRatio = 0.50f         // 纵向偏移比例
    @Volatile var priorityClass = -1              // 优先类别（-1 关闭）
    @Volatile var aimPredictionMultiplier = 0.70f // 轨迹预测倍率
    @Volatile var targetLostTolerance = 12        // 目标丢失容忍帧数（甩枪/快速转视角时防掉锁）
    @Volatile var lockBoxThreshold = 0.40f        // 锁框匹配阈值（放宽以扛住快速转视角的 IoU 骤降）
    @Volatile var lockCenterWeight = 0.45f        // 锁框中心权重
    @Volatile var convergeThresh = 3f             // 收敛阈值 px
    @Volatile var deadzoneHoldFrames = 2          // 死区保持帧数

    // ── Kalman 追踪（默认值对齐大肥鱼 KalmanObjectTracker 构造器）──
    @Volatile var kalmanPredictEnabled = true
    @Volatile var kalmanBoxSmooth = 0.60f         // 大肥鱼默认 0.6
    @Volatile var kalmanIouThreshold = 0.20f      // 大肥鱼默认 0.2
    @Volatile var kalmanMaxMissed = 5             // 大肥鱼默认 5
    @Volatile var kalmanProcessNoise = 70f        // 大肥鱼默认 70（过程噪声，协方差递推）
    @Volatile var kalmanMeasureNoise = 110f       // 大肥鱼默认 110（量测噪声，决定卡尔曼增益）

    // ── 陀螺仪注入（唯一的瞄准执行通道）──
    @Volatile var gyroEnabled = true              // 陀螺仪链路总开关
    @Volatile var gyroHookMode = 0                // 0=目标进程, 1=system_server
    @Volatile var gyroTargetPackage = "com.tencent.tmgp.dfm"
    @Volatile var gyroGain = 1.0f
    @Volatile var gyroDegPerPx = 0.30f
    @Volatile var gyroDeadbandDeg = 0.05f
    @Volatile var gyroMaxDegPerSec = 3200f
    @Volatile var gyroMaxStepDeg = 6.0f
    @Volatile var gyroSmooth = 0.20f
    @Volatile var flickBoost = true               // 甩枪加速：大误差时临时提增益/限速/单步并降平滑
    @Volatile var flickBoostMax = 2.5f            // 甩枪最大倍率
    @Volatile var gyroPitchAxis = -1              // -1 = 交给 shim 自动判定
    @Volatile var gyroYawAxis = -1
    @Volatile var gyroInvertPitch = false
    @Volatile var gyroInvertYaw = false
    // 大肥鱼 recoilEnabled / recoilStrength / gyroRecoilDegPerUnit 三件套
    @Volatile var gyroRecoilEnabled = true        // 陀螺仪压枪总开关（对齐大肥鱼 recoilEnabled）
    @Volatile var recoilStrength = 2.5f           // 压枪强度倍率（对齐大肥鱼 recoilStrength）
    @Volatile var gyroRecoilDegPerUnit = 0.05f    // 每 16ms 基础抬枪角（大肥鱼默认 0.05°）

    // ── HUD 显示开关 ──
    // 大肥鱼原版口径：悬浮窗绘制会被 MediaProjection 采进画面反过来干扰模型导致闪框，默认全关
    @Volatile var showHudStatus = true            // 仅状态栏（FPS/延迟/错误/采集缩略），不画检测框
    @Volatile var showCaptureBox = true           // 左上角采集缩略框 + 尺寸/亮度
    @Volatile var showCaptureRange = false
    @Volatile var showDetectionBox = false
    @Volatile var showCenterDot = false

    // ── 推理后端 ──
    @Volatile var useCpuInference = false
    @Volatile var cpuThreadCount = 4
    @Volatile var autoSpeed = true                // 自适应提速：延迟预算 40ms + sqrt(TARGET/EMA) 平方根比例控制送检半径
    @Volatile var fastMode = true                 // 极速模式：推理余量调度可选工作（2~15Hz 自适应）+ 无几何时不构造框

    private const val P = "aim_cfg"
    private const val V = 26

    // ── 变更通知：主页 ↔ 专属版陀螺仪悬浮窗双向同步 ──
    @Volatile var rev: Long = 0L
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun addListener(l: () -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    /** 任一方改了配置后调用：rev++ 并通知所有监听者把界面刷成最新值（监听者只读，不再回写） */
    fun notifyChanged() {
        rev++
        for (l in listeners) {
            try { l() } catch (_: Throwable) {}
        }
    }

    /** 全部持久化键；旧版触摸参数键在 load 时顺手清掉，不留在 SharedPreferences 里 */
    private val KEYS = setOf(
        "modelIndex", "enemyMask", "confidence",
        "range", "captureRange", "boxAimRatio", "aimOffsetYRatio", "priorityClass", "aimPredictionMultiplier",
        "targetLostTolerance", "lockBoxThreshold", "lockCenterWeight", "convergeThresh", "deadzoneHoldFrames",
        "kalmanPredictEnabled", "kalmanBoxSmooth", "kalmanIouThreshold", "kalmanMaxMissed",
        "kalmanProcessNoise", "kalmanMeasureNoise",
        "gyroEnabled", "gyroHookMode", "gyroTargetPackage", "gyroGain", "gyroDegPerPx", "gyroDeadbandDeg",
        "gyroMaxDegPerSec", "gyroMaxStepDeg", "gyroSmooth", "flickBoost", "flickBoostMax",
        "gyroPitchAxis", "gyroYawAxis",
        "gyroInvertPitch", "gyroInvertYaw", "gyroRecoilEnabled", "recoilStrength", "gyroRecoilDegPerUnit",
        "showHudStatus", "showCaptureBox", "showCaptureRange", "showDetectionBox", "showCenterDot",
        "useCpuInference", "cpuThreadCount", "autoSpeed", "fastMode"
    )

    fun load(ctx: Context) {
        val sp = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)
        // v26：Kalman 对齐大肥鱼默认（boxSmooth 0.6 / IoU 0.2 / maxMissed 5 / 过程噪声 70 / 量测噪声 110）
        val migrate = sp.getInt("ver", 0) < V
        confidence = sp.getFloat("confidence", confidence)
        enemyMask = sp.getInt("enemyMask", DeltaClasses.DEFAULT_MASK) and ((1 shl DeltaClasses.COUNT) - 1)
        modelIndex = if (migrate) 0 else sp.getInt("modelIndex", 0)
        model = if (modelIndex == 1) MODEL_256 else MODEL_320
        input = if (modelIndex == 1) 256 else 320
        range = sp.getInt("range", range)
        captureRange = if (migrate) 240 else sp.getInt("captureRange", captureRange).coerceIn(50, 800)
        boxAimRatio = sp.getFloat("boxAimRatio", boxAimRatio)
        aimOffsetYRatio = sp.getFloat("aimOffsetYRatio", aimOffsetYRatio)
        priorityClass = sp.getInt("priorityClass", priorityClass)
        aimPredictionMultiplier = sp.getFloat("aimPredictionMultiplier", aimPredictionMultiplier)
        targetLostTolerance = sp.getInt("targetLostTolerance", targetLostTolerance)
        lockBoxThreshold = sp.getFloat("lockBoxThreshold", lockBoxThreshold)
        lockCenterWeight = sp.getFloat("lockCenterWeight", lockCenterWeight)
        convergeThresh = sp.getFloat("convergeThresh", convergeThresh)
        deadzoneHoldFrames = sp.getInt("deadzoneHoldFrames", deadzoneHoldFrames)
        kalmanPredictEnabled = sp.getBoolean("kalmanPredictEnabled", kalmanPredictEnabled)
        kalmanBoxSmooth = if (migrate) 0.60f else sp.getFloat("kalmanBoxSmooth", kalmanBoxSmooth)
        kalmanIouThreshold = if (migrate) 0.20f else sp.getFloat("kalmanIouThreshold", kalmanIouThreshold)
        kalmanMaxMissed = if (migrate) 5 else sp.getInt("kalmanMaxMissed", kalmanMaxMissed)
        kalmanProcessNoise = if (migrate) 70f else sp.getFloat("kalmanProcessNoise", kalmanProcessNoise)
        kalmanMeasureNoise = if (migrate) 110f else sp.getFloat("kalmanMeasureNoise", kalmanMeasureNoise)
        gyroEnabled = sp.getBoolean("gyroEnabled", gyroEnabled)
        gyroHookMode = sp.getInt("gyroHookMode", gyroHookMode)
        gyroTargetPackage = sp.getString("gyroTargetPackage", gyroTargetPackage) ?: gyroTargetPackage
        gyroGain = sp.getFloat("gyroGain", gyroGain)
        gyroDegPerPx = sp.getFloat("gyroDegPerPx", gyroDegPerPx)
        gyroDeadbandDeg = sp.getFloat("gyroDeadbandDeg", gyroDeadbandDeg)
        gyroMaxDegPerSec = sp.getFloat("gyroMaxDegPerSec", gyroMaxDegPerSec)
        gyroMaxStepDeg = sp.getFloat("gyroMaxStepDeg", gyroMaxStepDeg)
        gyroSmooth = sp.getFloat("gyroSmooth", gyroSmooth)
        flickBoost = sp.getBoolean("flickBoost", flickBoost)
        flickBoostMax = sp.getFloat("flickBoostMax", flickBoostMax).coerceIn(1f, 4f)
        gyroPitchAxis = sp.getInt("gyroPitchAxis", gyroPitchAxis)
        gyroYawAxis = sp.getInt("gyroYawAxis", gyroYawAxis)
        gyroInvertPitch = sp.getBoolean("gyroInvertPitch", gyroInvertPitch)
        gyroInvertYaw = sp.getBoolean("gyroInvertYaw", gyroInvertYaw)
        gyroRecoilEnabled = sp.getBoolean("gyroRecoilEnabled", gyroRecoilEnabled)
        recoilStrength = sp.getFloat("recoilStrength", recoilStrength).coerceIn(0f, 8f)
        gyroRecoilDegPerUnit = sp.getFloat("gyroRecoilDegPerUnit", gyroRecoilDegPerUnit)
        showHudStatus = sp.getBoolean("showHudStatus", showHudStatus)
        showCaptureBox = sp.getBoolean("showCaptureBox", showCaptureBox)
        showCaptureRange = sp.getBoolean("showCaptureRange", showCaptureRange)
        showDetectionBox = sp.getBoolean("showDetectionBox", showDetectionBox)
        showCenterDot = sp.getBoolean("showCenterDot", showCenterDot)
        useCpuInference = if (migrate) false else sp.getBoolean("useCpuInference", useCpuInference)
        cpuThreadCount = if (migrate) 4 else sp.getInt("cpuThreadCount", cpuThreadCount).coerceIn(1, 8)
        autoSpeed = sp.getBoolean("autoSpeed", autoSpeed)
        fastMode = sp.getBoolean("fastMode", fastMode)
        val ed = sp.edit()
        for (k in sp.all.keys) if (k !in KEYS && k != "ver") ed.remove(k)
        ed.putInt("ver", V).apply()
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences(P, Context.MODE_PRIVATE).edit()
            .putInt("modelIndex", modelIndex).putInt("enemyMask", enemyMask)
            .putFloat("confidence", confidence)
            .putInt("range", range).putInt("captureRange", captureRange).putFloat("boxAimRatio", boxAimRatio)
            .putFloat("aimOffsetYRatio", aimOffsetYRatio).putInt("priorityClass", priorityClass)
            .putFloat("aimPredictionMultiplier", aimPredictionMultiplier)
            .putInt("targetLostTolerance", targetLostTolerance)
            .putFloat("lockBoxThreshold", lockBoxThreshold).putFloat("lockCenterWeight", lockCenterWeight)
            .putFloat("convergeThresh", convergeThresh).putInt("deadzoneHoldFrames", deadzoneHoldFrames)
            .putBoolean("kalmanPredictEnabled", kalmanPredictEnabled).putFloat("kalmanBoxSmooth", kalmanBoxSmooth)
            .putFloat("kalmanIouThreshold", kalmanIouThreshold).putInt("kalmanMaxMissed", kalmanMaxMissed)
            .putFloat("kalmanProcessNoise", kalmanProcessNoise).putFloat("kalmanMeasureNoise", kalmanMeasureNoise)
            .putBoolean("gyroEnabled", gyroEnabled).putInt("gyroHookMode", gyroHookMode)
            .putString("gyroTargetPackage", gyroTargetPackage).putFloat("gyroGain", gyroGain)
            .putFloat("gyroDegPerPx", gyroDegPerPx).putFloat("gyroDeadbandDeg", gyroDeadbandDeg)
            .putFloat("gyroMaxDegPerSec", gyroMaxDegPerSec).putFloat("gyroMaxStepDeg", gyroMaxStepDeg)
            .putFloat("gyroSmooth", gyroSmooth).putBoolean("flickBoost", flickBoost)
            .putFloat("flickBoostMax", flickBoostMax).putInt("gyroPitchAxis", gyroPitchAxis)
            .putInt("gyroYawAxis", gyroYawAxis).putBoolean("gyroInvertPitch", gyroInvertPitch)
            .putBoolean("gyroInvertYaw", gyroInvertYaw)
            .putBoolean("gyroRecoilEnabled", gyroRecoilEnabled)
            .putFloat("recoilStrength", recoilStrength)
            .putFloat("gyroRecoilDegPerUnit", gyroRecoilDegPerUnit)
            .putBoolean("showHudStatus", showHudStatus).putBoolean("showCaptureBox", showCaptureBox)
            .putBoolean("showCaptureRange", showCaptureRange).putBoolean("showDetectionBox", showDetectionBox)
            .putBoolean("showCenterDot", showCenterDot)
            .putBoolean("useCpuInference", useCpuInference).putInt("cpuThreadCount", cpuThreadCount)
            .putBoolean("autoSpeed", autoSpeed)
            .putBoolean("fastMode", fastMode)
            .putInt("ver", V).apply()
        notifyChanged()
    }
}
