package com.madfut27.hilo.util

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val tagName: String,
    val changelog: String,
    val downloadUrl: String,
    val releaseUrl: String
)

/**
 * Lightweight GitHub Releases update checker (no extra install permissions required).
 * Opens the latest APK download or release page in the user's browser when an update exists.
 */
object UpdateChecker {

    private const val REPO = "AlbertAA9/mf27-overlay"
    private const val LATEST_API = "https://api.github.com/repos/$REPO/releases/latest"

    fun currentVersionName(context: Context): String {
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            (info.versionName ?: "1.0.0").removeSuffix("-debug").removePrefix("v")
        }.getOrDefault("1.0.0")
    }

    suspend fun checkForUpdate(context: Context): Result<UpdateInfo?> = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(LATEST_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "MF27-Overlay")
            }
            try {
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_NOT_FOUND) return@runCatching null
                if (code !in 200..299) error("HTTP $code")
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val json = JSONObject(body)
                val tag = json.optString("tag_name").trim()
                if (tag.isEmpty()) return@runCatching null

                val current = currentVersionName(context)
                if (!isNewerVersion(tag, current)) return@runCatching null

                val releaseUrl = json.optString("html_url").ifBlank { "https://github.com/$REPO/releases/latest" }
                val changelog = json.optString("body").trim()
                var apkUrl = ""
                val assets = json.optJSONArray("assets")
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = a.optString("browser_download_url")
                            break
                        }
                    }
                }
                UpdateInfo(
                    tagName = tag,
                    changelog = changelog,
                    downloadUrl = apkUrl.ifBlank { releaseUrl },
                    releaseUrl = releaseUrl
                )
            } finally {
                conn.disconnect()
            }
        }
    }

    fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        val rParts = remoteTag.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val cParts = currentVersion.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val c = cParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }
}
