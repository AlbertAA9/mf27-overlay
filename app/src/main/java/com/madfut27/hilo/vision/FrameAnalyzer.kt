package com.madfut27.hilo.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.madfut27.hilo.data.CardDatabase
import com.madfut27.hilo.data.ClueField
import com.madfut27.hilo.data.RecognizedClue
import com.madfut27.hilo.data.RoundSnapshot
import com.madfut27.hilo.data.StatKey
import com.madfut27.hilo.data.Verdict
import com.madfut27.hilo.engine.ProbabilityEngine
import com.madfut27.hilo.util.SessionLogger
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Full on-device frame analysis pipeline:
 *  Bitmap -> ML Kit OCR -> OcrParser (card + question) -> CircleDetector -> ClueMatcher -> ProbabilityEngine
 */
class FrameAnalyzer(
    private val db: CardDatabase,
    private val engine: ProbabilityEngine,
    private val clueMatcher: ClueMatcher
) {
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    suspend fun analyze(
        frame: Bitmap,
        preferSkipWhenUncertain: Boolean,
        includeDebug: Boolean,
        showSmallPoolCards: Boolean = false
    ): RoundSnapshot {
        val visionText = recognizeText(frame)
            ?: return RoundSnapshot(verdict = Verdict.WAITING, subtitle = "OCR unavailable")

        val boxes = OcrParser.extractBoxes(visionText)
        val nextRoundBtn = OcrParser.findPlayNextRoundButton(boxes, frame.width, frame.height)
        if (nextRoundBtn != null) {
            return RoundSnapshot(
                verdict = Verdict.WAITING,
                subtitle = "Play next round detected",
                nextRoundBtnNormX = nextRoundBtn.first,
                nextRoundBtnNormY = nextRoundBtn.second,
                debugLine = if (includeDebug) "NEXT_BTN(${"%.2f".format(nextRoundBtn.first)},${"%.2f".format(nextRoundBtn.second)})" else null
            )
        }

        val endBtn = OcrParser.findEndScreenButton(boxes, frame.width, frame.height)
        if (endBtn != null) {
            return RoundSnapshot(
                verdict = Verdict.WAITING,
                subtitle = if (endBtn.first == "NO_THANKS") "End screen: NO THANKS" else "Results screen: CONTINUE",
                endScreenBtnLabel = endBtn.first,
                endScreenBtnNormX = endBtn.second,
                endScreenBtnNormY = endBtn.third,
                debugLine = if (includeDebug) "END_BTN:${endBtn.first}(${"%.2f".format(endBtn.second)},${"%.2f".format(endBtn.third)})" else null
            )
        }

        val parsed = OcrParser.parse(boxes, frame.width, frame.height)
            ?: return RoundSnapshot(
                verdict = Verdict.WAITING,
                subtitle = "Waiting for Higher or Lower round...",
                debugLine = if (includeDebug) "No PAC/SHO/PAS/DRI/DEF/PHY anchor (${boxes.size} boxes)" else null
            )

        if (parsed.isRevealingTwoCards) {
            return RoundSnapshot(
                verdict = Verdict.WAITING,
                subtitle = "Revealing next card...",
                skipsLeft = parsed.skipsLeft,
                streak = parsed.streak,
                debugLine = if (includeDebug) "Two cards detected" else null
            )
        }

        val stat = parsed.questionStat
            ?: return RoundSnapshot(
                verdict = Verdict.WAITING,
                subtitle = "Reading question stat...",
                cardSummary = formatCardSummary(parsed.card.ovr, parsed.card.pos, parsed.card.name),
                skipsLeft = parsed.skipsLeft,
                streak = parsed.streak,
                debugLine = if (includeDebug) "Anchor OK, no stat question matched" else null
            )

        val currentCard = db.identifyCurrentCard(parsed.card)
        val currentVal = parsed.card.stats[stat] ?: currentCard?.statValue(stat)
            ?: return RoundSnapshot(
                verdict = Verdict.WAITING,
                subtitle = "Reading ${stat.shortLabel} value...",
                cardSummary = formatCardSummary(parsed.card.ovr, parsed.card.pos, parsed.card.name),
                skipsLeft = parsed.skipsLeft,
                streak = parsed.streak
            )

        val roundKeyEarly = "${stat.shortLabel}:$currentVal:${currentCard?.id ?: parsed.card.name?.lowercase().orEmpty()}:${parsed.streak ?: -1}"
        SessionLogger.beginRound(roundKeyEarly)

        // Detect and classify the right-edge clue circles
        val circles = CircleDetector.detectRightStripCircles(frame)
        val clues = ArrayList<RecognizedClue>()
        val circleDebug = ArrayList<String>()
        for ((idx, circle) in circles.withIndex()) {
            val crop = cropCircle(frame, circle) ?: continue
            val dbg: String
            val clue = if (clueMatcher.looksLikePositionText(crop)) {
                val padded = padForOcr(crop)
                val posText = recognizeText(padded)?.text.orEmpty()
                padded.recycle()
                val pos = OcrParser.readPositionFromText(posText)
                if (pos != null) {
                    dbg = "POS=$pos"
                    RecognizedClue(ClueField.POSITION, listOf(pos), 0.90f, pos)
                } else {
                    val res = clueMatcher.matchClueWithDebug(crop)
                    dbg = "pos?(${posText.replace("\n", " ").take(6)})/${res.debug}"
                    res.clue
                }
            } else {
                val res = clueMatcher.matchClueWithDebug(crop)
                dbg = res.debug
                res.clue
            }
            if (includeDebug) {
                circleDebug.add("C${idx + 1}(${circle.cx.roundToInt()},${circle.cy.roundToInt()},${circle.radius.roundToInt()}):$dbg")
            }
            SessionLogger.log("C${idx + 1} (${circle.cx.roundToInt()},${circle.cy.roundToInt()},r=${circle.radius.roundToInt()}) -> $dbg")
            crop.recycle()
            if (clue != null && clues.none { it.field == clue.field }) {
                clues.add(clue)
            }
        }
        if (circles.isNotEmpty() && clues.isEmpty()) {
            CircleDetector.invalidateCache()
        }

        val prediction = engine.predict(
            stat = stat,
            currentVal = currentVal,
            clues = clues,
            currentCard = currentCard,
            preferSkipWhenUncertain = preferSkipWhenUncertain
        )

        val pct = if (prediction.verdict == Verdict.SKIP && !prediction.unanimous) {
            // Avoid rounding 69.6% up to "70%" on a SKIP verdict
            (prediction.confidence * 100.0).toInt().coerceIn(0, 69)
        } else {
            (prediction.confidence * 100.0).roundToInt().coerceIn(0, 100)
        }
        val sideLabel = if (prediction.side == Verdict.HIGHER) "↑ Higher" else "↓ Lower"
        val subtitle = buildString {
            append("${stat.shortLabel} vs $currentVal")
            when {
                prediction.verdict == Verdict.SKIP -> append(" · Lean: $sideLabel ($pct%)")
                prediction.unanimous -> append(" · Unanimous (100%)")
                else -> append(" · Prob: $pct%")
            }
            parsed.skipsLeft?.let { append(" · Skips: $it") }
        }

        val cluesText = if (clues.isEmpty()) {
            "Clues: none recognized (${circles.size} circles)"
        } else {
            "Clues: " + clues.joinToString(", ") { "${it.label} (${(it.confidence * 100).roundToInt()}%)" }
        }

        val poolText = buildString {
            append("Pool: ${prediction.matchesHigher}↑ / ${prediction.matchesLower}↓")
            if (prediction.tiesExcluded > 0) append(" (${prediction.tiesExcluded} ties)")
            if (prediction.discardedClues.isNotEmpty()) {
                append(" · dropped: ${prediction.discardedClues.joinToString(",") { it.displayName }}")
            }
            if (showSmallPoolCards && prediction.totalPool in 1..ProbabilityEngine.SMALL_POOL_PREVIEW_LIMIT) {
                if (prediction.higherCards.isNotEmpty()) {
                    append("\n↑ ${prediction.higherCards.size}: ")
                    append(prediction.higherCards.joinToString(", ") { "${it.ovr} ${it.name} (${it.statValue(stat)})" })
                }
                if (prediction.lowerCards.isNotEmpty()) {
                    append("\n↓ ${prediction.lowerCards.size}: ")
                    append(prediction.lowerCards.joinToString(", ") { "${it.ovr} ${it.name} (${it.statValue(stat)})" })
                }
            }
        }

        val debugText = if (includeDebug) {
            "DB:${db.cards.size} TPL:${clueMatcher.templateCount} C:${circles.size} M:${clues.size}" +
                (if (currentCard != null) " ID:${currentCard.id}" else " ID:?") +
                if (circleDebug.isNotEmpty()) "\n" + circleDebug.joinToString("\n") else ""
        } else null

        val skipsAvailable = parsed.skipsLeft ?: countOrangeSkipDots(frame)
        val timerSec = parsed.timerSeconds ?: if (clues.size < circles.size) readTimerFromCrop(frame) else null
        val roundKey = "${stat.shortLabel}:$currentVal:${currentCard?.id ?: parsed.card.name?.lowercase().orEmpty()}:${parsed.streak ?: -1}"
        val subtitleWithSkips = buildString {
            append("${stat.shortLabel} vs $currentVal")
            when {
                prediction.verdict == Verdict.SKIP -> append(" · Lean: $sideLabel ($pct%)")
                prediction.unanimous -> append(" · Unanimous (100%)")
                else -> append(" · Prob: $pct%")
            }
            append(" · Skips: $skipsAvailable")
        }
        SessionLogger.log(
            "ROUND card='${currentCard?.ovr ?: parsed.card.ovr} ${currentCard?.pos ?: parsed.card.pos} ${currentCard?.name ?: parsed.card.name}' " +
                "stat=${stat.shortLabel}:$currentVal verdict=${prediction.verdict} pct=$pct% " +
                "clues=${clues.size}/${circles.size} cd=${CircleDetector.lastSource} timer=${timerSec ?: "?"} skips=$skipsAvailable " +
                "pool=${prediction.matchesHigher}↑/${prediction.matchesLower}↓ tpl=${clueMatcher.templateCount} " +
                "btns=(L=${parsed.lowerBtnCenter != null},H=${parsed.higherBtnCenter != null},S=${parsed.skipBtnCenter != null})"
        )
        return RoundSnapshot(
            verdict = prediction.verdict,
            side = prediction.side,
            displayPercent = pct,
            subtitle = subtitleWithSkips,
            cardSummary = formatCardSummary(
                currentCard?.ovr ?: parsed.card.ovr,
                currentCard?.pos ?: parsed.card.pos,
                currentCard?.name ?: parsed.card.name
            ),
            cluesSummary = cluesText,
            poolSummary = poolText,
            skipsLeft = skipsAvailable,
            streak = parsed.streak,
            debugLine = debugText,
            roundKey = roundKey,
            lowerBtnNormX = parsed.lowerBtnCenter?.first,
            lowerBtnNormY = parsed.lowerBtnCenter?.second,
            higherBtnNormX = parsed.higherBtnCenter?.first,
            higherBtnNormY = parsed.higherBtnCenter?.second,
            skipBtnNormX = if (skipsAvailable > 0) parsed.skipBtnCenter?.first else null,
            skipBtnNormY = if (skipsAvailable > 0) parsed.skipBtnCenter?.second else null,
            recognizedCluesCount = clues.size,
            totalCirclesCount = circles.size,
            timerSeconds = timerSec
        )
    }

    /** Counts orange-filled dots in the top-right "SKIPS" widget (x: 0.84..0.99, y: 0.27..0.305). */
    private fun countOrangeSkipDots(frame: Bitmap): Int {
        val x0 = (frame.width * 0.84f).toInt().coerceIn(0, frame.width - 1)
        val x1 = (frame.width * 0.99f).toInt().coerceIn(x0 + 1, frame.width)
        val y0 = (frame.height * 0.27f).toInt().coerceIn(0, frame.height - 1)
        val y1 = (frame.height * 0.305f).toInt().coerceIn(y0 + 1, frame.height)
        val w = x1 - x0
        val colHits = IntArray(w)
        val stepY = 2
        for (y in y0 until y1 step stepY) {
            for (x in x0 until x1) {
                val c = frame.getPixel(x, y)
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                if (r > 190 && g > 110 && g < 210 && b < 80) {
                    colHits[x - x0]++
                }
            }
        }
        var dots = 0
        var inDot = false
        var width = 0
        for (hits in colHits) {
            if (hits >= 3) {
                width++
                if (!inDot && width >= 4) {
                    dots++
                    inDot = true
                }
            } else {
                inDot = false
                width = 0
            }
        }
        return dots.coerceIn(0, 3)
    }

    /** Tight padded OCR fallback for the single center timer digit (0.44..0.56 W, 0.19..0.27 H). */
    private suspend fun readTimerFromCrop(frame: Bitmap): Int? {
        val x0 = (frame.width * 0.44f).toInt().coerceIn(0, frame.width - 1)
        val y0 = (frame.height * 0.19f).toInt().coerceIn(0, frame.height - 1)
        val x1 = (frame.width * 0.56f).toInt().coerceIn(x0 + 1, frame.width)
        val y1 = (frame.height * 0.27f).toInt().coerceIn(y0 + 1, frame.height)
        val cw = x1 - x0
        val ch = y1 - y0
        if (cw < 16 || ch < 16) return null
        val crop = Bitmap.createBitmap(frame, x0, y0, cw, ch)
        val padded = padForOcr(crop)
        crop.recycle()
        val raw = recognizeText(padded)?.text.orEmpty()
        padded.recycle()
        val digits = raw.trim().replace('O', '0').replace('o', '0').filter { it.isDigit() }
        val v = digits.toIntOrNull()
        return if (v != null && v in 1..15) v else null
    }

    private fun padForOcr(src: Bitmap): Bitmap {
        val pad = maxOf(28, src.width / 3)
        val side = maxOf(180, maxOf(src.width, src.height) + pad * 2)
        val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(src, (side - src.width) / 2f, (side - src.height) / 2f, null)
        return out
    }

    private fun cropCircle(frame: Bitmap, c: ClueCircle): Bitmap? {
        val x0 = (c.cx - c.radius).roundToInt().coerceIn(0, frame.width - 1)
        val y0 = (c.cy - c.radius).roundToInt().coerceIn(0, frame.height - 1)
        val x1 = (c.cx + c.radius).roundToInt().coerceIn(x0 + 1, frame.width)
        val y1 = (c.cy + c.radius).roundToInt().coerceIn(y0 + 1, frame.height)
        val cw = x1 - x0
        val ch = y1 - y0
        if (cw < 16 || ch < 16) return null
        return Bitmap.createBitmap(frame, x0, y0, cw, ch)
    }

    private fun formatCardSummary(ovr: Int?, pos: String?, name: String?): String {
        val parts = listOfNotNull(ovr?.toString(), pos, name)
        return if (parts.isEmpty()) "Card: —" else "Card: ${parts.joinToString(" ")}"
    }

    private suspend fun recognizeText(bitmap: Bitmap) =
        suspendCancellableCoroutine<com.google.mlkit.vision.text.Text?> { cont ->
            val image = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result)
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume(null)
                }
        }

    fun close() {
        runCatching { recognizer.close() }
    }
}
