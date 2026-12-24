package com.yolotouchhelp.aimbot.inference

import java.nio.ByteBuffer

/**
 * 大肥鱼 1.02.95 的 libaimbot.so 原生推理引擎桥接（QNN HTP / LiteRT GPU / TFLite CPU）。
 * 包名与 native 符号 Java_com_yolotouchhelp_aimbot_inference_JniCallBack_* 严格一致，不可改名。
 *
 * detect 直接吃 ImageReader plane[0].buffer（RGBA_8888），返回 float[]：
 *   每 6 个一组 [classId, score, x1, y1, x2, y2]，坐标为相对 region 的归一化值。
 */
object JniCallBack {
    init { System.loadLibrary("aimbot") }

    @Volatile var ready = false
    @Volatile var backendName = "未加载"

    /** 加载模型文件（绝对路径），自动选 QNN HTP / GPU / CPU 后端 */
    @Synchronized
    fun initModel(path: String, inputSize: Int, cpuThreads: Int, forceCpu: Boolean): Boolean {
        // 与大肥鱼 FloatService.loadModel 顺序一致：release → setForceCpu → setCpuThreads → setInputSize → init
        release()
        setForceCpu(forceCpu)
        setCpuThreads(cpuThreads)
        if (inputSize > 0) setInputSize(inputSize, inputSize)
        ready = init(path)
        backendName = if (ready) getBackend() else "加载失败"
        return ready
    }

    external fun init(modelPath: String): Boolean
    @Synchronized
    external fun detect(
        buffer: ByteBuffer,
        offsetX: Int, offsetY: Int,
        regionWidth: Int, regionHeight: Int,
        screenWidth: Int, screenHeight: Int,
        rowStride: Int, pixelStride: Int
    ): FloatArray?
    external fun getBackend(): String
    @Synchronized
    external fun release()
    @Synchronized
    external fun setConfidence(threshold: Float)
    @Synchronized
    external fun setCpuThreads(threads: Int)
    @Synchronized
    external fun setForceCpu(useCpu: Boolean)
    @Synchronized
    external fun setInputSize(width: Int, height: Int)
}
