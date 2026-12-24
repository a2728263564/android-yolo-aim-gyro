package com.dafeiyu

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream

/**
 * App 侧 root 桥（陀螺仪专版）。
 * 交互式 su → "exec <nativeLibraryDir>/libroot_daemon.so\n" → READY → stdin 文本命令，每行回 OK:... / ERR:...
 *
 * 只保留陀螺仪注入需要的命令：GYRO_INIT / GYRO_SEPOLICY / GYRO_INJECT_PROC|SYSTEM / DESTROY。
 * 触摸注入相关的 SET_RESOLUTION / SET_DEVICE_RESOLUTION / SET_ORIENTATION / START_GETEVENT /
 * SET_ADS_ZONE / SET_FIRE_ZONE / SET_JOYSTICK_ZONE / SET_TRIGGER_ZONE / DOWN / MOVE / UP /
 * KEEP_ALIVE / TRIGGER_DOWN / TRIGGER_UP 全部删除，也不再扫描 /dev/input 触摸屏量程。
 */
object RootBridge {
    private const val TAG = "YoloAim"
    private const val DAEMON_SO = "libroot_daemon.so"

    @Volatile var connected = false
    @Volatile var state = "未启动（点此请求 su）"
    @Volatile var detail = ""
    @Volatile var lastError: String? = null

    @Volatile private var wantRun = false
    private var proc: Process? = null
    private var stdin: OutputStream? = null
    private var reader: BufferedReader? = null
    private var thread: Thread? = null
    private var daemonPath = ""

    fun start(ctx: Context) {
        synchronized(this) {
            if (wantRun && thread?.isAlive == true) return
            daemonPath = ctx.applicationInfo.nativeLibraryDir + "/" + DAEMON_SO
            wantRun = true
            lastError = null
            state = "正在请求 su…"
        }
        val t = Thread({ loop() }, "yoloaim-root")
        t.isDaemon = true
        thread = t
        t.start()
    }

    fun activeBackend(): String = "root"
    fun daemonFile(): String = daemonPath

    /** 同步发一行命令并返回 daemon 响应（OK:... / ERR:... / 原始行） */
    @Synchronized
    fun cmd(line: String): String? {
        val o = stdin ?: return null
        return try {
            o.write((line + "\n").toByteArray(Charsets.US_ASCII))
            o.flush()
            val r = reader?.readLine()
            if (r == null) {
                try { proc?.destroy() } catch (_: Throwable) {}
            } else {
                detail = r
            }
            r
        } catch (_: Throwable) {
            try { proc?.destroy() } catch (_: Throwable) {}
            null
        }
    }

    fun cmdOk(line: String): Boolean = cmd(line)?.startsWith("OK") == true

    /** 陀螺仪 shim 注入：GYRO_INIT → GYRO_SEPOLICY → GYRO_INJECT_SYSTEM|PROC */
    fun gyroInit(shimPath: String, hookMode: Int, pkg: String): String? {
        val r1 = cmd("GYRO_INIT")
        if (r1?.startsWith("ERR") == true) return r1
        cmd("GYRO_SEPOLICY")
        return if (hookMode == 1) cmd("GYRO_INJECT_SYSTEM $shimPath")
               else cmd("GYRO_INJECT_PROC $pkg $shimPath")
    }

    @Synchronized
    fun stop() {
        wantRun = false
        cmd("DESTROY")
        closeQuietly()
        connected = false
        state = "未启动（点此请求 su）"
        try { proc?.destroy() } catch (_: Throwable) {}
        proc = null
    }

    private fun loop() {
        while (wantRun) {
            try {
                connected = false
                closeQuietly()
                state = "启动 root daemon…"
                val p = ProcessBuilder("su").redirectErrorStream(true).start()
                proc = p
                stdin = p.outputStream
                reader = BufferedReader(InputStreamReader(p.inputStream))
                stdin?.write(("exec " + daemonPath + "\n").toByteArray(Charsets.UTF_8))
                stdin?.flush()
                var ready = false
                val deadline = SystemClock.uptimeMillis() + 10000L
                while (wantRun && SystemClock.uptimeMillis() < deadline) {
                    val line = reader?.readLine() ?: break
                    detail = line
                    if (line.trim() == "READY") { ready = true; break }
                }
                if (!ready) {
                    lastError = "root daemon 未返回 READY（su 被拒 / daemon 启动失败）"
                    state = "未连接 · $lastError"
                    try { p.destroy() } catch (_: Throwable) {}
                    closeQuietly(); proc = null; wantRun = false; break
                }
                connected = true
                lastError = null
                state = "已连接"
                Log.i(TAG, "root daemon READY ($daemonPath)")
                p.waitFor()
            } catch (e: Throwable) {
                if (wantRun) Log.w(TAG, "root bridge: ${e.message}")
            }
            connected = false
            stdin = null
            closeQuietly()
            if (!wantRun) break
            state = "daemon 断开，重连中…"
            try { Thread.sleep(400) } catch (_: InterruptedException) { break }
        }
        closeQuietly()
        connected = false
        try { proc?.destroy() } catch (_: Throwable) {}
        proc = null
        state = "未启动（点此请求 su）"
    }

    private fun closeQuietly() {
        try { stdin?.close() } catch (_: Throwable) {}
        try { reader?.close() } catch (_: Throwable) {}
        stdin = null; reader = null
    }
}
