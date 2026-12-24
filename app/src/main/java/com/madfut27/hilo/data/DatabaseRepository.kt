package com.madfut27.hilo.data

import android.content.Context
import android.net.Uri
import android.util.JsonReader
import android.util.JsonToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.time.Instant
import java.util.zip.ZipInputStream

/**
 * Manages the MADFUT 27 card database exclusively (NOT EA FC 27):
 *  1. Streaming live sync straight from madfutdata.com/27 + trivela-madfut Firestore + mf-data.b-cdn.net/27
 *     using android.util.JsonReader so ~50 MB realm27.json uses minimal heap memory (no OOM).
 *  2. Auto-unpack bundled assets/cards.zip on first launch.
 *  3. Offline import of cards.zip (from SAF file picker).
 *  4. Download of cards.zip from a user-provided URL.
 */
class DatabaseRepository(private val context: Context) {

    companion object {
        private const val SITE = "https://madfutdata.com"
        private const val FS = "https://firestore.googleapis.com/v1/projects/trivela-madfut/databases/(default)/documents"
        private const val CDN = "https://mf-data.b-cdn.net/27"
        private const val YEAR_PREFIX = "27_"
    }

    suspend fun installBundledDatabaseIfPresent(
        onProgress: (String) -> Unit
    ): DbStatus? = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("mf27_hilo_prefs", Context.MODE_PRIVATE)
        val bundledRev = 2 // Bump when bundled assets/overrides (e.g. Lazio crest 115841) change
        val alreadyLoaded = CardDatabase.status(context).loaded
        if (alreadyLoaded && prefs.getInt("bundled_db_rev", 0) >= bundledRev) {
            return@withContext CardDatabase.status(context)
        }
        val stream = runCatching { context.assets.open("cards.zip") }.getOrNull() ?: return@withContext null
        onProgress("Updating bundled MADFUT 27 database...")
        stream.use { extractZipToDb(it, onProgress) }
        prefs.edit().putInt("bundled_db_rev", bundledRev).apply()
        CardDatabase.status(context)
    }

    suspend fun importCardsZip(
        uri: Uri,
        onProgress: (String) -> Unit
    ): DbStatus = withContext(Dispatchers.IO) {
        onProgress("Reading selected cards.zip...")
        val stream = context.contentResolver.openInputStream(uri)
            ?: error("Could not open selected file.")
        stream.use { extractZipToDb(it, onProgress) }
        CardDatabase.status(context)
    }

    suspend fun downloadCardsZipFromUrl(
        zipUrl: String,
        onProgress: (String) -> Unit
    ): DbStatus = withContext(Dispatchers.IO) {
        val cleanUrl = zipUrl.trim()
        require(cleanUrl.startsWith("https://")) { "URL must start with https://" }
        onProgress("Downloading cards.zip...")
        val tmpZip = File(context.cacheDir, "cards_download.zip")
        try {
            downloadToFile(cleanUrl, tmpZip, referer = null, failOnError = true)
            val sha = sha256(tmpZip)
            onProgress("Extracting database (SHA-256 ${sha.take(8)}...)...")
            tmpZip.inputStream().buffered().use { extractZipToDb(it, onProgress) }
        } finally {
            tmpZip.delete()
        }
        CardDatabase.status(context)
    }

    suspend fun syncLiveFromMadfut27(
        onProgress: (String) -> Unit
    ): DbStatus = withContext(Dispatchers.IO) {
        val root = CardDatabase.dbRoot(context)
        val assetsDir = File(root, "assets")
        assetsDir.mkdirs()

        val cardsById = LinkedHashMap<String, Card>(25000)
        val counts = LinkedHashMap<String, Int>()
        val tmpJson = File(context.cacheDir, "mf27_stream_tmp.json")

        try {
            // 1. Objectives, SBC Groups, Draft League (lowest priority)
            onProgress("Fetching MADFUT 27 objectives & SBCs...")
            for ((fsCol, siteGroup, origem) in listOf(
                Triple("objectives", "objectives", "objectives"),
                Triple("sbcGroups", "sbcGroups", "sbcGroups")
            )) {
                runCatching { streamFirestoreCollection(fsCol, origem, tmpJson, cardsById, counts) }
                collectNumberedJson(siteGroup, origem, tmpJson, cardsById, counts)
            }

            runCatching { streamFirestoreCollection("draftLeagues", "draftLeague", tmpJson, cardsById, counts) }
            runCatching {
                downloadToFile("$SITE/27/json/draftLeague.json", tmpJson, referer = "$SITE/", failOnError = true)
                streamPlayersFile(tmpJson, "draftLeague", cardsById, counts)
            }

            // 2. Base realm27.json database (~50 MB) — streamed to disk, parsed via JsonReader!
            onProgress("Downloading realm27.json (~50 MB)...")
            downloadToFile("$SITE/27/json/realm27.json", tmpJson, referer = "$SITE/", timeoutMs = 120_000, failOnError = true)
            onProgress("Parsing realm27.json...")
            streamPlayersFile(tmpJson, "realm", cardsById, counts)

            // 3. Latest Firestore updates (highest priority)
            onProgress("Fetching latest MADFUT 27 updates...")
            runCatching { streamFirestoreCollection("updates", "updates", tmpJson, cardsById, counts) }
        } finally {
            tmpJson.delete()
        }

        if (cardsById.size < 1000) {
            error("Too few MADFUT 27 cards received (${cardsById.size}). Check your connection.")
        }

        // 4. Name mappings & card designs
        onProgress("Fetching club, league, nation mappings (${cardsById.size} cards)...")
        val mappings = parseMappings(runCatching { fetchText("$SITE/27/js/Mappings.js") }.getOrDefault(""))
        val designs = readDesigns(tmpJson)
        tmpJson.delete()

        val tiposUsed = sortedSetOf<String>()
        val clubsUsed = sortedSetOf<Int>()
        val leaguesUsed = sortedSetOf<Int>()
        val nationsUsed = sortedSetOf<Int>()

        for (c in cardsById.values) {
            if (c.type.isNotEmpty()) tiposUsed.add(c.type)
            if (c.isEligible) {
                if (c.nationId > 0) nationsUsed.add(c.nationId)
                if (c.leagueId > 0) leaguesUsed.add(c.leagueId)
                if (c.clubId > 0) clubsUsed.add(c.clubId)
            }
        }

        val now = Instant.now().toString()
        onProgress("Saving ${cardsById.size} MADFUT 27 cards...")
        writeCartasJsonStreaming(File(root, "cartas.json"), now, counts, cardsById.values)

        val tiposObj = JSONObject()
        for (t in tiposUsed) {
            tiposObj.put(t, designs[t]?.first ?: t.replace("_", " ").replaceFirstChar { it.uppercase() })
        }
        val nomesRoot = JSONObject()
            .put("clubes", JSONObject(mappings["clubes"] ?: emptyMap<String, String>()))
            .put("ligas", JSONObject(mappings["ligas"] ?: emptyMap<String, String>()))
            .put("nacoes", JSONObject(mappings["nacoes"] ?: emptyMap<String, String>()))
            .put("tipos", tiposObj)
        File(root, "nomes.json").writeText(nomesRoot.toString())

        // 5. Download only missing clue PNGs in parallel
        val tasks = ArrayList<Pair<String, File>>()
        for (cid in clubsUsed) {
            val f = File(assetsDir, "clubes/$cid.png")
            if (!f.exists()) tasks.add("$CDN/Badges/Clubs/club_small_$cid.png" to f)
        }
        for (lid in leaguesUsed) {
            val f = File(assetsDir, "ligas/$lid.png")
            if (!f.exists()) tasks.add("$CDN/Badges/Leagues/league_small_$lid.png" to f)
        }
        for (nid in nationsUsed) {
            val f = File(assetsDir, "nacoes/$nid.png")
            if (!f.exists()) tasks.add("$CDN/Badges/Nations/nation_small_$nid.png" to f)
        }
        for (t in tiposUsed) {
            val url = designs[t]?.second ?: continue
            val f = File(assetsDir, "tipos/$t.png")
            if (!f.exists()) tasks.add(url to f)
        }

        if (tasks.isNotEmpty()) {
            onProgress("Downloading ${tasks.size} new clue icons...")
            val sem = Semaphore(10)
            var done = 0
            coroutineScope {
                tasks.map { (url, dest) ->
                    async(Dispatchers.IO) {
                        sem.withPermit {
                            runCatching { downloadToFile(url, dest, referer = "$SITE/") }
                            synchronized(tasks) {
                                done++
                                if (done % 50 == 0 || done == tasks.size) {
                                    onProgress("Downloading icons ($done/${tasks.size})...")
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
        }

        val imageCount = CardDatabase.countAssetImages(assetsDir)
        val manifest = JSONObject()
            .put("versao", now)
            .put("cartas", cardsById.size)
            .put("imagens", imageCount)
        File(root, "cards.json").writeText(manifest.toString())

        CardDatabase.status(context)
    }

    /** Writes cartas.json directly to disk without building a giant JSONArray in RAM. */
    private fun writeCartasJsonStreaming(
        dest: File,
        generatedAt: String,
        counts: Map<String, Int>,
        cards: Collection<Card>
    ) {
        val fontesObj = JSONObject()
        for ((k, v) in counts) fontesObj.put(k, v)
        val metaJson = JSONObject()
            .put("gerado_em", generatedAt)
            .put("total", cards.size)
            .put("fontes", fontesObj)
            .toString()

        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        BufferedWriter(OutputStreamWriter(FileOutputStream(tmp), Charsets.UTF_8), 64 * 1024).use { w ->
            w.write("{\"meta\":")
            w.write(metaJson)
            w.write(",\"colunas\":[\"id\",\"nome\",\"ovr\",\"pos\",\"alt\",\"pac\",\"sho\",\"pas\",\"dri\",\"def\",\"phy\",\"nacao\",\"liga\",\"clube\",\"tipo\",\"homem\",\"origem\"],\"cartas\":[")
            var first = true
            for (c in cards) {
                if (!first) w.write(",")
                first = false
                w.write("[")
                w.write(JSONObject.quote(c.id)); w.write(",")
                w.write(JSONObject.quote(c.name)); w.write(",")
                w.write(c.ovr.toString()); w.write(",")
                w.write(JSONObject.quote(c.pos)); w.write(",")
                w.write(JSONObject.quote(c.alt)); w.write(",")
                w.write(c.pac.toString()); w.write(",")
                w.write(c.sho.toString()); w.write(",")
                w.write(c.pas.toString()); w.write(",")
                w.write(c.dri.toString()); w.write(",")
                w.write(c.def.toString()); w.write(",")
                w.write(c.phy.toString()); w.write(",")
                w.write(c.nationId.toString()); w.write(",")
                w.write(c.leagueId.toString()); w.write(",")
                w.write(c.clubId.toString()); w.write(",")
                w.write(JSONObject.quote(c.type)); w.write(",")
                w.write(if (c.isMan) "1" else "0"); w.write(",")
                w.write(JSONObject.quote(c.source))
                w.write("]")
            }
            w.write("]}")
        }
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
    }

    private fun extractZipToDb(input: InputStream, onProgress: (String) -> Unit) {
        val root = CardDatabase.dbRoot(context)
        val tempRoot = File(context.cacheDir, "db_extract_${System.currentTimeMillis()}")
        tempRoot.mkdirs()

        val canonicalBase = tempRoot.canonicalPath + File.separator
        var extracted = 0
        ZipInputStream(BufferedInputStream(input)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val safeName = entry.name.replace('\\', '/').trimStart('/')
                    if (safeName == "cartas.json" || safeName == "nomes.json" ||
                        (safeName.startsWith("assets/") && safeName.endsWith(".png"))
                    ) {
                        val outFile = File(tempRoot, safeName)
                        if (!outFile.canonicalPath.startsWith(canonicalBase)) {
                            error("Unsafe zip path: $safeName")
                        }
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out -> zis.copyTo(out) }
                        extracted++
                        if (extracted % 250 == 0) {
                            onProgress("Extracted $extracted files...")
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        if (!File(tempRoot, "cartas.json").exists()) {
            tempRoot.deleteRecursively()
            error("Selected zip does not contain cartas.json")
        }

        if (root.exists()) root.deleteRecursively()
        if (!tempRoot.renameTo(root)) {
            tempRoot.copyRecursively(root, overwrite = true)
            tempRoot.deleteRecursively()
        }
    }

    /** Streams a paginated Firestore collection directly into Card objects without giant DOM trees. */
    private fun streamFirestoreCollection(
        collection: String,
        origem: String,
        tmpFile: File,
        cardsById: MutableMap<String, Card>,
        counts: MutableMap<String, Int>
    ) {
        var pageToken = ""
        while (true) {
            val url = buildString {
                append("$FS/$collection?pageSize=300")
                if (pageToken.isNotEmpty()) append("&pageToken=").append(pageToken)
            }
            downloadToFile(url, tmpFile, referer = "$SITE/", timeoutMs = 45_000, failOnError = true)
            var nextToken = ""
            JsonReader(BufferedReader(InputStreamReader(FileInputStream(tmpFile), Charsets.UTF_8), 32 * 1024)).use { r ->
                if (r.peek() != JsonToken.BEGIN_OBJECT) return
                r.beginObject()
                while (r.hasNext()) {
                    when (r.nextName()) {
                        "documents" -> {
                            if (r.peek() == JsonToken.BEGIN_ARRAY) {
                                r.beginArray()
                                while (r.hasNext()) {
                                    readFirestoreDocPlayers(r, origem, filterPrefix = true, cardsById, counts)
                                }
                                r.endArray()
                            } else r.skipValue()
                        }
                        "nextPageToken" -> nextToken = readScalarAsString(r).orEmpty()
                        else -> r.skipValue()
                    }
                }
                r.endObject()
            }
            if (nextToken.isEmpty()) break
            pageToken = nextToken
        }
    }

    private fun readFirestoreDocPlayers(
        r: JsonReader,
        origem: String,
        filterPrefix: Boolean,
        cardsById: MutableMap<String, Card>,
        counts: MutableMap<String, Int>
    ) {
        if (r.peek() != JsonToken.BEGIN_OBJECT) {
            r.skipValue()
            return
        }
        var docName = ""
        val docCards = ArrayList<Card>()
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "name" -> docName = readScalarAsString(r).orEmpty()
                "fields" -> readFieldsObjectForPlayers(r, origem, docCards)
                else -> r.skipValue()
            }
        }
        r.endObject()
        if (!filterPrefix || docName.substringAfterLast('/').startsWith(YEAR_PREFIX)) {
            for (c in docCards) {
                cardsById[c.id] = c
                counts[origem] = (counts[origem] ?: 0) + 1
            }
        }
    }

    private fun collectNumberedJson(
        group: String,
        origem: String,
        tmpFile: File,
        cardsById: MutableMap<String, Card>,
        counts: MutableMap<String, Int>
    ) {
        var errors = 0
        for (n in 1..40) {
            val ok = runCatching {
                downloadToFile("$SITE/27/json/$group/27_$n.json", tmpFile, referer = "$SITE/", timeoutMs = 20_000, failOnError = true)
                streamPlayersFile(tmpFile, origem, cardsById, counts)
                true
            }.getOrDefault(false)
            if (!ok) {
                errors++
                if (errors >= 2) break
            } else {
                errors = 0
            }
        }
    }

    /** Streaming parser supporting both top-level arrays `[...]` and `{ fields: { players: ... } }` or `{ players: [...] }`. */
    private fun streamPlayersFile(
        file: File,
        origem: String,
        cardsById: MutableMap<String, Card>,
        counts: MutableMap<String, Int>
    ) {
        JsonReader(BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8), 64 * 1024)).use { r ->
            when (r.peek()) {
                JsonToken.BEGIN_ARRAY -> {
                    r.beginArray()
                    while (r.hasNext()) {
                        readPlayerObject(r, origem)?.let { c ->
                            cardsById[c.id] = c
                            counts[origem] = (counts[origem] ?: 0) + 1
                        }
                    }
                    r.endArray()
                }
                JsonToken.BEGIN_OBJECT -> {
                    val out = ArrayList<Card>()
                    r.beginObject()
                    while (r.hasNext()) {
                        when (r.nextName()) {
                            "fields" -> readFieldsObjectForPlayers(r, origem, out)
                            "players" -> readPlayersValue(r, origem, out)
                            "documents" -> {
                                if (r.peek() == JsonToken.BEGIN_ARRAY) {
                                    r.beginArray()
                                    while (r.hasNext()) {
                                        readFirestoreDocPlayers(r, origem, filterPrefix = false, cardsById, counts)
                                    }
                                    r.endArray()
                                } else r.skipValue()
                            }
                            else -> r.skipValue()
                        }
                    }
                    r.endObject()
                    for (c in out) {
                        cardsById[c.id] = c
                        counts[origem] = (counts[origem] ?: 0) + 1
                    }
                }
                else -> r.skipValue()
            }
        }
    }

    private fun readFieldsObjectForPlayers(r: JsonReader, origem: String, out: MutableList<Card>) {
        if (r.peek() != JsonToken.BEGIN_OBJECT) {
            r.skipValue()
            return
        }
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "players" -> readPlayersValue(r, origem, out)
                else -> r.skipValue()
            }
        }
        r.endObject()
    }

    private fun readPlayersValue(r: JsonReader, origem: String, out: MutableList<Card>) {
        when (r.peek()) {
            JsonToken.BEGIN_ARRAY -> {
                r.beginArray()
                while (r.hasNext()) {
                    readPlayerObject(r, origem)?.let(out::add)
                }
                r.endArray()
            }
            JsonToken.BEGIN_OBJECT -> {
                r.beginObject()
                while (r.hasNext()) {
                    when (r.nextName()) {
                        "arrayValue" -> {
                            if (r.peek() == JsonToken.BEGIN_OBJECT) {
                                r.beginObject()
                                while (r.hasNext()) {
                                    when (r.nextName()) {
                                        "values" -> {
                                            if (r.peek() == JsonToken.BEGIN_ARRAY) {
                                                r.beginArray()
                                                while (r.hasNext()) {
                                                    readPlayerObject(r, origem)?.let(out::add)
                                                }
                                                r.endArray()
                                            } else r.skipValue()
                                        }
                                        else -> r.skipValue()
                                    }
                                }
                                r.endObject()
                            } else r.skipValue()
                        }
                        else -> r.skipValue()
                    }
                }
                r.endObject()
            }
            else -> r.skipValue()
        }
    }

    /** Reads either a raw player JSON object or a Firestore `{"mapValue": {"fields": {...}}}` object. */
    private fun readPlayerObject(r: JsonReader, origem: String): Card? {
        if (r.peek() != JsonToken.BEGIN_OBJECT) {
            r.skipValue()
            return null
        }

        var id: String? = null
        var name: String? = null
        var ovr: Int? = null
        var pos = ""
        var alt = ""
        var pac = 0; var sho = 0; var pas = 0; var dri = 0; var def = 0; var phy = 0
        var nationId = 0; var leagueId = 0; var clubId = 0
        var type = ""
        var isMan = false

        var wrappedCard: Card? = null
        var hasMapValue = false

        r.beginObject()
        while (r.hasNext()) {
            when (val key = r.nextName()) {
                "mapValue" -> {
                    hasMapValue = true
                    if (r.peek() == JsonToken.BEGIN_OBJECT) {
                        r.beginObject()
                        while (r.hasNext()) {
                            when (r.nextName()) {
                                "fields" -> wrappedCard = readPlayerObject(r, origem)
                                else -> r.skipValue()
                            }
                        }
                        r.endObject()
                    } else r.skipValue()
                }
                "id" -> id = readScalarAsString(r)?.takeIf { it.isNotBlank() }
                "name" -> name = readScalarAsString(r)?.trim()?.takeIf { it.isNotBlank() }
                "rating" -> ovr = readScalarAsInt(r)
                "position" -> pos = readScalarAsString(r)?.trim()?.uppercase().orEmpty()
                "altPositions" -> alt = readScalarAsString(r)?.trim()?.uppercase().orEmpty()
                "PAC" -> pac = readScalarAsInt(r) ?: 0
                "SHO" -> sho = readScalarAsInt(r) ?: 0
                "PAS" -> pas = readScalarAsInt(r) ?: 0
                "DRI" -> dri = readScalarAsInt(r) ?: 0
                "DEF" -> def = readScalarAsInt(r) ?: 0
                "PHY" -> phy = readScalarAsInt(r) ?: 0
                "nationId" -> nationId = readScalarAsInt(r) ?: 0
                "leagueId" -> leagueId = readScalarAsInt(r) ?: 0
                "clubId" -> clubId = readScalarAsInt(r) ?: 0
                "color" -> type = readScalarAsString(r)?.trim()?.lowercase().orEmpty()
                "man" -> isMan = readScalarAsBool(r)
                else -> r.skipValue()
            }
        }
        r.endObject()

        if (hasMapValue) return wrappedCard
        val safeId = id ?: return null
        val safeName = name ?: return null
        val safeOvr = ovr ?: return null

        return Card(
            id = safeId,
            name = safeName,
            ovr = safeOvr,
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
            source = origem
        )
    }

    private fun readScalarAsString(r: JsonReader): String? = when (r.peek()) {
        JsonToken.STRING -> r.nextString()
        JsonToken.NUMBER -> r.nextString()
        JsonToken.BOOLEAN -> r.nextBoolean().toString()
        JsonToken.NULL -> { r.nextNull(); null }
        JsonToken.BEGIN_OBJECT -> {
            var out: String? = null
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "stringValue", "integerValue", "doubleValue" -> out = readScalarAsString(r)
                    "booleanValue" -> out = r.nextBoolean().toString()
                    "nullValue" -> { r.nextNull(); out = null }
                    else -> r.skipValue()
                }
            }
            r.endObject()
            out
        }
        else -> { r.skipValue(); null }
    }

    private fun readScalarAsInt(r: JsonReader): Int? = when (r.peek()) {
        JsonToken.NUMBER -> runCatching { r.nextString().toDouble().toInt() }.getOrNull()
        JsonToken.STRING -> runCatching { r.nextString().toDouble().toInt() }.getOrNull()
        JsonToken.NULL -> { r.nextNull(); null }
        JsonToken.BEGIN_OBJECT -> {
            var out: Int? = null
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "integerValue", "doubleValue", "stringValue" -> out = readScalarAsInt(r)
                    "nullValue" -> { r.nextNull(); out = null }
                    else -> r.skipValue()
                }
            }
            r.endObject()
            out
        }
        else -> { r.skipValue(); null }
    }

    private fun readScalarAsBool(r: JsonReader): Boolean = when (r.peek()) {
        JsonToken.BOOLEAN -> r.nextBoolean()
        JsonToken.STRING -> r.nextString().equals("true", ignoreCase = true)
        JsonToken.NULL -> { r.nextNull(); false }
        JsonToken.BEGIN_OBJECT -> {
            var out = false
            r.beginObject()
            while (r.hasNext()) {
                when (r.nextName()) {
                    "booleanValue" -> out = r.nextBoolean()
                    else -> r.skipValue()
                }
            }
            r.endObject()
            out
        }
        else -> { r.skipValue(); false }
    }

    private fun parseMappings(js: String): Map<String, Map<String, String>> {
        val result = HashMap<String, Map<String, String>>()
        val keyMap = mapOf(
            "clubIdToName" to "clubes",
            "leagueIdToName" to "ligas",
            "nationIdToName" to "nacoes"
        )
        val blockRe = Regex("""export\s+const\s+(\w+)\s*=\s*(\{.*?\})\s*;""", RegexOption.DOT_MATCHES_ALL)
        val pairRe = Regex(""""?(\d+)"?\s*:\s*"((?:[^"\\]|\\.)*)"""")
        for (m in blockRe.findAll(js)) {
            val target = keyMap[m.groupValues[1]] ?: continue
            val body = m.groupValues[2]
            val entries = LinkedHashMap<String, String>()
            val cleaned = body.replace(Regex(""",\s*\}"""), "}")
            val parsed = runCatching { JSONObject(cleaned) }.getOrNull()
            if (parsed != null) {
                val keys = parsed.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    entries[k] = parsed.optString(k)
                }
            } else {
                for (pm in pairRe.findAll(body)) {
                    entries[pm.groupValues[1]] = pm.groupValues[2]
                }
            }
            result[target] = entries
        }
        return result
    }

    private fun readDesigns(tmpFile: File): Map<String, Pair<String, String>> {
        val designs = HashMap<String, Pair<String, String>>()
        fun ingestFile() {
            JsonReader(BufferedReader(InputStreamReader(FileInputStream(tmpFile), Charsets.UTF_8), 32 * 1024)).use { r ->
                if (r.peek() != JsonToken.BEGIN_OBJECT) return
                r.beginObject()
                while (r.hasNext()) {
                    when (r.nextName()) {
                        "documents" -> {
                            if (r.peek() == JsonToken.BEGIN_ARRAY) {
                                r.beginArray()
                                while (r.hasNext()) readDesignDoc(r, designs)
                                r.endArray()
                            } else r.skipValue()
                        }
                        "fields" -> readDesignFields(r, designs)
                        else -> r.skipValue()
                    }
                }
                r.endObject()
            }
        }
        runCatching {
            downloadToFile("$SITE/27/json/color.json", tmpFile, referer = "$SITE/", failOnError = true)
            ingestFile()
        }
        var pageToken = ""
        runCatching {
            while (true) {
                val url = buildString {
                    append("$FS/images?pageSize=300")
                    if (pageToken.isNotEmpty()) append("&pageToken=").append(pageToken)
                }
                downloadToFile(url, tmpFile, referer = "$SITE/", failOnError = true)
                var next = ""
                JsonReader(BufferedReader(InputStreamReader(FileInputStream(tmpFile), Charsets.UTF_8), 32 * 1024)).use { r ->
                    if (r.peek() != JsonToken.BEGIN_OBJECT) return@runCatching
                    r.beginObject()
                    while (r.hasNext()) {
                        when (r.nextName()) {
                            "documents" -> {
                                if (r.peek() == JsonToken.BEGIN_ARRAY) {
                                    r.beginArray()
                                    while (r.hasNext()) readDesignDoc(r, designs)
                                    r.endArray()
                                } else r.skipValue()
                            }
                            "nextPageToken" -> next = readScalarAsString(r).orEmpty()
                            else -> r.skipValue()
                        }
                    }
                    r.endObject()
                }
                if (next.isEmpty()) break
                pageToken = next
            }
        }
        return designs
    }

    private fun readDesignDoc(r: JsonReader, designs: MutableMap<String, Pair<String, String>>) {
        if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); return }
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "fields" -> readDesignFields(r, designs)
                else -> r.skipValue()
            }
        }
        r.endObject()
    }

    private fun readDesignFields(r: JsonReader, designs: MutableMap<String, Pair<String, String>>) {
        if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); return }
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "images" -> {
                    if (r.peek() == JsonToken.BEGIN_OBJECT) {
                        r.beginObject()
                        while (r.hasNext()) {
                            when (r.nextName()) {
                                "arrayValue" -> {
                                    if (r.peek() == JsonToken.BEGIN_OBJECT) {
                                        r.beginObject()
                                        while (r.hasNext()) {
                                            when (r.nextName()) {
                                                "values" -> {
                                                    if (r.peek() == JsonToken.BEGIN_ARRAY) {
                                                        r.beginArray()
                                                        while (r.hasNext()) readDesignEntry(r, designs)
                                                        r.endArray()
                                                    } else r.skipValue()
                                                }
                                                else -> r.skipValue()
                                            }
                                        }
                                        r.endObject()
                                    } else r.skipValue()
                                }
                                else -> r.skipValue()
                            }
                        }
                        r.endObject()
                    } else r.skipValue()
                }
                else -> r.skipValue()
            }
        }
        r.endObject()
    }

    private fun readDesignEntry(r: JsonReader, designs: MutableMap<String, Pair<String, String>>) {
        if (r.peek() != JsonToken.BEGIN_OBJECT) { r.skipValue(); return }
        var id: String? = null
        var name: String? = null
        var micro: String? = null
        var small: String? = null
        r.beginObject()
        while (r.hasNext()) {
            when (r.nextName()) {
                "mapValue" -> {
                    if (r.peek() == JsonToken.BEGIN_OBJECT) {
                        r.beginObject()
                        while (r.hasNext()) {
                            when (r.nextName()) {
                                "fields" -> {
                                    if (r.peek() == JsonToken.BEGIN_OBJECT) {
                                        r.beginObject()
                                        while (r.hasNext()) {
                                            when (r.nextName()) {
                                                "id" -> id = readScalarAsString(r)
                                                "name" -> name = readScalarAsString(r)
                                                "url_micro" -> micro = readScalarAsString(r)
                                                "url_small" -> small = readScalarAsString(r)
                                                else -> r.skipValue()
                                            }
                                        }
                                        r.endObject()
                                    } else r.skipValue()
                                }
                                else -> r.skipValue()
                            }
                        }
                        r.endObject()
                    } else r.skipValue()
                }
                else -> r.skipValue()
            }
        }
        r.endObject()
        val did = (id ?: name)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return
        val url = micro?.trim()?.takeIf { it.isNotEmpty() } ?: small?.trim()?.takeIf { it.isNotEmpty() } ?: return
        designs[did] = (name?.trim().orEmpty().ifEmpty { did }) to url
    }

    private fun fetchText(url: String, timeoutMs: Int = 35_000): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", "Mozilla/5.0 (compatible; MF27HiLoOverlay/1.0)")
            setRequestProperty("Referer", "$SITE/")
            setRequestProperty("Accept", "*/*")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) error("HTTP $code for $url")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadToFile(
        url: String,
        dest: File,
        referer: String?,
        timeoutMs: Int = 45_000,
        failOnError: Boolean = false
    ) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 25_000
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", "Mozilla/5.0 (compatible; MF27HiLoOverlay/1.0)")
            if (referer != null) setRequestProperty("Referer", referer)
            setRequestProperty("Accept", "*/*")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                if (failOnError) error("HTTP $code for $url")
                return
            }
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, "${dest.name}.tmp")
            conn.inputStream.buffered().use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output, bufferSize = 32 * 1024) }
            }
            if (tmp.length() >= 50) {
                if (dest.exists()) dest.delete()
                tmp.renameTo(dest)
            } else {
                tmp.delete()
                if (failOnError) error("Empty response from $url")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
