package com.dafeiyu

import android.content.Context
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.yolotouchhelp.aimbot.inference.JniCallBack
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Root 方案启动初始化状态机（陀螺仪专版，7 步）。
 *
 * 这里只做**静态自检**：配置/模型/推理后端/su/daemon/ImageReader/陀螺仪 shim 可用性。
 * 真正的 libgyro_shim.so 注入放在点「开始锁敌」时做（CaptureService.startProjection），
 * 因为注入必须等游戏进程起来才有意义；注入失败会在 HUD 上标红，不阻塞启动。
 * 录屏授权同样在点开始时由 MainActivity 弹系统授权框，结果存 ProjectionHolder 交给 CaptureService。
 */
object BootInit {
    data class Step(
        val name: String,
        var status: String = "等待",
        var ok: Boolean = false,
        var detail: String = "",
        /** 已判定（无论通过与否）；进度只数这个 */
        var done: Boolean = false
    )

    @Volatile var running = false
    @Volatile var finished = false
    /** 全部步骤通过后才能进入锁敌；任何一步失败即为 false */
    @Volatile var passed = false
    /** 真实进度 0..1，按已判定步骤推进 */
    @Volatile var progress = 0f
    @Volatile var currentStage = "等待"
    @Volatile var failedStep = ""

    val steps = ArrayList<Step>().apply {
        add(Step("配置与模型清单"))
        add(Step("Native 模型引擎"))
        add(Step("QNN / LiteRT 后端"))
        add(Step("su 权限"))
        add(Step("ROOT daemon READY"))
        add(Step("采集 ImageReader"))
        add(Step("陀螺仪 shim 自检"))
    }

    @Volatile var backend = "未加载"
    @Volatile var modelPath = ""
    /** 模型路径 + 输入尺寸 + 线程数 + 强制CPU 的组合键；任一变化都要重载 native */
    private var lastModelKey = ""
    @Volatile var lastError: String? = null

    private val main = Handler(Looper.getMainLooper())
    var onUpdate: (() -> Unit)? = null

    /**
     * 状态写入同步完成，只把 UI 通知异步 post 到主线程。
     * 旧实现把写入也丢进 main.post：工作线程随后用 steps[i].ok 判 passed 时会读到旧值，
     * 出现「全过却报未通过」的竞态。
     */
    private fun emit(block: () -> Unit) {
        synchronized(this) { block() }
        if (Looper.myLooper() == Looper.getMainLooper()) onUpdate?.invoke()
        else main.post { onUpdate?.invoke() }
    }

    private fun recomputeProgress() {
        progress = steps.count { it.done }.toFloat() / steps.size
    }

    /** 完成一步就推进真实进度；同时把当前阶段标成下一步 */
    private fun emitStep(idx: Int, nextStage: String, block: () -> Unit) {
        emit {
            block()
            steps[idx].done = true
            recomputeProgress()
            currentStage = nextStage
            if (!steps[idx].ok && failedStep.isEmpty()) failedStep = steps[idx].name
        }
    }

    /** 按当前 AimConfig.model / input 确保 native 模型已加载；模型切换后即时重载 */
    @Synchronized
    fun ensureModel(ctx: Context, updateUi: Boolean = true): Boolean {
        val app = ctx.applicationContext
        val dir = File(app.cacheDir, "models").apply { if (!exists()) mkdirs() }
        val dst = File(dir, AimConfig.model)
        val key = "${dst.absolutePath}|${AimConfig.input}|${AimConfig.cpuThreadCount}|${AimConfig.useCpuInference}"
        if (JniCallBack.ready && modelPath == dst.absolutePath && lastModelKey == key) {
            backend = JniCallBack.backendName
            return true
        }
        assetsCopy(app, AimConfig.model, dst)
        JniCallBack.setConfidence(AimConfig.confidence)
        var ok = JniCallBack.initModel(dst.absolutePath, AimConfig.input, AimConfig.cpuThreadCount, AimConfig.useCpuInference)
        backend = JniCallBack.backendName
        // 自适应提速：没强制 CPU 却回退到 CPU 时，重载一次给 QNN HTP delegate 第二次机会（只重试一次）
        if (ok && AimConfig.autoSpeed && !AimConfig.useCpuInference && backend.contains("CPU", true)) {
            ok = JniCallBack.initModel(dst.absolutePath, AimConfig.input, AimConfig.cpuThreadCount, false)
            backend = JniCallBack.backendName
        }
        if (ok) { modelPath = dst.absolutePath; lastModelKey = key }
        if (updateUi) emit {
            steps[1].status = if (ok) "完成" else "失败"
            steps[1].ok = ok
            steps[1].done = true
            steps[1].detail = "%s (%.1f MiB)".format(AimConfig.model, dst.length() / 1048576f)
            steps[2].status = if (ok && backend != "加载失败") backend else "加载失败"
            steps[2].ok = ok && backend != "加载失败"
            steps[2].done = true
            steps[2].detail = "JniCallBack.getBackend()"
            val fail = steps.firstOrNull { !it.ok }
            lastError = fail?.let { "${it.name}: ${it.status}${if (it.detail.isNotBlank()) " (${it.detail})" else ""}" }
            passed = fail == null
            recomputeProgress()
        }
        return ok
    }

    /** 重新跑一遍初始化：失败后点击锁定按钮 / 「重新初始化」都走这里 */
    fun restart(ctx: Context) {
        if (running) return
        finished = false
        passed = false
        failedStep = ""
        lastError = null
        start(ctx)
    }

    /** App 启动时调用：后台线程做真实初始化，加载条与按钮状态实时刷新 */
    fun start(ctx: Context) {
        if (running || finished) return
        running = true
        finished = false
        passed = false
        progress = 0f
        currentStage = steps[0].name
        failedStep = ""
        lastError = null
        emit { for (s in steps) { s.status = "等待"; s.ok = false; s.detail = ""; s.done = false } }
        Thread({
            try {
                val app = ctx.applicationContext
                // 1) 配置与模型清单（调用方 onCreate 已 AimConfig.load，这里不再重复读盘，避免覆盖切换中的配置）
                emitStep(0, steps[1].name) {
                    steps[0].status = "完成"; steps[0].ok = true; steps[0].detail = AimConfig.model
                }
                // 2)+3) 解包模型到 cacheDir 并 libaimbot.so 真实 init + getBackend
                ensureModel(app)
                emitStep(2, steps[3].name) {}
                // 4) su 权限真实检测
                val su = shell("su -c id")
                val hasSu = su.contains("uid=0")
                emitStep(3, steps[4].name) {
                    steps[3].status = if (hasSu) "已授权" else "未授权"
                    steps[3].ok = hasSu
                    steps[3].detail = su.trim().take(60)
                }
                // 5) root daemon 初始化：交互式 su + exec libroot_daemon.so + READY
                RootBridge.start(app)
                val t0 = SystemClock.uptimeMillis()
                while (!RootBridge.connected && SystemClock.uptimeMillis() - t0 < 11000L)
                    Thread.sleep(100L)
                val ready = RootBridge.connected
                emitStep(4, steps[5].name) {
                    steps[4].status = if (ready) "READY" else "失败"
                    steps[4].ok = ready
                    steps[4].detail = RootBridge.detail.ifBlank { RootBridge.lastError ?: "" }
                }
                // 6) 采集 ImageReader 真实可建检测（全屏 RGBA_8888, maxImages=2，大肥鱼 setupImageReader 原参数）
                var capW = 0; var capH = 0
                val rd = try {
                    val wm = app.getSystemService(android.view.WindowManager::class.java)
                    val dm = android.util.DisplayMetrics()
                    @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
                    capW = dm.widthPixels; capH = dm.heightPixels
                    val r = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
                    r.close()
                    capW > 0 && capH > 0
                } catch (_: Throwable) { false }
                emitStep(5, steps[6].name) {
                    steps[5].status = if (rd) "可用" else "失败"
                    steps[5].ok = rd
                    steps[5].detail = if (rd) "${capW}x${capH} RGBA_8888, maxImages=2" else "ImageReader 创建失败"
                }
                // 7) 陀螺仪 shim 静态自检：shim 文件在不在 + daemon 认不认 GYRO_INIT + 共享区状态
                //    真正注入放到点「开始锁敌」时（CaptureService.startProjection），这里不注入
                val shimFile = File(RootBridge.daemonFile()).parentFile?.absolutePath + "/libgyro_shim.so"
                val shimExists = File(shimFile).exists()
                val gyroCmd = if (ready) RootBridge.cmd("GYRO_INIT") else null
                val supported = gyroCmd != null && !gyroCmd.startsWith("ERR:unknown")
                val shmMagic = try {
                    val f = File("/data/local/tmp/.gyro_aim.bin")
                    if (f.exists() && f.length() >= 4096L)
                        String.format("shm magic 0x%08x", RandomAccessFile(f, "r").use { it.readInt() })
                    else "shm 待创建"
                } catch (_: Throwable) { "shm 不可读" }
                val gok = supported && shimExists
                emitStep(6, "完成") {
                    steps[6].status = if (gok) "就绪" else "不可用"
                    steps[6].ok = gok
                    steps[6].detail = if (gok)
                        "$shmMagic · 点开始锁敌时注入 ${if (AimConfig.gyroHookMode == 1) "system_server" else AimConfig.gyroTargetPackage}"
                    else if (!shimExists) "缺少 libgyro_shim.so"
                    else "daemon 不支持 GYRO_INIT：${gyroCmd ?: "无响应"}"
                }
                val fail = steps.firstOrNull { !it.ok }
                lastError = fail?.let { "${it.name}: ${it.status}${if (it.detail.isNotBlank()) " (${it.detail})" else ""}" }
                passed = fail == null && lastError == null
                if (!passed && failedStep.isEmpty()) failedStep = fail?.name ?: "未知步骤"
                currentStage = if (passed) "全部通过" else failedStep
            } catch (e: Throwable) {
                lastError = e.message ?: e.javaClass.simpleName
                passed = false
                if (failedStep.isEmpty()) failedStep = currentStage
                currentStage = "初始化异常"
            } finally {
                running = false
                finished = true
                emit { if (passed) progress = 1f else recomputeProgress() }
            }
        }, "yoloaim-boot").apply { isDaemon = true; start() }
    }

    private fun assetsCopy(ctx: Context, name: String, dst: File) {
        ctx.assets.open(name).use { inp -> FileOutputStream(dst).use { out -> inp.copyTo(out) } }
    }

    private fun shell(cmd: String): String = try {
        val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
        val s = p.inputStream.bufferedReader().readText()
        p.waitFor()
        s
    } catch (_: Throwable) { "" }

    fun okCount(): Int = steps.count { it.ok }

    fun summary(): String {
        val okCnt = okCount()
        val pct = Math.round(progress * 100)
        return when {
            running -> "Root 初始化中 $pct% · $currentStage · $okCnt/${steps.size} 通过"
            passed -> "Root 初始化通过 100% · ${steps.size}/${steps.size} 通过 · $backend"
            else -> "Root 初始化未通过 · $okCnt/${steps.size} 通过 · $failedStep（点下方按钮重跑）"
        }
    }
}
