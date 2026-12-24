package com.madfut27.hilo.data

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader

/**
 * Loads the MADFUT 27 card database (`cartas.json`, `nomes.json`, and `assets/...`)
 * stored in the app's private files directory (`filesDir/db`).
 */
class CardDatabase(
    val cards: List<Card>,
    val eligibleCards: List<Card>,
    val names: NamesMap,
    val version: String,
    val assetsDir: File,
    val imageCount: Int
) {
    private val cardsByNameKey: Map<String, List<Card>> by lazy {
        cards.groupBy { normalizeName(it.name) }
    }

    /**
     * Attempts to match the OCR-read current card header against the MADFUT 27 DB
     * so we can exclude the exact current card and double-check the stat value.
     */
    fun identifyCurrentCard(read: CurrentCardRead): Card? {
        val ovr = read.ovr ?: return null
        val nameKey = read.name?.let(::normalizeName).orEmpty()
        val byOvr = cards.filter { it.ovr == ovr }
        if (byOvr.isEmpty()) return null

        val narrowed = if (read.pos != null) {
            byOvr.filter { it.pos == read.pos }.ifEmpty { byOvr }
        } else {
            byOvr
        }

        if (nameKey.isNotEmpty()) {
            val exact = narrowed.filter { normalizeName(it.name) == nameKey }
            if (exact.size == 1) return exact.first()
            val fuzzy = narrowed.filter {
                val dbName = normalizeName(it.name)
                dbName.contains(nameKey) || nameKey.contains(dbName)
            }
            if (fuzzy.size == 1) return fuzzy.first()
            if (fuzzy.isNotEmpty()) {
                return pickBestByStats(fuzzy, read.stats)
            }
        }
        return if (read.stats.isNotEmpty()) pickBestByStats(narrowed, read.stats) else null
    }

    private fun pickBestByStats(candidates: List<Card>, stats: Map<StatKey, Int>): Card? {
        if (stats.isEmpty()) return null
        var best: Card? = null
        var bestScore = -1
        for (c in candidates) {
            var score = 0
            for ((k, v) in stats) {
                if (c.statValue(k) == v) score++
            }
            if (score > bestScore) {
                bestScore = score
                best = c
            }
        }
        return if (bestScore >= 2) best else null
    }

    companion object {
        fun dbRoot(context: Context): File = File(context.filesDir, "db")

        fun normalizeName(raw: String): String {
            return raw.lowercase()
                .replace(Regex("[^a-z0-9]"), "")
        }

        fun countAssetImages(assetsDir: File): Int {
            if (!assetsDir.exists()) return 0
            return listOf("clubes", "ligas", "nacoes", "tipos").sumOf { sub ->
                File(assetsDir, sub).listFiles { f -> f.extension.lowercase() == "png" }?.size ?: 0
            }
        }

        fun status(context: Context): DbStatus {
            val root = dbRoot(context)
            val cartasFile = File(root, "cartas.json")
            val manifestFile = File(root, "cards.json")
            if (!cartasFile.exists()) {
                return DbStatus(loaded = false, version = "—", cardCount = 0, imageCount = 0)
            }
            var version = "local"
            var count = 0
            if (manifestFile.exists()) {
                runCatching {
                    val m = JSONObject(manifestFile.readText())
                    version = m.optString("versao", "local")
                    count = m.optInt("cartas", 0)
                }
            }
            if (count == 0) {
                runCatching {
                    JsonReader(BufferedReader(InputStreamReader(FileInputStream(cartasFile), Charsets.UTF_8), 16 * 1024)).use { r ->
                        if (r.peek() == JsonToken.BEGIN_OBJECT) {
                            r.beginObject()
                            while (r.hasNext()) {
                                when (r.nextName()) {
                                    "meta" -> {
                                        r.beginObject()
                                        while (r.hasNext()) {
                                            when (r.nextName()) {
                                                "gerado_em" -> version = r.nextString()
                                                "total" -> count = r.nextInt()
                                                else -> r.skipValue()
                                            }
                                        }
                                        r.endObject()
                                    }
                                    else -> r.skipValue()
                                }
                            }
                            r.endObject()
                        }
                    }
                }
            }
            val images = countAssetImages(File(root, "assets"))
            return DbStatus(loaded = count > 0, version = version, cardCount = count, imageCount = images)
        }

        fun loadFromDisk(context: Context): CardDatabase? {
            val root = dbRoot(context)
            val cartasFile = File(root, "cartas.json")
            val nomesFile = File(root, "nomes.json")
            if (!cartasFile.exists()) return null

            var version = "local"
            val cards = ArrayList<Card>(22000)

            JsonReader(BufferedReader(InputStreamReader(FileInputStream(cartasFile), Charsets.UTF_8), 64 * 1024)).use { r ->
                if (r.peek() != JsonToken.BEGIN_OBJECT) return null
                r.beginObject()
                while (r.hasNext()) {
                    when (r.nextName()) {
                        "meta" -> {
                            r.beginObject()
                            while (r.hasNext()) {
                                when (r.nextName()) {
                                    "gerado_em" -> version = r.nextString()
                                    else -> r.skipValue()
                                }
                            }
                            r.endObject()
                        }
                        "cartas" -> {
                            fun nextStr(jr: JsonReader): String = when (jr.peek()) {
                                JsonToken.STRING, JsonToken.NUMBER -> jr.nextString()
                                JsonToken.BOOLEAN -> jr.nextBoolean().toString()
                                JsonToken.NULL -> { jr.nextNull(); "" }
                                else -> { jr.skipValue(); "" }
                            }
                            fun nextIntSafe(jr: JsonReader): Int = when (jr.peek()) {
                                JsonToken.NUMBER, JsonToken.STRING -> runCatching { jr.nextString().toDouble().toInt() }.getOrDefault(0)
                                JsonToken.NULL -> { jr.nextNull(); 0 }
                                else -> { jr.skipValue(); 0 }
                            }
                            r.beginArray()
                            while (r.hasNext()) {
                                r.beginArray()
                                val id = if (r.hasNext()) nextStr(r) else ""
                                val name = if (r.hasNext()) nextStr(r) else ""
                                val ovr = if (r.hasNext()) nextIntSafe(r) else 0
                                val pos = if (r.hasNext()) nextStr(r).uppercase() else ""
                                val alt = if (r.hasNext()) nextStr(r).uppercase() else ""
                                val pac = if (r.hasNext()) nextIntSafe(r) else 0
                                val sho = if (r.hasNext()) nextIntSafe(r) else 0
                                val pas = if (r.hasNext()) nextIntSafe(r) else 0
                                val dri = if (r.hasNext()) nextIntSafe(r) else 0
                                val def = if (r.hasNext()) nextIntSafe(r) else 0
                                val phy = if (r.hasNext()) nextIntSafe(r) else 0
                                val nationId = if (r.hasNext()) nextIntSafe(r) else 0
                                val leagueId = if (r.hasNext()) nextIntSafe(r) else 0
                                val clubId = if (r.hasNext()) nextIntSafe(r) else 0
                                val type = if (r.hasNext()) nextStr(r).lowercase() else ""
                                val isMan = if (r.hasNext()) nextIntSafe(r) == 1 else false
                                val source = if (r.hasNext()) nextStr(r) else "realm"
                                while (r.hasNext()) r.skipValue()
                                r.endArray()
                                if (id.isNotEmpty()) {
                                    cards.add(
                                        Card(
                                            id = id,
                                            name = name,
                                            ovr = ovr,
                                            pos = pos,
                                            alt = alt,
                                            pac = pac,
                                            sho = sho,
                                            pas = pas,
                                            dri = dri,
                                            def = def,
                                            phy = phy,
                                            nationId = nationId,
                                            leagueId = leagueId,
                                            clubId = clubId,
                                            type = type,
                                            isMan = isMan,
                                            source = source
                                        )
                                    )
                                }
                            }
                            r.endArray()
                        }
                        else -> r.skipValue()
                    }
                }
                r.endObject()
            }

            val names = if (nomesFile.exists()) parseNames(nomesFile.readText()) else NamesMap()
            val assetsDir = File(root, "assets")
            val eligible = cards.filter { it.isEligible }
            return CardDatabase(
                cards = cards,
                eligibleCards = eligible,
                names = names,
                version = version,
                assetsDir = assetsDir,
                imageCount = countAssetImages(assetsDir)
            )
        }

        private fun parseNames(text: String): NamesMap {
            val obj = JSONObject(text)
            fun intMap(key: String): Map<Int, String> {
                val o = obj.optJSONObject(key) ?: return emptyMap()
                val m = HashMap<Int, String>(o.length())
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    k.toIntOrNull()?.let { m[it] = o.optString(k) }
                }
                return m
            }

            fun strMap(key: String): Map<String, String> {
                val o = obj.optJSONObject(key) ?: return emptyMap()
                val m = HashMap<String, String>(o.length())
                val keys = o.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    m[k] = o.optString(k)
                }
                return m
            }

            return NamesMap(
                clubs = intMap("clubes"),
                leagues = intMap("ligas"),
                nations = intMap("nacoes"),
                types = strMap("tipos")
            )
        }
    }
}
