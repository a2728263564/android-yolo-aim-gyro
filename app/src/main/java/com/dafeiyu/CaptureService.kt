package com.dafeiyu

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import com.yolotouchhelp.aimbot.inference.JniCallBack

/**
 * 全链路（陀螺仪专版 · 录屏采集按大肥鱼 1.02.95 原版 InferenceManager 实现）：
 *
 *   采集+推理 infer-loop（单线程、低优先级 8）：
 *        ImageReader(RGBA_8888, maxImages=2) 自拉帧 acquireLatestImage()
 *        → libaimbot.so JniCallBack.detect(QNN HTP / LiteRT) 中心 ROI
 *        → 7 类解析 → KalmanTracker → AimEngine.pick() → 推送 HUD 检测框 → close()
 *        上一帧推理完才取下一帧，ImageReader 自然给 VirtualDisplay 反压，
 *        不再有 60Hz 采集回调和双线程交接（旧方案会把全分辨率画面按 60FPS 持续合成，拖垮 GPU）。
 *   控制线程 control：固定 8ms（120Hz，对齐 120Hz 陀螺仪采样）从最新目标 + 提前量速度外推算误差
 *        → AimEngine.step() → GyroController.pulse() 写共享区
 *        → libgyro_shim.so 把角度注入游戏传感器流。
 *
 * 全程不产生任何触摸事件：没有 uinput 触点、没有扳机、没有自动调参。
 */
class CaptureService : Service() {
    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val EXTRA_RESULT = "result"
        const val EXTRA_DATA = "data"
        private const val CH = "aim"
        /** 控制线程节拍：8ms = 120Hz，对齐 120Hz 陀螺仪采样率（原 16ms/60Hz 只覆盖一半传感器事件） */
        private const val CONTROL_TICK_MS = 8L

        @Volatile var running = false
        /** 真实屏幕尺寸（range 用屏幕像素口径，HUD 换算用） */
        @Volatile var displayW = 0
        @Volatile var displayH = 0
        /** 采集帧率（ImageReader 实际出帧，不再被推理拖慢） */
        @Volatile var fps = 0f
        /** 后台推理帧率 */
        @Volatile var inferFps = 0f
        @Volatile var dets = 0
        @Volatile var modelError: String? = null
        @Volatile var modelReady = false
        /** 单次推理耗时 ms */
        @Volatile var detectMs = 0L
        /** 端到端帧延迟 ms（采集 → 推理 → 写出结果） */
        @Volatile var frameLatencyMs = 0L
        /** 自适应提速状态（AUTO ROI xxx 或空） */
        @Volatile var autoRoiNote = ""
        /** native 返回的真实后端（QNN HTP / LiteRT GPU / CPU） */
        @Volatile var delegateName = "初始化中"
        @Volatile var blackFrame = false
        @Volatile var preview: Bitmap? = null
        @Volatile var previewW = 0
        @Volatile var previewH = 0
        @Volatile var luma = 0
        /** 7 类目标计数（HUD 状态与图例直接读，不再从 HudBox 列表统计） */
        @Volatile var classCounts = IntArray(DeltaClasses.COUNT)
        @Volatile var gyroStats = "陀螺仪未启用"
        /** 陀螺仪注入失败原因（HUD 标红用） */
        @Volatile var gyroError: String? = null
        @Volatile var gyroReady = false
        /** 当前运行中的陀螺仪控制器引用：主界面改滑杆时用来同步 shm 命令行参数 */
        @Volatile var gyroRef: GyroController? = null
        /** 供伴生对象在切换模型/配置后强制 HUD 重绘 */
        @Volatile private var hudRef: HudView? = null
        @Volatile private var instanceRef: CaptureService? = null

        /** 配置/HUD 开关变化后立即在主线程同步悬浮窗（增删）并强制重绘 */
        fun syncHudNow() {
            try { Handler(Looper.getMainLooper()).post { instanceRef?.syncHud() } } catch (_: Throwable) {}
        }

        fun invalidateHud() {
            try { hudRef?.postInvalidate() } catch (_: Throwable) {}
            syncHudNow()
        }
    }

    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var controlThread: HandlerThread? = null
    private var controlH: Handler? = null
    /** 大肥鱼原版：单条推理循环线程（自己 acquireLatestImage，不挂 OnImageAvailableListener） */
    private var inferLoop: Thread? = null
    @Volatile private var inferLoopRunning = false

    @Volatile private var currentTarget: Detection? = null
    private var lastInferT = 0L
    /** 上一次推理时刻（算推理间隔帧数，供 applyPrediction 折算提前量） */
    private var prevInferAt = 0L
    private var lastInferIntervalMs = 100L
    private var capFrames = 0
    private var capT0 = 0L
    private var infFrames = 0
    private var infT0 = 0L
    private var lastPreviewT = 0L
    private var lastStatsT = 0L
    private var lastConf = -1f
    /** 自适应送检半径控制器（延迟预算 + 平方根比例控制，重写版） */
    private val roiCtl = AdaptiveRoi()
    /** 极速模式余量调度器（按推理余量决定可选工作节拍，重写版） */
    private val fastGate = HeadroomScheduler()
    /** HUD 显示用框的低通结果（控制线程仍用原始 tracked，保证陀螺仪响应） */
    private var displayTracked: List<Detection> = emptyList()
    private var displayTargetId = -1
    private var lastHudCheck = 0L
    /** 大肥鱼空帧自愈：3 秒没取到画面就重建抓屏链路 */
    @Volatile private var lastFrameOkAt = 0L

    private val aim = AimEngine()
    private var capW = 0
    private var capH = 0
    private var screenW = 0
    private var screenH = 0
    private var lastRot = -1
    @Volatile private var pendingRebuild = false
    private var lastGeomCheck = 0L

    private var hud: HudView? = null
    private var hudWm: WindowManager? = null
    private var hudReqW = 0
    private var hudReqH = 0

    private val projCallback = object : MediaProjection.Callback() {
        override fun onStop() { stopSelf() }
    }

    override fun onCreate() {
        super.onCreate()
        instanceRef = this
        AimConfig.load(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "aim", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, Notification.Builder(this, CH)
            .setContentTitle("陀螺仪锁敌 · 运行中")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build())
        // 复用 BootInit 已初始化的模型；若用户切换过模型则按当前 AimConfig 重新加载
        try {
            BootInit.start(this)
            modelReady = BootInit.ensureModel(this)
            delegateName = JniCallBack.backendName
            modelError = if (modelReady) null else "libaimbot.so 初始化失败（查看 logcat: YoloAim）"
            Log.i("YoloAim", "native model ready=$modelReady backend=$delegateName path=${BootInit.modelPath}")
        } catch (e: Throwable) {
            modelError = e.message ?: e.javaClass.simpleName
            modelReady = false
            delegateName = "failed"
            Log.e("YoloAim", "libaimbot 加载失败: ${e.message}", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { RootBridge.stop(); stopSelf() }
            ACTION_START -> {
                val code = intent.getIntExtra(EXTRA_RESULT, 0)
                val data = if (Build.VERSION.SDK_INT >= 33)
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)
                if (data != null) startProjection(code, data)
            }
        }
        return START_NOT_STICKY
    }

    private fun startProjection(code: Int, data: Intent) {
        release()
        val wm = getSystemService(WindowManager::class.java)
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        screenW = dm.widthPixels
        screenH = dm.heightPixels
        displayW = screenW
        displayH = screenH
        lastRot = currentRotation()
        capW = screenW
        capH = screenH
        if (!BootInit.finished) BootInit.start(applicationContext)
        // 双保险：Root 初始化加载条未全部通过，Service 侧同样拒绝启动
        if (!BootInit.passed || !RootBridge.connected) {
            modelError = BootInit.lastError ?: "Root 初始化未通过，请等加载条全部通过"
            RootBridge.stop()
            stopSelf()
            return
        }
        if (!modelReady) {
            modelError = BootInit.lastError ?: "模型未就绪，请等启动初始化完成"
            return
        }

        // ── 陀螺仪注入就在这一步做（选项 C：初始化只做静态自检，注入放开始锁敌时）──
        aim.gyro.release()
        aim.reset()
        gyroRef = aim.gyro
        gyroError = null
        if (AimConfig.gyroEnabled) {
            val ok = aim.gyro.init()
            gyroReady = ok
            gyroStats = if (ok) aim.gyro.stats() else "陀螺仪注入失败：${aim.gyro.lastError}"
            gyroError = if (ok) null else aim.gyro.lastError.ifBlank { "libgyro_shim.so 注入失败" }
            Log.i("YoloAim", "gyro init ok=$ok stats=$gyroStats")
        } else {
            gyroReady = false
            gyroStats = "陀螺仪未启用"
            gyroError = "陀螺仪未启用（打开开关后重新开始锁敌）"
        }

        // 用 ProjectionHolder 的 resultCode/resultData 建 MediaProjection
        val mgr = getSystemService(MediaProjectionManager::class.java)
        projection = try {
            mgr.getMediaProjection(code, data)
        } catch (e: Throwable) {
            Log.e("YoloAim", "getMediaProjection 失败: ${e.message}", e)
            null
        }
        if (projection == null) {
            modelError = "projection创建失败，请重新点开始锁敌授权录屏"
            stopSelf()
            return
        }
        projection?.registerCallback(projCallback, Handler(mainLooper))

        // 大肥鱼原版：不再有采集线程 / 推理线程两条 HandlerThread，只留 120Hz 控制线程 + 单条推理循环
        controlThread = HandlerThread("aim-ctrl").also { it.start() }
        controlH = Handler(controlThread!!.looper)

        // 大肥鱼 FloatService.setupImageReader：ImageReader.newInstance(w, h, RGBA_8888, maxImages=2)，
        // flags=16，callback/handler=null，不挂 OnImageAvailableListener —— 由 startInferLoop 自己拉帧
        reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        vd = projection!!.createVirtualDisplay(
            "AimbotCapture", capW, capH, dm.densityDpi,
            16, reader!!.surface, null, null
        )

        capFrames = 0; capT0 = System.currentTimeMillis(); fps = 0f
        lastFrameOkAt = capT0
        infFrames = 0; infT0 = capT0; inferFps = 0f
        lastInferT = 0L
        prevInferAt = 0L
        lastInferIntervalMs = 100L
        lastPreviewT = 0L
        roiCtl.reset(AimConfig.captureRange)
        fastGate.reset()
        autoRoiNote = ""
        currentTarget = null
        running = true
        controlH?.post(controlTick)
        startInferLoop()
    }

    // ── 大肥鱼 InferenceManager.startInferLoop 原版：单线程自拉帧 → 推理 → 关帧 ──
    private fun startInferLoop() {
        if (inferLoopRunning) return
        inferLoopRunning = true
        inferLoop = Thread({
            // 大肥鱼 Process.setThreadPriority(8)：低优先级后台线程，不抢游戏渲染 / 传感器线程
            try { Process.setThreadPriority(8) } catch (_: Throwable) {}
            while (inferLoopRunning && running) {
                if (pendingRebuild) {
                    pendingRebuild = false
                    rebuildProjection()
                }
                val img = try { reader?.acquireLatestImage() } catch (_: Throwable) { null }
                if (img == null) {
                    // 大肥鱼：取不到帧就 Thread.yield() 让出 CPU；连续 3 秒空帧重建抓屏链路
                    val now = System.currentTimeMillis()
                    if (now - lastFrameOkAt > 3000L) {
                        lastFrameOkAt = now
                        Log.w("YoloAim", "3秒没取到画面 → 重建抓屏链路")
                        pendingRebuild = true
                    }
                    Thread.yield()
                    try { Thread.sleep(1) } catch (_: InterruptedException) {}
                    continue
                }
                try {
                    inferFrame(img)
                } catch (e: Throwable) {
                    Log.w("YoloAim", "推理帧异常: ${e.message}")
                } finally {
                    try { img.close() } catch (_: Throwable) {}
                }
            }
        }, "infer-loop").also { it.isDaemon = true; it.start() }
    }

    /** 一帧的完整处理：旋转检测 → 缩略图（仅采集框开着时）→ 中心 ROI 推理 → 跟踪 → 选目标 → HUD */
    private fun inferFrame(img: Image) {
        val now0 = System.currentTimeMillis()
        lastFrameOkAt = now0
        val r = currentRotation()
        if (r != lastRot) {
            lastRot = r
            pendingRebuild = true
            clearLock()
            return
        }
        capFrames++
        if (now0 - capT0 >= 1000L) {
            fps = capFrames * 1000f / (now0 - capT0)
            capFrames = 0; capT0 = now0
        }
        // 采集缩略图：只在打开「显示采集框」时读 buffer；极速模式下按推理余量节拍抽样（2~15Hz 自适应）
        if (AimConfig.showCaptureBox) {
            val due = if (AimConfig.fastMode) fastGate.allowPreview(SystemClock.uptimeMillis())
                      else now0 - lastPreviewT >= 250L
            if (due) {
                lastPreviewT = now0
                samplePreview(img)
            }
        } else if (preview != null) {
            preview = null
        }
        if (!modelReady) { dets = 0; return }
        val plane = img.planes[0] ?: return
        val buf = plane.buffer
        // 大肥鱼 cachedRangePx：只把以准星为中心、边长 2*captureRange 的捕获区送推理，其余裁掉
        // 实际半径由 AdaptiveRoi 闭环给出（延迟预算 40ms + 平方根比例控制）
        val roi = maxOf(64, roiCtl.radius.coerceIn(AdaptiveRoi.MIN_R, AdaptiveRoi.MAX_R) * 2)
        val cw = roi.coerceAtMost(capW)
        val ch = roi.coerceAtMost(capH)
        val ox = (capW - cw) / 2
        val oy = (capH - ch) / 2
        val t0 = System.currentTimeMillis()
        val list = try {
            if (AimConfig.confidence != lastConf) {
                JniCallBack.setConfidence(AimConfig.confidence)
                lastConf = AimConfig.confidence
            }
            parseNative(
                JniCallBack.detect(buf, ox, oy, cw, ch, capW, capH, plane.rowStride, plane.pixelStride)
            )
        } catch (e: Throwable) {
            modelError = "推理失败: " + (e.message ?: e.javaClass.simpleName)
            Log.w("YoloAim", "detect error", e)
            dets = 0
            detectMs = 0L
            return
        }
        val ms = System.currentTimeMillis() - t0
        detectMs = ms
        frameLatencyMs = ms
        // 自适应送检半径闭环 + 极速模式余量调度
        roiCtl.update(ms, AimConfig.captureRange, AimConfig.autoSpeed)
        autoRoiNote = roiCtl.note
        fastGate.onInfer(ms)
        delegateName = JniCallBack.backendName
        dets = list.size
        modelError = null

        val tracked = aim.track(list)
        val target = aim.pick(tracked, capW, capH, screenW)
        currentTarget = target
        lastInferT = SystemClock.uptimeMillis()
        val now = System.currentTimeMillis()
        if (prevInferAt > 0L) lastInferIntervalMs = (now - prevInferAt).coerceIn(16L, 500L)
        prevInferAt = now
        infFrames++
        if (now - infT0 >= 1000L) {
            inferFps = infFrames * 1000f / (now - infT0)
            infFrames = 0; infT0 = now
        }
        val cnt = IntArray(DeltaClasses.COUNT)
        // 只统计本帧有真实检测的框（missed==0），漏检外推框不计入类别计数
        for (d in tracked) if (d.missed == 0 && d.cls in cnt.indices) cnt[d.cls]++
        classCounts = cnt
        publishHud(tracked, target)
    }

    /** 控制线程看门狗：长时间没取到帧就置重建标记，由推理循环自己重建（不跨线程碰 ImageReader） */
    private fun captureWatchdog() {
        if (!running) return
        val now = System.currentTimeMillis()
        if (now - lastFrameOkAt > 3000L) {
            lastFrameOkAt = now
            Log.w("YoloAim", "采集看门狗：3秒0帧 → 重建 VirtualDisplay + ImageReader")
            pendingRebuild = true
        }
    }

    /** 直接从 Image 的 RGBA 缓冲抽样算亮度 + 生成 180px 缩略图（避免全屏 copyPixelsFromBuffer） */
    private fun samplePreview(img: Image) {
        val plane = img.planes[0] ?: return
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val w = img.width
        val h = img.height
        if (w < 2 || h < 2) return

        val withThumb = AimConfig.showCaptureBox
        val gx = maxOf(1, w / 32)
        val gy = maxOf(1, h / 32)
        var sum = 0L
        var n = 0
        var y = gy / 2
        while (y < h) {
            val row = y * rowStride
            var x = gx / 2
            while (x < w) {
                val o = row + x * pixelStride
                if (o + 2 < buf.limit()) {
                    sum += ((buf.get(o).toInt() and 0xFF) +
                        (buf.get(o + 1).toInt() and 0xFF) +
                        (buf.get(o + 2).toInt() and 0xFF)) / 3
                    n++
                }
                x += gx
            }
            y += gy
        }
        luma = if (n == 0) 0 else (sum / n).toInt()
        blackFrame = luma < 6

        if (!withThumb) {
            preview = null
            return
        }
        val pw = 120
        val ph = (pw * h / w).coerceIn(40, 80)
        val px = IntArray(pw * ph)
        val sx = w.toFloat() / pw
        val sy = h.toFloat() / ph
        for (py in 0 until ph) {
            val iy = minOf(h - 1, (py * sy).toInt())
            val row = iy * rowStride
            for (pxi in 0 until pw) {
                val ix = minOf(w - 1, (pxi * sx).toInt())
                val o = row + ix * pixelStride
                val r = buf.get(o).toInt() and 0xFF
                val g = buf.get(o + 1).toInt() and 0xFF
                val b = buf.get(o + 2).toInt() and 0xFF
                px[py * pw + pxi] = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
            }
        }
        val bmp = try { Bitmap.createBitmap(px, pw, ph, Bitmap.Config.ARGB_8888) } catch (_: Throwable) { null }
        if (bmp != null) {
            preview = bmp
            previewW = w
            previewH = h
            // 不主动 recycle 旧 Bitmap：HUD 主线程可能正在绘制上一张，交给 GC 回收
        }
    }

    /** 显示框按 trackId 做一阶低通，抑制单帧抖动；控制线程仍用原始 tracked，不影响陀螺仪响应 */
    private fun smoothDisplay(tracked: List<Detection>, target: Detection?): List<Detection> {
        val prev = displayTracked.associateBy { it.trackId }
        val a = 0.65f
        val out = ArrayList<Detection>(tracked.size)
        for (d in tracked) {
            val p = prev[d.trackId]
            out.add(if (p == null) d else Detection(
                p.cx + (d.cx - p.cx) * a,
                p.cy + (d.cy - p.cy) * a,
                p.w + (d.w - p.w) * a,
                p.h + (d.h - p.h) * a,
                maxOf(p.conf, d.conf), d.cls, d.trackId
            ))
        }
        displayTracked = out
        displayTargetId = target?.trackId ?: -1
        return out
    }

    /**
     * HUD 发布（极速模式重写版）：
     *  · 极速模式 + 没有任何几何要画（识别框/范围圈都关，中心点/状态栏/采集框都是静态或状态类）：
     *    不构造 HudBox/RectF，只按 HeadroomScheduler 的余量节拍（2~15Hz 自适应）触发重绘；
     *  · 有几何要画（或非极速模式）：照常构造并发布，漏检一帧保留上一帧检测框。
     */
    private fun publishHud(tracked: List<Detection>, target: Detection?) {
        val hv = hud ?: return
        val now = SystemClock.uptimeMillis()
        val drawGeom = AimConfig.showDetectionBox || AimConfig.showCaptureRange
        if (AimConfig.fastMode && !drawGeom) {
            if (!fastGate.allowStatus(now)) return
            hv.srcW = capW
            hv.srcH = capH
            hv.postInvalidateOnAnimation()
            return
        }
        // 只画本帧真实检测框（missed==0）；Kalman 漏检外推框只用于跟踪/丢失容忍，不画到 HUD，
        // 避免目标闪断时屏幕上堆出一片幽灵框。
        val real = if (tracked.isEmpty()) tracked else tracked.filter { it.missed == 0 }
        // 漏检一帧时只保留上一帧检测框，不提前 return：锁定目标由 120Hz 控制线程持续外推驱动
        val shown = if (real.isEmpty() && hv.boxes.isNotEmpty() && target != null) displayTracked
                    else smoothDisplay(real, target)
        val shownTarget = if (displayTargetId >= 0) shown.firstOrNull { it.trackId == displayTargetId } else null
        val boxes = ArrayList<HudBox>(shown.size)
        for (d in shown) {
            boxes.add(
                HudBox(
                    RectF(d.cx - d.w / 2, d.cy - d.h / 2, d.cx + d.w / 2, d.cy + d.h / 2),
                    d.conf, d.cls, d === shownTarget
                )
            )
        }
        hv.srcW = capW
        hv.srcH = capH
        hv.boxes = boxes
        if (shownTarget == null) {
            hv.target = null
        } else {
            hv.target = RectF(shownTarget.cx - shownTarget.w / 2, shownTarget.cy - shownTarget.h / 2,
                shownTarget.cx + shownTarget.w / 2, shownTarget.cy + shownTarget.h / 2)
            hv.conf = shownTarget.conf
        }
        hv.postInvalidateOnAnimation()
    }

    // ── 控制线程：固定 120Hz（8ms，对齐 120Hz 陀螺仪采样）推进陀螺仪，用提前量速度外推弥合推理间隔 ──
    private val controlTick = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                val t = extrapolatedTarget()
                aim.step(t, capW, capH, screenW, screenH)
                // 锁定高亮框由 120Hz 控制线程跟随外推目标实时更新，不再等 3~15 FPS 的推理帧
                val hv = hud
                if (t != null && hv != null && AimConfig.showDetectionBox) {
                    val tr = hv.target
                    if (tr != null) {
                        tr.set(t.cx - t.w / 2, t.cy - t.h / 2, t.cx + t.w / 2, t.cy + t.h / 2)
                    } else {
                        hv.target = RectF(t.cx - t.w / 2, t.cy - t.h / 2, t.cx + t.w / 2, t.cy + t.h / 2)
                    }
                    hv.conf = t.conf
                    hv.postInvalidateOnAnimation()
                } else if (t == null && hv != null && hv.target != null) {
                    // 目标丢失立刻隐藏锁定框，不等下一次推理帧
                    hv.target = null
                    hv.postInvalidate()
                }
                val now = SystemClock.uptimeMillis()
                if (now - lastHudCheck >= 300L) {
                    lastHudCheck = now
                    syncHud()
                }
                if (now - lastStatsT >= 500L) {
                    lastStatsT = now
                    captureWatchdog()
                    if (AimConfig.gyroEnabled) {
                        gyroReady = aim.gyro.ready
                        gyroStats = if (aim.gyro.ready) aim.gyro.stats() + String.format(
                            java.util.Locale.US, " yaw=%.2f pitch=%.2f", aim.lastYawPulse, aim.lastPitchPulse
                        ) else "陀螺仪未就绪：${aim.gyro.lastError}"
                        gyroError = if (aim.gyro.ready) null else aim.gyro.lastError.ifBlank { "libgyro_shim.so 注入失败" }
                    } else {
                        gyroReady = false
                        gyroStats = "陀螺仪未启用"
                        gyroError = "陀螺仪未启用（打开开关后重新开始锁敌）"
                    }
                }
            } catch (e: Throwable) {
                Log.w("YoloAim", "controlTick: ${e.message}")
            }
            controlH?.postDelayed(this, CONTROL_TICK_MS)
        }
    }

    /**
     * 两次推理之间按大肥鱼 applyPrediction 的提前量把目标位置往前推，避免低推理帧率导致转向一顿一顿。
     * 提前量 = updatePredictionState 的平滑速度（px/推理帧）× 倍率 ×（距上次推理时间 / 推理间隔帧数），
     * 预测点限制在框外扩 1 个框宽/高内（与 applyPrediction 的 coerceIn 一致）。
     */
    private fun extrapolatedTarget(): Detection? {
        val t = currentTarget ?: return null
        val age = SystemClock.uptimeMillis() - lastInferT
        if (!AimConfig.kalmanPredictEnabled || age <= 16L || age > 400L) return t
        val mult = AimConfig.aimPredictionMultiplier.coerceIn(0f, 2f)
        if (mult <= 0f) return t
        val v = aim.predictedVelocity()
        val frames = (age.toFloat() / lastInferIntervalMs.coerceAtLeast(16L)).coerceIn(0f, 1.5f)
        val k = frames * mult
        val nx = (t.cx + v.first * k).coerceIn(t.cx - t.w * 1.5f, t.cx + t.w * 1.5f)
        val ny = (t.cy + v.second * k).coerceIn(t.cy - t.h * 1.5f, t.cy + t.h * 1.5f)
        return Detection(nx, ny, t.w, t.h, t.conf, t.cls, t.trackId)
    }

    private fun clearLock() {
        currentTarget = null
        displayTracked = emptyList()
        displayTargetId = -1
        aim.reset()
        aim.gyro.clearPulse()
        hud?.target = null
        hud?.boxes = emptyList()
        preview = null
    }

    /**
     * 大肥鱼 InferenceManager.restartCapture 原版：
     *   Thread.sleep(200) → 旧 ImageReader 置空并 close → new ImageReader(w,h,RGBA_8888,2)
     *   → captureVirtualDisplay.resize(w,h,density) → setSurface(新 reader.surface)（复用同一个 VirtualDisplay）
     * 只有 VirtualDisplay 还没建起来时才 createVirtualDisplay。
     */
    private fun rebuildProjection() {
        try {
            val p = projection ?: return
            val wm = getSystemService(WindowManager::class.java)
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
            val nw = dm.widthPixels
            val nh = dm.heightPixels
            val density = dm.densityDpi
            screenW = nw
            screenH = nh
            displayW = nw
            displayH = nh
            lastRot = currentRotation()
            // 大肥鱼 restartCapture：先让出 200ms，避免旧 Surface 还在被合成
            try { Thread.sleep(200) } catch (_: InterruptedException) {}
            val oldRd = reader
            reader = null
            try { oldRd?.close() } catch (_: Throwable) {}
            // 大肥鱼原版：maxImages=2，不挂 OnImageAvailableListener，由推理循环自己拉帧
            val nr = ImageReader.newInstance(nw, nh, PixelFormat.RGBA_8888, 2)
            val dv = vd
            if (dv != null) {
                try { dv.resize(nw, nh, density) } catch (e: Throwable) { Log.w("YoloAim", "VirtualDisplay resize 失败: ${e.message}") }
                try { dv.setSurface(nr.surface) } catch (e: Throwable) { Log.w("YoloAim", "VirtualDisplay setSurface 失败: ${e.message}") }
            } else {
                vd = p.createVirtualDisplay(
                    "AimbotCapture", nw, nh, density,
                    16, nr.surface, null, null
                )
            }
            reader = nr
            capW = nw
            capH = nh
            lastFrameOkAt = System.currentTimeMillis()
            clearLock()
            resizeHud()
            Log.i("YoloAim", "旋转重建录屏 ${nw}x$nh rot=$lastRot")
        } catch (e: Throwable) {
            Log.w("YoloAim", "rebuildProjection: ${e.message}")
        }
    }

    private fun resizeHud() {
        val hv = hud ?: return
        try {
            hv.srcW = capW
            hv.srcH = capH
            val lp = hv.layoutParams
            if (hudReqW != screenW || hudReqH != screenH) {
                lp.width = screenW
                lp.height = screenH
                hudReqW = screenW
                hudReqH = screenH
                hudWm?.updateViewLayout(hv, lp)
            }
            hv.requestLayout()
            hv.invalidate()
        } catch (_: Throwable) {}
    }

    /** 每 300ms 核对一次真实屏幕尺寸与捕获分辨率，变化时立刻重设悬浮窗并换算 */
    private fun syncHudGeometry() {
        val hv = hud ?: return
        try {
            if (hv.srcW != capW || hv.srcH != capH) {
                hv.srcW = capW
                hv.srcH = capH
            }
            val now = SystemClock.uptimeMillis()
            if (now - lastGeomCheck < 300L) return
            lastGeomCheck = now
            val wm = getSystemService(WindowManager::class.java) ?: return
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
            val sizeChanged = dm.widthPixels != screenW || dm.heightPixels != screenH
            if (sizeChanged) {
                screenW = dm.widthPixels
                screenH = dm.heightPixels
                displayW = screenW
                displayH = screenH
                pendingRebuild = true
            }
            if (sizeChanged || hudReqW != screenW || hudReqH != screenH) resizeHud()
        } catch (_: Throwable) {}
    }

    private fun syncHud() {
        // WindowManager.addView/removeView 必须在主线程做（原来在 capture 线程调用，开关会失效）
        if (Looper.myLooper() != Looper.getMainLooper()) { syncHudNow(); return }
        val want = (AimConfig.showHudStatus || AimConfig.showCaptureBox || AimConfig.showCaptureRange ||
            AimConfig.showDetectionBox || AimConfig.showCenterDot) &&
            Settings.canDrawOverlays(this)
        if (want && hud == null) addHud()
        else if (!want && hud != null) removeHud()
        if (hud != null) syncHudGeometry()
        hud?.invalidate()
    }

    private fun addHud() {
        try {
            hudReqW = screenW
            hudReqH = screenH
            val wm = getSystemService(WindowManager::class.java)
            val v = HudView(this)
            v.srcW = capW
            v.srcH = capH
            val lp = WindowManager.LayoutParams(
                screenW, screenH,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            lp.gravity = Gravity.TOP or Gravity.START
            wm.addView(v, lp)
            hud = v
            hudRef = v
            hudWm = wm
        } catch (e: Throwable) {
            Log.w("YoloAim", "addHud: ${e.message}")
        }
    }

    private fun removeHud() {
        try { hud?.let { hudWm?.removeView(it) } } catch (_: Throwable) {}
        hud = null
        hudRef = null
        hudReqW = 0
        hudReqH = 0
    }

    /**
     * 解析 libaimbot.so 返回的 [cls, score, x1, y1, x2, y2] * N。
     * 反编译大肥鱼 InferenceManager.startInferLoop 确认：native 输出已经按 screenWidth/screenHeight
     * （即我们传的 capW/capH）归一化并含裁剪偏移，直接用 captureW/captureH 还原即可，
     * 不能再加 offsetX/offsetY 或乘 regionW/regionH，否则 ROI 一收窄就整体偏位。
     */
    private fun parseNative(raw: FloatArray?): List<Detection> {
        if (raw == null || raw.size < 6) return emptyList()
        val thr = AimConfig.confidence
        val n = raw.size / 6
        val out = ArrayList<Detection>(n)
        for (i in 0 until n) {
            val o = i * 6
            val cls = raw[o].toInt()
            val score = raw[o + 1]
            if (score < thr) continue
            val x1 = raw[o + 2] * capW
            val y1 = raw[o + 3] * capH
            val x2 = raw[o + 4] * capW
            val y2 = raw[o + 5] * capH
            out.add(Detection((x1 + x2) * 0.5f, (y1 + y2) * 0.5f, x2 - x1, y2 - y1, score, cls))
        }
        return out
    }

    /** 当前显示旋转角（旋转后必须重建 VirtualDisplay，否则 Map 与坐标系错位） */
    private fun currentRotation(): Int = try {
        val wm = getSystemService(WindowManager::class.java)
        @Suppress("DEPRECATION") val d = wm.defaultDisplay
        d.rotation
    } catch (_: Throwable) { 0 }

    private fun release() {
        running = false
        inferLoopRunning = false
        preview = null
        removeHud()
        inferLoop?.interrupt()
        try { inferLoop?.join(1000) } catch (_: Throwable) {}
        inferLoop = null
        controlH?.removeCallbacks(controlTick)
        try { vd?.release() } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        try { projection?.unregisterCallback(projCallback); projection?.stop() } catch (_: Throwable) {}
        try { controlThread?.quitSafely() } catch (_: Throwable) {}
        vd = null; reader = null; projection = null
        controlThread = null
        controlH = null
    }

    override fun onDestroy() {
        instanceRef = null
        release()
        // MediaProjection 一次性：停止后授权作废，下一次点开始重新弹系统授权框
        ProjectionHolder.clear()
        aim.gyro.release()
        gyroRef = null
        gyroReady = false
        RootBridge.stop()
        try { JniCallBack.release() } catch (_: Throwable) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
