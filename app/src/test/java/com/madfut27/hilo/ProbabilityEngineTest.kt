package com.madfut27.hilo

import com.madfut27.hilo.data.Card
import com.madfut27.hilo.data.CardDatabase
import com.madfut27.hilo.data.ClueField
import com.madfut27.hilo.data.NamesMap
import com.madfut27.hilo.data.RecognizedClue
import com.madfut27.hilo.data.StatKey
import com.madfut27.hilo.data.Verdict
import com.madfut27.hilo.engine.ProbabilityEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProbabilityEngineTest {

    private fun makeDb(): CardDatabase {
        val cards = listOf(
            Card("1", "Striker A", 88, "ST", "", 90, 88, 76, 86, 40, 80, 18, 13, 10, "rare_gold", true, "realm"),
            Card("2", "Striker B", 84, "ST", "", 82, 83, 74, 82, 42, 75, 18, 13, 10, "rare_gold", true, "realm"),
            Card("3", "Keeper C", 75, "GK", "", 70, 70, 70, 70, 70, 70, 18, 13, 10, "rare_gold", true, "realm"),
            Card("4", "Women D", 91, "ST", "", 95, 91, 88, 92, 50, 78, 18, 13, 10, "rare_gold", false, "realm"),
            Card("5", "Mid E", 62, "CM", "", 60, 58, 61, 63, 55, 60, 21, 19, 99, "rare_bronze", true, "realm")
        )
        return CardDatabase(
            cards = cards,
            eligibleCards = cards.filter { it.isEligible },
            names = NamesMap(),
            version = "test",
            assetsDir = File("."),
            imageCount = 0
        )
    }

    @Test
    fun unanimousHigherExcludesGkAndWomen() {
        val engine = ProbabilityEngine(makeDb())
        val pred = engine.predict(
            stat = StatKey.PAC,
            currentVal = 78,
            clues = listOf(RecognizedClue(ClueField.CLUB, listOf("10"), 0.9f, "Club 10"))
        )
        assertEquals(Verdict.HIGHER, pred.verdict)
        assertEquals(2, pred.matchesHigher)
        assertEquals(0, pred.matchesLower)
        assertTrue(pred.unanimous)
        assertEquals(1.0, pred.confidence, 0.0001)
    }

    @Test
    fun below70PercentRecommendsSkipButKeepsProbability() {
        // Two equal-weight gold cards (both ovr 80) -> ~50% higher, < 70%
        val cards = listOf(
            Card("a", "A", 80, "ST", "", 90, 80, 80, 80, 50, 70, 1, 1, 10, "rare_gold", true, "realm"),
            Card("b", "B", 80, "ST", "", 70, 80, 80, 80, 50, 70, 1, 1, 10, "rare_gold", true, "realm")
        )
        val db = CardDatabase(cards, cards, NamesMap(), "test", File("."), 0)
        val pred = ProbabilityEngine(db).predict(
            stat = StatKey.PAC,
            currentVal = 80,
            clues = listOf(RecognizedClue(ClueField.CLUB, listOf("10"), 0.9f, "Club 10")),
            preferSkipWhenUncertain = true
        )
        assertEquals(Verdict.SKIP, pred.verdict)
        assertEquals(0.5, pred.confidence, 0.01)
    }

    @Test
    fun atLeast70PercentCallsSideEvenWhenNotUnanimous() {
        // 3 cards higher + 1 card lower (all ovr 80 gold) -> 75% higher (>= 70%)
        val cards = listOf(
            Card("1", "A", 80, "ST", "", 90, 80, 80, 80, 50, 70, 1, 1, 10, "rare_gold", true, "realm"),
            Card("2", "B", 80, "ST", "", 88, 80, 80, 80, 50, 70, 1, 1, 10, "rare_gold", true, "realm"),
            Card("3", "C", 80, "ST", "", 86, 80, 80, 80, 50, 70, 1, 1, 10, "rare_gold", true, "realm"),
            Card("4", "D", 80, "ST", "", 70, 80, 80, 80, 50, 70, 1, 1, 10, "rare_gold", true, "realm")
        )
        val db = CardDatabase(cards, cards, NamesMap(), "test", File("."), 0)
        val pred = ProbabilityEngine(db).predict(
            stat = StatKey.PAC,
            currentVal = 80,
            clues = listOf(RecognizedClue(ClueField.CLUB, listOf("10"), 0.9f, "Club 10")),
            preferSkipWhenUncertain = true
        )
        assertEquals(Verdict.HIGHER, pred.verdict)
        assertTrue(pred.confidence >= 0.70)
    }

    @Test
    fun excludingCurrentCardMakesSplitUnanimous() {
        val db = makeDb()
        val engine = ProbabilityEngine(db)
        val pred = engine.predict(
            stat = StatKey.PAC,
            currentVal = 85,
            clues = listOf(RecognizedClue(ClueField.CLUB, listOf("10"), 0.9f, "Club 10")),
            currentCard = db.cards[1] // id = "2" (pac = 82)
        )
        assertEquals(Verdict.HIGHER, pred.verdict)
        assertEquals(1, pred.matchesHigher)
        assertEquals(0, pred.matchesLower)
    }

    @Test
    fun impossibleClueIsDiscarded() {
        val engine = ProbabilityEngine(makeDb())
        val pred = engine.predict(
            stat = StatKey.PAC,
            currentVal = 80,
            clues = listOf(RecognizedClue(ClueField.CLUB, listOf("12345"), 0.55f, "Unknown"))
        )
        assertEquals(Verdict.SKIP, pred.verdict)
        assertEquals(listOf(ClueField.CLUB), pred.discardedClues)
    }

    @Test
    fun smallPoolPreviewOnlyPopulatedUpToFiveCards() {
        val fiveCards = (1..5).map { i ->
            Card("$i", "P$i", 75 + i, "ST", "", 70 + i * 5, 70, 70, 70, 50, 70, 1, 1, 10, "rare_gold", true, "realm")
        }
        val db5 = CardDatabase(fiveCards, fiveCards, NamesMap(), "test", File("."), 0)
        val p5 = ProbabilityEngine(db5).predict(
            stat = StatKey.PAC,
            currentVal = 82,
            clues = listOf(RecognizedClue(ClueField.CLUB, listOf("10"), 0.9f, "Club 10"))
        )
        assertEquals(listOf("P5", "P4", "P3"), p5.higherCards.map { it.name })
        assertEquals(listOf("P2", "P1"), p5.lowerCards.map { it.name })

        val sixCards = fiveCards + Card("6", "P6", 81, "ST", "", 99, 70, 70, 70, 50, 70, 1, 1, 10, "rare_gold", true, "realm")
        val db6 = CardDatabase(sixCards, sixCards, NamesMap(), "test", File("."), 0)
        val p6 = ProbabilityEngine(db6).predict(
            stat = StatKey.PAC,
            currentVal = 82,
            clues = listOf(RecognizedClue(ClueField.CLUB, listOf("10"), 0.9f, "Club 10"))
        )
        assertTrue(p6.higherCards.isEmpty())
        assertTrue(p6.lowerCards.isEmpty())
    }
}
