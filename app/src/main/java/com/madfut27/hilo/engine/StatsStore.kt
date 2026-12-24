package com.madfut27.hilo.engine

import android.content.Context
import com.madfut27.hilo.data.RunStats

class StatsStore(context: Context) {
    private val prefs = context.getSharedPreferences("mf27_hilo_prefs", Context.MODE_PRIVATE)

    var preferSkipWhenUncertain: Boolean
        get() = prefs.getBoolean("prefer_skip", true)
        set(value) = prefs.edit().putBoolean("prefer_skip", value).apply()

    var showDebug: Boolean
        get() = prefs.getBoolean("show_debug", false)
        set(value) = prefs.edit().putBoolean("show_debug", value).apply()

    var showSmallPoolCards: Boolean
        get() = prefs.getBoolean("show_small_pool_cards", false)
        set(value) = prefs.edit().putBoolean("show_small_pool_cards", value).apply()

    var autoTapEnabled: Boolean
        get() = prefs.getBoolean("auto_tap_enabled", false)
        set(value) = prefs.edit().putBoolean("auto_tap_enabled", value).apply()

    var autoTapEndScreens: Boolean
        get() = prefs.getBoolean("auto_tap_end_screens", false)
        set(value) = prefs.edit().putBoolean("auto_tap_end_screens", value).apply()

    var saveSessionLogs: Boolean
        get() = prefs.getBoolean("save_session_logs", false)
        set(value) = prefs.edit().putBoolean("save_session_logs", value).apply()

    var lastDbUrl: String
        get() = prefs.getString("last_db_url", "") ?: ""
        set(value) = prefs.edit().putString("last_db_url", value).apply()

    var appLanguage: String
        get() = prefs.getString("app_language", "en") ?: "en"
        set(value) = prefs.edit().putString("app_language", if (value == "ru") "ru" else "en").apply()

    fun loadStats(): RunStats = RunStats(
        runs = prefs.getInt("runs", 0),
        bestStreak = prefs.getInt("best_streak", 0),
        totalPoints = prefs.getInt("total_points", 0)
    )

    fun recordRun(streak: Int, points: Int) {
        val current = loadStats()
        prefs.edit()
            .putInt("runs", current.runs + 1)
            .putInt("best_streak", maxOf(current.bestStreak, streak))
            .putInt("total_points", current.totalPoints + points)
            .apply()
    }

    fun resetStats() {
        prefs.edit()
            .putInt("runs", 0)
            .putInt("best_streak", 0)
            .putInt("total_points", 0)
            .apply()
    }
}
