package com.madfut27.hilo.vision

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

data class ClueCircle(
    val cx: Float,
    val cy: Float,
    val radius: Float,
    val completeness: Float
)

/**
 * Pure-Kotlin circle detector targeting the vertically stacked "NEXT CARD" clue circles
 * on the right edge of MADFUT 27 Higher or Lower screens.
 *
 * Primary pass detects glowing purple ring circles with dark interiors (exact geometry
 * and sub-radius contrast). Falls back to generic edge-circle voting (preferring larger
 * radii on ties) in case a theme changes the ring color.
 */
object CircleDetector {

    private const val ANALYSIS_WIDTH = 480
    private const val ANGLES = 24
    private const val CACHE_TTL_MS = 3000L
    private const val CACHE_MIN_RING_SCORE = 130f
    private val COS_TAB = FloatArray(ANGLES) { cos(it * 2.0 * Math.PI / ANGLES).toFloat() }
    private val SIN_TAB = FloatArray(ANGLES) { sin(it * 2.0 * Math.PI / ANGLES).toFloat() }
    @Volatile
    private var lastColumn480: List<ClueCircle> = emptyList()
    @Volatile
    private var lastColumnTimeMs: Long = 0L
    @Volatile
    var lastSource: String = "NONE"
        private set

    fun invalidateCache() {
        lastColumn480 = emptyList()
        lastColumnTimeMs = 0L
    }

    fun detectRightStripCircles(frame: Bitmap): List<ClueCircle> {
        val fw = frame.width
        val fh = frame.height
        if (fw < 100 || fh < 100) {
            lastSource = "NONE"
            return emptyList()
        }

        val scale = ANALYSIS_WIDTH.toFloat() / fw
        val sw = ANALYSIS_WIDTH
        val sh = (fh * scale).roundToInt().coerceAtLeast(100)
        val small = Bitmap.createScaledBitmap(frame, sw, sh, true)

        val stripX0 = (sw * 0.68f).toInt()
        val stripW = sw - stripX0
        val pixels = IntArray(stripW * sh)
        small.getPixels(pixels, 0, stripW, stripX0, 0, stripW, sh)
        if (small !== frame) small.recycle()

        val lum = FloatArray(stripW * sh)
        val purple = BooleanArray(stripW * sh)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = Color.red(c)
            val g = Color.green(c)
            val b = Color.blue(c)
            lum[i] = 0.299f * r + 0.587f * g + 0.114f * b
            purple[i] = (b - g > 35) && (r - g > 5) && (b > 100)
        }

        // Fast-path: verify previously found purple-ring column in <1ms before scanning the full strip
        val cached = lastColumn480
        val now = System.currentTimeMillis()
        if (cached.size >= 2 && now - lastColumnTimeMs <= CACHE_TTL_MS) {
            var allValid = true
            for (c in cached) {
                val lx = (c.cx - stripX0).roundToInt()
                val ly = c.cy.roundToInt()
                val r = c.radius.roundToInt()
                val sc = scorePurpleRing(lum, purple, stripW, sh, lx, ly, r)
                if (sc < CACHE_MIN_RING_SCORE) {
                    allValid = false
                    break
                }
            }
            if (allValid) {
                lastSource = "CACHE"
                return cached.map {
                    ClueCircle(it.cx / scale, it.cy / scale, it.radius / scale, it.completeness)
                }
            }
        }

        // Primary pass: MADFUT 27 neon purple ring + dark interior contrast
        val ringGroup = detectPurpleRingColumn(lum, purple, sw, sh, stripX0, stripW)
        if (ringGroup.isNotEmpty()) {
            lastColumn480 = ringGroup
            lastColumnTimeMs = now
            lastSource = "PURPLE"
            return ringGroup.map {
                ClueCircle(
                    cx = it.cx / scale,
                    cy = it.cy / scale,
                    radius = it.radius / scale,
                    completeness = it.completeness
                )
            }
        }
        invalidateCache()

        // Fallback pass: generic edge-based circle column (strict radius & spacing bounds)
        val edgeGroup = detectEdgeColumn(lum, sw, sh, stripX0, stripW)
        lastSource = if (edgeGroup.isNotEmpty()) "EDGE" else "NONE"
        return edgeGroup.map {
            ClueCircle(
                cx = it.cx / scale,
                cy = it.cy / scale,
                radius = it.radius / scale,
                completeness = it.completeness
            )
        }
    }

    private fun scorePurpleRing(
        lum: FloatArray,
        purple: BooleanArray,
        stripW: Int,
        sh: Int,
        x: Int,
        y: Int,
        r: Int
    ): Float {
        var valid = 0
        var purpleHits = 0
        var ringLumSum = 0f
        var innerLumSum = 0f
        val innerR = (r - 6).coerceAtLeast(10)
        for (a in 0 until ANGLES) {
            val px = (x + r * COS_TAB[a]).roundToInt()
            val py = (y + r * SIN_TAB[a]).roundToInt()
            if (px !in 0 until stripW || py !in 0 until sh) continue
            val idx = py * stripW + px
            valid++
            if (purple[idx]) purpleHits++
            ringLumSum += lum[idx]

            val ix = (x + innerR * COS_TAB[a]).roundToInt().coerceIn(0, stripW - 1)
            val iy = (y + innerR * SIN_TAB[a]).roundToInt().coerceIn(0, sh - 1)
            innerLumSum += lum[iy * stripW + ix]
            // Early exit halfway if purple ratio can't possibly reach 0.65
            if (a == ANGLES / 2 && purpleHits < 5) return 0f
        }
        if (valid < 18) return 0f
        val pHit = purpleHits.toFloat() / valid
        if (pHit < 0.65f) return 0f
        val contrast = (ringLumSum - innerLumSum) / valid
        if (contrast < 25f) return 0f
        return pHit * 100f + contrast
    }

    private fun detectPurpleRingColumn(
        lum: FloatArray,
        purple: BooleanArray,
        sw: Int,
        sh: Int,
        stripX0: Int,
        stripW: Int
    ): List<ClueCircle> {
        // Real MADFUT 27 clue circles sit around r = 29-31px at 480px width (0.060-0.065 W)
        val minR = (sw * 0.052f).roundToInt().coerceAtLeast(18)
        val maxR = (sw * 0.069f).roundToInt().coerceAtLeast(minR + 4)
        val minCxLocal = ((sw * 0.82f).toInt() - stripX0).coerceAtLeast(minR)
        val yMin = (sh * 0.16f).toInt()
        val yMax = (sh * 0.82f).toInt()

        val candidates = ArrayList<ClueCircle>()
        for (y in yMin until yMax step 3) {
            for (x in minCxLocal until (stripW - minR / 2) step 3) {
                var bestScore = 0f
                var bestR = 0
                var r = minR
                while (r <= maxR) {
                    val score = scorePurpleRing(lum, purple, stripW, sh, x, y, r)
                    if (score > bestScore) {
                        bestScore = score
                        bestR = r
                    }
                    r += 2
                }
                if (bestR > 0) {
                    // Refine radius at ±1px so exact peak (e.g. r=30) is captured
                    for (dr in intArrayOf(-1, 1)) {
                        val rr = bestR + dr
                        if (rr in minR..maxR) {
                            val score = scorePurpleRing(lum, purple, stripW, sh, x, y, rr)
                            if (score > bestScore) {
                                bestScore = score
                                bestR = rr
                            }
                        }
                    }
                    candidates.add(ClueCircle(x + stripX0.toFloat(), y.toFloat(), bestR.toFloat(), bestScore))
                }
            }
        }

        if (candidates.size < 2) return emptyList()
        candidates.sortByDescending { it.completeness }
        val kept = ArrayList<ClueCircle>()
        val minDist = sw * 0.10f
        for (c in candidates) {
            if (kept.none { hypot(it.cx - c.cx, it.cy - c.cy) < minDist }) {
                kept.add(c)
            }
        }
        return selectVerticalColumn(kept, minScoreQuality = 240f)
    }

    private fun detectEdgeColumn(
        lum: FloatArray,
        sw: Int,
        sh: Int,
        stripX0: Int,
        stripW: Int
    ): List<ClueCircle> {
        val edge = BooleanArray(stripW * sh)
        for (y in 1 until sh - 1) {
            val row = y * stripW
            for (x in 1 until stripW - 1) {
                val idx = row + x
                val gx = lum[idx + 1] - lum[idx - 1]
                val gy = lum[idx + stripW] - lum[idx - stripW]
                if (gx * gx + gy * gy >= 900f) edge[idx] = true
            }
        }

        val minR = (sw * 0.052f).roundToInt().coerceAtLeast(18)
        val maxR = (sw * 0.069f).roundToInt().coerceAtLeast(minR + 4)
        val targetR = sw * 0.0625f
        val minCxLocal = ((sw * 0.80f).toInt() - stripX0).coerceAtLeast(minR)
        val yMin = (sh * 0.16f).toInt()
        val yMax = (sh * 0.82f).toInt()

        val candidates = ArrayList<ClueCircle>()
        for (y in yMin until yMax step 3) {
            for (x in minCxLocal until (stripW - minR / 2) step 3) {
                var bestR = 0
                var bestScore = 0f
                var r = minR
                while (r <= maxR) {
                    var hits = 0
                    for (a in 0 until ANGLES) {
                        val px = (x + r * COS_TAB[a]).roundToInt()
                        val py = (y + r * SIN_TAB[a]).roundToInt()
                        if (hasEdgeNear(edge, stripW, sh, px, py)) hits++
                    }
                    val score = hits.toFloat() / ANGLES
                    // On equal edge coverage, prefer radius closest to the physical clue circle size
                    if (score > bestScore || (score == bestScore && abs(r - targetR) < abs(bestR - targetR))) {
                        bestScore = score
                        bestR = r
                    }
                    r += 2
                }
                if (bestScore >= 0.68f) {
                    candidates.add(ClueCircle(x + stripX0.toFloat(), y.toFloat(), bestR.toFloat(), bestScore))
                }
            }
        }

        candidates.sortByDescending { it.completeness }
        val kept = ArrayList<ClueCircle>()
        val minDist = sw * 0.10f
        for (c in candidates) {
            if (kept.none { hypot(it.cx - c.cx, it.cy - c.cy) < minDist }) {
                kept.add(c)
            }
        }
        return selectVerticalColumn(kept, minScoreQuality = 1.35f)
    }

    private fun hasEdgeNear(edge: BooleanArray, w: Int, h: Int, x: Int, y: Int): Boolean {
        for (dy in -2..2) {
            val yy = y + dy
            if (yy !in 0 until h) continue
            val row = yy * w
            for (dx in -2..2) {
                val xx = x + dx
                if (xx in 0 until w && edge[row + xx]) return true
            }
        }
        return false
    }

    private fun selectVerticalColumn(
        circles: List<ClueCircle>,
        minScoreQuality: Float
    ): List<ClueCircle> {
        if (circles.size < 2) return emptyList()
        // Sort top-to-bottom so every vertical pair (a, b) with j > i is considered
        // regardless of which circle scored highest (e.g. C3 > C2 > C1).
        val byY = circles.sortedBy { it.cy }
        var bestGroup: List<ClueCircle> = emptyList()
        var bestQuality = 0f

        for (i in byY.indices) {
            val a = byY[i]
            for (j in i + 1 until byY.size) {
                val b = byY[j]
                if (b.cy <= a.cy) continue
                val minR = minOf(a.radius, b.radius)
                val maxR = maxOf(a.radius, b.radius)
                if (maxR > 1.25f * minR) continue
                if (abs(a.cx - b.cx) > 0.30f * maxR) continue
                val step = b.cy - a.cy
                // Real stacked clue circles have vertical spacing ~2.42-2.69x radius (never overlapping)
                if (step < 2.20f * maxR || step > 3.10f * minR) continue
                val pairR = 0.5f * (a.radius + b.radius)

                val members = byY.filter { c ->
                    if (abs(c.cx - 0.5f * (a.cx + b.cx)) > 0.32f * maxR) return@filter false
                    if (c.radius < 0.80f * pairR || c.radius > 1.20f * pairR) return@filter false
                    val k = (c.cy - a.cy) / step
                    val kr = k.roundToInt()
                    kr in -2..3 && abs(k - kr) <= 0.14f
                }

                if (members.size < 2) continue
                val quality = members.sumOf { it.completeness.toDouble() }.toFloat()
                if (quality >= minScoreQuality && quality > bestQuality) {
                    bestQuality = quality
                    bestGroup = members
                }
            }
        }

        if (bestGroup.isEmpty()) return emptyList()
        val picked = bestGroup
            .sortedByDescending { it.completeness }
            .take(3)
            .sortedBy { it.cy }
        val sortedX = picked.map { it.cx }.sorted()
        val sortedR = picked.map { it.radius }.sorted()
        val medX = if (sortedX.size == 2) 0.5f * (sortedX[0] + sortedX[1]) else sortedX[sortedX.size / 2]
        val medR = if (sortedR.size == 2) 0.5f * (sortedR[0] + sortedR[1]) else sortedR[sortedR.size / 2]
        // Final non-overlap guard across the selected column
        for (i in 1 until picked.size) {
            if (picked[i].cy - picked[i - 1].cy < 2.15f * medR) return emptyList()
        }
        // MADFUT 27 Higher or Lower shows at most 3 clue circles, all the same physical size
        return picked.map { ClueCircle(medX, it.cy, medR, it.completeness) }
    }
}
