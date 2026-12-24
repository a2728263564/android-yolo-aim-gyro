package com.dafeiyu

import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * 大肥鱼 GyroController 对应实现（按 1.02.95 反编译逐字节对齐）：
 *  1) 交互式 su 执行 libroot_daemon.so，发 GYRO_INIT / GYRO_SEPOLICY / GYRO_INJECT_* 安装 libgyro_shim.so；
 *     hookMode==1 -> GYRO_INJECT_SYSTEM <shimPath>，否则 -> GYRO_INJECT_PROC <pkg> <shimPath>
 *  2) mmap /data/local/tmp/.gyro_aim.bin（4096B，nativeOrder），校验 offset 0 magic = 0x47594f31 ('1OYG')；
 *  3) 按大肥鱼精确偏移读写：
 *     offset 8 = enable，20 = hookError，28/32/36 = pulseYaw/pulsePitch/pulseZ（float 整字 bits），
 *     40 = seq，44/48/52/56 = injectCommandLine(maxDegPerSec, deadbandDeg, degPerPx, gain)，
 *     60 = hitCount，76 = 读数，80 = 传感器类型，120/124 = yawAxis/pitchAxis，128 = 重力。
 */
class GyroController {
    companion object {
        private const val SHM_PATH = "/data/local/tmp/.gyro_aim.bin"
        private const val SHM_SIZE = 4096L
        private const val SHM_MAGIC = 0x47594f31   // '1OYG'，小端字节序
    }

    @Volatile var ready = false
    @Volatile var lastError = ""
    @Volatile var statsText = "未初始化"
    private var mapped: MappedByteBuffer? = null
    private val writeLock = Any()
    private var seq = 0

    fun init(): Boolean {
        if (!AimConfig.gyroEnabled) return false
        return try {
            val shim = File(RootBridge.daemonFile()).parentFile?.absolutePath + "/libgyro_shim.so"
            val r = RootBridge.gyroInit(shim, AimConfig.gyroHookMode, AimConfig.gyroTargetPackage)
            if (r == null || r.startsWith("ERR")) {
                lastError = r ?: "daemon 无响应"
                ready = false
                return false
            }
            val f = RandomAccessFile(SHM_PATH, "rw")
            val m = f.channel.map(FileChannel.MapMode.READ_WRITE, 0, SHM_SIZE)
            m.order(ByteOrder.nativeOrder())
            mapped = m
            val magic = m.getInt(0)
            if (magic != SHM_MAGIC) {
                lastError = String.format("共享区 magic 不匹配: 0x%08x", magic)
                statsText = lastError
                mapped = null
                ready = false
                Log.e("YoloAim", "gyro $lastError")
                return false
            }
            injectCommandLine(
                AimConfig.gyroMaxDegPerSec,
                AimConfig.gyroDeadbandDeg,
                AimConfig.gyroDegPerPx,
                AimConfig.gyroGain
            )
            setAxes(AimConfig.gyroYawAxis, AimConfig.gyroPitchAxis)
            setEnabled(true)
            ready = m.getInt(8) != 0
            statsText = stats()
            Log.i("YoloAim", "gyro init: $statsText")
            ready
        } catch (e: Throwable) {
            lastError = e.message ?: e.javaClass.simpleName
            statsText = "失败：$lastError"
            ready = false
            false
        }
    }

    /** readPulseBits / writePulseBits：整字 intBits 读写，避免跨进程 float 撕裂 */
    private fun readPulseBits(m: MappedByteBuffer, offset: Int): Float =
        java.lang.Float.intBitsToFloat(m.getInt(offset))

    private fun writePulseBits(m: MappedByteBuffer, offset: Int, value: Float) {
        m.putInt(offset, java.lang.Float.floatToRawIntBits(value))
    }

    /** 大肥鱼 injectCommandLine：写 offset 44/48/52/56 并递增 seq(40) */
    fun injectCommandLine(maxDegPerSec: Float, deadbandDeg: Float, degPerPx: Float, gain: Float) {
        val m = mapped ?: return
        synchronized(writeLock) {
            m.putFloat(44, maxDegPerSec)
            m.putFloat(48, deadbandDeg)
            m.putFloat(52, degPerPx)
            m.putFloat(56, gain)
            m.putInt(40, m.getInt(40) + 1)
        }
    }

    /** 大肥鱼 pulse：检查 enable 与 NaN/Inf，累加 28/32 并递增 seq(40) */
    fun pulse(yawDeg: Float, pitchDeg: Float) {
        val m = mapped ?: return
        if (m.getInt(8) == 0) return
        if (yawDeg.isInfinite() || yawDeg.isNaN() || pitchDeg.isInfinite() || pitchDeg.isNaN()) return
        synchronized(writeLock) {
            writePulseBits(m, 28, readPulseBits(m, 28) + yawDeg)
            writePulseBits(m, 32, readPulseBits(m, 32) + pitchDeg)
            m.putInt(40, m.getInt(40) + 1)
            seq++
        }
    }

    /** 大肥鱼 setAxes：写入 shm offset 120/124 并递增 seq(40) */
    fun setAxes(yawAxis: Int, pitchAxis: Int) {
        val m = mapped ?: return
        synchronized(writeLock) {
            m.putInt(120, yawAxis)
            m.putInt(124, pitchAxis)
            m.putInt(40, m.getInt(40) + 1)
        }
    }

    /** 大肥鱼 setEnabled：写入 shm offset 8，关闭时清零 pulse */
    fun setEnabled(on: Boolean) {
        val m = mapped ?: return
        synchronized(writeLock) {
            m.putInt(8, if (on) 1 else 0)
            if (!on) clearPulseLocked(m)
        }
    }

    fun clearPulse() {
        val m = mapped ?: return
        synchronized(writeLock) { clearPulseLocked(m) }
    }

    private fun clearPulseLocked(m: MappedByteBuffer) {
        m.putInt(28, 0)
        m.putInt(32, 0)
        m.putInt(36, 0)
    }

    fun release() {
        setEnabled(false)
        clearPulse()
        mapped = null
        ready = false
        statsText = "已释放"
    }

    /** 与大肥鱼 stats() 一致，输出 hookErr / 读数 / 类型 / 注入 / 重力 + 注入目标 */
    fun stats(): String {
        val m = mapped ?: return "未初始化"
        val type = when (val t = m.getInt(80)) {
            0 -> "无"
            1 -> "陀螺仪"
            4 -> "加速度计"
            16 -> "陀螺仪*"
            else -> "其他($t)"
        }
        val hookErr = m.getInt(20)
        val reads = m.getInt(76)
        val hits = m.getInt(60)
        val gravity = m.getInt(128)
        val target = if (AimConfig.gyroHookMode == 1) "system_server" else AimConfig.gyroTargetPackage
        return "hookErr=$hookErr 读数=$reads 类型=$type 注入=$hits 重力=$gravity 目标=$target 脉冲=$seq"
    }
}
