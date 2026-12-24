package com.madfut27.hilo.overlay

import android.content.Intent

/**
 * In-memory bridge holding the one-shot MediaProjection consent Intent
 * returned by the system dialog so OverlayService can acquire the projection.
 */
object ScreenCaptureHolder {
    @Volatile
    var resultCode: Int = 0

    @Volatile
    var resultData: Intent? = null

    @Volatile
    var isServiceRunning: Boolean = false

    fun hasToken(): Boolean = resultData != null

    fun consume(): Pair<Int, Intent>? {
        val data = resultData ?: return null
        val code = resultCode
        resultData = null
        resultCode = 0
        return code to data
    }

    fun clear() {
        resultData = null
        resultCode = 0
    }
}
