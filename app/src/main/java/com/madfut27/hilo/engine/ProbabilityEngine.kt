package com.madfut27.hilo.engine

import com.madfut27.hilo.data.Card
import com.madfut27.hilo.data.CardDatabase
import com.madfut27.hilo.data.ClueField
import com.madfut27.hilo.data.Prediction
import com.madfut27.hilo.data.RecognizedClue
import com.madfut27.hilo.data.StatKey
import com.madfut27.hilo.data.Verdict

/**
 * Probability engine matching MADFUT 27 Higher or Lower rules:
 *  - Excludes goalkeepers (pos == "GK") and non-men cards (homem == 0)
 *  - Next card never ties the current stat value
 *  - Weighted by rarity (bronze 0.19, silver 0.08, gold 1.0, special 0.9) * 1.145^(ovr - 80)
 *  - Smoothed toward the unconditioned prior with k = 0.25 * meanWeight
 *  - Drops lowest-confidence clues one by one if 0 candidates match
 *  - Verdicts HIGHER / LOWER when unanimous OR probability >= 70% (with no discarded clues);
 *    otherwise recommends SKIP while still displaying the exact weighted probability %.
 */
class ProbabilityEngine(private val db: CardDatabase) {

    companion object {
        private const val SMOOTHING = 0.25
        const val DEFAULT_SKIP_THRESHOLD = 0.70
        const val SMALL_POOL_PREVIEW_LIMIT = 5
    }

    fun predict(
        stat: StatKey,
        currentVal: Int,
        clues: List<RecognizedClue>,
        currentCard: Card? = null,
        preferSkipWhenUncertain: Boolean = true,
        skipThreshold: Double = DEFAULT_SKIP_THRESHOLD
    ): Prediction {
        val eligible = db.eligibleCards
        val excludeId = currentCard?.id

        // Unconditioned prior excluding ties
        var baseTotal = 0.0
        var baseAbove = 0.0
        for (c in eligible) {
            val v = c.statValue(stat)
            if (v == currentVal) continue
            val w = c.rarityWeight
            baseTotal += w
            if (v > currentVal) baseAbove += w
        }
        val baseRate = if (baseTotal > 0.0) baseAbove / baseTotal else 0.5

        // Build active clues map, discard order = lowest confidence first
        val active = LinkedHashMap<ClueField, Set<String>>()
        for (clue in clues) {
            if (clue.values.isNotEmpty()) {
                active[clue.field] = clue.values.toSet()
            }
        }
        val discardQueue = clues.sortedBy { it.confidence }.map { it.field }
        val discarded = ArrayList<ClueField>()

        var pool = filterPool(eligible, active, excludeId)
        for (field in discardQueue) {
            if (pool.isNotEmpty()) break
            if (active.remove(field) != null) {
                discarded.add(field)
                pool = filterPool(eligible, active, excludeId)
            }
        }

        var nHigher = 0
        var nLower = 0
        var ties = 0
        var sumWeight = 0.0
        var sumHigher = 0.0
        var nonTieCount = 0
        val higherPreview = ArrayList<Card>(SMALL_POOL_PREVIEW_LIMIT + 1)
        val lowerPreview = ArrayList<Card>(SMALL_POOL_PREVIEW_LIMIT + 1)

        for (c in pool) {
            val v = c.statValue(stat)
            if (v == currentVal) {
                ties++
                continue
            }
            nonTieCount++
            val w = c.rarityWeight
            sumWeight += w
            if (v > currentVal) {
                nHigher++
                sumHigher += w
                if (nonTieCount <= SMALL_POOL_PREVIEW_LIMIT) higherPreview.add(c)
            } else {
                nLower++
                if (nonTieCount <= SMALL_POOL_PREVIEW_LIMIT) lowerPreview.add(c)
            }
        }
        val showPreview = nonTieCount in 1..SMALL_POOL_PREVIEW_LIMIT

        val pHigher = if (sumWeight <= 0.0) {
            baseRate
        } else {
            val k = SMOOTHING * (sumWeight / maxOf(nonTieCount, 1))
            (sumHigher + k * baseRate) / (sumWeight + k)
        }

        val side = if (pHigher >= 0.5) Verdict.HIGHER else Verdict.LOWER
        val rawConf = maxOf(pHigher, 1.0 - pHigher)
        val unanimous = nonTieCount > 0 && active.isNotEmpty() && discarded.isEmpty() && (nHigher == 0 || nLower == 0)
        val displayConf = if (unanimous) 1.0 else minOf(rawConf, 0.99)
        val confirmedCurrent = unanimous && currentCard != null && currentCard.statValue(stat) == currentVal

        val confident = nonTieCount > 0 && discarded.isEmpty() && (unanimous || rawConf >= skipThreshold)
        val verdict = if (!preferSkipWhenUncertain || confident) side else Verdict.SKIP

        return Prediction(
            verdict = verdict,
            side = side,
            probabilityHigher = pHigher,
            confidence = displayConf,
            unanimous = unanimous,
            matchesHigher = nHigher,
            matchesLower = nLower,
            tiesExcluded = ties,
            totalPool = nonTieCount,
            discardedClues = discarded,
            confirmedCurrentCard = confirmedCurrent,
            higherCards = if (showPreview) higherPreview.sortedByDescending { it.ovr } else emptyList(),
            lowerCards = if (showPreview) lowerPreview.sortedByDescending { it.ovr } else emptyList()
        )
    }

    private fun filterPool(
        eligible: List<Card>,
        active: Map<ClueField, Set<String>>,
        excludeId: String?
    ): List<Card> {
        if (active.isEmpty() && excludeId == null) return eligible
        val out = ArrayList<Card>()
        for (c in eligible) {
            if (excludeId != null && c.id == excludeId) continue
            var ok = true
            for ((field, allowed) in active) {
                val match = when (field) {
                    ClueField.TYPE -> c.type in allowed
                    ClueField.CLUB -> c.clubId.toString() in allowed
                    ClueField.LEAGUE -> c.leagueId.toString() in allowed
                    ClueField.NATION -> c.nationId.toString() in allowed
                    ClueField.POSITION -> c.pos in allowed
                }
                if (!match) {
                    ok = false
                    break
                }
            }
            if (ok) out.add(c)
        }
        return out
    }
}
