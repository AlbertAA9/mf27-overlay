package com.madfut27.hilo.data

enum class StatKey(val shortLabel: String) {
    OVR("OVR"),
    PAC("PAC"),
    SHO("SHO"),
    PAS("PAS"),
    DRI("DRI"),
    DEF("DEF"),
    PHY("PHY");

    companion object {
        fun fromToken(token: String): StatKey? = when (token.uppercase()) {
            "RATING", "OVERALL", "OVR", "GERAL", "NOTA" -> OVR
            "PAC", "PACE" -> PAC
            "SHO", "SHOOTING" -> SHO
            "PAS", "PASSING" -> PAS
            "DRI", "DRIBBLING" -> DRI
            "DEF", "DEFENDING", "DEFENSE" -> DEF
            "PHY", "PHYSICAL", "PHYSICALITY" -> PHY
            else -> null
        }
    }
}

enum class ClueField(val displayName: String) {
    TYPE("Card Type"),
    CLUB("Club"),
    LEAGUE("League"),
    NATION("Nation"),
    POSITION("Position")
}

enum class Verdict {
    HIGHER,
    LOWER,
    SKIP,
    WAITING
}

data class Card(
    val id: String,
    val name: String,
    val ovr: Int,
    val pos: String,
    val alt: String,
    val pac: Int,
    val sho: Int,
    val pas: Int,
    val dri: Int,
    val def: Int,
    val phy: Int,
    val nationId: Int,
    val leagueId: Int,
    val clubId: Int,
    val type: String,
    val isMan: Boolean,
    val source: String
) {
    fun statValue(stat: StatKey): Int = when (stat) {
        StatKey.OVR -> ovr
        StatKey.PAC -> pac
        StatKey.SHO -> sho
        StatKey.PAS -> pas
        StatKey.DRI -> dri
        StatKey.DEF -> def
        StatKey.PHY -> phy
    }

    val isEligible: Boolean get() = isMan && pos != "GK"

    val rarityWeight: Double
        get() {
            val base = when (type) {
                "rare_bronze" -> 0.19
                "rare_silver" -> 0.08
                "rare_gold" -> 1.0
                else -> 0.9
            }
            return base * Math.pow(1.145, ovr - 80.0)
        }
}

data class NamesMap(
    val clubs: Map<Int, String> = emptyMap(),
    val leagues: Map<Int, String> = emptyMap(),
    val nations: Map<Int, String> = emptyMap(),
    val types: Map<String, String> = emptyMap()
) {
    fun labelFor(field: ClueField, rawValue: String): String = when (field) {
        ClueField.CLUB -> rawValue.toIntOrNull()?.let { clubs[it] } ?: rawValue
        ClueField.LEAGUE -> rawValue.toIntOrNull()?.let { leagues[it] } ?: rawValue
        ClueField.NATION -> rawValue.toIntOrNull()?.let { nations[it] } ?: rawValue
        ClueField.TYPE -> types[rawValue] ?: rawValue.replace("_", " ")
        ClueField.POSITION -> rawValue
    }
}

data class RecognizedClue(
    val field: ClueField,
    val values: List<String>,
    val confidence: Float,
    val label: String
)

data class Prediction(
    val verdict: Verdict,
    val side: Verdict,
    val probabilityHigher: Double,
    val confidence: Double,
    val unanimous: Boolean,
    val matchesHigher: Int,
    val matchesLower: Int,
    val tiesExcluded: Int,
    val totalPool: Int,
    val discardedClues: List<ClueField>,
    val confirmedCurrentCard: Boolean,
    val higherCards: List<Card> = emptyList(),
    val lowerCards: List<Card> = emptyList()
)

data class CurrentCardRead(
    val ovr: Int?,
    val pos: String?,
    val name: String?,
    val stats: Map<StatKey, Int>
)

data class RoundSnapshot(
    val verdict: Verdict,
    val side: Verdict = Verdict.WAITING,
    val displayPercent: Int? = null,
    val subtitle: String = "Open Higher or Lower in MADFUT 27",
    val cardSummary: String = "Card: —",
    val cluesSummary: String = "Clues: —",
    val poolSummary: String = "Pool: —",
    val skipsLeft: Int? = null,
    val streak: Int? = null,
    val debugLine: String? = null,
    val roundKey: String? = null,
    val lowerBtnNormX: Float? = null,
    val lowerBtnNormY: Float? = null,
    val higherBtnNormX: Float? = null,
    val higherBtnNormY: Float? = null,
    val skipBtnNormX: Float? = null,
    val skipBtnNormY: Float? = null,
    val nextRoundBtnNormX: Float? = null,
    val nextRoundBtnNormY: Float? = null,
    val endScreenBtnLabel: String? = null,
    val endScreenBtnNormX: Float? = null,
    val endScreenBtnNormY: Float? = null,
    val recognizedCluesCount: Int = 0,
    val totalCirclesCount: Int = 0,
    val timerSeconds: Int? = null
)

data class RunStats(
    val runs: Int = 0,
    val bestStreak: Int = 0,
    val totalPoints: Int = 0
)

data class DbStatus(
    val loaded: Boolean,
    val version: String,
    val cardCount: Int,
    val imageCount: Int
)
