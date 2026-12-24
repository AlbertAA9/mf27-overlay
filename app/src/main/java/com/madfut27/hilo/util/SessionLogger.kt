package com.madfut27.hilo.util

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Compact session logger for clipboard sharing without Wi-Fi ADB.
 * Keeps only the previous and current round (deduplicating identical repeated frames),
 * so pasting the log after a loss gives ~10-20 crisp lines instead of hundreds.
 */
object SessionLogger {

    private const val TAG = "MF27HiLo"
    private const val MAX_LINES_PER_ROUND = 30
    private const val LOG_FILE_NAME = "last_session_log.txt"

    private val lock = Any()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var headerLine: String = ""
    private var prevRoundLines: List<String> = emptyList()
    private var currRoundKey: String? = null
    private val currRoundLines = ArrayList<String>(MAX_LINES_PER_ROUND)
    private val currRoundSeen = HashSet<String>()

    @Volatile
    var recording: Boolean = false
        private set

    fun startSession(context: Context, header: String) {
        recording = true
        synchronized(lock) {
            headerLine = header
            prevRoundLines = emptyList()
            currRoundKey = null
            currRoundLines.clear()
            currRoundSeen.clear()
        }
        Log.d(TAG, header)
        persist(context)
    }

    /** Advances the rolling 2-round window when a new roundKey appears. */
    fun beginRound(roundKey: String) {
        if (!recording) return
        synchronized(lock) {
            if (roundKey == currRoundKey) return
            if (currRoundLines.isNotEmpty()) {
                prevRoundLines = currRoundLines.toList()
            }
            currRoundLines.clear()
            currRoundSeen.clear()
            currRoundKey = roundKey
        }
    }

    fun log(msg: String) {
        Log.d(TAG, msg)
        if (!recording) return
        appendDeduped(msg)
    }

    fun warn(msg: String) {
        Log.w(TAG, msg)
        if (!recording) return
        appendDeduped("WARN: $msg")
    }

    private fun appendDeduped(msg: String) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        synchronized(lock) {
            // Skip duplicate C1/C2/C3/ROUND snapshots on cached frames to keep logs tiny
            if (!currRoundSeen.add(msg)) return
            if (currRoundLines.size >= MAX_LINES_PER_ROUND) {
                currRoundLines.removeAt(0)
            }
            currRoundLines.add("$ts $msg")
        }
    }

    fun stopAndPersist(context: Context) {
        if (!recording) return
        recording = false
        persist(context)
    }

    fun persist(context: Context) {
        val text = buildTextLocked()
        if (text.isEmpty()) return
        runCatching {
            File(context.filesDir, LOG_FILE_NAME).writeText(text, Charsets.UTF_8)
        }
    }

    private fun buildTextLocked(): String = synchronized(lock) {
        if (headerLine.isEmpty() && prevRoundLines.isEmpty() && currRoundLines.isEmpty()) return ""
        buildString {
            append("=== MF27 Overlay (last 2 rounds) ===")
            if (headerLine.isNotEmpty()) {
                append('\n').append(headerLine)
            }
            if (prevRoundLines.isNotEmpty()) {
                append("\n--- previous ---")
                for (ln in prevRoundLines) append('\n').append(ln)
            }
            if (currRoundLines.isNotEmpty()) {
                append("\n--- last ---")
                for (ln in currRoundLines) append('\n').append(ln)
            }
        }
    }

    fun lineCount(context: Context): Int {
        val memCount = synchronized(lock) {
            if (headerLine.isNotEmpty() || prevRoundLines.isNotEmpty() || currRoundLines.isNotEmpty()) {
                1 + (if (headerLine.isNotEmpty()) 1 else 0) +
                    (if (prevRoundLines.isNotEmpty()) 1 + prevRoundLines.size else 0) +
                    (if (currRoundLines.isNotEmpty()) 1 + currRoundLines.size else 0)
            } else 0
        }
        if (memCount > 0) return memCount
        val f = File(context.filesDir, LOG_FILE_NAME)
        if (!f.exists() || f.length() == 0L) return 0
        return runCatching { f.useLines { it.count() } }.getOrDefault(0)
    }

    fun readAll(context: Context): String {
        val mem = buildTextLocked()
        if (mem.isNotEmpty()) return mem
        val f = File(context.filesDir, LOG_FILE_NAME)
        return if (f.exists()) runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("") else ""
    }

    /** Copies the saved log text to the system clipboard. Returns number of lines copied (0 if empty). */
    fun copyToClipboard(context: Context): Int {
        val text = readAll(context)
        if (text.isBlank()) return 0
        val count = text.count { it == '\n' } + 1
        return runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("MF27 Overlay Logs", text))
            count
        }.getOrDefault(0)
    }

    fun clear(context: Context) {
        synchronized(lock) {
            headerLine = ""
            prevRoundLines = emptyList()
            currRoundKey = null
            currRoundLines.clear()
            currRoundSeen.clear()
        }
        runCatching {
            File(context.filesDir, LOG_FILE_NAME).delete()
        }
    }
}
