package com.madfut27.hilo.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.madfut27.hilo.MainActivity
import com.madfut27.hilo.R
import com.madfut27.hilo.data.CardDatabase
import com.madfut27.hilo.data.RoundSnapshot
import com.madfut27.hilo.data.Verdict
import com.madfut27.hilo.engine.ProbabilityEngine
import com.madfut27.hilo.engine.StatsStore
import com.madfut27.hilo.util.LocaleHelper
import com.madfut27.hilo.util.SessionLogger
import com.madfut27.hilo.vision.ClueMatcher
import com.madfut27.hilo.vision.FrameAnalyzer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

class OverlayService : Service() {

    companion object {
        const val ACTION_STOP = "com.madfut27.hilo.action.STOP"
        private const val CHANNEL_ID = "mf27_hilo_overlay"
        private const val NOTIFICATION_ID = 2701
        private const val CAPTURE_INTERVAL_MS = 120L
        private const val WAITING_RESET_FRAMES = 8
        private const val REVEAL_RESET_FRAMES = 2
        private const val AUTO_TAP_CONFIRM_FRAMES = 2
        private const val AUTO_TAP_COOLDOWN_MS = 1800L
        private const val NEXT_ROUND_COOLDOWN_MS = 1500L
        private const val NEXT_ROUND_AFTER_ANSWER_MS = 900L
        private const val END_SCREEN_CONFIRM_FRAMES = 2
        private const val END_SCREEN_COOLDOWN_MS = 2200L
        private const val TIMER_FALLBACK_SEC = 7
        private const val TIMER_MIN_ELAPSED_FOR_OCR_MS = 2500L
        private const val ROUND_FALLBACK_WAIT_MS = 7_500L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var captureLoopJob: Job? = null

    private lateinit var windowManager: WindowManager
    private lateinit var statsStore: StatsStore
    private var overlayView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var readerThread: HandlerThread? = null
    private var readerHandler: Handler? = null

    private var frameAnalyzer: FrameAnalyzer? = null
    private var captureWidth = 720
    private var captureHeight = 1600
    private var captureDensity = 320
    private var screenWidthPx = 1080
    private var screenHeightPx = 2400

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        statsStore = StatsStore(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val token = ScreenCaptureHolder.consume()
        if (token == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        ScreenCaptureHolder.isServiceRunning = true
        attachOverlayView()
        renderSnapshot(
            RoundSnapshot(
                verdict = Verdict.WAITING,
                subtitle = "Loading MADFUT 27 database..."
            )
        )

        val projectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(token.first, token.second)
        if (projection == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        mediaProjection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { stopSelf() }
            }
        }, mainHandler)

        setupVirtualDisplay(projection)
        startAnalysisLoop()
        return START_NOT_STICKY
    }

    private fun setupVirtualDisplay(projection: MediaProjection) {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidthPx = metrics.widthPixels
        screenHeightPx = metrics.heightPixels
        // Downscale capture width to ~960px max for sharper tiny stat labels & thin club crests
        val targetW = 960.coerceAtMost(metrics.widthPixels)
        val scale = targetW.toFloat() / metrics.widthPixels.coerceAtLeast(1)
        captureWidth = targetW
        captureHeight = (metrics.heightPixels * scale).toInt().coerceAtLeast(640)
        captureDensity = (metrics.densityDpi * scale).toInt().coerceAtLeast(120)

        readerThread = HandlerThread("MF27ImageReader").apply { start() }
        readerHandler = Handler(readerThread!!.looper)
        imageReader = ImageReader.newInstance(
            captureWidth,
            captureHeight,
            PixelFormat.RGBA_8888,
            2
        )
        virtualDisplay = projection.createVirtualDisplay(
            "MF27HiLoCapture",
            captureWidth,
            captureHeight,
            captureDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            readerHandler
        )
    }

    private fun startAnalysisLoop() {
        captureLoopJob = serviceScope.launch {
            val db = CardDatabase.loadFromDisk(this@OverlayService)
            if (db == null || db.cards.isEmpty()) {
                mainHandler.post {
                    renderSnapshot(
                        RoundSnapshot(
                            verdict = Verdict.WAITING,
                            subtitle = "No MADFUT 27 DB loaded — sync in app"
                        )
                    )
                }
                return@launch
            }

            val matcher = ClueMatcher(db.assetsDir, db.names)
            val engine = ProbabilityEngine(db)
            val analyzer = FrameAnalyzer(db, engine, matcher)
            frameAnalyzer = analyzer

            if (statsStore.saveSessionLogs) {
                SessionLogger.startSession(
                    this@OverlayService,
                    "screen=${screenWidthPx}x${screenHeightPx} cap=${captureWidth}x${captureHeight} cards=${db.cards.size} tpl=${matcher.templateCount} autoTap=${statsStore.autoTapEnabled}"
                )
            }

            mainHandler.post {
                renderSnapshot(
                    RoundSnapshot(
                        verdict = Verdict.WAITING,
                        subtitle = "Ready (${db.cards.size} cards). Open MADFUT 27!"
                    )
                )
            }

            var lastGoodSnapshot: RoundSnapshot? = null
            var waitingStreak = 0
            var confirmKey: String? = null
            var confirmVerdict: Verdict? = null
            var confirmCount = 0
            var lastTappedRoundKey: String? = null
            var lastTapTag: String? = null
            var lastTapTimeMs = 0L
            var lastNextRoundTapMs = 0L
            var lastEndScreenTapMs = 0L
            var endConfirmLabel: String? = null
            var endConfirmCount = 0
            var seenRoundKey: String? = null
            var roundFirstSeenMs = 0L

            while (isActive) {
                val frame = grabLatestFrame()
                if (frame != null) {
                    val t0 = System.currentTimeMillis()
                    val snapshot = runCatching {
                        analyzer.analyze(
                            frame = frame,
                            preferSkipWhenUncertain = statsStore.preferSkipWhenUncertain,
                            includeDebug = statsStore.showDebug,
                            showSmallPoolCards = statsStore.showSmallPoolCards
                        )
                    }.getOrElse { err ->
                        Log.e("MF27HiLo", "Analyze error", err)
                        RoundSnapshot(
                            verdict = Verdict.WAITING,
                            subtitle = "Read error: ${err.message?.take(40)}"
                        )
                    }
                    val dt = System.currentTimeMillis() - t0
                    if (snapshot.verdict != Verdict.WAITING) {
                        android.util.Log.d("MF27HiLo", "Frame ${frame.width}x${frame.height} took ${dt}ms")
                    }
                    frame.recycle()

                    var renderedSnapshot: RoundSnapshot? = if (snapshot.verdict != Verdict.WAITING) {
                        lastGoodSnapshot = snapshot
                        waitingStreak = 0
                        snapshot
                    } else {
                        waitingStreak++
                        confirmKey = null
                        confirmVerdict = null
                        confirmCount = 0
                        val threshold = if (snapshot.subtitle.startsWith("Revealing")) {
                            REVEAL_RESET_FRAMES
                        } else {
                            WAITING_RESET_FRAMES
                        }
                        if (lastGoodSnapshot == null || waitingStreak >= threshold) {
                            lastGoodSnapshot = null
                            snapshot
                        } else {
                            null // Hold last valid verdict during transient OCR flicker
                        }
                    }

                    // Optional Auto-tap for PLAY NEXT ROUND
                    if (statsStore.autoTapEnabled &&
                        AutoTapService.isEnabled &&
                        snapshot.nextRoundBtnNormX != null &&
                        snapshot.nextRoundBtnNormY != null
                    ) {
                        val now = System.currentTimeMillis()
                        if (now - lastNextRoundTapMs >= NEXT_ROUND_COOLDOWN_MS &&
                            now - lastTapTimeMs >= NEXT_ROUND_AFTER_ANSWER_MS
                        ) {
                            val tapX = snapshot.nextRoundBtnNormX * screenWidthPx
                            val tapY = snapshot.nextRoundBtnNormY * screenHeightPx
                            val fired = AutoTapService.tap(tapX, tapY)
                            if (fired) {
                                lastNextRoundTapMs = now
                                lastTapTimeMs = now
                                lastGoodSnapshot = null
                                confirmKey = null
                                confirmVerdict = null
                                confirmCount = 0
                                renderedSnapshot = snapshot.copy(subtitle = "Next round · Tapped")
                            }
                        }
                    }

                    // Optional ad-safe Auto-tap for WRONG -> NO THANKS and RESULTS -> CONTINUE
                    if (statsStore.autoTapEnabled &&
                        statsStore.autoTapEndScreens &&
                        AutoTapService.isEnabled &&
                        snapshot.endScreenBtnLabel != null &&
                        snapshot.endScreenBtnNormX != null &&
                        snapshot.endScreenBtnNormY != null
                    ) {
                        if (snapshot.endScreenBtnLabel == endConfirmLabel) {
                            endConfirmCount++
                        } else {
                            endConfirmLabel = snapshot.endScreenBtnLabel
                            endConfirmCount = 1
                        }
                        val now = System.currentTimeMillis()
                        if (endConfirmCount >= END_SCREEN_CONFIRM_FRAMES &&
                            now - lastEndScreenTapMs >= END_SCREEN_COOLDOWN_MS &&
                            now - lastTapTimeMs >= NEXT_ROUND_AFTER_ANSWER_MS
                        ) {
                            val tapX = snapshot.endScreenBtnNormX * screenWidthPx
                            val tapY = snapshot.endScreenBtnNormY * screenHeightPx
                            val fired = AutoTapService.tap(tapX, tapY)
                            if (fired) {
                                lastEndScreenTapMs = now
                                lastTapTimeMs = now
                                endConfirmLabel = null
                                endConfirmCount = 0
                                lastGoodSnapshot = null
                                val lbl = snapshot.endScreenBtnLabel
                                SessionLogger.log("ACTION -> $lbl (End screen)")
                                renderedSnapshot = snapshot.copy(subtitle = "$lbl · Tapped")
                            }
                        }
                    } else {
                        endConfirmLabel = null
                        endConfirmCount = 0
                    }

                    // Track how long the current round has been visible (fallback when overlay hides the timer)
                    val nowLoop = System.currentTimeMillis()
                    if (snapshot.verdict != Verdict.WAITING && snapshot.roundKey != null) {
                        if (snapshot.roundKey != seenRoundKey) {
                            seenRoundKey = snapshot.roundKey
                            roundFirstSeenMs = nowLoop
                        }
                    }

                    // Optional Auto-tap (strictly opt-in, gesture-only, exact OCR button coords, 1 tap/round)
                    val skipActionReady = snapshot.skipBtnNormX != null &&
                        snapshot.skipBtnNormY != null &&
                        (snapshot.skipsLeft ?: 0) > 0
                    val noSkipsLeft = snapshot.skipsLeft == 0

                    val effectiveTapAction: Verdict? = when {
                        snapshot.verdict == Verdict.HIGHER || snapshot.verdict == Verdict.LOWER -> snapshot.verdict
                        snapshot.verdict == Verdict.SKIP && skipActionReady -> Verdict.SKIP
                        // When skips are exhausted and confidence < 70%, tap the heavier side instead of timing out
                        snapshot.verdict == Verdict.SKIP && noSkipsLeft &&
                            (snapshot.side == Verdict.HIGHER || snapshot.side == Verdict.LOWER) -> snapshot.side
                        else -> null
                    }
                    val isFallbackGuess = snapshot.verdict == Verdict.SKIP &&
                        (effectiveTapAction == Verdict.HIGHER || effectiveTapAction == Verdict.LOWER)

                    if (statsStore.autoTapEnabled &&
                        AutoTapService.isEnabled &&
                        effectiveTapAction != null &&
                        snapshot.roundKey != null
                    ) {
                        val elapsedMs = (nowLoop - roundFirstSeenMs).coerceAtLeast(0L)
                        val allCluesReady = snapshot.totalCirclesCount >= 2 &&
                            snapshot.recognizedCluesCount >= snapshot.totalCirclesCount
                        val isUnanimous = snapshot.displayPercent == 100 &&
                            (effectiveTapAction == Verdict.HIGHER || effectiveTapAction == Verdict.LOWER)
                        val timerLow = (snapshot.timerSeconds != null &&
                            snapshot.timerSeconds < TIMER_FALLBACK_SEC &&
                            elapsedMs >= TIMER_MIN_ELAPSED_FOR_OCR_MS) ||
                            elapsedMs >= ROUND_FALLBACK_WAIT_MS
                        val readyToAct = allCluesReady || isUnanimous || timerLow

                        if (!readyToAct) {
                            confirmKey = null
                            confirmVerdict = null
                            confirmCount = 0
                            if (snapshot.roundKey != lastTappedRoundKey) {
                                val tTag = snapshot.timerSeconds?.let { " ${it}s" }.orEmpty()
                                renderedSnapshot = snapshot.copy(
                                    subtitle = snapshot.subtitle + " · Wait ${snapshot.recognizedCluesCount}/${snapshot.totalCirclesCount}$tTag"
                                )
                            }
                        } else {
                            if (snapshot.roundKey == confirmKey && effectiveTapAction == confirmVerdict) {
                                confirmCount++
                            } else {
                                confirmKey = snapshot.roundKey
                                confirmVerdict = effectiveTapAction
                                confirmCount = 1
                            }
                            if (confirmCount >= AUTO_TAP_CONFIRM_FRAMES &&
                                snapshot.roundKey != lastTappedRoundKey &&
                                nowLoop - lastTapTimeMs >= AUTO_TAP_COOLDOWN_MS
                            ) {
                                val btnNormX = when (effectiveTapAction) {
                                    Verdict.HIGHER -> snapshot.higherBtnNormX
                                    Verdict.LOWER -> snapshot.lowerBtnNormX
                                    Verdict.SKIP -> snapshot.skipBtnNormX
                                    Verdict.WAITING -> null
                                }
                                val btnNormY = when (effectiveTapAction) {
                                    Verdict.HIGHER -> snapshot.higherBtnNormY
                                    Verdict.LOWER -> snapshot.lowerBtnNormY
                                    Verdict.SKIP -> snapshot.skipBtnNormY
                                    Verdict.WAITING -> null
                                }
                                if (btnNormX != null && btnNormY != null) {
                                    val tapX = btnNormX * screenWidthPx
                                    val tapY = btnNormY * screenHeightPx
                                    val fired = AutoTapService.tap(tapX, tapY)
                                    if (fired) {
                                        lastTappedRoundKey = snapshot.roundKey
                                        lastTapTimeMs = nowLoop
                                        val tag = when {
                                            effectiveTapAction == Verdict.SKIP -> "Skip tapped"
                                            isFallbackGuess -> "Guess tapped"
                                            else -> "Tapped"
                                        }
                                        lastTapTag = tag
                                        SessionLogger.log("ACTION -> $effectiveTapAction ($tag)")
                                        renderedSnapshot = snapshot.copy(subtitle = snapshot.subtitle + " · $tag")
                                    }
                                }
                            }
                        }
                        if (snapshot.roundKey == lastTappedRoundKey && lastTapTag != null && renderedSnapshot == snapshot) {
                            renderedSnapshot = snapshot.copy(subtitle = snapshot.subtitle + " · $lastTapTag")
                        }
                    }

                    if (renderedSnapshot != null) {
                        val toPost = renderedSnapshot
                        mainHandler.post { renderSnapshot(toPost) }
                    }
                }
                delay(CAPTURE_INTERVAL_MS)
            }
        }
    }

    private fun grabLatestFrame(): Bitmap? {
        val reader = imageReader ?: return null
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return null
        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val paddedWidth = image.width + rowPadding / pixelStride
            val temp = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            buffer.rewind()
            temp.copyPixelsFromBuffer(buffer)
            if (paddedWidth == image.width) {
                temp
            } else {
                val cropped = Bitmap.createBitmap(temp, 0, 0, image.width, image.height)
                temp.recycle()
                cropped
            }
        } catch (_: Throwable) {
            null
        } finally {
            image.close()
        }
    }

    private fun attachOverlayView() {
        if (overlayView != null) return
        val lCtx = LocaleHelper.localizedContext(this, statsStore.appLanguage)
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
            // Top-center compact position sits cleanly above SKIP, timer, SKIPS dots, and clue circles
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = statusBarPx + (6 * resources.displayMetrics.density).toInt()
        }

        val details = view.findViewById<View>(R.id.overlayDetails)
        val toggle = view.findViewById<TextView>(R.id.btnOverlayToggle)
        val close = view.findViewById<TextView>(R.id.btnOverlayClose)

        toggle.setOnClickListener {
            val show = details.visibility != View.VISIBLE
            details.visibility = if (show) View.VISIBLE else View.GONE
            toggle.text = if (show) "▴" else "▾"
        }
        close.setOnClickListener { stopSelf() }

        enableDragging(view, params)
        windowManager.addView(view, params)
        overlayView = view
        layoutParams = params
    }

    private fun enableDragging(view: View, params: WindowManager.LayoutParams) {
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var dragged = false

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) {
                        dragged = true
                        params.x = initialX + dx
                        params.y = initialY + dy
                        runCatching { windowManager.updateViewLayout(view, params) }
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
    }

    private fun renderSnapshot(snapshot: RoundSnapshot) {
        val view = overlayView ?: return
        applyOverlaySnapshot(this, view, snapshot)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val lCtx = LocaleHelper.localizedContext(this, statsStore.appLanguage)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(lCtx.getString(R.string.notif_title))
            .setContentText(lCtx.getString(R.string.notif_text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, lCtx.getString(R.string.notif_stop), stopIntent)
            .build()
    }

    override fun onDestroy() {
        ScreenCaptureHolder.isServiceRunning = false
        captureLoopJob?.cancel()
        serviceScope.cancel()
        frameAnalyzer?.close()
        frameAnalyzer = null

        if (SessionLogger.recording) {
            SessionLogger.stopAndPersist(this)
            // Best-effort clipboard copy (Android 10+ allows reliably when app has focus via Stop/Copy button)
            SessionLogger.copyToClipboard(this)
        }

        overlayView?.let { v -> runCatching { windowManager.removeView(v) } }
        overlayView = null

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { readerThread?.quitSafely() }
        readerThread = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null

        super.onDestroy()
    }
}

/** Shared renderer used by both the live OverlayService and the MainActivity demo overlay. */
fun applyOverlaySnapshot(context: Context, view: View, snapshot: RoundSnapshot) {
    val lCtx = LocaleHelper.localizedContext(context, StatsStore(context).appLanguage)
    val root = view.findViewById<View>(R.id.overlayRoot)
    val tvVerdict = view.findViewById<TextView>(R.id.tvOverlayVerdict)
    val tvPct = view.findViewById<TextView>(R.id.tvOverlayPct)
    val tvSub = view.findViewById<TextView>(R.id.tvOverlaySub)
    val tvCard = view.findViewById<TextView>(R.id.tvOverlayCard)
    val tvClues = view.findViewById<TextView>(R.id.tvOverlayClues)
    val tvPool = view.findViewById<TextView>(R.id.tvOverlayPool)

    val (strokeColor, bgColor, label) = when (snapshot.verdict) {
        Verdict.HIGHER -> Triple(
            ContextCompat.getColor(context, R.color.verdict_higher),
            ContextCompat.getColor(context, R.color.verdict_higher_bg),
            "▲ ${lCtx.getString(R.string.verdict_higher)}"
        )
        Verdict.LOWER -> Triple(
            ContextCompat.getColor(context, R.color.verdict_lower),
            ContextCompat.getColor(context, R.color.verdict_lower_bg),
            "▼ ${lCtx.getString(R.string.verdict_lower)}"
        )
        Verdict.SKIP -> Triple(
            ContextCompat.getColor(context, R.color.verdict_skip),
            ContextCompat.getColor(context, R.color.verdict_skip_bg),
            "↷ ${lCtx.getString(R.string.verdict_skip)}"
        )
        Verdict.WAITING -> Triple(
            ContextCompat.getColor(context, R.color.verdict_idle),
            ContextCompat.getColor(context, R.color.verdict_idle_bg),
            lCtx.getString(R.string.verdict_waiting)
        )
    }

    val radiusPx = 16f * context.resources.displayMetrics.density
    val strokePx = (1.8f * context.resources.displayMetrics.density).toInt()
    root.background = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(bgColor)
        setStroke(strokePx, strokeColor)
    }

    tvVerdict.text = label
    tvPct.text = snapshot.displayPercent?.let { "$it%" } ?: "--%"
    tvSub.text = snapshot.subtitle
    tvCard.text = snapshot.cardSummary
    tvClues.text = snapshot.cluesSummary
    tvPool.text = buildString {
        append(snapshot.poolSummary)
        if (!snapshot.debugLine.isNullOrEmpty()) {
            append("\n").append(snapshot.debugLine)
        }
    }
}
