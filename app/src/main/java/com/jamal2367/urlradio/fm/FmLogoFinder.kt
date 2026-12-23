/*
 * FmLogoFinder.kt
 * Finds the logo of an FM station on the internet, and draws a stand-in card when there is none
 *
 * Sources, in this order: the table of FmLogos, TuneIn (the list of the stations of Santiago, then its search),
 * the Radio Browser directory, Wikipedia's page picture and, last, an image search (Bing, DuckDuckGo).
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

    // the open directories want to know who asks; picture hosts and image searches answer only to a browser
    private const val UA = "URLRadio/1.0 (Android head unit)"
    private const val UA_BROWSER = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private val RADIO_BROWSER = listOf("https://de1.api.radio-browser.info", "https://nl1.api.radio-browser.info", "https://at1.api.radio-browser.info")

    /**
     * A picture from an address (used when the owner pastes one). The address may also be a web page:
     * then the picture the page itself offers (og:image, twitter:image, touch icon) is taken. Null when there is none.
     */
    fun download(url: String): ByteArray? {
        if (url.startsWith("data:")) return dataUri(url) ?: throw java.io.IOException("the picture in the page could not be read")
        val u = url.trim().let { if (it.startsWith("http://") || it.startsWith("https://")) it else "https://$it" }
        val bytes = get(u) ?: throw java.io.IOException("the address answered with an error")
        if (widthOf(bytes) >= 16) return bytes
        // not a picture: a web page?
        val html = String(bytes, 0, minOf(bytes.size, 400_000), Charsets.UTF_8)
        val img = pageImage(html, u) ?: throw java.io.IOException("no picture found in that address")
        val picture = get(img) ?: throw java.io.IOException("the page's picture did not download")
        return picture.takeIf { widthOf(it) >= 16 } ?: throw java.io.IOException("the page's picture is not usable")
    }

    /* "data:image/jpeg;base64,...": the small pictures of a results page come written in the page itself */
    private fun dataUri(uri: String): ByteArray? = try {
        val comma = uri.indexOf(',')
        if (comma < 0 || !uri.substring(0, comma).contains("base64")) null
        else android.util.Base64.decode(java.net.URLDecoder.decode(uri.substring(comma + 1).replace("+", "%2B"), "UTF-8"), android.util.Base64.DEFAULT)
            .takeIf { widthOf(it) >= 16 }
    } catch (e: Exception) { null }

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

    /** Only the table of known logos (no searching): the picture, or null; throws when there is no internet. */
    fun fromTable(khz: Int): ByteArray? {
        val urls = FmLogos.of(khz)
        if (urls.isEmpty()) return null
        var answered = false
        var last: Exception? = null
        var spare: ByteArray? = null   // a small one, kept in case no big one downloads
        for (u in urls) {
            try {
                val b = get(u)
                answered = true
                val w = if (b != null) widthOf(b) else 0
                com.jamal2367.urlradio.log.AppLog.d("FmLogoFinder", "table $khz: $w px from $u")
                if (b == null || w < 48) continue
                if (w >= 140) return b
                if (spare == null) spare = b
            } catch (e: Exception) {
                last = e
            }
        }
        if (!answered && last != null) throw last
        return spare
    }

    /** [name] may be empty (frequency only); [mhz] is like "96.3". The table is not looked at here. */
    fun find(name: String, mhz: String): Result {
        var reachable = false
        // 1) TuneIn: the stations of Santiago, then its search
        try {
            val region = regionEntries()
            reachable = true
            val fits = region.filter { tuneInFits(it.text, name, mhz) }
            val best = pickBest(fits.map { it.image })
            if (best != null) {
                val title = fits.firstOrNull { it.image == best.second }?.text
                com.jamal2367.urlradio.log.AppLog.d("FmLogoFinder", "TuneIn Santiago: '$title'")
                return Result(Found(best.first, if (name.isBlank()) title else null), true)
            }
        } catch (e: Exception) {
            // no TuneIn answer: the other sources follow
        }
        if (name.isNotBlank()) {
            try {
                val fits = searchTuneInEntries(name).also { reachable = true }.filter { tuneInFits(it.text, name, mhz) }
                val best = pickBest(fits.map { it.image })
                if (best != null) {
                    com.jamal2367.urlradio.log.AppLog.d("FmLogoFinder", "TuneIn: '${fits.firstOrNull { it.image == best.second }?.text}'")
                    return Result(Found(best.first, null), true)
                }
            } catch (e: Exception) {
                // the other sources follow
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
                // no connection or an odd answer
            }
            // 4) an image search: only a squarish picture whose title or page speaks of this very station
            try {
                val hits = webImages(webQuery(name, mhz)).also { reachable = true }
                val sure = hits.filter { surelyThis(it, name, mhz) }.take(4)
                val best = pickBest(sure.map { it.image }) ?: pickBest(sure.map { it.thumb })
                if (best != null) {
                    com.jamal2367.urlradio.log.AppLog.d("FmLogoFinder", "image search: ${best.second}")
                    return Result(Found(best.first, null), true)
                }
            } catch (e: Exception) {
                // the stand-in card is used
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

    /** One picture on offer: what it is, its address, a small version for the list and where it comes from. */
    class Candidate(val title: String, val imageUrl: String, val thumbUrl: String, val source: String)

    /** What is asked to the image searches by default. */
    fun webQuery(name: String, mhz: String, city: String = "Santiago"): String =
        (if (name.isNotBlank()) "$name $mhz FM" else "emisora $mhz FM") + " $city República Dominicana logo"

    /**
     * The pictures the owner can pick from. With [query] null: the known ones, the directories and an image search
     * for the station; with a [query]: only the image search, for those words. Only addresses are collected; whoever
     * shows them downloads them. Blocking: call from IO. Throws when nobody answers.
     */
    fun candidates(khz: Int, name: String, mhz: String, query: String?): List<Candidate> {
        val label = name.ifBlank { "$mhz FM" }
        val jobs = ArrayList<() -> List<Candidate>>()
        if (query == null) {
            jobs += {
                regionEntries().filter { tuneInFits(it.text, name, mhz) || score(it.text, name, mhz) > 0 }
                    .map { Candidate(it.text, it.image, it.image, "TuneIn") }
            }
            if (name.isNotBlank()) jobs += {
                searchTuneInEntries(name).filter { score(it.text, name, mhz) > 0 }.map { Candidate(it.text, it.image, it.image, "TuneIn") }
            }
            jobs += {
                searchDirectory(name.ifBlank { mhz }).filter { score(it.first, name, mhz) > 0 }
                    .map { Candidate(it.first, it.second, it.second, "Radio Browser") }
            }
        }
        val words = query ?: webQuery(name, mhz)
        jobs += {
            webImages(words).sortedByDescending { (if (surelyThis(it, name, mhz)) 2 else 0) + (if (it.squarish) 1 else 0) }
                .map { Candidate(it.title, it.image, it.thumb, "Internet") }
        }
        // all at the same time: the list is ready as soon as the slowest one answers
        val pool = java.util.concurrent.Executors.newFixedThreadPool(jobs.size)
        val out = ArrayList<Candidate>()
        if (query == null) FmLogos.offered(khz).forEach { out += Candidate(label, it, it, "Conocida") }
        var answered = 0
        try {
            val futures = jobs.map { j -> pool.submit(java.util.concurrent.Callable { j() }) }
            val until = System.currentTimeMillis() + 25_000
            for (f in futures) {
                try {
                    out += f.get(maxOf(1L, until - System.currentTimeMillis()), TimeUnit.MILLISECONDS)
                    answered++
                } catch (e: Exception) {
                    com.jamal2367.urlradio.log.AppLog.e("FmPicker", "a source did not answer: ${(e.cause ?: e).javaClass.simpleName}: ${(e.cause ?: e).message}")
                }
            }
        } finally {
            pool.shutdownNow()
        }
        if (answered == 0) throw java.io.IOException("no source answered")
        com.jamal2367.urlradio.log.AppLog.d("FmPicker", "$mhz '$words': ${out.groupBy { it.source }.map { (k, v) -> "$k ${v.size}" }}")
        return out.distinctBy { it.imageUrl }.take(48)
    }

    /* ---- image search ---- */

    private class WebImage(val image: String, val thumb: String, val title: String, val page: String, val width: Int, val height: Int) {
        // a logo is about as wide as high; without a size it may be
        val squarish: Boolean get() = width <= 0 || height <= 0 || width.toFloat() / height in 0.7f..1.5f
    }

    /* The picture's title or page names this station and its frequency (or a name of its own, long enough) */
    private fun surelyThis(w: WebImage, name: String, mhz: String): Boolean {
        if (!w.squarish) return false
        val text = norm(w.title + " " + w.page + " " + w.image)
        // "95.5", "95-5", "95_5" or "955"
        val freq = Regex("(^|[^0-9])" + mhz.replace(".", "[^0-9]?") + "([^0-9]|$)").containsMatchIn(text)
        val tokens = tokens(name)
        val named = if (tokens.isNotEmpty()) tokens.all { text.contains(it) } else text.contains(norm(name))
        return freq && named
    }

    /* Bing first (its page carries the results), DuckDuckGo when Bing gives none. No account or key is needed. */
    private fun webImages(query: String): List<WebImage> {
        var error: Exception? = null
        try {
            val list = bingImages(query)
            if (list.isNotEmpty()) return list
        } catch (e: Exception) { error = e }
        try {
            return duckImages(query)
        } catch (e: Exception) { throw error ?: e }
    }

    private fun bingImages(query: String): List<WebImage> {
        val html = get("https://www.bing.com/images/search?q=${enc(query)}&first=1&mkt=es-US&setlang=es", UA_BROWSER)?.toString(Charsets.UTF_8) ?: return emptyList()
        val out = ArrayList<WebImage>()
        // each result is <a class="iusc" ... m="{&quot;murl&quot;:&quot;...&quot;, ...}">
        for (m in Regex("\\sm=\"(\\{&quot;.*?\\})\"").findAll(html)) {
            try {
                val o = JSONObject(unescape(m.groupValues[1]))
                val image = o.optString("murl")
                if (!image.startsWith("http")) continue
                val thumb = o.optString("turl").ifEmpty { image }
                // the size of the thumbnail is not in the data; the real one is written near ("600 x 600")
                val after = html.substring(m.range.last, minOf(html.length, m.range.last + 2500))
                val size = Regex("(\\d{2,5})\\s*(?:x|\u00D7|&#215;|&times;)\\s*(\\d{2,5})").find(after.substringBefore("&quot;murl"))
                out += WebImage(image, thumb, unescape(o.optString("t")), o.optString("purl"),
                    size?.groupValues?.get(1)?.toIntOrNull() ?: 0, size?.groupValues?.get(2)?.toIntOrNull() ?: 0)
            } catch (e: Exception) {
                // an odd one: the next
            }
        }
        return out
    }

    private fun duckImages(query: String): List<WebImage> {
        val home = "https://duckduckgo.com/?q=${enc(query)}&iax=images&ia=images"
        val page = get(home, UA_BROWSER)?.toString(Charsets.UTF_8) ?: throw java.io.IOException("DuckDuckGo gave no answer")
        val token = Regex("vqd=[\"']?([0-9-]+)").find(page)?.groupValues?.get(1) ?: throw java.io.IOException("DuckDuckGo gave no token")
        val body = get("https://duckduckgo.com/i.js?l=wt-wt&o=json&q=${enc(query)}&vqd=$token&f=,,,&p=1", UA_BROWSER, home)?.toString(Charsets.UTF_8)
            ?: throw java.io.IOException("DuckDuckGo gave no results")
        val arr = JSONObject(body).optJSONArray("results") ?: return emptyList()
        val out = ArrayList<WebImage>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val image = o.optString("image")
            if (!image.startsWith("http")) continue
            out += WebImage(image, o.optString("thumbnail").ifEmpty { image }, o.optString("title"), o.optString("url"), o.optInt("width"), o.optInt("height"))
        }
        return out
    }

    private fun unescape(s: String): String =
        s.replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")

    /** Bytes of a picture for the list (null when it does not download). */
    fun fetch(url: String): ByteArray? = try { get(url)?.takeIf { widthOf(it) >= 16 } } catch (e: Exception) { null }

    private class TuneInEntry(val text: String, val image: String)

    @Volatile private var region: List<TuneInEntry>? = null

    /* Every station of Santiago in TuneIn, in one answer (kept while the app runs). The descriptions there are the
       stations' slogans and seldom name the country, which is why its search alone missed most of them. */
    private fun regionEntries(): List<TuneInEntry> {
        region?.let { return it }
        val body = get("https://opml.radiotime.com/Browse.ashx?id=r100729&render=json")?.toString(Charsets.UTF_8)
            ?: throw java.io.IOException("TuneIn gave no answer")
        val list = tuneInEntries(body, onlyDominican = false)
        com.jamal2367.urlradio.log.AppLog.d("FmLogoFinder", "TuneIn Santiago: ${list.size} stations")
        if (list.isNotEmpty()) region = list
        return list
    }

    private fun searchTuneInEntries(query: String): List<TuneInEntry> {
        val body = get("https://opml.radiotime.com/Search.ashx?render=json&query=${enc(query)}")?.toString(Charsets.UTF_8)
            ?: throw java.io.IOException("TuneIn gave no answer")
        return tuneInEntries(body, onlyDominican = true)
    }

    private fun tuneInEntries(body: String, onlyDominican: Boolean): List<TuneInEntry> {
        val out = ArrayList<TuneInEntry>()
        fun walk(arr: JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                walk(o.optJSONArray("children"))
                val text = o.optString("text")
                val image = o.optString("image").trim()
                val where = norm(text + " " + o.optString("subtext"))
                if (image.isEmpty() || (onlyDominican && !where.contains("dominican"))) continue
                val https = image.replace("http://", "https://")
                // ...q.jpg is the small one; ...g.jpg is the large one
                val big = if (https.endsWith("q.jpg")) https.removeSuffix("q.jpg") + "g.jpg" else https
                out += TuneInEntry(text, big)
            }
        }
        walk(JSONObject(body).optJSONArray("body"))
        return out
    }

    /* ---- helpers ---- */

    private val API_HOSTS = listOf("radio-browser.info", "wikipedia.org", "wikimedia.org", "radiotime.com")

    private fun get(url: String, agent: String? = null, referer: String? = null): ByteArray? {
        val ua = agent ?: if (API_HOSTS.any { url.substringAfter("://").substringBefore('/').endsWith(it) }) UA else UA_BROWSER
        val req = Request.Builder().url(url).header("User-Agent", ua).header("Accept-Language", "es-DO,es;q=0.9")
            .apply { if (referer != null) header("Referer", referer) }.build()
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
