package com.dafeiyu

import android.app.Activity
import android.content.Intent

/**
 * 录屏授权结果持有者（对齐大肥鱼 util/ProjectionHolder：静态保存 resultCode / resultData）。
 * MainActivity 收到系统 MediaProjection 授权结果后写入，CaptureService 启动时取出
 * resultCode/resultData 调 MediaProjectionManager.getMediaProjection()，与大肥鱼 FloatService 同一顺序。
 */
object ProjectionHolder {
    @Volatile var resultCode: Int = -1
    @Volatile var resultData: Intent? = null

    fun grant(code: Int, data: Intent?) {
        resultCode = code
        resultData = data
    }

    fun has(): Boolean = resultData != null && resultCode == Activity.RESULT_OK

    fun clear() {
        resultCode = -1
        resultData = null
    }
}
