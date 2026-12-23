/*
 * FmLogoFinder.kt
 * Finds the logo of an FM station on the internet, and draws a stand-in card when there is none
 *
 * Sources, in this order: logos known for sure, TuneIn (Dominican stations), the Radio Browser
 * directory (station icons, Dominican Republic first), then Wikipedia's page picture.
 * Blocking: call from a background dispatcher.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.fm

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.text.Normalizer
import java.util.concurrent.TimeUnit

object FmLogoFinder {

    class Found(val bytes: ByteArray, val stationName: String?)

    /** Result of a search: [found] null with [reachable] true means "the internet answered, there is none". */
    class Result(val found: Found?, val reachable: Boolean)

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private const val UA = "URLRadio/1.0 (Android head unit)"
    private val RADIO_BROWSER = listOf("https://de1.api.radio-browser.info", "https://nl1.api.radio-browser.info", "https://at1.api.radio-browser.info")

    // logos known for sure, by frequency ("91.3" -> picture)
    private val KNOWN_LOGOS = mapOf(
        "91.3" to "https://cdn-profiles.tunein.com/s13440/images/logog.jpg",   // La 91
    )

    /**
     * A picture from an address (used when the owner pastes one). The address may also be a web page:
     * then the picture the page itself offers (og:image, twitter:image, touch icon) is taken. Null when there is none.
     */
    fun download(url: String): ByteArray? {
        val u = url.trim().let { if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it" }
        val bytes = get(u) ?: throw java.io.IOException("the address answered with an error")
        if (widthOf(bytes) >= 16) return bytes
        // not a picture: a web page?
        val html = String(bytes, 0, minOf(bytes.size, 400_000), Charsets.UTF_8)
        val img = pageImage(html, u) ?: throw java.io.IOException("no picture found in that address")
        val picture = get(img) ?: throw java.io.IOException("the page's picture did not download")
        return picture.takeIf { widthOf(it) >= 16 } ?: throw java.io.IOException("the page's picture is not usable")
    }

    private fun pageImage(html: String, base: String): String? {
        val metas = Regex("<meta\\s[^>]*>", RegexOption.IGNORE_CASE).findAll(html).map { it.value }.toList()
        fun content(tag: String) = Regex("content\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(tag)?.groupValues?.get(1)
        val wanted = listOf("og:image:secure_url", "og:image", "twitter:image", "twitter:image:src")
        for (w in wanted) {
            val tag = metas.firstOrNull { Regex("(property|name)\\s*=\\s*[\"']" + Regex.escape(w) + "[\"']", RegexOption.IGNORE_CASE).containsMatchIn(it) } ?: continue
            content(tag)?.let { return resolve(base, it) }
        }
        val icon = Regex("<link\\s[^>]*rel\\s*=\\s*[\"'][^\"']*apple-touch-icon[^\"']*[\"'][^>]*>", RegexOption.IGNORE_CASE).find(html)?.value
        icon?.let { tag ->
            Regex("href\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE).find(tag)?.groupValues?.get(1)?.let { return resolve(base, it) }
        }
        return null
    }

    private fun resolve(base: String, ref: String): String =
        try { java.net.URI(base).resolve(ref.trim().replace("&amp;", "&")).toString() } catch (e: Exception) { ref }

    /** [name] may be empty (frequency only); [mhz] is like "96.3". */
    fun find(name: String, mhz: String): Result {
        var reachable = false
        // 0) a logo known for sure
        KNOWN_LOGOS[mhz]?.let { u ->
            try {
                val b = get(u)
                reachable = true
                if (b != null && widthOf(b) >= 64) return Result(Found(b, null), true)
            } catch (e: Exception) {
                // falls through to the searches
            }
        }
        // 1) TuneIn: the Dominican stations with their logos
        if (name.isNotBlank()) {
            try {
                val list = searchTuneIn(name)
                reachable = true
                val fits = list.filter { tuneInFits(it.first, name, mhz) }
                val best = pickBest(fits.map { it.second })
                if (best != null) {
                    val title = fits.firstOrNull { it.second == best.second }?.first
                    return Result(Found(best.first, null), true).also { com.jamal2367.urlradio.log.AppLog.d("FmLogoFinder", "TuneIn: '$title'") }
                }
            } catch (e: Exception) {
                // no TuneIn answer: the other sources follow
            }
        }
        val queries = listOfNotNull(name.takeIf { it.isNotBlank() }, mhz)
        // 2) radio directory: icons of the stations of the country
        for (q in queries) {
            val list = try {
                searchDirectory(q).also { reachable = true }
            } catch (e: Exception) {
                continue
            }
            val ranked = list.sortedByDescending { score(it.first, name, mhz) }
            val best = pickBest(ranked.filter { score(it.first, name, mhz) > 0 }.map { it.second })
            if (best != null) {
                val title = ranked.firstOrNull { it.second == best.second }?.first
                return Result(Found(best.first, title), true)
            }
        }
        // 3) Wikipedia: the picture of the station's page
        if (name.isNotBlank()) {
            try {
                val bytes = wikipediaImage(name)
                reachable = true
                if (bytes != null) return Result(Found(bytes, null), true)
            } catch (e: Exception) {
                // no connection or an odd answer: the stand-in card is used
            }
        }
        return Result(null, reachable)
    }

    /* ---- TuneIn ---- */

    /*
     * A TuneIn entry is taken only when it is surely this station: its text carries the frequency, or the whole
     * name (as words). A short single word ("Salsa", "Digital") needs the frequency: there are many stations like that.
     */
    private fun tuneInFits(entry: String, name: String, mhz: String): Boolean {
        val n = " " + norm(entry).replace(Regex("[^a-z0-9.]+"), " ") + " "
        if (mhz.isNotEmpty() && Regex("(^|[^0-9])" + Regex.escape(mhz) + "([^0-9]|$)").containsMatchIn(n)) return true
        val wanted = norm(name).replace(Regex("[^a-z0-9]+"), " ").trim()
        if (wanted.isEmpty()) return false
        val words = wanted.split(' ').size
        return n.contains(" $wanted ") && (words >= 2 || wanted.length >= 7)
    }

    // (station name, logo url): only Dominican entries; the bigger picture is tried before the small one
    private fun searchTuneIn(query: String): List<Pair<String, String>> {
        val body = get("https://opml.radiotime.com/Search.ashx?render=json&query=${enc(query)}")?.toString(Charsets.UTF_8)
            ?: throw java.io.IOException("TuneIn gave no answer")
        val out = ArrayList<Pair<String, String>>()
        fun walk(arr: JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                walk(o.optJSONArray("children"))
                val text = o.optString("text")
                val image = o.optString("image").trim()
                val where = norm(text + " " + o.optString("subtext"))
                if (image.isEmpty() || !(where.contains("dominican") || where.contains("dominicana"))) continue
                val https = image.replace("http://", "https://")
                // ...q.jpg is the small one; ...g.jpg is the large one
                if (https.endsWith("q.jpg")) out += text to https.removeSuffix("q.jpg") + "g.jpg"
                out += text to https
            }
        }
        walk(JSONObject(body).optJSONArray("body"))
        return out
    }

    /* ---- Radio Browser ---- */

    // (station name, icon url)
    private fun searchDirectory(query: String): List<Pair<String, String>> {
        var last: Exception? = null
        for (host in RADIO_BROWSER) {
            try {
                val url = "$host/json/stations/search?name=${enc(query)}&countrycode=DO&hidebroken=true&limit=25&order=clickcount&reverse=true"
                val body = get(url)?.toString(Charsets.UTF_8) ?: continue
                val arr = JSONArray(body)
                val out = ArrayList<Pair<String, String>>()
                for (i in 0 until arr.length()) {
                    val o: JSONObject = arr.getJSONObject(i)
                    val icon = o.optString("favicon").trim()
                    if (icon.startsWith("http")) out += o.optString("name") to icon
                }
                return out
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: java.io.IOException("no directory answered")
    }

    /* How well a directory entry fits what we are looking for (0 = does not fit) */
    private fun score(entryName: String, name: String, mhz: String): Int {
        val n = norm(entryName)
        var s = 0
        if (mhz.isNotEmpty() && Regex("(^|[^0-9])" + Regex.escape(mhz) + "([^0-9]|$)").containsMatchIn(n)) s += 2
        val tokens = tokens(name)
        if (tokens.isNotEmpty() && tokens.all { n.contains(it) }) s += 3
        // names with no word of their own ("La 91") match as a whole
        else if (tokens.isEmpty() && norm(name).isNotBlank() && n.contains(norm(name))) s += 3
        return s
    }

    /* Downloads the candidates and keeps the sharpest one; the first one that is big enough wins right away */
    private fun pickBest(urls: List<String>): Pair<ByteArray, String>? {
        var best: Pair<ByteArray, String>? = null
        var bestW = 0
        for (u in urls.distinct().take(5)) {
            val bytes = try { get(u) } catch (e: Exception) { null } ?: continue
            val w = widthOf(bytes)
            if (w < 64) continue
            if (w >= 300) return bytes to u
            if (w > bestW) { best = bytes to u; bestW = w }
        }
        return best
    }

    /* ---- Wikipedia ---- */

    private fun wikipediaImage(name: String): ByteArray? {
        val q = "$name radio República Dominicana"
        val url = "https://es.wikipedia.org/w/api.php?action=query&format=json&generator=search&gsrlimit=4" +
            "&gsrsearch=${enc(q)}&prop=pageimages&piprop=thumbnail&pithumbsize=800"
        val body = get(url)?.toString(Charsets.UTF_8) ?: return null
        val pages = JSONObject(body).optJSONObject("query")?.optJSONObject("pages") ?: return null
        val tokens = tokens(name)
        val keys = pages.keys().asSequence().toList()
        // the title has to carry the station's name, otherwise it is some other page
        for (k in keys) {
            val p = pages.getJSONObject(k)
            val title = norm(p.optString("title"))
            val thumb = p.optJSONObject("thumbnail")?.optString("source").orEmpty()
            if (thumb.isEmpty() || tokens.isEmpty() || !tokens.all { title.contains(it) }) continue
            val bytes = get(thumb) ?: continue
            if (widthOf(bytes) >= 150) return bytes
        }
        return null
    }

    /* ---- the list the owner picks from ---- */

    /** One picture on offer: where it comes from, which station it belongs to and how far that is from the car. */
    class Candidate(
        val title: String,
        val place: String,          // province / city as the source writes it, "" when unknown
        val imageUrl: String,
        val source: String,         // "TuneIn", "Radio Browser", "Wikipedia"
        val distanceKm: Double?,    // null when the source gives no position
        val rank: Double,
    )

    /**
     * The pictures that could be this frequency's, from TuneIn, Radio Browser and Wikipedia, best first: the ones
     * whose name fits come first, and among them the ones nearest to [lat], [lon]. Only addresses are collected here;
     * the pictures are downloaded by whoever shows them. Blocking: call from IO. Throws when no source answers at all.
     */
    fun candidates(name: String, mhz: String, lat: Double, lon: Double): List<Candidate> {
        val out = ArrayList<Candidate>()
        var answered = false

        fun add(title: String, place: String, url: String, source: String, geo: Pair<Double, Double>?, fit: Int) {
            if (!url.startsWith("http")) return
            var dist: Double? = geo?.let { FmZone.km(lat, lon, it.first, it.second) }
            if (dist == null) {
                // a place written as text: the distance to the city it names
                FmZone.cityIn(place)?.let { dist = FmZone.km(lat, lon, it.lat, it.lon) }
            }
            val d = dist
            // text that fits weighs most; then the nearer, the better; an unknown place sits in the middle
            val rank = fit * 1000.0 - (d ?: 120.0)
            out += Candidate(title, place, url, source, d, rank)
        }

        // 0) a logo known for sure for this frequency
        KNOWN_LOGOS[mhz]?.let { add(if (name.isNotBlank()) name else "$mhz FM", "", it, "TuneIn", null, 6) }

        // 1) TuneIn: every Dominican entry the search finds; the place comes from the station's description
        val queries = listOfNotNull(name.takeIf { it.isNotBlank() }, "$mhz fm")
        val seenIds = HashSet<String>()
        for (q in queries) {
            try {
                for (e in searchTuneInEntries(q)) {
                    answered = true
                    if (!seenIds.add(e.guideId.ifEmpty { e.image })) continue
                    val fit = (if (tuneInFits(e.text, name, mhz)) 3 else 0) + (if (score(e.text, name, mhz) > 0) 1 else 0)
                    val place = if (e.guideId.isNotEmpty() && seenIds.size <= 8) tuneInPlace(e.guideId) else ""
                    add(e.text, place, e.image, "TuneIn", null, fit)
                }
            } catch (ex: Exception) {
                // the other sources follow
            }
        }

        // 2) Radio Browser: the stations of the country, with province and, often, a position
        for (q in queries.distinct()) {
            try {
                for (e in searchDirectoryFull(q)) {
                    answered = true
                    val sc = score(e.name, name, mhz)
                    if (sc <= 0 && name.isNotBlank()) continue
                    val geo = if (e.lat != null && e.lon != null && !(e.lat == 0.0 && e.lon == 0.0)) e.lat to e.lon else null
                    add(e.name, e.state, e.icon, "Radio Browser", geo, sc)
                }
            } catch (ex: Exception) {
                // next
            }
        }

        // 3) Wikipedia: the picture of the station's page
        if (name.isNotBlank()) {
            try {
                val w = wikipediaImageUrl(name)
                answered = true
                if (w != null) add(w.first, "", w.second, "Wikipedia", null, 2)
            } catch (ex: Exception) {
                // none
            }
        }

        if (!answered) throw java.io.IOException("no source answered")
        return out.distinctBy { it.imageUrl }.sortedByDescending { it.rank }.take(18)
    }

    /** Bytes of a picture for the list (null when it does not download). */
    fun fetch(url: String): ByteArray? = try { get(url)?.takeIf { widthOf(it) >= 16 } } catch (e: Exception) { null }

    private class TuneInEntry(val text: String, val image: String, val guideId: String)

    private fun searchTuneInEntries(query: String): List<TuneInEntry> {
        val body = get("https://opml.radiotime.com/Search.ashx?render=json&query=${enc(query)}")?.toString(Charsets.UTF_8)
            ?: throw java.io.IOException("TuneIn gave no answer")
        val out = ArrayList<TuneInEntry>()
        fun walk(arr: JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                walk(o.optJSONArray("children"))
                val text = o.optString("text")
                val image = o.optString("image").trim()
                val where = norm(text + " " + o.optString("subtext"))
                if (image.isEmpty() || !(where.contains("dominican") || where.contains("dominicana"))) continue
                val https = image.replace("http://", "https://")
                // ...q.jpg is the small one; ...g.jpg is the large one
                val big = if (https.endsWith("q.jpg")) https.removeSuffix("q.jpg") + "g.jpg" else https
                out += TuneInEntry(text, big, o.optString("guide_id"))
            }
        }
        walk(JSONObject(body).optJSONArray("body"))
        return out
    }

    /* The place TuneIn gives for a station ("Santiago, Dominican Republic"), "" when it says none */
    private fun tuneInPlace(guideId: String): String {
        return try {
            val body = get("https://opml.radiotime.com/Describe.ashx?render=json&id=${enc(guideId)}")?.toString(Charsets.UTF_8) ?: return ""
            var found = ""
            fun look(o: Any?) {
                if (found.isNotEmpty()) return
                when (o) {
                    is JSONObject -> {
                        for (k in listOf("location", "current_location")) {
                            val v = o.optString(k).trim()
                            if (v.isNotEmpty()) { found = v; return }
                        }
                        o.keys().forEach { look(o.opt(it)) }
                    }
                    is JSONArray -> for (i in 0 until o.length()) look(o.opt(i))
                }
            }
            look(JSONObject(body).opt("body"))
            found
        } catch (e: Exception) { "" }
    }

    private class DirEntry(val name: String, val icon: String, val state: String, val lat: Double?, val lon: Double?)

    private fun searchDirectoryFull(query: String): List<DirEntry> {
        var last: Exception? = null
        for (host in RADIO_BROWSER) {
            try {
                val url = "$host/json/stations/search?name=${enc(query)}&countrycode=DO&hidebroken=true&limit=30&order=clickcount&reverse=true"
                val body = get(url)?.toString(Charsets.UTF_8) ?: continue
                val arr = JSONArray(body)
                val out = ArrayList<DirEntry>()
                for (i in 0 until arr.length()) {
                    val o: JSONObject = arr.getJSONObject(i)
                    val icon = o.optString("favicon").trim()
                    if (!icon.startsWith("http")) continue
                    val lat = if (o.isNull("geo_lat")) null else o.optDouble("geo_lat")
                    val lon = if (o.isNull("geo_long")) null else o.optDouble("geo_long")
                    out += DirEntry(o.optString("name"), icon, o.optString("state").trim(), lat?.takeIf { !it.isNaN() }, lon?.takeIf { !it.isNaN() })
                }
                return out
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: java.io.IOException("no directory answered")
    }

    /* (page title, picture address) of the Wikipedia page of the station, or null */
    private fun wikipediaImageUrl(name: String): Pair<String, String>? {
        val q = "$name radio República Dominicana"
        val url = "https://es.wikipedia.org/w/api.php?action=query&format=json&generator=search&gsrlimit=4" +
            "&gsrsearch=${enc(q)}&prop=pageimages&piprop=thumbnail&pithumbsize=800"
        val body = get(url)?.toString(Charsets.UTF_8) ?: return null
        val pages = JSONObject(body).optJSONObject("query")?.optJSONObject("pages") ?: return null
        val tokens = tokens(name)
        for (k in pages.keys().asSequence().toList()) {
            val p = pages.getJSONObject(k)
            val title = norm(p.optString("title"))
            val thumb = p.optJSONObject("thumbnail")?.optString("source").orEmpty()
            if (thumb.isEmpty() || tokens.isEmpty() || !tokens.all { title.contains(it) }) continue
            return p.optString("title") to thumb
        }
        return null
    }

    /* ---- helpers ---- */

    private fun get(url: String): ByteArray? {
        val req = Request.Builder().url(url).header("User-Agent", UA).build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return null
            val b = r.body ?: return null
            // a logo is never huge; refuse anything over 6 MB
            if (b.contentLength() > 6_000_000) return null
            return b.bytes().takeIf { it.size <= 6_000_000 }
        }
    }

    private fun widthOf(bytes: ByteArray): Int {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        return o.outWidth
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun norm(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")

    // the words that identify a station: no "radio", "fm", articles or numbers
    private fun tokens(name: String): List<String> =
        norm(name).split(Regex("[^a-z0-9]+")).filter { it.length > 1 && it !in STOP && !it.all(Char::isDigit) }

    private val STOP = setOf("radio", "fm", "la", "el", "de", "del", "los", "las", "tele", "mhz")


    /* ---- stand-in card: used when no logo exists ---- */

    /**
     * A square picture in a colour taken from the name. With a name it shows the name alone (the frequency
     * is already written next to the picture); without one it shows the frequency, big.
     */
    fun card(name: String, mhz: String, size: Int = 700): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val hue = ((name.ifEmpty { mhz }.hashCode() and 0x7fffffff) % 360).toFloat()
        val top = Color.HSVToColor(floatArrayOf(hue, 0.55f, 0.55f))
        val bottom = Color.HSVToColor(floatArrayOf((hue + 30f) % 360f, 0.65f, 0.25f))
        val bg = Paint().apply { shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(), top, bottom, Shader.TileMode.CLAMP) }
        c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bg)

        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val cx = size / 2f
        if (name.isBlank()) {
            // nothing known but the frequency
            white.textSize = size * 0.30f
            c.drawText(mhz.ifEmpty { "FM" }, cx, size * 0.52f, white)
            white.textSize = size * 0.07f
            white.alpha = 200
            c.drawText("FM  \u00B7  MHz", cx, size * 0.62f, white)
            return bmp
        }
        // the name, in as few lines as fit (at most three), as big as possible
        val maxWidth = size * 0.84f
        var ts = size * 0.17f
        var lines: List<String> = listOf(name)
        while (ts >= size * 0.05f) {
            white.textSize = ts
            lines = wrap(name, white, maxWidth)
            if (lines.size <= 3 && lines.all { white.measureText(it) <= maxWidth }) break
            ts -= 2f
        }
        val lineHeight = ts * 1.18f
        var y = size / 2f - (lines.size - 1) * lineHeight / 2f - (white.ascent() + white.descent()) / 2f
        for (line in lines) {
            c.drawText(line, cx, y, white)
            y += lineHeight
        }
        return bmp
    }

    private fun wrap(text: String, paint: Paint, maxWidth: Float): List<String> {
        val out = mutableListOf<String>()
        var line = ""
        for (word in text.split(' ').filter { it.isNotEmpty() }) {
            val tryLine = if (line.isEmpty()) word else "$line $word"
            if (line.isNotEmpty() && paint.measureText(tryLine) > maxWidth) {
                out += line
                line = word
            } else {
                line = tryLine
            }
        }
        if (line.isNotEmpty()) out += line
        return out
    }
}
