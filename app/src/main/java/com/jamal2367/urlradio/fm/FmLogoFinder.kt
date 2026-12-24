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

    class Found(val bytes: ByteArray, val stationName: String?, val width: Int)

    /**
     * Result of a search: [found] null with [reachable] true means "the internet answered, there is none".
     * [complete] is false when a source did not answer, so that something better may still turn up another day.
     */
    class Result(val found: Found?, val reachable: Boolean, val complete: Boolean)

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
        val bytes = getBiggest(u) ?: throw java.io.IOException("the address answered with an error")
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

    /* The sharpest picture seen so far, and what happened with the sources */
    private class Best(val khz: Int) {
        var bytes: ByteArray? = null
        var width = 0
        var title: String? = null
        var answered = false
        var failed = false
        val good: Boolean get() = width >= FmLogos.GOOD_PX
        private val seen = HashSet<String>()

        /* Downloads one address and keeps it when it is bigger than the best one so far */
        fun offer(url: String, entryTitle: String?, from: String) {
            if (good || !url.startsWith("http") || !seen.add(url) || FmLogos.unwanted(khz, url)) return
            try {
                val b = getBiggest(url)
                answered = true
                val w = if (b != null) widthOf(b) else 0
                com.jamal2367.urlradio.log.AppLog.d("FmLogoFinder", "$khz $from: $w px ${entryTitle?.let { "'$it' " } ?: ""}$url")
                if (b != null && w >= 64 && w > width) { bytes = b; width = w; title = entryTitle }
            } catch (e: Exception) {
                failed = true
            }
        }

        fun source(block: () -> Unit) {
            if (good) return
            try { block(); answered = true } catch (e: Exception) { failed = true }
        }
    }

    /**
     * The sharpest logo of a station. The sources are asked one after the other, the surest ones first, until one
     * gives a picture that is big enough; otherwise the biggest of all is kept. A picture is taken only when its
     * entry names the station: the frequency alone is not enough, in other cities it belongs to somebody else.
     * [name] may be empty (then the frequency has to do); [mhz] is like "96.3". Blocking: call from IO.
     */
    fun find(khz: Int, name: String, mhz: String): Result {
        val best = Best(khz)
        // 1) the addresses known for this frequency
        for (u in FmLogos.of(khz)) best.offer(u, null, "table")
        // 2) TuneIn: the stations of Santiago, then its search
        best.source { regionEntries().filter { fits(it.text, name, mhz) }.take(3).forEach { best.offer(it.image, it.text, "TuneIn Santiago") } }
        if (name.isNotBlank()) {
            best.source { searchTuneInEntries(name).filter { fits(it.text, name, mhz) }.take(3).forEach { best.offer(it.image, it.text, "TuneIn") } }
        }
        // 3) radio directory: icons of the stations of the country
        best.source { searchDirectory(name.ifBlank { mhz }).filter { fits(it.first, name, mhz) }.take(3).forEach { best.offer(it.second, it.first, "Radio Browser") } }
        if (name.isNotBlank()) {
            // 4) an image search: only a squarish picture whose title or page names this very station and its frequency
            best.source {
                webImages(webQuery(name, mhz)).filter { surelyThis(it, name, mhz) && it.width >= FmLogos.GOOD_PX && it.width <= 2000 }
                    .take(4).forEach { best.offer(it.image, it.title.take(60), "image search") }
            }
            // 5) Wikipedia: the picture of the station's page (a name of one common word finds other things there)
            if (strong(name)) best.source { wikipediaImage(name)?.let { best.offer(it.second, it.first, "Wikipedia") } }
        }
        val b = best.bytes
        return Result(if (b != null) Found(b, if (name.isBlank()) best.title else null, best.width) else null, best.answered, !best.failed)
    }

    /* A name that by itself tells a station: two words or a long one. "Mix", "Salsa" or "Flow" need the frequency too. */
    private fun strong(name: String): Boolean {
        val words = plainWords(name).split(' ').filter { it.isNotEmpty() && it !in STOP }
        return words.size >= 2 && words.any { it.length >= 4 && !it.all(Char::isDigit) } || words.any { it.length >= 7 }
    }

    private fun plainWords(s: String): String = norm(s).replace(Regex("[^a-z0-9]+"), " ").trim()

    /* The text carries the station's own words, as whole words */
    private fun named(text: String, name: String): Boolean {
        val t = " " + plainWords(text) + " "
        val tokens = tokens(name)
        if (tokens.isNotEmpty()) return tokens.all { t.contains(" $it ") }
        // names with no word of their own ("La 91", "La N", "H-102") match as a whole
        val whole = plainWords(name)
        return whole.isNotEmpty() && t.contains(" $whole ")
    }

    private fun hasFrequency(text: String, mhz: String): Boolean =
        mhz.isNotEmpty() && Regex("(^|[^0-9])" + mhz.replace(".", "[.,]") + "([^0-9]|$)").containsMatchIn(text)

    private fun fits(entry: String, name: String, mhz: String): Boolean =
        if (name.isBlank()) hasFrequency(entry, mhz) else named(entry, name) && (hasFrequency(entry, mhz) || strong(name))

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

    /* ---- Wikipedia ---- */

    // (page title, picture address)
    private fun wikipediaImage(name: String): Pair<String, String>? {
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
            return p.optString("title") to thumb
        }
        return null
    }

    /* ---- the list the owner picks from ---- */

    /** One picture on offer: what it is, its address, a small version for the list, where it comes from and its size (0 = not known). */
    class Candidate(val title: String, val imageUrl: String, val thumbUrl: String, val source: String, val width: Int = 0, val height: Int = 0)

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
                regionEntries().filter { hasFrequency(it.text, mhz) || (name.isNotBlank() && named(it.text, name)) }
                    .map { Candidate(it.text, it.image, it.image, "TuneIn") }
            }
            if (name.isNotBlank()) jobs += {
                searchTuneInEntries(name).filter { hasFrequency(it.text, mhz) || named(it.text, name) }.map { Candidate(it.text, it.image, it.image, "TuneIn") }
            }
            jobs += {
                searchDirectory(name.ifBlank { mhz }).filter { hasFrequency(it.first, mhz) || (name.isNotBlank() && named(it.first, name)) }
                    .map { Candidate(it.first, it.second, it.second, "Radio Browser") }
            }
        }
        val words = query ?: webQuery(name, mhz)
        jobs += {
            // the ones that are surely this station first; among equals the big and squarish ones
            webImages(words).sortedByDescending {
                (if (surelyThis(it, name, mhz)) 4 else 0) + (if (it.width >= FmLogos.GOOD_PX) 2 else 0) + (if (it.squarish) 1 else 0)
            }.map { Candidate(it.title, it.image, it.thumb, "Internet", it.width, it.height) }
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
        return freq && named(text, name)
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
    fun fetch(url: String): ByteArray? = try { getBiggest(url)?.takeIf { widthOf(it) >= 16 } } catch (e: Exception) { null }

    /*
     * TuneIn keeps each logo in several sizes, told apart by the last letter (g = 600 px, d = 300, q = 145), and as
     * jpg or png: which of the two is not known beforehand, and asking for the wrong one gives an error.
     */
    private val TUNEIN_LOGO = Regex("^(https?://[^/]*(?:tunein|radiotime)\\.com/.*?)[a-z]\\.(jpg|png)(?:\\?.*)?$")

    private fun variants(url: String): List<String> {
        val m = TUNEIN_LOGO.find(url) ?: return listOf(url)
        val base = m.groupValues[1]
        val other = if (m.groupValues[2] == "jpg") "png" else "jpg"
        return (listOf("g", "d", "q").flatMap { listOf("$base$it.${m.groupValues[2]}", "$base$it.$other") } + url).distinct()
    }

    /* The picture of an address, in the biggest size its host has. Null = the host answered that there is none. */
    private fun getBiggest(url: String): ByteArray? {
        val all = variants(url)
        if (all.size == 1) return get(url)
        for (v in all) get(v)?.takeIf { widthOf(it) >= 16 }?.let { return it }
        return null
    }

    /** Width in pixels of a picture (0 or less when it is not one). */
    fun widthOfPicture(bytes: ByteArray): Int = widthOf(bytes)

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
                out += TuneInEntry(text, https)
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

    private val STOP = setOf("radio", "fm", "la", "el", "de", "del", "los", "las", "tele", "mhz", "hd")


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
