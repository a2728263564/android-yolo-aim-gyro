package com.dafeiyu

import android.graphics.RectF
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 陀螺仪瞄准引擎（唯一执行通道 = 陀螺仪）。
 *
 * 链路：检测框 → Kalman 轨迹 → 选目标（trackId 优先 / 锁框评分 / 最近距离）
 *      → 算瞄准点 → 像素误差 → 角度增量 → GyroController.pulse() 写共享区
 *      → libgyro_shim.so 把角度注入游戏传感器流。
 *
 * 这里不再有任何触摸注入：没有 PID 拖动、没有贝塞尔、没有 DOWN/MOVE/UP、
 * 没有扳机触点，也没有「陀螺仪没就绪就回退 PID」的降级路径 —— 陀螺仪没就绪就什么都不做。
 */
class AimEngine {
    private var lockedTrackId = -1
    private var lockedRect: RectF? = null
    private var lostFrames = 0
    private var lastTarget: Detection? = null
    private var deadMs = 0f
    private var smoothYaw = 0f
    private var smoothPitch = 0f
    private var lastGyroTry = 0L
    private var lastStepT = 0L

    // ── 大肥鱼 AimController.updatePredictionState：按目标轨迹做逐帧平滑的提前量速度（px/推理帧）──
    private var predTrackId = -1
    private var predLabel = -1
    private var predTargetX = Float.NaN
    private var predTargetY = Float.NaN
    private var predVelX = 0f
    private var predVelY = 0f

    /** 当前锁定目标到准星的像素误差（HUD 显示用） */
    @Volatile var lockErrPx = 0f
    /** 最近一次写出的 yaw / pitch 脉冲（HUD 调试显示，确认上下轴是否在输出） */
    @Volatile var lastYawPulse = 0f
    @Volatile var lastPitchPulse = 0f
    /** 本帧是否真的往共享区写了脉冲 */
    @Volatile var pulsing = false

    private val tracker = KalmanTracker()
    var gyro = GyroController()

    fun reset() {
        lockedTrackId = -1; lockedRect = null; lostFrames = 0; deadMs = 0f
        lastTarget = null
        smoothYaw = 0f; smoothPitch = 0f
        lastStepT = 0L; lastGyroTry = 0L
        lockErrPx = 0f; pulsing = false
        predTrackId = -1; predLabel = -1
        predTargetX = Float.NaN; predTargetY = Float.NaN
        predVelX = 0f; predVelY = 0f
        tracker.reset()
    }

    /** 大肥鱼 lockedBoxScore 精确公式：IoU*(1-w) + 中心评分*w */
    fun lockedBoxScore(a: RectF, b: RectF): Float {
        val ix = max(0f, min(a.right, b.right) - max(a.left, b.left))
        val iy = max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val inter = ix * iy
        val areaA = max(1f, a.width() * a.height())
        val areaB = max(1f, b.width() * b.height())
        val union = max(1f, areaA + areaB - inter)
        val iouScore = inter / union
        val centerDist = hypot(a.centerX() - b.centerX(), a.centerY() - b.centerY())
        val normalized = min(1f, centerDist / max(1f, sqrt(areaA)))
        val centerScore = 1f - normalized
        val w = AimConfig.lockCenterWeight.coerceIn(0f, 1f)
        return iouScore * (1f - w) + centerScore * w
    }

    private fun rectOf(d: Detection) =
        RectF(d.cx - d.w / 2, d.cy - d.h / 2, d.cx + d.w / 2, d.cy + d.h / 2)

    /** 大肥鱼 matchLockedBox：选评分最高且 >= lockBoxThreshold 的框 */
    fun matchLockedBox(dets: List<Detection>, lock: RectF): Detection? {
        var best: Detection? = null
        var bestScore = 0f
        for (d in dets) {
            val s = lockedBoxScore(rectOf(d), lock)
            if (s > bestScore) { bestScore = s; best = d }
        }
        return if (bestScore >= AimConfig.lockBoxThreshold.coerceIn(0f, 1f)) best else null
    }

    /** 大肥鱼 selectRawTarget：trackId 优先 → matchLockedBox → 最近距离 */
    fun selectRawTarget(dets: List<Detection>, cx: Float, cy: Float): Detection? {
        if (lockedTrackId >= 0) {
            val byId = dets.firstOrNull { it.trackId == lockedTrackId }
            if (byId != null) return byId
        }
        lockedRect?.let { lock ->
            val m = matchLockedBox(dets, lock)
            if (m != null) return m
        }
        lockedTrackId = -1; lockedRect = null
        var best: Detection? = null
        var bestD = Float.MAX_VALUE
        for (d in dets) {
            if (!DeltaClasses.isEnemy(d.cls)) continue
            val dist = (d.cx - cx) * (d.cx - cx) + (d.cy - cy) * (d.cy - cy)
            if (dist < bestD) { bestD = dist; best = d }
        }
        return best
    }

    /** Kalman 平滑预测（HUD 与选目标共用同一份轨迹结果） */
    fun track(raw: List<Detection>): List<Detection> = tracker.update(raw)

    /** 当前轨迹速度（px/s），供 120Hz 控制线程在两次推理之间外推目标位置 */
    fun velocity(trackId: Int): Pair<Float, Float>? = tracker.velocity(trackId)

    /** 选目标：范围圈内 + 优先类别 + 丢失容忍（range 是屏幕像素，按采集缩放换算到捕获坐标） */
    fun pick(dets: List<Detection>, w: Int, h: Int, screenW: Int): Detection? {
        val cx = w / 2f
        val cy = h / 2f
        val radius = AimConfig.range.toFloat() * (w.toFloat() / screenW.coerceAtLeast(1))
        // 大肥鱼 selectTarget：missedFrames > 0 的轨迹（漏检外推框）不参与选目标，
        // 否则会锁到幽灵框、到处乱转；这类帧走下面的丢失容忍分支沿用上一帧目标。
        val cand = dets.filter {
            DeltaClasses.isEnemy(it.cls) && it.missed == 0 &&
                hypot(it.cx - cx, aimY(it) - cy) <= radius
        }
        val prioritized = if (AimConfig.priorityClass >= 0) {
            val p = cand.filter { it.cls == AimConfig.priorityClass }
            if (p.isNotEmpty()) p else cand
        } else cand
        val sel = selectRawTarget(prioritized, cx, cy)
        if (sel == null) {
            lostFrames++
            val keep = lastTarget
            if (keep != null && lostFrames <= AimConfig.targetLostTolerance) return keep
            lockedTrackId = -1; lockedRect = null; lastTarget = null
            return null
        }
        lostFrames = 0
        lastTarget = sel
        lockedTrackId = sel.trackId
        lockedRect = rectOf(sel)
        // 大肥鱼 selectTarget：选中目标后立刻 updatePredictionState(det, aimX, aimY)
        updatePredictionState(sel, sel.cx, aimY(sel))
        return sel
    }

    /**
     * 大肥鱼 AimController.updatePredictionState：
     *   同一 trackId + 同一类别 → 提前量速度按 0.65 旧 + 0.35 新帧位移 平滑；
     *   若 Kalman 速度近似为 0 则直接用 Kalman 速度（px/s ÷ 60 → px/推理帧）；
     *   换了目标 → 重置为目标当前瞄准点、速度清零。
     */
    private fun updatePredictionState(det: Detection, x: Float, y: Float) {
        if (det.trackId < 0) {
            predTrackId = -1; predLabel = -1
            predTargetX = Float.NaN; predTargetY = Float.NaN
            predVelX = 0f; predVelY = 0f
            return
        }
        val v = tracker.velocity(det.trackId)
        val kvx = v?.first ?: 0f
        val kvy = v?.second ?: 0f
        if (det.trackId == predTrackId && det.cls == predLabel &&
            !predTargetX.isNaN() && !predTargetY.isNaN()
        ) {
            if (abs(kvx) > 0.001f || abs(kvy) > 0.001f) {
                predVelX = predVelX * 0.65f + (x - predTargetX) * 0.35f
                predVelY = predVelY * 0.65f + (y - predTargetY) * 0.35f
            } else {
                predVelX = kvx / 60f
                predVelY = kvy / 60f
            }
            predTargetX = x
            predTargetY = y
        } else {
            predTrackId = det.trackId
            predLabel = det.cls
            predTargetX = x
            predTargetY = y
            predVelX = 0f
            predVelY = 0f
        }
    }

    /** 大肥鱼 predictedVelocityX/Y（px/推理帧），供 120Hz 控制线程做两次推理之间的外推 */
    fun predictedVelocity(): Pair<Float, Float> = predVelX to predVelY

    /** 大肥鱼 computeAimPoint 精确公式：cy + h*(0.5 - boxAimRatio - aimOffsetYRatio) */
    fun aimY(d: Detection): Float = d.cy + d.h * (0.5f - AimConfig.boxAimRatio - AimConfig.aimOffsetYRatio)

    /**
     * 每帧推进：算误差 → 写陀螺仪脉冲。
     * 返回 Unit：本引擎不产生任何触摸位移，调用方不需要再决定往哪儿注入。
     */
    fun step(target: Detection?, w: Int, h: Int, screenW: Int, screenH: Int) {
        if (target == null) {
            deadMs = 0f
            lockErrPx = 0f
            lastYawPulse = 0f; lastPitchPulse = 0f
            pulsing = false
            smoothYaw = 0f; smoothPitch = 0f
            lastStepT = 0L
            gyro.clearPulse()
            return
        }
        val kx = screenW.toFloat() / w
        val ky = screenH.toFloat() / h
        val tx = target.cx * kx
        val ty = aimY(target) * ky
        val errX = tx - screenW / 2f
        val errY = ty - screenH / 2f
        val dist = hypot(errX.toDouble(), errY.toDouble()).toFloat()
        lockErrPx = dist

        val now = SystemClock.uptimeMillis()
        // 控制线程 8ms（120Hz，对齐 120Hz 陀螺仪）；首帧按 8ms 估
        val dt = if (lastStepT == 0L) 8f else (now - lastStepT).toFloat().coerceIn(2f, 100f)
        lastStepT = now

        // 大肥鱼 executeAimingGyro：逐轴用 convergeThresh 归零；两轴都归零 → 清脉冲直接返回（不再叠压枪）
        val ex = if (abs(errX) < AimConfig.convergeThresh) 0f else errX
        val ey = if (abs(errY) < AimConfig.convergeThresh) 0f else errY
        if (ex == 0f && ey == 0f) {
            // 死区保持按时间累计（deadzoneHoldFrames 以 16ms/帧 计），120Hz 下不会缩水一半
            deadMs += dt
            if (deadMs >= AimConfig.deadzoneHoldFrames * 16f) {
                smoothYaw = 0f; smoothPitch = 0f
                lastYawPulse = 0f; lastPitchPulse = 0f
                gyro.clearPulse()
                pulsing = false
                return
            }
        } else deadMs = 0f

        stepGyro(ex, ey, dt)
    }

    /** 陀螺仪没就绪就什么都不做（不再回退 PID 拖动）；初始化走 su，节流到 2s 一次 */
    private fun ensureGyro(): Boolean {
        if (!AimConfig.gyroEnabled) return false
        if (gyro.ready) return true
        val t = SystemClock.uptimeMillis()
        if (t - lastGyroTry >= 2000L) {
            lastGyroTry = t
            gyro.init()
        }
        return gyro.ready
    }

    /**
     * 大肥鱼 executeAimingGyro 压枪口径：recoilStrength × gyroRecoilDegPerUnit，按 dt 折算到每帧；
     * 反转/轴映射在最终 pulse 前统一作用于 pitch，所以压枪也跟着走（不单独硬编码方向）。
     */
    private fun recoilDeg(dt: Float): Float {
        if (!AimConfig.gyroRecoilEnabled || !ensureGyro()) return 0f
        // 大肥鱼 executeAimingGyro：每个推理帧叠加一次 recoilStrength × gyroRecoilDegPerUnit。
        // 这里是 120Hz 控制线程，必须按「每推理间隔一次」折算，否则每 8ms 都加一次 ≈ 120 倍压枪，
        // 俯仰会被顶到固定偏差上（水平正常、上下不跟手）。
        val frameMs = (1000f / CaptureService.inferFps.coerceAtLeast(1f)).coerceIn(16f, 500f)
        var r = AimConfig.recoilStrength.coerceIn(0f, 8f) *
            AimConfig.gyroRecoilDegPerUnit * (dt / frameMs)
        if (AimConfig.gyroPitchAxis == 2) r = -r
        if (AimConfig.gyroInvertPitch) r = -r
        return r
    }

    /** 像素误差 → 角度增量：degPerPx*gain 换算，再按轴映射/反转/限速/单步/死区/平滑处理 */
    private fun stepGyro(errX: Float, errY: Float, dt: Float) {
        if (!ensureGyro()) {
            pulsing = false
            return
        }
        // 甩枪加速：手动快速转视角时像素误差骤增，按误差分段放大增益/限速/单步并压低平滑滞后
        val errDist = hypot(errX.toDouble(), errY.toDouble()).toFloat()
        val boost = if (AimConfig.flickBoost && errDist > 120f) {
            1f + ((errDist - 120f) / 380f).coerceIn(0f, 1f) *
                (AimConfig.flickBoostMax.coerceIn(1f, 4f) - 1f)
        } else 1f
        val k = AimConfig.gyroDegPerPx * AimConfig.gyroGain * boost
        var yaw = (errX * k) * (dt / 1000f)
        var pitch = (errY * k) * (dt / 1000f)
        // 轴映射：0=X 1=Y 2=Z，按 gyroYawAxis/gyroPitchAxis 决定正负
        if (AimConfig.gyroYawAxis == 2) yaw = -yaw
        if (AimConfig.gyroPitchAxis == 2) pitch = -pitch
        if (AimConfig.gyroInvertYaw) yaw = -yaw
        if (AimConfig.gyroInvertPitch) pitch = -pitch
        // 大肥鱼 executeAimingGyro 在 App 侧不做 deadband、也不做 maxDegPerSec 限速：
        // 两者都是写进共享区（44/48）由 shim 统一处理。之前 App 侧按每步 0.05° 再砍一次，
        // 小目标（瞄准点偏移 0.35×h）的 pitch 每步常小于 0.05° 被直接清零 → 水平能动、上下不动。
        // 单步上限按 dt/16 折算：120Hz 每步只有 8ms，按比例缩放后每秒上限与 60Hz 时一致。
        val stepScale = (dt / 16f).coerceIn(0.25f, 2f)
        val maxStep = AimConfig.gyroMaxStepDeg.coerceIn(0.05f, 30f) * boost * stepScale
        yaw = yaw.coerceIn(-maxStep, maxStep)
        pitch = pitch.coerceIn(-maxStep, maxStep)
        // 低通系数按时间折算：gs^(dt/16)，120Hz 下每步更轻、但时间常数与 60Hz 一致，不会因为节拍翻倍而变迟钝/变灵敏
        val gsBase = (AimConfig.gyroSmooth.coerceIn(0f, 0.95f) / boost).coerceIn(0f, 0.95f)
        val gs = if (gsBase <= 0f) 0f else Math.pow(gsBase.toDouble(), (dt / 16f).toDouble()).toFloat().coerceIn(0f, 0.99f)
        smoothYaw = (smoothYaw * gs + yaw * (1f - gs)).coerceIn(-maxStep, maxStep)
        smoothPitch = (smoothPitch * gs + pitch * (1f - gs)).coerceIn(-maxStep, maxStep)
        val recoil = recoilDeg(dt)
        val pitchOut = smoothPitch + recoil
        lastYawPulse = smoothYaw
        lastPitchPulse = pitchOut
        gyro.pulse(smoothYaw, pitchOut)
        pulsing = smoothYaw != 0f || pitchOut != 0f
    }
}
