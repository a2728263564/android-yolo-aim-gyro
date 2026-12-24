package com.dafeiyu

import android.graphics.RectF
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 大肥鱼 1.02.95 `KalmanObjectTracker` / `TrackedObject` 逐项对接实现（重写版）。
 *
 * 状态与协方差（与原版字段完全同构）：
 *   state[4]      = [cx, cy, vx, vy]          （位置 px，速度 px/s）
 *   covariance[4] = [px, py, pvx, pvy]        （对角近似，无交叉项）
 *
 * 预测（每帧先跑一遍所有轨迹）：
 *   dt = (now − lastUpdateMs) / 1000，夹在 [0, 0.2]
 *   cx += vx·dt；cy += vy·dt
 *   cov[0] += cov[2]·dt² + q；cov[1] += cov[3]·dt² + q；cov[2] += q；cov[3] += q
 *   box 由 state ± w/2, h/2 重新生成
 *
 * 匹配（原版逐行）：
 *   对每个检测，在「同类别、未被占用、IoU ≥ matchIouThreshold」的轨迹里找评分最高的一条：
 *     score = 0.75·IoU + 0.25·centerScore
 *     centerScore = max(0, 1 − dist / (2·max(检测框宽, 高) + 1))
 *   （旧实现不看类别、只按 IoU 贪心，头/身框会互相串轨，每帧多出一批新轨迹 → 满屏乱框）
 *
 * 量测更新（已匹配轨迹）：
 *   gainX = cov[0] / (cov[0] + r)；gainY = cov[1] / (cov[1] + r)
 *   state[0] += (cx − state[0])·gainX；state[1] += (cy − state[1])·gainY
 *   vx = vx·0.55 + ((state[0]新 − state[0]旧) / dt)·0.45；vy 同理（dt 夹在 [0.001, 0.2]）
 *   cov[0] *= (1 − gainX)；cov[1] *= (1 − gainY)
 *   w = w·(1 − boxSmooth) + 检测宽·boxSmooth；h 同理
 *   box = 检测框原样（匹配帧不做位置平滑，和原版 setBox(RectF(rect)) 一致）
 *   missed = 0；score = 检测 score；lastUpdateMs = now
 *
 * 未匹配轨迹：missed++；box 用 state ± w/2,h/2 重建（漏检外推框）；score *= 0.85；lastUpdateMs = now
 * 未匹配检测：新建轨迹，state = [cx, cy, 0, 0]，covariance = [0, 0, 0, 0]，missed = 0
 * 清理：missed > maxMissed 或 w ≤ 0 或 h ≤ 0 的轨迹删除
 * 输出：每条轨迹一个 Detection（box 原样 + trackId + missed）；关闭预测时 reset 并原样返回检测
 */
class TrackedBox(
    val trackId: Int,
    val cls: Int,
    var conf: Float,
    var w: Float,
    var h: Float,
    cx: Float,
    cy: Float,
    var lastMs: Long
) {
    /** [cx, cy, vx, vy] */
    val state = floatArrayOf(cx, cy, 0f, 0f)
    /** [px, py, pvx, pvy] */
    val cov = floatArrayOf(0f, 0f, 0f, 0f)
    /** 当前输出框：匹配帧 = 检测框原样，漏检帧 = 状态预测框 */
    val box = RectF(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
    var missed = 0

    val vx: Float get() = state[2]
    val vy: Float get() = state[3]

    /** 用 state 重建预测框（预测步 / 漏检帧） */
    fun rebuildBoxFromState() {
        box.set(state[0] - w / 2f, state[1] - h / 2f, state[0] + w / 2f, state[1] + h / 2f)
    }
}

class KalmanTracker {
    private var nextId = 1
    private val tracks = ArrayList<TrackedBox>()

    fun reset() {
        tracks.clear()
        nextId = 1
    }

    /** 指定轨迹的当前速度（px/s），供 120Hz 控制线程在两次推理之间外推目标位置 */
    fun velocity(trackId: Int): Pair<Float, Float>? {
        val t = tracks.firstOrNull { it.trackId == trackId } ?: return null
        return t.vx to t.vy
    }

    private fun iou(a: RectF, b: RectF): Float {
        val ix = min(a.right, b.right) - max(a.left, b.left)
        val iy = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (ix <= 0f || iy <= 0f) return 0f
        val inter = ix * iy
        val union = a.width() * a.height() + b.width() * b.height() - inter
        return if (union <= 0f) 0f else inter / union
    }

    fun update(dets: List<Detection>, nowMs: Long = System.currentTimeMillis()): List<Detection> {
        // 大肥鱼 InferenceManager：轨迹预测关闭时每帧 kalmanTracker.reset()，
        // 避免关闭期间残留的旧轨迹在下次打开时带着过期时间戳被外推成一片幽灵框。
        if (!AimConfig.kalmanPredictEnabled) {
            if (tracks.isNotEmpty()) reset()
            return dets
        }

        val maxMissed = AimConfig.kalmanMaxMissed.coerceIn(0, 30)
        val q = AimConfig.kalmanProcessNoise.coerceIn(0f, 500f)
        val r = AimConfig.kalmanMeasureNoise.coerceIn(1f, 500f)
        val boxSmooth = AimConfig.kalmanBoxSmooth.coerceIn(0f, 1f)
        val iouThr = AimConfig.kalmanIouThreshold.coerceIn(0f, 1f)

        // 1) 预测：位移外推 + 协方差递推（对角近似，与原版逐项一致）
        for (t in tracks) {
            val dt = ((nowMs - t.lastMs) / 1000f).coerceIn(0f, 0.2f)
            t.state[0] += t.state[2] * dt
            t.state[1] += t.state[3] * dt
            t.cov[0] += t.cov[2] * dt * dt + q
            t.cov[1] += t.cov[3] * dt * dt + q
            t.cov[2] += q
            t.cov[3] += q
            t.rebuildBoxFromState()
        }

        // 2) 匹配：逐个检测在同类别轨迹里找最优（IoU 硬门槛 + 0.75·IoU + 0.25·中心评分）
        val matchedTrack = IntArray(dets.size) { -1 }
        val usedTrack = BooleanArray(tracks.size)
        for (di in dets.indices) {
            val d = dets[di]
            val dr = RectF(d.cx - d.w / 2f, d.cy - d.h / 2f, d.cx + d.w / 2f, d.cy + d.h / 2f)
            val maxDim = max(d.w, d.h)
            var bestIdx = -1
            var bestScore = 0f
            for (ti in tracks.indices) {
                if (usedTrack[ti]) continue
                val t = tracks[ti]
                if (t.cls != d.cls) continue
                val iouScore = iou(t.box, dr)
                if (iouScore < iouThr) continue
                val dist = hypot((d.cx - t.state[0]).toDouble(), (d.cy - t.state[1]).toDouble()).toFloat()
                val centerScore = max(0f, 1f - dist / (2f * maxDim + 1f))
                val score = 0.75f * iouScore + 0.25f * centerScore
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = ti
                }
            }
            if (bestIdx >= 0) {
                matchedTrack[di] = bestIdx
                usedTrack[bestIdx] = true
            }
        }

        // 3) 已匹配检测 → 量测更新
        for (di in dets.indices) {
            val ti = matchedTrack[di]
            if (ti < 0) continue
            val t = tracks[ti]
            val d = dets[di]
            val prevX = t.state[0]
            val prevY = t.state[1]
            val sx = t.cov[0] + r
            val sy = t.cov[1] + r
            val gainX = if (sx > 0f) t.cov[0] / sx else 0f
            val gainY = if (sy > 0f) t.cov[1] / sy else 0f
            t.state[0] += (d.cx - t.state[0]) * gainX
            t.state[1] += (d.cy - t.state[1]) * gainY
            val vdt = ((nowMs - t.lastMs) / 1000f).coerceIn(0.001f, 0.2f)
            t.state[2] = t.state[2] * 0.55f + ((t.state[0] - prevX) / vdt) * 0.45f
            t.state[3] = t.state[3] * 0.55f + ((t.state[1] - prevY) / vdt) * 0.45f
            t.cov[0] *= (1f - gainX)
            t.cov[1] *= (1f - gainY)
            t.w = t.w * (1f - boxSmooth) + d.w * boxSmooth
            t.h = t.h * (1f - boxSmooth) + d.h * boxSmooth
            // 原版：匹配帧 setBox(RectF(检测框))，不做位置平滑
            t.box.set(d.cx - d.w / 2f, d.cy - d.h / 2f, d.cx + d.w / 2f, d.cy + d.h / 2f)
            t.conf = d.conf
            t.missed = 0
            t.lastMs = nowMs
        }

        // 4) 未匹配轨迹：漏检计数 + 预测框重建 + score 衰减
        for (ti in tracks.indices) {
            if (usedTrack[ti]) continue
            val t = tracks[ti]
            t.missed++
            t.rebuildBoxFromState()
            t.conf *= 0.85f
            t.lastMs = nowMs
        }

        // 5) 未匹配检测 → 新建轨迹（state=[cx,cy,0,0]，协方差清零，与原版一致）
        for (di in dets.indices) {
            if (matchedTrack[di] >= 0) continue
            val d = dets[di]
            tracks.add(TrackedBox(nextId++, d.cls, d.conf, d.w, d.h, d.cx, d.cy, nowMs))
        }

        // 6) 清理：漏检超过 maxMissed 或宽高非法
        tracks.removeAll { it.missed > maxMissed || it.w <= 0f || it.h <= 0f }

        // 7) 输出：box 原样（匹配帧 = 检测框，漏检帧 = 状态预测框），带 trackId 与 missed
        return tracks.map { t ->
            Detection(
                t.box.centerX(), t.box.centerY(), t.box.width(), t.box.height(),
                t.conf, t.cls, t.trackId, t.missed
            )
        }
    }
}
