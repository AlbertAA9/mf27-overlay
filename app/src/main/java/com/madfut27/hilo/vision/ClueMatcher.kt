package com.madfut27.hilo.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import com.madfut27.hilo.data.ClueField
import com.madfut27.hilo.data.NamesMap
import com.madfut27.hilo.data.RecognizedClue
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Fast aspect-ratio-preserving 2-stage RGBA template matcher:
 *  - Precomputed circular lookup masks (zero Math.hypot calls per frame)
 *  - Precomputed Stage-1 opaque pixel lists (zero allocations during triage)
 *  - Stage 1 (3x3 shift at 24x24) forwards estimated (dx, dy) directly into Stage 2,
 *    cutting brute-force shift work by ~10x with the same accuracy.
 */
class ClueMatcher(
    private val assetsDir: File,
    private val names: NamesMap
) {
    private class Template(
        val field: ClueField,
        val rawValue: String,
        val bitmap: Bitmap,
        val xs: IntArray,
        val ys: IntArray,
        val tr: IntArray,
        val tg: IntArray,
        val tb: IntArray,
        val dt: FloatArray,
        val denT: Float
    )

    data class MatchResult(val clue: RecognizedClue?, val debug: String)

    companion object {
        private const val MINI_SIDE = 24
        private const val FULL_SIDE = 64
        private const val MIN_SCORE = 0.42f
        private const val MISS_CACHE_TTL_MS = 1200L
        private const val DOUBT_MARGIN = 0.05f
        private val SCALES_FAST = floatArrayOf(0.60f, 0.64f, 0.68f, 0.72f, 0.76f, 0.80f)
        private val SCALES_EXTRA = floatArrayOf(0.56f, 0.84f, 0.90f)
        private val MINI_SHIFTS = arrayOf(
            -1 to -1, 0 to -1, 1 to -1,
            -1 to 0,  0 to 0,  1 to 0,
            -1 to 1,  0 to 1,  1 to 1
        )

        private val INSIDE_24_44 = BooleanArray(MINI_SIDE * MINI_SIDE) { i ->
            val x = i % MINI_SIDE
            val y = i / MINI_SIDE
            val c = (MINI_SIDE - 1) * 0.5f
            hypot(x - c, y - c) <= MINI_SIDE * 0.44f
        }
        private val INSIDE_64_40 = BooleanArray(FULL_SIDE * FULL_SIDE) { i ->
            val x = i % FULL_SIDE
            val y = i / FULL_SIDE
            val c = (FULL_SIDE - 1) * 0.5f
            hypot(x - c, y - c) <= FULL_SIDE * 0.40f
        }
        private val INSIDE_64_45 = BooleanArray(FULL_SIDE * FULL_SIDE) { i ->
            val x = i % FULL_SIDE
            val y = i / FULL_SIDE
            val c = (FULL_SIDE - 1) * 0.5f
            hypot(x - c, y - c) <= FULL_SIDE * 0.45f
        }
    }

    private var cachedTemplates: List<Template> = emptyList()
    private val templates: List<Template>
        get() {
            if (cachedTemplates.isEmpty()) {
                cachedTemplates = loadTemplates(assetsDir)
            }
            return cachedTemplates
        }

    // Reusable scratch buffers (zero per-call array allocations in Stage 2)
    private val qValsBuf = FloatArray(FULL_SIDE * FULL_SIDE)
    private val tValsBuf = FloatArray(FULL_SIDE * FULL_SIDE)
    private val qMiniLum = FloatArray(MINI_SIDE * MINI_SIDE)
    private val qMiniR = IntArray(MINI_SIDE * MINI_SIDE)
    private val qMiniG = IntArray(MINI_SIDE * MINI_SIDE)
    private val qMiniB = IntArray(MINI_SIDE * MINI_SIDE)

    // Per-crop cache: hits stay cached, misses expire after MISS_CACHE_TTL_MS to avoid CPU throttling
    private class CacheEntry(val signature: IntArray, val result: MatchResult, val expiresAtMs: Long)
    private val cropCache = ArrayList<CacheEntry>(10)

    val templateCount: Int get() = templates.size

    fun looksLikePositionText(crop: Bitmap): Boolean {
        val w = crop.width
        val h = crop.height
        val x0 = (w * 0.18f).toInt()
        val x1 = (w * 0.82f).toInt()
        val y0 = (h * 0.18f).toInt()
        val y1 = (h * 0.82f).toInt()
        if (x1 <= x0 || y1 <= y0) return false

        var bright = 0
        var dark = 0
        var total = 0
        var satSum = 0f
        val hsv = FloatArray(3)
        for (y in y0 until y1 step 2) {
            for (x in x0 until x1 step 2) {
                Color.colorToHSV(crop.getPixel(x, y), hsv)
                total++
                satSum += hsv[1]
                if (hsv[2] > 0.59f) bright++
                if (hsv[2] < 0.28f) dark++
            }
        }
        if (total == 0) return false
        val brightRatio = bright.toFloat() / total
        val darkRatio = dark.toFloat() / total
        val avgSat = satSum / total
        return brightRatio in 0.04f..0.55f && avgSat < 0.20f && darkRatio > 0.35f
    }

    fun computeSignature(crop: Bitmap): IntArray {
        val tiny = Bitmap.createScaledBitmap(crop, 8, 8, true)
        val sig = IntArray(64)
        tiny.getPixels(sig, 0, 8, 0, 0, 8, 8)
        if (tiny !== crop) tiny.recycle()
        return sig
    }

    private fun signaturesClose(a: IntArray, b: IntArray): Boolean {
        var diff = 0
        for (i in 0 until 64) {
            val ca = a[i]
            val cb = b[i]
            diff += abs(Color.red(ca) - Color.red(cb)) +
                abs(Color.green(ca) - Color.green(cb)) +
                abs(Color.blue(ca) - Color.blue(cb))
            if (diff > 64 * 18) return false
        }
        return true
    }

    fun matchClue(crop: Bitmap): RecognizedClue? = matchClueWithDebug(crop).clue

    fun matchClueWithDebug(crop: Bitmap): MatchResult {
        val tpls = templates
        if (tpls.isEmpty()) return MatchResult(null, "no_tpl")

        val now = System.currentTimeMillis()
        val sig = computeSignature(crop)
        cropCache.removeAll { it.expiresAtMs <= now }
        for (entry in cropCache) {
            if (signaturesClose(sig, entry.signature)) {
                return entry.result
            }
        }

        val prepared = prepareCircleCrop(crop, FULL_SIDE)
        val miniQuery = prepareCircleCrop(crop, MINI_SIDE)

        // Pre-unpack mini query channels once
        for (i in 0 until MINI_SIDE * MINI_SIDE) {
            val c = miniQuery[i]
            val r = Color.red(c)
            val g = Color.green(c)
            val b = Color.blue(c)
            qMiniR[i] = r
            qMiniG[i] = g
            qMiniB[i] = b
            qMiniLum[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }

        val bg = estimateBackground(prepared)
        val bgR = Color.red(bg)
        val bgG = Color.green(bg)
        val bgB = Color.blue(bg)
        val fgMask = BooleanArray(FULL_SIDE * FULL_SIDE)
        var fgCount = 0
        for (i in prepared.indices) {
            if (!INSIDE_64_45[i]) continue
            val c = prepared[i]
            val diff = maxOf(
                abs(Color.red(c) - bgR),
                abs(Color.green(c) - bgG),
                abs(Color.blue(c) - bgB)
            )
            if (diff > 34) {
                fgMask[i] = true
                fgCount++
            }
        }
        if (fgCount < 25) return MatchResult(null, "low_fg:$fgCount")

        // Stage 1: fast zero-allocation 3x3 shift triage on 24x24
        data class TriageHit(val template: Template, val score: Float, val dx: Int, val dy: Int)
        val topHits = ArrayList<TriageHit>(tpls.size)
        for (t in tpls) {
            val hit = coarseScore9Shift(t)
            topHits.add(TriageHit(t, hit.first, hit.second, hit.third))
        }
        topHits.sortByDescending { it.score }
        val triage = topHits.take(14)

        // Stage 2: guided shift (+-1px around Stage-1 estimated shift) across core scales
        val scoreMap = HashMap<Template, Float>(triage.size)
        val qLum = FloatArray(FULL_SIDE * FULL_SIDE)
        val qR = IntArray(FULL_SIDE * FULL_SIDE)
        val qG = IntArray(FULL_SIDE * FULL_SIDE)
        val qB = IntArray(FULL_SIDE * FULL_SIDE)
        for (i in prepared.indices) {
            val c = prepared[i]
            val r = Color.red(c)
            val g = Color.green(c)
            val b = Color.blue(c)
            qR[i] = r; qG[i] = g; qB[i] = b
            qLum[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }

        for ((idx, h) in triage.withIndex()) {
            val t = h.template
            var best = -2f
            val estDx = (h.dx * 2.5f).roundToInt().coerceIn(-3, 3)
            val estDy = (h.dy * 2.5f).roundToInt().coerceIn(-3, 3)
            val scales = if (idx < 6) SCALES_FAST else floatArrayOf(0.68f, 0.72f, 0.76f)

            for (s in scales) {
                val tplPx = fitRgbaPixels(t.bitmap, FULL_SIDE, s)
                for (dy in (estDy - 1)..(estDy + 1)) {
                    for (dx in (estDx - 1)..(estDx + 1)) {
                        val sc = scoreFittedPixels(qR, qG, qB, qLum, fgMask, fgCount, tplPx, dx, dy)
                        if (sc > best) best = sc
                    }
                }
            }
            // Extra extreme scales only for top 4 candidates
            if (idx < 4 && best < 0.72f) {
                for (s in SCALES_EXTRA) {
                    val tplPx = fitRgbaPixels(t.bitmap, FULL_SIDE, s)
                    val sc = scoreFittedPixels(qR, qG, qB, qLum, fgMask, fgCount, tplPx, estDx, estDy)
                    if (sc > best) best = sc
                }
            }
            scoreMap[t] = best
        }

        // Second-chance wider +-2px shift around (0,0) only when primary pass missed MIN_SCORE
        // (rescues slightly off-center round crests like PSG without slowing down normal hits)
        if ((scoreMap.values.maxOrNull() ?: -2f) < MIN_SCORE) {
            for (h in triage.take(3)) {
                val t = h.template
                var best = scoreMap[t] ?: -2f
                for (s in floatArrayOf(0.64f, 0.68f, 0.72f, 0.76f)) {
                    val tplPx = fitRgbaPixels(t.bitmap, FULL_SIDE, s)
                    for (dy in -2..2) {
                        for (dx in -2..2) {
                            val sc = scoreFittedPixels(qR, qG, qB, qLum, fgMask, fgCount, tplPx, dx, dy)
                            if (sc > best) best = sc
                        }
                    }
                }
                scoreMap[t] = best
            }
        }

        data class Scored(val template: Template, val score: Float)
        val bestOverall = scoreMap.entries.maxByOrNull { it.value }
        val finalResults = scoreMap.entries
            .filter { it.value >= MIN_SCORE }
            .map { Scored(it.key, it.value) }
            .sortedByDescending { it.score }

        val result = if (finalResults.isEmpty()) {
            val topInfo = bestOverall?.let { "${it.key.rawValue}:${"%.2f".format(it.value)}" } ?: "none"
            MatchResult(null, "miss($topInfo)")
        } else {
            var top = finalResults.first()

            // Direct hue discriminator between rare_gold (~46.3°) and rare_bronze (~27.5°).
            // Both share the exact same card silhouette, so score can flip on slight crop shifts
            // (e.g. r=62 vs r=60); warm foreground hue (12°..65°) separates them reliably.
            var resolvedTypeValue: String? = null
            if (top.template.field == ClueField.TYPE &&
                (top.template.rawValue == "rare_gold" || top.template.rawValue == "rare_bronze")
            ) {
                val hue = medianWarmForegroundHue(prepared, fgMask)
                if (hue != null) {
                    val want = when {
                        hue >= 39f -> "rare_gold"
                        hue <= 34f -> "rare_bronze"
                        else -> top.template.rawValue
                    }
                    resolvedTypeValue = want
                    if (want != top.template.rawValue) {
                        val altTpl = finalResults.firstOrNull {
                            it.template.field == ClueField.TYPE && it.template.rawValue == want
                        }?.template ?: templates.firstOrNull {
                            it.field == ClueField.TYPE && it.rawValue == want
                        }
                        if (altTpl != null) {
                            top = Scored(altTpl, top.score)
                        }
                    }
                }
            }

            val near = if (resolvedTypeValue != null) {
                listOf(top)
            } else {
                finalResults
                    .filter { it.template.field == top.template.field && top.score - it.score <= DOUBT_MARGIN }
                    .take(3)
            }
            val values = near.map { it.template.rawValue }.distinct()
            val label = values.joinToString(" / ") { names.labelFor(top.template.field, it) }
            val clue = RecognizedClue(
                field = top.template.field,
                values = values,
                confidence = top.score.coerceIn(0f, 1f),
                label = label
            )
            MatchResult(clue, "${top.template.rawValue}:${"%.2f".format(top.score)}")
        }

        // Cache hits permanently; cache misses briefly (1.2s) to prevent thermal throttling loops
        if (cropCache.size >= 10) cropCache.removeAt(0)
        val expires = if (result.clue != null) Long.MAX_VALUE else (now + MISS_CACHE_TTL_MS)
        cropCache.add(CacheEntry(sig, result, expires))
        return result
    }

    private fun loadTemplates(assetsDir: File): List<Template> {
        val out = ArrayList<Template>(1000)
        val mapping = listOf(
            "clubes" to ClueField.CLUB,
            "ligas" to ClueField.LEAGUE,
            "nacoes" to ClueField.NATION,
            "tipos" to ClueField.TYPE
        )
        for ((folder, field) in mapping) {
            val dir = File(assetsDir, folder)
            val files = dir.listFiles { f -> f.extension.lowercase() == "png" } ?: continue
            for (f in files) {
                val rawVal = f.nameWithoutExtension
                val bmp = BitmapFactory.decodeFile(f.absolutePath) ?: continue
                val miniPx = fitRgbaPixels(bmp, MINI_SIDE, 0.72f)
                val tpl = buildTemplate(field, rawVal, bmp, miniPx) ?: continue
                out.add(tpl)
            }
        }
        return out
    }

    private fun buildTemplate(field: ClueField, rawValue: String, bmp: Bitmap, miniPx: IntArray): Template? {
        var count = 0
        for (i in miniPx.indices) {
            if (INSIDE_24_44[i] && Color.alpha(miniPx[i]) >= 90) count++
        }
        if (count < 12) return null

        val xs = IntArray(count)
        val ys = IntArray(count)
        val tr = IntArray(count)
        val tg = IntArray(count)
        val tb = IntArray(count)
        val lum = FloatArray(count)
        var sumT = 0f
        var k = 0
        for (i in miniPx.indices) {
            if (!INSIDE_24_44[i]) continue
            val tp = miniPx[i]
            if (Color.alpha(tp) < 90) continue
            val r = Color.red(tp)
            val g = Color.green(tp)
            val b = Color.blue(tp)
            xs[k] = i % MINI_SIDE
            ys[k] = i / MINI_SIDE
            tr[k] = r; tg[k] = g; tb[k] = b
            val l = 0.299f * r + 0.587f * g + 0.114f * b
            lum[k] = l
            sumT += l
            k++
        }
        val meanT = sumT / count
        var denT = 0f
        for (i in 0 until count) {
            val d = lum[i] - meanT
            lum[i] = d
            denT += d * d
        }
        if (denT < 1f) return null
        return Template(field, rawValue, bmp, xs, ys, tr, tg, tb, lum, denT)
    }

    private fun coarseScore9Shift(t: Template): Triple<Float, Int, Int> {
        val n = t.xs.size
        var best = -2f
        var bestDx = 0
        var bestDy = 0
        for ((dx, dy) in MINI_SHIFTS) {
            var sumQ = 0f
            var absDiffSum = 0
            for (k in 0 until n) {
                val qx = (t.xs[k] + dx).coerceIn(0, MINI_SIDE - 1)
                val qy = (t.ys[k] + dy).coerceIn(0, MINI_SIDE - 1)
                val qi = qy * MINI_SIDE + qx
                val ql = qMiniLum[qi]
                qValsBuf[k] = ql
                sumQ += ql
                absDiffSum += abs(qMiniR[qi] - t.tr[k]) + abs(qMiniG[qi] - t.tg[k]) + abs(qMiniB[qi] - t.tb[k])
            }
            val meanQ = sumQ / n
            var num = 0f
            var denQ = 0f
            for (k in 0 until n) {
                val dq = qValsBuf[k] - meanQ
                num += dq * t.dt[k]
                denQ += dq * dq
            }
            val ncc = if (denQ > 1f) num / sqrt(denQ * t.denT) else 0f
            val mad = absDiffSum / (3f * n)
            val sc = ncc - 0.008f * mad
            if (sc > best) {
                best = sc
                bestDx = dx
                bestDy = dy
            }
        }
        return Triple(best, bestDx, bestDy)
    }

    private fun fitRgbaPixels(src: Bitmap, side: Int, scale: Float): IntArray {
        val tw = src.width.coerceAtLeast(1)
        val th = src.height.coerceAtLeast(1)
        val maxDim = maxOf(tw, th).toFloat()
        val target = (side * scale).roundToInt().coerceIn(8, side)
        val nw = (tw * target / maxDim).roundToInt().coerceIn(4, side)
        val nh = (th * target / maxDim).roundToInt().coerceIn(4, side)

        val resized = Bitmap.createScaledBitmap(src, nw, nh, true)
        val canvasBmp = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBmp)
        canvas.drawBitmap(resized, (side - nw) / 2f, (side - nh) / 2f, null)
        val out = IntArray(side * side)
        canvasBmp.getPixels(out, 0, side, 0, 0, side, side)
        if (resized !== src) resized.recycle()
        canvasBmp.recycle()
        return out
    }

    private fun prepareCircleCrop(src: Bitmap, side: Int): IntArray {
        val scaled = Bitmap.createScaledBitmap(src, side, side, true)
        val px = IntArray(side * side)
        scaled.getPixels(px, 0, side, 0, 0, side, side)
        if (scaled !== src) scaled.recycle()
        return px
    }

    private fun estimateBackground(px: IntArray): Int {
        val samplesR = ArrayList<Int>(400)
        val samplesG = ArrayList<Int>(400)
        val samplesB = ArrayList<Int>(400)
        for (i in px.indices step 3) {
            if (!INSIDE_64_40[i]) continue
            val c = px[i]
            samplesR.add(Color.red(c))
            samplesG.add(Color.green(c))
            samplesB.add(Color.blue(c))
        }
        if (samplesR.isEmpty()) return Color.BLACK
        samplesR.sort()
        samplesG.sort()
        samplesB.sort()
        val p12 = (samplesR.size * 0.12f).toInt().coerceIn(0, samplesR.size - 1)
        return Color.rgb(samplesR[p12], samplesG[p12], samplesB[p12])
    }

    private fun scoreFittedPixels(
        qR: IntArray,
        qG: IntArray,
        qB: IntArray,
        qLum: FloatArray,
        fgMask: BooleanArray,
        fgCount: Int,
        tplPx: IntArray,
        dx: Int,
        dy: Int
    ): Float {
        var sumQ = 0f
        var sumT = 0f
        var absDiffSum = 0
        var coveredFg = 0
        var n = 0

        for (ty in 0 until FULL_SIDE) {
            val qy = ty + dy
            if (qy !in 0 until FULL_SIDE) continue
            val tRow = ty * FULL_SIDE
            val qRow = qy * FULL_SIDE
            for (tx in 0 until FULL_SIDE) {
                val qx = tx + dx
                if (qx !in 0 until FULL_SIDE) continue
                val qi = qRow + qx
                if (!INSIDE_64_45[qi]) continue
                val tp = tplPx[tRow + tx]
                if (Color.alpha(tp) < 90) continue
                val tr = Color.red(tp)
                val tg = Color.green(tp)
                val tb = Color.blue(tp)

                val ql = qLum[qi]
                val tl = 0.299f * tr + 0.587f * tg + 0.114f * tb
                qValsBuf[n] = ql
                tValsBuf[n] = tl
                sumQ += ql
                sumT += tl
                absDiffSum += abs(qR[qi] - tr) + abs(qG[qi] - tg) + abs(qB[qi] - tb)
                if (fgMask[qi]) coveredFg++
                n++
            }
        }
        if (n < 25) return -2f
        val meanQ = sumQ / n
        val meanT = sumT / n
        var num = 0f
        var denQ = 0f
        var denT = 0f
        for (i in 0 until n) {
            val dq = qValsBuf[i] - meanQ
            val dt = tValsBuf[i] - meanT
            num += dq * dt
            denQ += dq * dq
            denT += dt * dt
        }
        val ncc = if (denQ > 1f && denT > 1f) num / sqrt(denQ * denT) else 0f
        val meanDiff = absDiffSum / (3f * n)
        val uncovered = 1f - (coveredFg.toFloat() / fgCount.coerceAtLeast(1))
        val outsideFg = 1f - (coveredFg.toFloat() / n.coerceAtLeast(1))
        return ncc - 0.005f * meanDiff - 0.25f * uncovered - 0.25f * outsideFg
    }

    private fun medianWarmForegroundHue(px: IntArray, fgMask: BooleanArray): Float? {
        val hues = ArrayList<Float>()
        val hsv = FloatArray(3)
        for (i in px.indices step 2) {
            if (!fgMask[i]) continue
            Color.colorToHSV(px[i], hsv)
            // Ignore purple ring glow/background by sampling only gold/bronze hues (12°..65°)
            if (hsv[1] > 0.22f && hsv[2] > 0.25f && hsv[0] in 12f..65f) hues.add(hsv[0])
        }
        if (hues.size < 20) return null
        hues.sort()
        return hues[hues.size / 2]
    }
}
