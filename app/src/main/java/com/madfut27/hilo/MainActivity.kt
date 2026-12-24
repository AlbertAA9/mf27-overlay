package com.madfut27.hilo

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.tabs.TabLayout
import com.madfut27.hilo.data.CardDatabase
import com.madfut27.hilo.data.DatabaseRepository
import com.madfut27.hilo.databinding.ActivityMainBinding
import com.madfut27.hilo.demo.DemoRounds
import com.madfut27.hilo.engine.StatsStore
import com.madfut27.hilo.overlay.AutoTapService
import com.madfut27.hilo.overlay.OverlayService
import com.madfut27.hilo.overlay.ScreenCaptureHolder
import com.madfut27.hilo.overlay.applyOverlaySnapshot
import com.madfut27.hilo.util.LocaleHelper
import com.madfut27.hilo.util.SessionLogger
import com.madfut27.hilo.util.UpdateChecker
import com.madfut27.hilo.util.UpdateInfo
import kotlinx.coroutines.launch
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: DatabaseRepository
    private lateinit var statsStore: StatsStore

    private var demoOverlayView: View? = null
    private var demoIndex = 0

    private val overlayPermLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { refreshUiState() }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshUiState() }

    private val importZipLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) runDbTask { repo.importCardsZip(uri, it) }
    }

    private val captureConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            removeDemoOverlay()
            ScreenCaptureHolder.resultCode = result.resultCode
            ScreenCaptureHolder.resultData = result.data
            val svc = Intent(this, OverlayService::class.java)
            ContextCompat.startForegroundService(this, svc)
            binding.tvServiceStatus.text = getString(R.string.service_running)
            refreshUiState()
        } else {
            Toast.makeText(this, getString(R.string.capture_denied), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        statsStore = StatsStore(this)
        LocaleHelper.applyLanguage(statsStore.appLanguage)
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.mainScroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        repo = DatabaseRepository(this)

        binding.btnLangEn.setOnClickListener { switchLanguage("en") }
        binding.btnLangRu.setOnClickListener { switchLanguage("ru") }

        binding.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                val isDev = tab.position == 1
                binding.tabMainContainer.visibility = if (isDev) View.GONE else View.VISIBLE
                binding.tabDevContainer.visibility = if (isDev) View.VISIBLE else View.GONE
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })

        binding.etDbUrl.setText(statsStore.lastDbUrl)
        binding.switchSkipRule.isChecked = statsStore.preferSkipWhenUncertain
        binding.switchSmallPool.isChecked = statsStore.showSmallPoolCards
        binding.switchDebug.isChecked = statsStore.showDebug
        binding.switchSaveLogs.isChecked = statsStore.saveSessionLogs
        binding.switchAutoTap.isChecked = statsStore.autoTapEnabled
        binding.switchAutoTapEnd.isChecked = statsStore.autoTapEndScreens

        binding.btnGrantOverlay.setOnClickListener { requestOverlayPermission() }
        binding.btnGrantNotif.setOnClickListener { requestNotificationPermission() }

        binding.btnSyncLive.setOnClickListener {
            runDbTask { repo.syncLiveFromMadfut27(it) }
        }
        binding.btnImportZip.setOnClickListener {
            importZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
        }
        binding.btnDownloadUrl.setOnClickListener {
            val url = binding.etDbUrl.text.toString().trim()
            if (!url.startsWith("https://")) {
                Toast.makeText(this, getString(R.string.db_invalid_url), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            statsStore.lastDbUrl = url
            runDbTask { repo.downloadCardsZipFromUrl(url, it) }
        }

        binding.btnStartOverlay.setOnClickListener { startLiveOverlay() }
        binding.btnStopOverlay.setOnClickListener { stopOverlays() }
        binding.btnDemoOverlay.setOnClickListener { toggleDemoOverlay() }

        binding.switchSkipRule.setOnCheckedChangeListener { _, checked ->
            statsStore.preferSkipWhenUncertain = checked
        }
        binding.switchSmallPool.setOnCheckedChangeListener { _, checked ->
            statsStore.showSmallPoolCards = checked
        }
        binding.switchDebug.setOnCheckedChangeListener { _, checked ->
            statsStore.showDebug = checked
        }
        binding.switchSaveLogs.setOnCheckedChangeListener { _, checked ->
            statsStore.saveSessionLogs = checked
            if (checked) {
                if (ScreenCaptureHolder.isServiceRunning) {
                    SessionLogger.startSession(this, "recording started mid-session")
                    Toast.makeText(this, getString(R.string.log_toast_mid), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, getString(R.string.log_toast_armed), Toast.LENGTH_SHORT).show()
                }
            } else if (SessionLogger.recording) {
                SessionLogger.stopAndPersist(this)
            }
            refreshUiState()
        }
        binding.btnCopyLogs.setOnClickListener {
            val count = SessionLogger.copyToClipboard(this)
            if (count > 0) {
                Toast.makeText(this, getString(R.string.log_toast_copied, count), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, getString(R.string.log_toast_none), Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnClearLogs.setOnClickListener {
            SessionLogger.clear(this)
            refreshUiState()
        }
        binding.switchAutoTap.setOnCheckedChangeListener { _, checked ->
            statsStore.autoTapEnabled = checked
            if (checked && !AutoTapService.isEnabled) {
                Toast.makeText(
                    this,
                    getString(R.string.a11y_toast),
                    Toast.LENGTH_LONG
                ).show()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            refreshUiState()
        }
        binding.switchAutoTapEnd.setOnCheckedChangeListener { _, checked ->
            statsStore.autoTapEndScreens = checked
        }
        binding.btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.btnResetStats.setOnClickListener {
            statsStore.resetStats()
            refreshUiState()
        }
        binding.btnCheckUpdates.setOnClickListener { checkForUpdates(manual = true) }
        binding.btnOpenGithub.setOnClickListener { openUrl("https://github.com/AlbertAA9/mf27-overlay") }
        binding.btnOpenTelegram.setOnClickListener { openUrl("https://t.me/mfoverlay") }
        binding.tvVersion.text = getString(R.string.version_fmt, UpdateChecker.currentVersionName(this))

        refreshUiState()
        checkForUpdates(manual = false)

        lifecycleScope.launch {
            binding.progressDb.visibility = View.VISIBLE
            binding.btnStartOverlay.isEnabled = false
            val installed = runCatching {
                repo.installBundledDatabaseIfPresent { msg ->
                    runOnUiThread { binding.tvDbStatus.text = msg }
                }
            }.getOrNull()
            binding.progressDb.visibility = View.GONE
            if (installed != null && installed.loaded) {
                refreshUiState()
            } else {
                refreshUiState()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUiState()
    }

    private fun refreshUiState() {
        val overlayGranted = Settings.canDrawOverlays(this)
        binding.btnGrantOverlay.text = if (overlayGranted) getString(R.string.granted) else getString(R.string.grant)
        binding.btnGrantOverlay.isEnabled = !overlayGranted

        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else true
        binding.btnGrantNotif.text = if (notifGranted) getString(R.string.granted) else getString(R.string.grant)
        binding.btnGrantNotif.isEnabled = !notifGranted

        val dbStatus = CardDatabase.status(this)
        binding.tvDbStatus.text = if (dbStatus.loaded) {
            getString(
                R.string.db_loaded_fmt,
                dbStatus.cardCount,
                dbStatus.imageCount,
                dbStatus.version.take(19).replace('T', ' ')
            )
        } else {
            getString(R.string.db_not_loaded)
        }

        val running = ScreenCaptureHolder.isServiceRunning || demoOverlayView != null
        binding.btnStartOverlay.isEnabled = overlayGranted && !ScreenCaptureHolder.isServiceRunning
        binding.btnStopOverlay.isEnabled = running
        binding.btnDemoOverlay.text = if (demoOverlayView != null) getString(R.string.close_demo) else getString(R.string.start_demo)

        val stats = statsStore.loadStats()
        binding.tvStats.text = getString(R.string.stats_fmt, stats.runs, stats.bestStreak, stats.totalPoints)

        val a11yOn = AutoTapService.isEnabled
        binding.tvAutoTapStatus.text = if (a11yOn) getString(R.string.a11y_on) else getString(R.string.a11y_off)
        binding.btnAccessibility.text = if (a11yOn) getString(R.string.btn_settings) else getString(R.string.btn_enable)
        binding.switchAutoTapEnd.isEnabled = statsStore.autoTapEnabled

        val logLines = SessionLogger.lineCount(this)
        binding.tvLogStatus.text = when {
            SessionLogger.recording -> getString(R.string.log_recording_fmt, logLines)
            logLines > 0 -> getString(R.string.log_saved_fmt, logLines)
            statsStore.saveSessionLogs -> getString(R.string.log_armed)
            else -> getString(R.string.log_empty)
        }
        binding.btnCopyLogs.isEnabled = logLines > 0
        binding.btnClearLogs.isEnabled = logLines > 0

        val isRu = statsStore.appLanguage == "ru"
        val activeTint = android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_primary))
        val idleTint = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
        binding.btnLangEn.backgroundTintList = if (isRu) idleTint else activeTint
        binding.btnLangRu.backgroundTintList = if (isRu) activeTint else idleTint
        binding.btnLangEn.setTextColor(
            ContextCompat.getColor(this, if (isRu) R.color.text_secondary else R.color.bg_screen)
        )
        binding.btnLangRu.setTextColor(
            ContextCompat.getColor(this, if (isRu) R.color.bg_screen else R.color.text_secondary)
        )
    }

    private fun openUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }

    private fun switchLanguage(lang: String) {
        if (statsStore.appLanguage == lang) return
        statsStore.appLanguage = lang
        LocaleHelper.applyLanguage(lang)
    }

    private fun checkForUpdates(manual: Boolean) {
        binding.btnCheckUpdates.isEnabled = false
        lifecycleScope.launch {
            val result = UpdateChecker.checkForUpdate(this@MainActivity)
            binding.btnCheckUpdates.isEnabled = true
            result.onSuccess { info ->
                if (info != null) {
                    showUpdateDialog(info)
                } else if (manual) {
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.update_up_to_date, UpdateChecker.currentVersionName(this@MainActivity)),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }.onFailure { err ->
                if (manual) {
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.update_failed, err.message ?: ""),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun showUpdateDialog(info: UpdateInfo) {
        val message = info.changelog.ifBlank { getString(R.string.update_no_notes) }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.update_title, info.tagName))
            .setMessage(message)
            .setNegativeButton(getString(R.string.update_later), null)
            .setPositiveButton(getString(R.string.update_download)) { _, _ ->
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(info.downloadUrl)))
                }
            }
            .show()
    }

    private fun runDbTask(block: suspend (onProgress: (String) -> Unit) -> com.madfut27.hilo.data.DbStatus) {
        binding.progressDb.visibility = View.VISIBLE
        binding.btnSyncLive.isEnabled = false
        binding.btnImportZip.isEnabled = false
        binding.btnDownloadUrl.isEnabled = false

        lifecycleScope.launch {
            runCatching {
                block { msg ->
                    runOnUiThread { binding.tvDbStatus.text = msg }
                }
            }.onSuccess { status ->
                binding.tvDbStatus.text = getString(R.string.db_ready_fmt, status.cardCount, status.imageCount)
                Toast.makeText(this@MainActivity, getString(R.string.db_updated_toast, status.cardCount), Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                binding.tvDbStatus.text = getString(R.string.db_error_fmt, err.message ?: "")
                Toast.makeText(this@MainActivity, getString(R.string.db_update_failed_toast, err.message ?: ""), Toast.LENGTH_LONG).show()
            }
            binding.progressDb.visibility = View.GONE
            binding.btnSyncLive.isEnabled = true
            binding.btnImportZip.isEnabled = true
            binding.btnDownloadUrl.isEnabled = true
            refreshUiState()
        }
    }

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        overlayPermLauncher.launch(intent)
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun startLiveOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            requestOverlayPermission()
            return
        }
        if (!CardDatabase.status(this).loaded) {
            Toast.makeText(this, getString(R.string.db_sync_first), Toast.LENGTH_LONG).show()
            return
        }
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        captureConsentLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun stopOverlays() {
        removeDemoOverlay()
        if (ScreenCaptureHolder.isServiceRunning) {
            val wasRecording = SessionLogger.recording
            if (wasRecording) {
                SessionLogger.stopAndPersist(this)
            }
            stopService(Intent(this, OverlayService::class.java))
            ScreenCaptureHolder.isServiceRunning = false
            if (wasRecording) {
                val copied = SessionLogger.copyToClipboard(this)
                if (copied > 0) {
                    Toast.makeText(this, getString(R.string.log_toast_copied, copied), Toast.LENGTH_SHORT).show()
                }
            }
        }
        binding.tvServiceStatus.text = getString(R.string.service_idle)
        refreshUiState()
    }

    private fun toggleDemoOverlay() {
        if (demoOverlayView != null) {
            removeDemoOverlay()
            refreshUiState()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            requestOverlayPermission()
            return
        }
        showDemoOverlay()
        refreshUiState()
    }

    private fun showDemoOverlay() {
        val wm = applicationContext.getSystemService(WINDOW_SERVICE) as WindowManager
        val lCtx = LocaleHelper.localizedContext(applicationContext, statsStore.appLanguage)
        val view = LayoutInflater.from(lCtx).inflate(R.layout.overlay_panel, null)
        val statusBarRes = resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBarPx = if (statusBarRes > 0) resources.getDimensionPixelSize(statusBarRes) else 96
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = statusBarPx + (6 * resources.displayMetrics.density).toInt()
        }

        val details = view.findViewById<View>(R.id.overlayDetails)
        val toggle = view.findViewById<TextView>(R.id.btnOverlayToggle)
        val nextBtn = view.findViewById<TextView>(R.id.btnOverlayDemoNext)
        val closeBtn = view.findViewById<TextView>(R.id.btnOverlayClose)

        details.visibility = View.VISIBLE
        toggle.text = "▴"
        nextBtn.visibility = View.VISIBLE

        applyOverlaySnapshot(applicationContext, view, DemoRounds.rounds[demoIndex % DemoRounds.rounds.size])

        toggle.setOnClickListener {
            val show = details.visibility != View.VISIBLE
            details.visibility = if (show) View.VISIBLE else View.GONE
            toggle.text = if (show) "▴" else "▾"
        }
        nextBtn.setOnClickListener {
            demoIndex = (demoIndex + 1) % DemoRounds.rounds.size
            applyOverlaySnapshot(applicationContext, view, DemoRounds.rounds[demoIndex])
        }
        closeBtn.setOnClickListener {
            removeDemoOverlay()
            refreshUiState()
        }

        // Simple drag handling
        var ix = 0
        var iy = 0
        var tx = 0f
        var ty = 0f
        var dragged = false
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    ix = params.x; iy = params.y; tx = event.rawX; ty = event.rawY; dragged = false; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - tx).toInt()
                    val dy = (event.rawY - ty).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) {
                        dragged = true
                        params.x = ix + dx
                        params.y = iy + dy
                        runCatching { wm.updateViewLayout(view, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragged) view.performClick()
                    true
                }
                else -> false
            }
        }

        wm.addView(view, params)
        demoOverlayView = view
    }

    private fun removeDemoOverlay() {
        val v = demoOverlayView ?: return
        val wm = applicationContext.getSystemService(WINDOW_SERVICE) as WindowManager
        runCatching { wm.removeView(v) }
        demoOverlayView = null
    }
}
