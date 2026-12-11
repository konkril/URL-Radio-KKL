/*
 * CoverArtFinder.kt
 * Looks up album art on the internet for a song (iTunes first, Deezer as a second try)
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.cover

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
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

    /** The result of a search: the picture, or nothing; "failed" means the connection failed, so it is worth trying again. */
    class Lookup(val bytes: ByteArray?, val failed: Boolean)

    private var dir: File? = null

    /** Folder where found covers are kept, so they stay available without a connection. */
    fun init(context: Context) {
        if (dir == null) dir = File(context.applicationContext.filesDir, "covers").also { it.mkdirs() }
    }

    fun find(artist: String, title: String): ByteArray? = lookup(artist, title).bytes

    fun lookup(artist: String, title: String): Lookup {
        if (!com.jamal2367.urlradio.PlayerOptions.coversOnline) return Lookup(null, false)
        val a = cleanArtist(artist)
        val t = clean(title)
        if (t.isEmpty()) return Lookup(null, false)
        val key = "$a|$t".lowercase()
        cache.get(key)?.let { return Lookup(it.takeIf { b -> b.isNotEmpty() }, false) }
        readDisk(key)?.let { cache.put(key, it); return Lookup(it, false) }
        var failed = false
        fun <T> attempt(block: () -> T?): T? = try { block() } catch (e: Exception) { failed = true; null }
        val url = attempt { itunes(a, t) }
            ?: attempt { deezer(a, t) }
            // the artist came from a folder name and may be wrong: try the song alone
            ?: if (a.isNotEmpty()) attempt { itunes("", t) } else null
        val bytes = url?.let { attempt { download(it) } }
        if (bytes != null) {
            cache.put(key, bytes)
            writeDisk(key, bytes)
            return Lookup(bytes, false)
        }
        // a failed connection is not remembered as "no cover": the next try may work
        if (failed) return Lookup(null, true)
        cache.put(key, ByteArray(0))
        return Lookup(null, false)
    }

    private fun diskFile(key: String): File? {
        val d = dir ?: return null
        val h = MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
        return File(d, "$h.img")
    }

    private fun readDisk(key: String): ByteArray? = try {
        diskFile(key)?.takeIf { it.exists() && it.length() in 2_000..900_000 }?.readBytes()
    } catch (_: Exception) { null }

    private fun writeDisk(key: String, bytes: ByteArray) {
        try {
            diskFile(key)?.writeBytes(bytes)
            // keeps the folder from growing without limit: the oldest files go first
            val files = dir?.listFiles() ?: return
            if (files.size > 500) files.sortedBy { it.lastModified() }.take(100).forEach { it.delete() }
        } catch (_: Exception) {
        }
    }

    /** A card with the song and the artist, for when no picture exists: the image is there as long as the name is. */
    fun card(artist: String, title: String, size: Int = 500): ByteArray {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val seed = (artist + title).lowercase().hashCode()
        val hue = ((seed.toLong() and 0x7fffffff) % 360).toFloat()
        val top = Color.HSVToColor(floatArrayOf(hue, 0.55f, 0.55f))
        val bottom = Color.HSVToColor(floatArrayOf((hue + 40f) % 360f, 0.7f, 0.22f))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(), top, bottom, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
        paint.shader = null
        // big music note
        paint.color = Color.argb(70, 255, 255, 255)
        paint.textSize = size * 0.62f
        paint.textAlign = Paint.Align.CENTER
        c.drawText("\u266A", size / 2f, size * 0.60f, paint)
        // title and artist
        val pad = size * 0.08f
        val width = (size - 2 * pad).toInt()
        val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = size * 0.08f; isFakeBoldText = true }
        val ap = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(220, 255, 255, 255); textSize = size * 0.058f }
        val tl = StaticLayout.Builder.obtain(displayTitle(title), 0, displayTitle(title).length, tp, width)
            .setMaxLines(3).setEllipsize(TextUtils.TruncateAt.END).setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        val artistText = cleanArtist(artist)
        val al = StaticLayout.Builder.obtain(artistText, 0, artistText.length, ap, width)
            .setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        val total = tl.height + (if (artistText.isNotEmpty()) al.height + size * 0.03f else 0f)
        var y = size - pad - total
        c.save(); c.translate(pad, y); tl.draw(c); c.restore()
        y += tl.height + size * 0.03f
        if (artistText.isNotEmpty()) { c.save(); c.translate(pad, y); al.draw(c); c.restore() }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 88, out)
        bmp.recycle()
        return out.toByteArray()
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
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            return r.body?.string()
        }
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
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val b = r.body?.bytes() ?: return null
            return b.takeIf { it.size in 2_000..900_000 }
        }
    }
}
