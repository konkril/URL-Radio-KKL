/*
 * CoverArtFinder.kt
 * Looks up album art on the internet for a song (iTunes first, Deezer as a second try)
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.cover

import android.util.LruCache
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** Finds cover art as JPEG/PNG bytes. Blocking: call from a background dispatcher. */
object CoverArtFinder {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    // key -> image bytes, or an empty array when nothing was found (so misses are not repeated)
    private val cache = object : LruCache<String, ByteArray>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size + 64
    }

    /** "Artist - Title" as radio streams send it. Falls back to the whole text as the title. */
    fun split(streamTitle: String): Pair<String, String> {
        val cleaned = streamTitle.trim()
        val i = cleaned.indexOf(" - ")
        return if (i > 0) cleaned.substring(0, i).trim() to cleaned.substring(i + 3).trim()
        else "" to cleaned
    }

    fun find(artist: String, title: String): ByteArray? {
        if (!com.jamal2367.urlradio.PlayerOptions.coversOnline) return null
        val a = cleanArtist(artist)
        val t = clean(title)
        if (t.isEmpty()) return null
        val key = "$a|$t".lowercase()
        cache.get(key)?.let { return it.takeIf { b -> b.isNotEmpty() } }
        val url = runCatching { itunes(a, t) }.getOrNull()
            ?: runCatching { deezer(a, t) }.getOrNull()
            // the artist came from a folder name and may be wrong: try the song alone
            ?: if (a.isNotEmpty()) runCatching { itunes("", t) }.getOrNull() else null
        val bytes = url?.let { runCatching { download(it) }.getOrNull() }
        cache.put(key, bytes ?: ByteArray(0))
        return bytes
    }

    // drops "(feat. X)", "[Remastered]", "- Radio Edit" and similar noise that spoils the search
    private fun clean(s: String): String = s
        .replace(Regex("^\\s*\\d{1,3}\\s*[-._)]\\s*"), "") // leading track number: "01 - Aces High"
        .replace(Regex("\\(.*?\\)|\\[.*?]"), " ")
        .replace(Regex("(?i)\\b(feat|ft)\\.?\\s.*$"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    /** A song title as it is shown: without the track number in front ("10 - Devil's Child" -> "Devil's Child"). */
    fun displayTitle(s: String): String =
        s.replace(Regex("^\\s*\\d{1,3}\\s*[-._)]\\s*"), "").replace(Regex("\\s+"), " ").trim().ifEmpty { s.trim() }

    // folder names like "IRON MAIDEN - DISCOGRAPHY (1980-15) [CHANNEL NEO]" -> "IRON MAIDEN"
    fun cleanArtist(s: String): String {
        var r = clean(s)
        val dash = r.indexOf(" - ")
        if (dash > 0) r = r.substring(0, dash)
        r = r.replace(Regex("(?i)\\b(discograph(y|ia)|discograf[ií]a|complete|collection|colecci[oó]n|greatest hits|flac|mp3)\\b.*$"), " ")
        return r.replace(Regex("\\s+"), " ").trim()
    }

    private fun get(url: String): String? {
        val req = Request.Builder().url(url).header("User-Agent", "URLRadio-Navara/1.0").build()
        client.newCall(req).execute().use { r -> return if (r.isSuccessful) r.body?.string() else null }
    }

    private fun itunes(artist: String, title: String): String? {
        val term = URLEncoder.encode("$artist $title".trim(), "UTF-8")
        val json = JSONObject(get("https://itunes.apple.com/search?term=$term&media=music&entity=song&limit=5") ?: return null)
        val results = json.optJSONArray("results") ?: return null
        for (i in 0 until results.length()) {
            val o = results.getJSONObject(i)
            // when an artist is known it has to be part of the hit - avoids covers of other songs with the same title
            if (artist.isNotEmpty() && !o.optString("artistName").contains(artist.take(8), ignoreCase = true)) continue
            if (artist.isEmpty() && !o.optString("trackName").contains(title.take(12), ignoreCase = true)) continue
            val art = o.optString("artworkUrl100")
            if (art.isNotEmpty()) return art.replace("100x100bb", "600x600bb")
        }
        return null
    }

    private fun deezer(artist: String, title: String): String? {
        val q = if (artist.isNotEmpty()) "artist:\"$artist\" track:\"$title\"" else title
        val json = JSONObject(get("https://api.deezer.com/search?q=" + URLEncoder.encode(q, "UTF-8") + "&limit=1") ?: return null)
        val data = json.optJSONArray("data") ?: return null
        if (data.length() == 0) return null
        return data.getJSONObject(0).optJSONObject("album")?.optString("cover_big")?.takeIf { it.isNotEmpty() }
    }

    private fun download(url: String): ByteArray? {
        val req = Request.Builder().url(url).header("User-Agent", "URLRadio-Navara/1.0").build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return null
            val b = r.body?.bytes() ?: return null
            return b.takeIf { it.size in 2_000..900_000 }
        }
    }
}
