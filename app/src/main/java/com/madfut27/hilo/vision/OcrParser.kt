package com.madfut27.hilo.vision

import android.graphics.Rect
import com.google.mlkit.vision.text.Text
import com.madfut27.hilo.data.CurrentCardRead
import com.madfut27.hilo.data.StatKey
import kotlin.math.abs

data class OcrBox(
    val text: String,
    val rect: Rect
) {
    val cx: Float get() = rect.exactCenterX()
    val cy: Float get() = rect.exactCenterY()
    val w: Int get() = rect.width().coerceAtLeast(1)
    val h: Int get() = rect.height().coerceAtLeast(1)
}

data class ParsedRoundOcr(
    val card: CurrentCardRead,
    val questionStat: StatKey?,
    val skipsLeft: Int?,
    val streak: Int?,
    val points: Int?,
    val isRevealingTwoCards: Boolean,
    val anchorRect: Rect?,
    val lowerBtnCenter: Pair<Float, Float>? = null,
    val higherBtnCenter: Pair<Float, Float>? = null,
    val skipBtnCenter: Pair<Float, Float>? = null,
    val timerSeconds: Int? = null
)

/**
 * Resilient OCR parser for MADFUT 27 Higher or Lower:
 *  - Anchors on PAC/SHO/PAS/DRI/DEF/PHY even when ML Kit merges digits ("PAS 83")
 *    or misreads characters on bright promo cards ("DR1", "SH0", "P4C").
 *  - Falls back to question-anchored card header parsing if the stat label row is obscured.
 */
object OcrParser {

    val POSITIONS = setOf(
        "ST", "CF", "LW", "RW", "LM", "RM", "CAM", "CM", "CDM",
        "LB", "RB", "LWB", "RWB", "CB", "GK"
    )

    private val STAT_LABELS = listOf("PAC", "SHO", "PAS", "DRI", "DEF", "PHY")
    private val LABEL_ONLY_RE = Regex("""^(?:PAC|SHO|PAS|DRI|DEF|PHY)+$""")
    private val TWO_DIGIT_RE = Regex("""\b(\d{2})\b""")
    private val LETTERS_RE = Regex("""[A-Za-zÀ-ÿ]{2,}""")
    private val WORD_RE = Regex("""[A-Za-z]+""")
    private val SKIP_RE = Regex("""(?:SKIP|SKIPS)\s*[:\-]?\s*(\d)""", RegexOption.IGNORE_CASE)
    private val STREAK_RE = Regex("""STREAK\s*[:\-]?\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val POINTS_RE = Regex("""(\d[\d,]*)\s*(?:PTS|POINTS)""", RegexOption.IGNORE_CASE)

    fun extractBoxes(visionText: Text): List<OcrBox> {
        val out = ArrayList<OcrBox>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val rect = line.boundingBox ?: continue
                val txt = line.text.trim()
                if (txt.isNotEmpty()) out.add(OcrBox(txt, rect))
            }
        }
        return out
    }

    fun parse(boxes: List<OcrBox>, frameWidth: Int, frameHeight: Int = 0): ParsedRoundOcr? {
        val skips = extractSkips(boxes)
        val streak = extractStreak(boxes)
        val points = extractPoints(boxes)
        val (lowerBtn, higherBtn) = extractActionButtons(boxes, frameWidth, frameHeight)
        val skipBtn = extractSkipButton(boxes, frameWidth, frameHeight)
        val timerSec = extractTimerSeconds(boxes, frameWidth, frameHeight)

        val anchorInfo = findLabelRow(boxes, frameWidth)
        if (anchorInfo != null) {
            if (anchorInfo.twoCards) {
                return ParsedRoundOcr(
                    card = CurrentCardRead(null, null, null, emptyMap()),
                    questionStat = null,
                    skipsLeft = skips,
                    streak = streak,
                    points = points,
                    isRevealingTwoCards = true,
                    anchorRect = anchorInfo.rect,
                    lowerBtnCenter = lowerBtn,
                    higherBtnCenter = higherBtn,
                    skipBtnCenter = skipBtn,
                    timerSeconds = timerSec
                )
            }
            val anchor = anchorInfo.rect
            val stats = extractStats(boxes, anchor)
            val (ovr, pos, name) = extractHeader(boxes, anchor)
            val questionStat = extractQuestionStat(boxes, anchor)
            return ParsedRoundOcr(
                card = CurrentCardRead(ovr = ovr, pos = pos, name = name, stats = stats),
                questionStat = questionStat,
                skipsLeft = skips,
                streak = streak,
                points = points,
                isRevealingTwoCards = false,
                anchorRect = anchor,
                lowerBtnCenter = lowerBtn,
                higherBtnCenter = higherBtn,
                skipBtnCenter = skipBtn,
                timerSeconds = timerSec
            )
        }

        // Fallback when promo card background hides the PAC/SHO/PAS/DRI/DEF/PHY label row:
        // Anchor on "WILL THE NEXT <STAT> BE HIGHER OR LOWER?" and read OVR/POS/name above it.
        val questionMatch = findQuestionBox(boxes, anchorBottom = null) ?: return null
        val (qStat, qBox) = questionMatch
        val fallbackCard = extractHeaderAboveQuestion(boxes, qBox, frameWidth)
        return ParsedRoundOcr(
            card = fallbackCard,
            questionStat = qStat,
            skipsLeft = skips,
            streak = streak,
            points = points,
            isRevealingTwoCards = false,
            anchorRect = null,
            lowerBtnCenter = lowerBtn,
            higherBtnCenter = higherBtn,
            skipBtnCenter = skipBtn,
            timerSeconds = timerSec
        )
    }

    /** Reads the center countdown timer digit (1..15) located around (0.50 W, 0.23 H). */
    private fun extractTimerSeconds(
        boxes: List<OcrBox>,
        frameWidth: Int,
        frameHeight: Int
    ): Int? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        val minX = frameWidth * 0.43f
        val maxX = frameWidth * 0.57f
        val minY = frameHeight * 0.19f
        val maxY = frameHeight * 0.28f
        for (b in boxes) {
            if (b.cx < minX || b.cx > maxX || b.cy < minY || b.cy > maxY) continue
            val digits = b.text.trim()
                .replace('O', '0')
                .replace('o', '0')
                .filter { it.isDigit() }
            val v = digits.toIntOrNull()
            if (v != null && v in 1..15) return v
        }
        return null
    }

    /** Detects the left-side orange "SKIP" button (only rendered by MADFUT 27 when skips > 0). */
    private fun extractSkipButton(
        boxes: List<OcrBox>,
        frameWidth: Int,
        frameHeight: Int
    ): Pair<Float, Float>? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        val minY = frameHeight * 0.18f
        val maxY = frameHeight * 0.36f
        val maxX = frameWidth * 0.36f
        for (b in boxes) {
            if (b.cy < minY || b.cy > maxY || b.cx > maxX) continue
            val clean = b.text.uppercase().replace(Regex("[^A-Z]"), "")
            if (clean == "SKIP") {
                return (b.cx / frameWidth) to (b.cy / frameHeight)
            }
        }
        return null
    }

    fun findPlayNextRoundButton(
        boxes: List<OcrBox>,
        frameWidth: Int,
        frameHeight: Int
    ): Pair<Float, Float>? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        val minY = frameHeight * 0.65f
        val maxY = frameHeight * 0.90f
        val minX = frameWidth * 0.25f
        val maxX = frameWidth * 0.75f
        for (b in boxes) {
            if (b.cy < minY || b.cy > maxY || b.cx < minX || b.cx > maxX) continue
            val upper = b.text.uppercase()
            if (upper.contains("PLAY NEXT") || upper.contains("NEXT ROUND")) {
                return (b.cx / frameWidth) to (b.cy / frameHeight)
            }
        }
        return null
    }

    /**
     * Ad-safe detector for MADFUT 27 end-of-run buttons:
     *  - "NO THANKS" ONLY when the exact "WRONG" header AND "EXTRA LIFE" button are also present.
     *  - "CONTINUE" ONLY when the exact "RESULTS" header AND ("WIN STREAK" / "PERSONAL BEST" / "LTM POINTS") are present.
     * All coordinates stay strictly above the bottom banner ad zone (y < 0.91 H).
     */
    fun findEndScreenButton(
        boxes: List<OcrBox>,
        frameWidth: Int,
        frameHeight: Int
    ): Triple<String, Float, Float>? {
        if (frameWidth <= 0 || frameHeight <= 0) return null

        // 1. WRONG screen -> right-side "NO THANKS" button (never taps EXTRA LIFE or ads)
        val hasWrongHeader = boxes.any { b ->
            b.cx in (frameWidth * 0.25f)..(frameWidth * 0.75f) &&
                b.cy in (frameHeight * 0.60f)..(frameHeight * 0.75f) &&
                b.text.uppercase().replace(Regex("[^A-Z]"), "") == "WRONG"
        }
        val hasExtraLife = boxes.any { b ->
            b.cx in (frameWidth * 0.05f)..(frameWidth * 0.54f) &&
                b.cy in (frameHeight * 0.72f)..(frameHeight * 0.88f) &&
                b.text.uppercase().contains("EXTRA")
        }
        if (hasWrongHeader && hasExtraLife) {
            for (b in boxes) {
                if (b.cx !in (frameWidth * 0.50f)..(frameWidth * 0.95f)) continue
                if (b.cy !in (frameHeight * 0.72f)..(frameHeight * 0.88f)) continue
                val clean = b.text.uppercase().replace(Regex("[^A-Z]"), "")
                if (clean == "NOTHANKS") {
                    return Triple("NO_THANKS", b.cx / frameWidth, b.cy / frameHeight)
                }
            }
        }

        // 2. RESULTS screen -> center "CONTINUE" button (requires MADFUT 27 results anchors)
        val hasResultsHeader = boxes.any { b ->
            b.cx in (frameWidth * 0.20f)..(frameWidth * 0.80f) &&
                b.cy in (frameHeight * 0.20f)..(frameHeight * 0.34f) &&
                b.text.uppercase().replace(Regex("[^A-Z]"), "") == "RESULTS"
        }
        val hasResultsStats = boxes.any { b ->
            if (b.cy !in (frameHeight * 0.34f)..(frameHeight * 0.68f)) return@any false
            val u = b.text.uppercase()
            u.contains("WIN STREAK") || u.contains("PERSONAL BEST") || u.contains("LTM POINTS")
        }
        if (hasResultsHeader && hasResultsStats) {
            for (b in boxes) {
                if (b.cx !in (frameWidth * 0.25f)..(frameWidth * 0.75f)) continue
                if (b.cy !in (frameHeight * 0.78f)..(frameHeight * 0.91f)) continue
                val clean = b.text.uppercase().replace(Regex("[^A-Z]"), "")
                if (clean == "CONTINUE") {
                    return Triple("CONTINUE", b.cx / frameWidth, b.cy / frameHeight)
                }
            }
        }

        return null
    }

    private fun extractActionButtons(
        boxes: List<OcrBox>,
        frameWidth: Int,
        frameHeight: Int
    ): Pair<Pair<Float, Float>?, Pair<Float, Float>?> {
        if (frameWidth <= 0 || frameHeight <= 0) return null to null
        var lower: Pair<Float, Float>? = null
        var higher: Pair<Float, Float>? = null
        val minY = frameHeight * 0.72f
        val maxY = frameHeight * 0.90f
        for (b in boxes) {
            if (b.cy < minY || b.cy > maxY) continue
            val clean = b.text.uppercase().replace(Regex("[^A-Z]"), "")
            if (clean == "LOWER" && b.cx < frameWidth * 0.50f) {
                lower = (b.cx / frameWidth) to (b.cy / frameHeight)
            } else if (clean == "HIGHER" && b.cx > frameWidth * 0.50f) {
                higher = (b.cx / frameWidth) to (b.cy / frameHeight)
            }
        }
        return lower to higher
    }

    fun readPositionFromText(rawText: String): String? {
        val clean = rawText.uppercase().replace(Regex("[^A-Z]"), "")
        if (clean in POSITIONS) return clean
        val fixed = clean.replace('0', 'O').replace('1', 'I')
        if (fixed in POSITIONS) return fixed
        for (token in WORD_RE.findAll(rawText.uppercase())) {
            if (token.value in POSITIONS) return token.value
        }
        return null
    }

    private fun normalizeForStatLabels(raw: String): String {
        return raw.uppercase()
            .replace('0', 'O')
            .replace('1', 'I')
            .replace('|', 'I')
            .replace('4', 'A')
            .replace('5', 'S')
            .replace(Regex("[^A-Z]"), "")
    }

    private data class AnchorResult(val rect: Rect, val twoCards: Boolean)

    private fun findLabelRow(boxes: List<OcrBox>, frameWidth: Int): AnchorResult? {
        val labelBoxes = ArrayList<OcrBox>()
        for (b in boxes) {
            val rawUpper = b.text.uppercase()
            if (rawUpper.contains("HIGHER") || rawUpper.contains("LOWER") || rawUpper.contains("NEXT")) continue
            val lettersOnly = normalizeForStatLabels(rawUpper)
            if (lettersOnly.length < 3 || lettersOnly.length > 28) continue
            val hitCount = STAT_LABELS.count { lettersOnly.contains(it) }
            if (hitCount >= 1 && (LABEL_ONLY_RE.matches(lettersOnly) || hitCount >= 2 || lettersOnly.length <= 6)) {
                labelBoxes.add(b)
            }
        }
        if (labelBoxes.isEmpty()) return null

        // Pick the box/row with the most distinct stat labels aligned horizontally
        var bestRow: List<OcrBox> = emptyList()
        var bestDistinct = 0
        for (ref in labelBoxes) {
            val row = labelBoxes.filter { abs(it.cy - ref.cy) <= 1.1f * ref.h.coerceAtLeast(18) }
            val distinct = STAT_LABELS.count { lbl ->
                row.any { normalizeForStatLabels(it.text).contains(lbl) }
            }
            if (distinct > bestDistinct || (distinct == bestDistinct && row.size > bestRow.size)) {
                bestDistinct = distinct
                bestRow = row
            }
        }
        if (bestDistinct < 2) return null

        val totalLabels = bestRow.sumOf { b ->
            val u = normalizeForStatLabels(b.text)
            STAT_LABELS.count { u.contains(it) }
        }
        val minX = bestRow.minOf { it.rect.left }
        val maxX = bestRow.maxOf { it.rect.right }
        val minY = bestRow.minOf { it.rect.top }
        val maxY = bestRow.maxOf { it.rect.bottom }
        val span = maxX - minX

        val twoCards = totalLabels > 6 || (frameWidth > 0 && span > frameWidth * 0.62f)
        return AnchorResult(Rect(minX, minY, maxX, maxY), twoCards)
    }

    private fun extractStats(boxes: List<OcrBox>, anchor: Rect): Map<StatKey, Int> {
        val h = anchor.height().coerceAtLeast(1)
        val out = LinkedHashMap<StatKey, Int>()

        // 1. Check inline "PAC 86", "PAS 83" merged boxes first
        for (b in boxes) {
            if (b.cy < anchor.top - 0.8f * h || b.cy > anchor.bottom + 2.4f * h) continue
            val m = Regex("""\b(PAC|SHO|PAS|DRI|DEF|PHY)\s*[:\-]?\s*(\d{2})\b""", RegexOption.IGNORE_CASE).find(b.text)
            if (m != null) {
                val k = StatKey.fromToken(m.groupValues[1])
                val v = m.groupValues[2].toIntOrNull()
                if (k != null && v != null && v in 1..99) out[k] = v
            }
        }
        if (out.size >= 4) return out

        // 2. Classic row of 6 numbers right below the label row
        val candidates = boxes.filter { b ->
            b.cy > anchor.bottom - 0.4f * h &&
                b.cy < anchor.bottom + 2.6f * h &&
                b.rect.left >= anchor.left - h * 2 &&
                b.rect.right <= anchor.right + h * 2 &&
                b.text.any { it.isDigit() || it == 'O' || it == 'o' }
        }.sortedBy { it.cx }

        val nums = ArrayList<Int>()
        for (b in candidates) {
            val normalized = b.text.replace('O', '0').replace('o', '0')
            val digitsOnly = normalized.filter { it.isDigit() }
            if (digitsOnly.length == 12) {
                for (i in 0 until 12 step 2) {
                    digitsOnly.substring(i, i + 2).toIntOrNull()?.let { nums.add(it) }
                }
                break
            }
            for (m in Regex("""\d{1,2}""").findAll(normalized)) {
                m.value.toIntOrNull()?.let { if (it in 1..99) nums.add(it) }
            }
        }

        if (nums.size >= 6) {
            val statOrder = listOf(
                StatKey.PAC, StatKey.SHO, StatKey.PAS,
                StatKey.DRI, StatKey.DEF, StatKey.PHY
            )
            statOrder.zip(nums.take(6)).forEach { (k, v) -> out.putIfAbsent(k, v) }
        }
        return out
    }

    private fun extractHeader(boxes: List<OcrBox>, anchor: Rect): Triple<Int?, String?, String?> {
        val cardW = anchor.width().coerceAtLeast(1)
        val rotH = anchor.height().coerceAtLeast(1)
        val cardCx = anchor.exactCenterX()

        val above = boxes.filter { b ->
            b.rect.bottom <= anchor.top + 0.35f * rotH &&
                b.cy > anchor.top - 1.55f * cardW &&
                b.cx >= anchor.left - 0.25f * cardW &&
                b.cx <= anchor.right + 0.25f * cardW
        }

        val ovrBox = above
            .filter { it.cx < cardCx && it.h > 1.3f * rotH && TWO_DIGIT_RE.containsMatchIn(it.text) }
            .maxByOrNull { it.h }
        val ovr = ovrBox?.let { TWO_DIGIT_RE.find(it.text)?.groupValues?.get(1)?.toIntOrNull() }

        val posBox = if (ovrBox != null) {
            above.filter { b ->
                b.cy > ovrBox.cy &&
                    abs(b.cx - ovrBox.cx) < 1.3f * ovrBox.w &&
                    readPositionFromText(b.text) != null
            }.minByOrNull { it.cy }
        } else null
        val pos = posBox?.let { readPositionFromText(it.text) }

        val nameBox = above
            .filter { b ->
                val upper = b.text.trim().uppercase()
                anchor.top - b.rect.bottom < 1.85f * rotH &&
                    LETTERS_RE.containsMatchIn(b.text) &&
                    upper !in POSITIONS &&
                    STAT_LABELS.none { upper == it }
            }
            .maxByOrNull { it.rect.bottom }
        val name = nameBox?.text?.trim()

        return Triple(ovr, pos, name)
    }

    private fun extractHeaderAboveQuestion(
        boxes: List<OcrBox>,
        qBox: OcrBox,
        frameWidth: Int
    ): CurrentCardRead {
        val centerRegion = boxes.filter { b ->
            b.rect.bottom < qBox.rect.top - 20 &&
                b.cy > qBox.rect.top - frameWidth * 0.95f &&
                b.cx > frameWidth * 0.20f &&
                b.cx < frameWidth * 0.72f
        }
        val ovrBox = centerRegion
            .filter { it.cx < frameWidth * 0.48f && TWO_DIGIT_RE.containsMatchIn(it.text) }
            .maxByOrNull { it.h }
        val ovr = ovrBox?.let { TWO_DIGIT_RE.find(it.text)?.groupValues?.get(1)?.toIntOrNull() }

        val posBox = if (ovrBox != null) {
            centerRegion.filter { b ->
                b.cy > ovrBox.cy &&
                    abs(b.cx - ovrBox.cx) < 1.4f * ovrBox.w &&
                    readPositionFromText(b.text) != null
            }.minByOrNull { it.cy }
        } else null
        val pos = posBox?.let { readPositionFromText(it.text) }

        val stats = LinkedHashMap<StatKey, Int>()
        for (b in centerRegion) {
            val m = Regex("""\b(PAC|SHO|PAS|DRI|DEF|PHY)\s*[:\-]?\s*(\d{2})\b""", RegexOption.IGNORE_CASE).find(b.text)
            if (m != null) {
                val k = StatKey.fromToken(m.groupValues[1])
                val v = m.groupValues[2].toIntOrNull()
                if (k != null && v != null && v in 1..99) stats[k] = v
            }
        }

        val nameBox = centerRegion
            .filter { b ->
                val upper = b.text.trim().uppercase()
                LETTERS_RE.containsMatchIn(b.text) &&
                    upper !in POSITIONS &&
                    !upper.contains("SKIP") &&
                    !upper.contains("STREAK") &&
                    !upper.contains("POINT") &&
                    STAT_LABELS.none { upper.contains(it) } &&
                    b.text.none { it.isDigit() }
            }
            .maxByOrNull { it.rect.bottom }

        return CurrentCardRead(
            ovr = ovr,
            pos = pos,
            name = nameBox?.text?.trim(),
            stats = stats
        )
    }

    private fun extractQuestionStat(boxes: List<OcrBox>, anchor: Rect): StatKey? {
        return findQuestionBox(boxes, anchorBottom = anchor.bottom)?.first
    }

    private fun normalizeQuestionWord(word: String): String {
        return word.uppercase()
            .replace('0', 'O')
            .replace('1', 'I')
            .replace('4', 'A')
            .replace('5', 'S')
    }

    private fun findQuestionBox(boxes: List<OcrBox>, anchorBottom: Int?): Pair<StatKey, OcrBox>? {
        // Build candidate lines from both individual OCR boxes AND horizontally merged rows
        // (ML Kit occasionally splits "WILL THE NEXT", yellow "RATING", and "BE HIGHER OR LOWER?")
        val merged = ArrayList<OcrBox>(boxes.size * 2)
        merged.addAll(boxes)
        val sortedByY = boxes.sortedBy { it.cy }
        val used = BooleanArray(sortedByY.size)
        for (i in sortedByY.indices) {
            if (used[i]) continue
            val ref = sortedByY[i]
            val row = mutableListOf(ref)
            used[i] = true
            for (j in i + 1 until sortedByY.size) {
                if (used[j]) continue
                val other = sortedByY[j]
                if (abs(other.cy - ref.cy) <= 0.75f * maxOf(ref.h, other.h)) {
                    row.add(other)
                    used[j] = true
                }
            }
            if (row.size >= 2) {
                row.sortBy { it.cx }
                val text = row.joinToString(" ") { it.text }
                val r = Rect(
                    row.minOf { it.rect.left },
                    row.minOf { it.rect.top },
                    row.maxOf { it.rect.right },
                    row.maxOf { it.rect.bottom }
                )
                merged.add(OcrBox(text, r))
            }
        }

        var best: Pair<StatKey, OcrBox>? = null
        var bestScore = 0
        for (b in merged) {
            val upper = b.text.uppercase()
            val compact = upper.replace(Regex("[^A-Z]"), "")
            if (LABEL_ONLY_RE.matches(compact)) continue

            val words = Regex("""[A-Za-z0-9]+""").findAll(upper).map { normalizeQuestionWord(it.value) }.toList()
            if (words.size < 4) continue

            val matchedStats = words.mapNotNull { w ->
                StatKey.fromToken(w) ?: when (w) {
                    "RATINO", "RATNG" -> StatKey.OVR
                    "OVERALL", "OVERAI" -> StatKey.OVR
                    else -> null
                }
            }.distinct()
            if (matchedStats.size != 1) continue

            var score = 0
            if (upper.contains("?")) score++
            if ("NEXT" in words) score++
            if ("HIGHER" in words) score++
            if ("LOWER" in words) score++
            if (anchorBottom != null && b.cy > anchorBottom) score++

            if (score > bestScore && score >= 2) {
                bestScore = score
                best = matchedStats.first() to b
            }
        }
        return best
    }

    private fun extractSkips(boxes: List<OcrBox>): Int? {
        for (b in boxes) {
            SKIP_RE.find(b.text)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        }
        return null
    }

    private fun extractStreak(boxes: List<OcrBox>): Int? {
        for (b in boxes) {
            STREAK_RE.find(b.text)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        }
        return null
    }

    private fun extractPoints(boxes: List<OcrBox>): Int? {
        for (b in boxes) {
            POINTS_RE.find(b.text)?.groupValues?.get(1)?.replace(",", "")?.toIntOrNull()?.let { return it }
        }
        return null
    }
}
