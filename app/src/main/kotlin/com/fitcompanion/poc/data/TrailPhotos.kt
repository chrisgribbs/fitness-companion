package com.fitcompanion.poc.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Pictures of the spot you've reached on a virtual walk, from several free sources, best first:
 *  Closest first: photos within 500 m; only if there are none, within 1 km; never further.
 *  1. Wikimedia Commons: geotagged photos.
 *  2. Wikipedia: the main photo of nearby articles (lookouts, beaches, parks, towns), if it's freely licensed on Commons.
 *  3. Only if nothing is within 1 km: Openverse (openly licensed photos incl. Creative Commons Flickr), searched by the
 *     stage's name and labelled "exact spot unknown".
 *  4. Google Street View (optional, your own key).
 * Every candidate goes through the same "scenery only" check (no birds, people, plants…) and is ranked together;
 * "Next photo" steps through the rest. Credits and licences are shown as the licences require. Photos are cached.
 *
 * Only the trail position and the stage's name are sent, never your real location.
 */
class TrailPhotos(private val context: Context) {

    enum class Source(val label: String) { WIKIMEDIA("Wikimedia Commons"), WIKIPEDIA("Wikipedia"), OPENVERSE("Openverse"), STREET_VIEW("Google Street View") }

    data class Photo(
        val bitmap: Bitmap,
        val source: Source,
        /** Attribution line to show under the photo. */
        val credit: String,
        val title: String?,
        val distanceMeters: Double?,
        /** Which of how many photos found for this spot. */
        val index: Int = 0,
        val count: Int = 1,
    )

    /** A photo we could show, before downloading it. */
    private data class Candidate(val url: String, val source: Source, val credit: String, val title: String?, val distanceMeters: Double?,
                                 val score: Int, val cacheName: String)

    private val ua = "FitnessCompanionPersonal/0.1 (github.com/chrisgribbs/fitness-companion)"
    private val cacheDir = File(context.cacheDir, "trail-photos").apply { mkdirs() }
    private val lists = mutableMapOf<String, List<Candidate>>()

    fun clearCache() { lists.clear(); cacheDir.listFiles()?.forEach { it.delete() } }

    /**
     * Photo number [index] for this spot (wraps round). With a Google key and [prefer] = STREET_VIEW, Street View
     * comes first. [placeName] (the stage's name) lets Openverse search by name.
     */
    suspend fun near(lat: Double, lon: Double, googleKey: String?, prefer: Source = Source.WIKIMEDIA,
                     placeName: String? = null, index: Int = 0): Photo? {
        val sv = if (!googleKey.isNullOrBlank() && prefer == Source.STREET_VIEW) runCatching { streetView(lat, lon, googleKey) }.getOrNull() else null
        val web = candidates(lat, lon, placeName)
        val total = web.size + (if (sv != null) 1 else 0)
        if (total == 0) return if (!googleKey.isNullOrBlank()) runCatching { streetView(lat, lon, googleKey) }.getOrNull() else null
        var i = ((index % total) + total) % total
        if (sv != null) { if (i == 0) return sv.copy(index = 0, count = total); i -= 1 }
        // Try this one, then the next few if a download fails.
        for (k in 0 until minOf(4, web.size)) {
            val c = web[(i + k) % web.size]
            val bmp = runCatching { bitmap(c) }.getOrNull() ?: continue
            return Photo(bmp, c.source, c.credit, c.title, c.distanceMeters, (i + k) % web.size + (if (sv != null) 1 else 0), total)
        }
        return null
    }

    private suspend fun candidates(lat: Double, lon: Double, placeName: String?): List<Candidate> = withContext(Dispatchers.IO) {
        val key = "c3:%.3f,%.3f:%s".format(lat, lon, placeName.orEmpty())
        lists[key]?.let { return@withContext it }
        // Closest photos win: within 500 m if there are any; otherwise within 1 km. Nothing further away.
        val geo = runCatching { commonsAndWikipedia(lat, lon) }.getOrDefault(emptyList()).distinctBy { it.url }
        val close = geo.filter { (it.distanceMeters ?: 9e9) <= NEAR_M }
        val ok = close.ifEmpty { geo.filter { (it.distanceMeters ?: 9e9) <= MAX_M } }
        // Only if nothing at all is within 1 km: a photo of the place by name (its exact spot unknown), clearly labelled.
        val all = (if (ok.isNotEmpty()) ok else placeName?.let { runCatching { openverse(it) }.getOrDefault(emptyList()) } ?: emptyList())
            .sortedWith(compareBy<Candidate> { it.distanceMeters ?: 9e9 }.thenByDescending { it.score }).take(12)
        lists[key] = all
        all
    }

    private fun clean(s: String?) = s?.replace(Regex("<[^>]*>"), " ")?.replace(Regex("\\s+"), " ")?.trim().orEmpty()

    // ---- Wikimedia Commons + Wikipedia lead images ------------------------------------------------

    private fun commonsAndWikipedia(lat: Double, lon: Double): List<Candidate> {
        val api = "https://commons.wikimedia.org/w/api.php"
        // Geotagged Commons photos near the spot.
        val geo = getJson("$api?action=query&list=geosearch&gscoord=$lat%7C$lon&gsradius=1000&gsnamespace=6&gslimit=50&format=json")
        val near = mutableMapOf<String, Pair<Double, String?>>() // file title -> (distance, article it illustrates)
        geo.optJSONObject("query")?.optJSONArray("geosearch")?.let { a ->
            for (k in 0 until a.length()) a.getJSONObject(k).let { near[it.getString("title")] = it.optDouble("dist") to null }
        }
        // Main photos of nearby Wikipedia articles (often the best scenic shot of a lookout, beach or park).
        runCatching {
            val wp = getJson("https://en.wikipedia.org/w/api.php?action=query&generator=geosearch&ggscoord=$lat%7C$lon&ggsradius=1000&ggslimit=15" +
                "&prop=pageimages%7Ccoordinates&piprop=name&format=json")
            val pages = wp.optJSONObject("query")?.optJSONObject("pages")
            pages?.keys()?.forEach { id ->
                val pg = pages.getJSONObject(id)
                val img = pg.optString("pageimage").ifBlank { null } ?: return@forEach
                val c = pg.optJSONArray("coordinates")?.optJSONObject(0)
                val d = if (c != null) com.fitcompanion.core.Geo.haversineMeters(lat, lon, c.getDouble("lat"), c.getDouble("lon")) else return@forEach
                near.putIfAbsent("File:" + img.replace('_', ' '), d to pg.optString("title"))
            }
        }
        val titles = near.keys.filter { it.lowercase().let { t -> t.endsWith(".jpg") || t.endsWith(".jpeg") } }
        if (titles.isEmpty()) return emptyList()
        val out = mutableListOf<Candidate>()
        titles.chunked(45).forEach { chunk ->
            // Only freely licensed files on Commons come back; Wikipedia-only (non-free) images are skipped.
            val info = getJson("$api?action=query&prop=imageinfo&iiprop=url%7Csize%7Cextmetadata&iiurlwidth=1200&iiextmetadatafilter=" +
                enc("ObjectName|ImageDescription|Categories|Artist|LicenseShortName") + "&format=json&titles=" + enc(chunk.joinToString("|")))
            val pages = info.optJSONObject("query")?.optJSONObject("pages") ?: return@forEach
            pages.keys().forEach { id ->
                val pg = pages.getJSONObject(id)
                val title = pg.optString("title")
                val ii = pg.optJSONArray("imageinfo")?.optJSONObject(0) ?: return@forEach
                val meta = ii.optJSONObject("extmetadata")
                fun m(k: String) = clean(meta?.optJSONObject(k)?.optString("value"))
                val (dist, article) = near[title] ?: return@forEach
                val text = listOfNotNull(title, m("ObjectName"), m("ImageDescription"), m("Categories"), article).joinToString(" | ")
                // A Wikipedia article's main photo is chosen by editors, so it gets a small boost.
                val score = (com.fitcompanion.core.TrailPhotoScoring.score(text, ii.optInt("width"), ii.optInt("height"), dist, requireScenery = article == null) ?: return@forEach) +
                    (if (article != null) 2 else 0)
                val url = ii.optString("thumburl").ifBlank { return@forEach }
                val src = if (article != null) Source.WIKIPEDIA else Source.WIKIMEDIA
                out += Candidate(url, src, "Photo: ${m("Artist").ifBlank { "Unknown author" }} · ${m("LicenseShortName").ifBlank { "see Wikimedia Commons" }} · Wikimedia Commons",
                    article ?: m("ObjectName").ifBlank { title.removePrefix("File:").substringBeforeLast('.') }, dist, score, "wm-" + pg.optString("pageid"))
            }
        }
        return out
    }

    // ---- Openverse (incl. Creative Commons Flickr photos) -----------------------------------------

    private fun openverse(placeName: String): List<Candidate> {
        val q = placeName.replace(Regex("\\(.*?\\)"), "").trim().ifBlank { return emptyList() }
        val r = getJson("https://api.openverse.org/v1/images/?q=" + enc(q) + "&page_size=20&excluded_source=wikimedia&mature=false")
        val res = r.optJSONArray("results") ?: return emptyList()
        val words = q.lowercase().split(Regex("[^a-z]+")).filter { it.length >= 4 }
        return (0 until res.length()).mapNotNull { k ->
            val o = res.getJSONObject(k)
            val title = clean(o.optString("title"))
            val tags = o.optJSONArray("tags")?.let { t -> (0 until t.length()).joinToString(" ") { t.getJSONObject(it).optString("name") } }.orEmpty()
            val text = "$title | $tags"
            // Must actually be about this place: the title or tags mention the name.
            if (words.isNotEmpty() && words.none { text.lowercase().contains(it) }) return@mapNotNull null
            // No location from Openverse, so it ranks below geotagged photos of similar quality.
            val score = com.fitcompanion.core.TrailPhotoScoring.score(text, o.optInt("width"), o.optInt("height"), 2500.0) ?: return@mapNotNull null
            val lic = o.optString("license").let { l -> when (l) { "cc0" -> "CC0"; "pdm" -> "Public domain"; else -> "CC " + l.uppercase() } } +
                o.optString("license_version").let { if (it.isBlank() || it == "N/A") "" else " $it" }
            val from = o.optString("source").replaceFirstChar { it.uppercase() }
            Candidate(o.optString("url").ifBlank { return@mapNotNull null }, Source.OPENVERSE,
                "Photo: ${o.optString("creator").ifBlank { "Unknown author" }} · $lic · $from via Openverse",
                "${title.ifBlank { q }} (photo of $q, exact spot unknown)", null, score,
                "ov-" + o.optString("id"))
        }
    }

    /** Downloads (once) and decodes a candidate, scaled to about 1200 px wide. */
    private suspend fun bitmap(c: Candidate): Bitmap? = withContext(Dispatchers.IO) {
        val file = File(cacheDir, c.cacheName + ".jpg")
        if (!file.exists()) download(c.url, emptyMap())?.let { file.writeBytes(it) } ?: return@withContext null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 1200) sample *= 2
        BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    // ---- Google Street View ---------------------------------------------------------------------

    private suspend fun streetView(lat: Double, lon: Double, key: String): Photo? = withContext(Dispatchers.IO) {
        val headers = mapOf("X-Android-Package" to context.packageName, "X-Android-Cert" to SHA1_NO_COLONS)
        val loc = "location=$lat,$lon&radius=1000&source=outdoor&key=" + enc(key)
        // Free check: is there a panorama near this point?
        val meta = JSONObject(String(download("https://maps.googleapis.com/maps/api/streetview/metadata?$loc", headers) ?: return@withContext null))
        when (meta.optString("status")) {
            "OK" -> Unit
            "REQUEST_DENIED" -> throw IllegalStateException("Google rejected the key: ${meta.optString("error_message")}")
            else -> return@withContext null
        }
        val bytes = download("https://maps.googleapis.com/maps/api/streetview?size=640x400&$loc", headers) ?: return@withContext null
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext null
        val date = meta.optString("date").ifBlank { null }
        Photo(bmp, Source.STREET_VIEW, "© Google Street View" + (date?.let { " · $it" } ?: ""), null, null)
    }

    /** Checks a Google key with the free metadata call. Returns null if OK, or the problem. */
    suspend fun testGoogleKey(key: String): String? = withContext(Dispatchers.IO) {
        runCatching {
            val headers = mapOf("X-Android-Package" to context.packageName, "X-Android-Cert" to SHA1_NO_COLONS)
            val meta = JSONObject(String(download(
                "https://maps.googleapis.com/maps/api/streetview/metadata?location=-26.6814,153.1210&source=outdoor&key=" + enc(key), headers)
                ?: return@runCatching "No response from Google"))
            when (meta.optString("status")) {
                "OK", "ZERO_RESULTS" -> null
                else -> "${meta.optString("status")}: ${meta.optString("error_message")}"
            }
        }.getOrElse { it.message ?: "Couldn't reach Google" }
    }

    // ---- HTTP -----------------------------------------------------------------------------------

    private fun getJson(url: String) = JSONObject(String(download(url, emptyMap()) ?: error("no response")))

    private fun download(url: String, headers: Map<String, String>): ByteArray? {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.setRequestProperty("User-Agent", ua)
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.connectTimeout = 10_000; c.readTimeout = 20_000
            if (c.responseCode != 200) null else c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    companion object {
        /** Photos within this distance are preferred; only if there are none, up to [MAX_M]. */
        const val NEAR_M = 500.0
        const val MAX_M = 1000.0
        /** The app's signing fingerprint (see app/debug.keystore), sent so an Android-restricted key works. */
        const val SHA1_NO_COLONS = "69CE07EE1292C7224D7E1F44ABD75E3628707183"
    }
}
