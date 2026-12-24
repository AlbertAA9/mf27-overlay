package com.madfut27.hilo.demo

import com.madfut27.hilo.data.RoundSnapshot
import com.madfut27.hilo.data.Verdict

/**
 * Sample rounds so the user can preview overlay colors, dragging, and layout
 * before starting live MediaProjection capture.
 */
object DemoRounds {
    val rounds: List<RoundSnapshot> = listOf(
        RoundSnapshot(
            verdict = Verdict.HIGHER,
            side = Verdict.HIGHER,
            displayPercent = 100,
            subtitle = "PAC vs 74 · Unanimous · Skips: 3",
            cardSummary = "Card: 74 LW Demo Player",
            cluesSummary = "Clues: Premier League, France, ST",
            poolSummary = "Pool: 14↑ / 0↓ (2 ties)"
        ),
        RoundSnapshot(
            verdict = Verdict.LOWER,
            side = Verdict.LOWER,
            displayPercent = 78,
            subtitle = "SHO vs 91 · Prob: 78% · Skips: 3",
            cardSummary = "Card: 91 ST Demo Striker",
            cluesSummary = "Clues: Rare Gold, Serie A",
            poolSummary = "Pool: 7↑ / 29↓"
        ),
        RoundSnapshot(
            verdict = Verdict.SKIP,
            side = Verdict.HIGHER,
            displayPercent = 58,
            subtitle = "DEF vs 71 · Lean: ↑ Higher (58%) · Skips: 2",
            cardSummary = "Card: 82 CM Demo Mid",
            cluesSummary = "Clues: La Liga, Spain",
            poolSummary = "Pool: 43↑ / 31↓ (5 ties)"
        )
    )
}
