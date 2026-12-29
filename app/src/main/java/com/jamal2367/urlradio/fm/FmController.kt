/*
 * FmController.kt
 * Follows the head unit's own FM tuner app (com.acloud.stub.extradio): it listens to the frequency
 * the tuner announces, and shows the station (name and logo, searched on the internet). The station
 * itself is changed on the real radio; this app does not tune, scan or save frequencies.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.fm

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the screen and the widget show for the FM source. */
data class FmInfo(val freqKhz: Int, val name: String, val logoUri: String)

class FmController(private val context: Context) {

    private val prefs = context.getSharedPreferences("fm_favorites", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var searchJob: Job? = null

    private val _freqKhz = MutableStateFlow(prefs.getInt("last_freq", 0))
    /** Current frequency in kHz (95900 = 95.9 MHz), 0 when unknown. */
    val freqKhz: StateFlow<Int> = _freqKhz.asStateFlow()

    private val _info = MutableStateFlow(infoFor(prefs.getInt("last_freq", 0)))
    /** Frequency, station name and logo of what the tuner plays. */
    val info: StateFlow<FmInfo> = _info.asStateFlow()

    private val _tunerSeen = MutableStateFlow(0L)
    /** Counts the announcements of the tuner: the screen reads the source again whenever it grows. */
    val tunerSeen: StateFlow<Long> = _tunerSeen.asStateFlow()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            val extras = intent?.extras ?: return
            com.jamal2367.urlradio.log.AppLog.d(TAG, "tuner broadcast ${intent.action}: " + extras.keySet().joinToString { k -> "$k=${extras.get(k)}" })
            // the tuner sends "freq" (seen in the log); the vendor constant is kept as a fallback
            val raw = extras.get("freq") ?: extras.get(EXTRA_FREQ) ?: return
            // it announces 96299 and then 96300 for the same station: round to the 100 kHz grid
            val khz = (toKhz(raw) + 50) / 100 * 100
            if (khz in 60_000..110_000) {
                setFreq(khz)
                com.jamal2367.urlradio.widget.RadioWidget.tunerAnnounced(context)
                _tunerSeen.value = _tunerSeen.value + 1
            }
        }
    }

    private var registered = false

    fun start() {
        if (registered) return
        registered = true
        com.jamal2367.urlradio.log.AppLog.d(TAG, "listening to the tuner")
        // what can be told about the sound at start (to see in the log what the unit does at power-on)
        runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            com.jamal2367.urlradio.log.AppLog.d(TAG, "start: saved source=${com.jamal2367.urlradio.widget.RadioWidget.source(context)}, last FM=${_freqKhz.value}, " +
                "someone is playing music=${am.isMusicActive}, our player asked to play=${com.jamal2367.urlradio.widget.RadioWidget.ourPlayerActive()}")
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION_FREQ_UPDATE), ContextCompat.RECEIVER_EXPORTED)
        forgetOldMisses()
        // the station that was on last time: its logo may still be missing
        if (_freqKhz.value > 0) searchLogo(_freqKhz.value)
        prefetchKnownLogos()
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { context.unregisterReceiver(receiver) }
    }

    /**
     * Opens the tuner app, the real radio. While our player sounds, the unit closes this app when the tuner takes
     * the sound, and the radio stays silent (seen in the log): our player is stopped first, then the tuner opens.
     */
    fun openTuner() {
        if (com.jamal2367.urlradio.widget.RadioWidget.ourPlayerActive()) {
            try {
                context.startService(Intent(context, com.jamal2367.urlradio.PlayerService::class.java).setAction(com.jamal2367.urlradio.Keys.ACTION_STOP_FOR_FM))
                return
            } catch (e: Exception) {
                com.jamal2367.urlradio.log.AppLog.e(TAG, "our player could not be stopped: ${e.message}")
            }
        }
        launchTuner()
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** The player just stopped: a moment for the unit to notice, and the tuner opens. */
    fun openTunerSoon() {
        com.jamal2367.urlradio.log.AppLog.d(TAG, "our player stopped, the tuner opens now")
        mainHandler.postDelayed({ launchTuner() }, 400L)
    }

    /** Moving from FM to another source: the radio stops, and nothing else starts. */
    fun silenceTuner() {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val listener = android.media.AudioManager.OnAudioFocusChangeListener { }
        @Suppress("DEPRECATION")
        val ok = am.requestAudioFocus(listener, android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.AUDIOFOCUS_GAIN) == android.media.AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        com.jamal2367.urlradio.log.AppLog.d(TAG, "the radio is asked to be silent: ${if (ok) "granted" else "refused"}")
        @Suppress("DEPRECATION")
        mainHandler.postDelayed({ am.abandonAudioFocus(listener) }, 1_500L)
    }

    private fun launchTuner() {
        try {
            context.startActivity(
                Intent().setComponent(ComponentName(TUNER_PKG, "$TUNER_PKG.QtActivity")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            com.jamal2367.urlradio.log.AppLog.d(TAG, "tuner opened")
        } catch (e: Exception) {
            com.jamal2367.urlradio.log.AppLog.e(TAG, "could not open the tuner", e)
        }
    }

    /** Remembers the frequency (the widget shows it even when the app is not open), refreshes the widget and looks for the logo. */
    private fun setFreq(khz: Int) {
        if (khz == _freqKhz.value) return
        _freqKhz.value = khz
        prefs.edit().putInt("last_freq", khz).apply()
        _info.value = infoFor(khz)
        com.jamal2367.urlradio.widget.RadioWidget.refresh(context)
        searchLogo(khz)
    }

    /* ---- name and logo ---- */

    private fun logoFile(khz: Int) = java.io.File(java.io.File(context.filesDir, "fm_logos_auto"), "$khz.img")

    private fun customLogoFile(khz: Int) = java.io.File(java.io.File(context.filesDir, "fm_logos_custom"), "$khz.img")

    private fun infoFor(khz: Int): FmInfo {
        if (khz <= 0) return FmInfo(0, "", "")
        // the owner's own name first, then the table, then what the logo search found
        val custom = prefs.getString("custom_name_$khz", null)?.takeIf { it.isNotBlank() }
        val raw = custom
            ?: FmStations.nameFor(khz)
            ?: prefs.getString("auto_name_$khz", null)?.takeIf { it.isNotBlank() }.orEmpty()
        val name = if (custom != null) custom else FmStations.display(raw, khz)
        // the owner's own picture first, then the one found on the internet
        val file = customLogoFile(khz).takeIf { it.isFile && it.length() > 0 } ?: logoFile(khz)
        return FmInfo(khz, name, if (file.isFile && file.length() > 0) android.net.Uri.fromFile(file).toString() + "?v=" + file.lastModified() else "")
    }

    /* ---- changes made by hand: they win over the table and the search ---- */

    private fun changed(khz: Int) {
        if (_freqKhz.value == khz) _info.value = infoFor(khz)
        com.jamal2367.urlradio.widget.RadioWidget.refresh(context)
    }

    /** The name written by the owner for this frequency (blank = back to the automatic one). */
    fun setCustomName(khz: Int, name: String) {
        if (khz <= 0) return
        val e = prefs.edit()
        if (name.isBlank()) e.remove("custom_name_$khz") else e.putString("custom_name_$khz", name.trim())
        e.apply()
        com.jamal2367.urlradio.log.AppLog.d(TAG, "name of ${formatMhz(khz)} set by hand: '${name.trim()}'")
        changed(khz)
    }

    /** The owner's picture (from a file or from the internet), shrunk and stored. [done] runs on the main thread. */
    fun setCustomLogo(khz: Int, bytes: ByteArray?, fromUrl: String?, spare: ByteArray? = null, done: (Boolean) -> Unit) {
        scope.launch {
            val ok = try {
                val data = bytes ?: fromUrl?.let { u ->
                    // some sites refuse the big picture: then the small one of the list is used
                    try { FmLogoFinder.download(u) } catch (e: Exception) { spare ?: throw e }
                }
                val bmp = data?.let { shrink(it) } ?: spare?.let { shrink(it) }
                if (bmp == null) {
                    com.jamal2367.urlradio.log.AppLog.e(TAG, "could not set the logo by hand: the picture could not be read (${data?.size ?: 0} bytes)")
                    false
                } else {
                    val f = customLogoFile(khz)
                    f.parentFile?.mkdirs()
                    java.io.FileOutputStream(f).use { out -> bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out) }
                    com.jamal2367.urlradio.log.AppLog.d(TAG, "logo of ${formatMhz(khz)} set by hand (${f.length()} bytes)")
                    true
                }
            } catch (e: Exception) {
                com.jamal2367.urlradio.log.AppLog.e(TAG, "could not set the logo by hand: ${e.javaClass.simpleName}: ${e.message}")
                false
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (ok) changed(khz)
                done(ok)
            }
        }
    }

    /** Back to the automatic name and logo; the logo is looked for again. */
    fun resetCustom(khz: Int) {
        prefs.edit().remove("custom_name_$khz").remove("auto_name_$khz").remove("tried_$khz").remove("logo_ver_$khz").remove("logo_try_$khz").apply()
        customLogoFile(khz).delete()
        logoFile(khz).delete()
        com.jamal2367.urlradio.log.AppLog.d(TAG, "${formatMhz(khz)} back to automatic")
        changed(khz)
        searchLogo(khz)
    }

    /* A picture of any size, decoded at most 800 px wide */
    private fun shrink(data: ByteArray): android.graphics.Bitmap? {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, o)
        if (o.outWidth <= 0) return null
        var sample = 1
        while (o.outWidth / (sample * 2) >= 800) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        return android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, opts)
    }

    /* Looks for the logo of the station being heard, unless there is one already or it was looked for a short while ago */
    private fun searchLogo(khz: Int) {
        searchJob?.cancel()
        if (!wantsLogo(khz)) return
        searchJob = scope.launch {
            delay(400)   // somebody turning the dial passes many frequencies
            if (fetchLogo(khz) == Fetch.NEW && _freqKhz.value == khz) {
                _info.value = infoFor(khz)
                com.jamal2367.urlradio.widget.RadioWidget.refresh(context)
            }
        }
    }

    private enum class Fetch { NEW, NONE, OFFLINE, SKIPPED }

    /* The way of choosing logos got better since this one was picked (or it never was) */
    private fun isOutdated(khz: Int): Boolean = prefs.getInt("logo_ver_$khz", 0) < FmLogos.VERSION

    /* Is there something to look for on this frequency? The owner's own picture is never touched. */
    private fun wantsLogo(khz: Int): Boolean {
        if (khz <= 0 || customLogoFile(khz).let { it.isFile && it.length() > 0 }) return false
        val has = logoFile(khz).let { it.isFile && it.length() > 0 }
        if (has && !isOutdated(khz)) return false
        val wait = if (isOutdated(khz)) RETRY_OUTDATED_MS else SEARCH_AGAIN_AFTER_MS
        return System.currentTimeMillis() - prefs.getLong("tried_$khz", 0L) >= wait
    }

    private fun widthOfFile(f: java.io.File): Int {
        if (!f.isFile || f.length() <= 0) return 0
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(f.path, o)
        return maxOf(0, o.outWidth)
    }

    /* Up to version 28 nearly every frequency was marked "the internet has none" because of a filter that was too
       strict: those marks are erased once, so that the logos are looked for again. */
    private fun forgetOldMisses() {
        if (prefs.getInt("logos_version", 0) >= FmLogos.VERSION) return
        val e = prefs.edit()
        prefs.all.keys.filter { it.startsWith("tried_") }.forEach { e.remove(it) }
        e.remove("prefetch_at").putInt("logos_version", FmLogos.VERSION).apply()
        com.jamal2367.urlradio.log.AppLog.d(TAG, "logos: a new table, the old misses are forgotten")
    }

    /* Two searches at the same time (the station being heard and the background round) would download twice */
    private val fetchLock = Any()

    /* Downloads and stores the logo of a frequency. Blocking: call from IO. */
    private fun fetchLogo(khz: Int): Fetch = synchronized(fetchLock) { fetchLogoLocked(khz) }

    private fun fetchLogoLocked(khz: Int): Fetch {
        if (!com.jamal2367.urlradio.PlayerOptions.fmLogosOnline || !wantsLogo(khz)) return Fetch.SKIPPED
        val outdated = isOutdated(khz)
        val hadWidth = widthOfFile(logoFile(khz))
        // a logo that version 29 may have taken from another station: whatever is found now replaces it
        val suspect = outdated && khz in FmLogos.recheck && hadWidth > 0
        if (hadWidth >= FmLogos.GOOD_PX && !suspect) {
            // it is sharp already: nothing is downloaded
            prefs.edit().putInt("logo_ver_$khz", FmLogos.VERSION).apply()
            return Fetch.SKIPPED
        }
        // the name to look for: the owner's, the table's, or the one an earlier search found
        val searchName = prefs.getString("custom_name_$khz", null)?.takeIf { it.isNotBlank() }
            ?: FmStations.nameFor(khz)
            ?: prefs.getString("auto_name_$khz", null).orEmpty()
        val result = try {
            FmLogoFinder.find(khz, searchName, formatMhz(khz))
        } catch (e: Exception) {
            com.jamal2367.urlradio.log.AppLog.e(TAG, "logo search failed: ${e.javaClass.simpleName}: ${e.message}")
            return Fetch.OFFLINE
        }
        if (!result.reachable) return Fetch.OFFLINE
        val found = result.found
        // done for this version when every source answered or the picture is good; otherwise some more days, three in all
        val tries = prefs.getInt("logo_try_$khz", 0) + 1
        val finished = result.complete || tries >= 3 || (found != null && found.width >= FmLogos.GOOD_PX)
        prefs.edit().putLong("tried_$khz", System.currentTimeMillis()).apply {
            if (finished) { putInt("logo_ver_$khz", FmLogos.VERSION); remove("logo_try_$khz") } else putInt("logo_try_$khz", tries)
        }.apply()
        if (found == null) {
            com.jamal2367.urlradio.log.AppLog.d(TAG, "no logo found for ${formatMhz(khz)}")
            if (!suspect || !finished) return Fetch.NONE
            // the card with the right name is better than the logo of another station
            logoFile(khz).delete()
            com.jamal2367.urlradio.log.AppLog.d(TAG, "logo of ${formatMhz(khz)} removed: it was not surely this station's")
            return Fetch.NEW
        }
        if (!suspect && found.width <= hadWidth) return Fetch.NONE
        com.jamal2367.urlradio.log.AppLog.d(TAG, "logo of ${formatMhz(khz)}: $hadWidth px -> ${found.width} px")
        return if (store(khz, found.bytes, found.stationName)) Fetch.NEW else Fetch.NONE
    }

    private fun store(khz: Int, bytes: ByteArray, stationName: String?): Boolean = try {
        val file = logoFile(khz)
        file.parentFile?.mkdirs()
        // written apart and then renamed: a power cut never leaves half a picture
        val tmp = java.io.File(file.parentFile, "$khz.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
        stationName?.takeIf { it.isNotBlank() }?.let { prefs.edit().putString("auto_name_$khz", it.trim()).apply() }
        com.jamal2367.urlradio.log.AppLog.d(TAG, "logo for ${formatMhz(khz)}: ${bytes.size} bytes")
        true
    } catch (e: Exception) {
        com.jamal2367.urlradio.log.AppLog.e(TAG, "could not store the logo", e)
        false
    }

    /*
     * The stations of the local list get their logos in the background, so that tuning one finds it ready: the ones
     * that are heard most first. After an update every blurred logo is looked for again, once; later only the missing
     * ones, at most once a day. What is downloaded stays on the unit. Without internet the round waits.
     */
    private fun prefetchKnownLogos() {
        if (!com.jamal2367.urlradio.PlayerOptions.fmLogosOnline) return
        val pending = FmStations.all.keys.any { isOutdated(it) && wantsLogo(it) }
        if (!pending && System.currentTimeMillis() - prefs.getLong("prefetch_at", 0L) < PREFETCH_EVERY_MS) return
        scope.launch {
            delay(15_000)
            var got = 0
            var waits = 0
            for (khz in (FmLogos.first + FmStations.all.keys).distinct()) {
                if (!wantsLogo(khz)) continue
                var r = fetchLogo(khz)
                // the phone's hotspot often comes up some minutes after the car starts
                while (r == Fetch.OFFLINE && waits < 10) {
                    waits++
                    delay(60_000)
                    r = fetchLogo(khz)
                }
                if (r == Fetch.OFFLINE) {
                    com.jamal2367.urlradio.log.AppLog.d(TAG, "logos: no internet, $got new; the rest at the next start")
                    return@launch
                }
                if (r == Fetch.NEW) {
                    got++
                    if (khz == _freqKhz.value) changed(khz)
                }
                if (r != Fetch.SKIPPED) delay(1_000)
            }
            prefs.edit().putLong("prefetch_at", System.currentTimeMillis()).apply()
            fun widthOfLogo(khz: Int) = widthOfFile(customLogoFile(khz).takeIf { it.isFile && it.length() > 0 } ?: logoFile(khz))
            val widths = FmStations.all.keys.associateWith { widthOfLogo(it) }
            val missing = widths.filterValues { it <= 0 }.keys.joinToString { formatMhz(it) }
            val small = widths.filterValues { it in 1 until FmLogos.GOOD_PX }.entries.joinToString { "${formatMhz(it.key)} (${it.value})" }
            com.jamal2367.urlradio.log.AppLog.d(TAG, "logos: $got new; without one: ${missing.ifEmpty { "none" }}; small: ${small.ifEmpty { "none" }}")
        }
    }

    companion object {
        private const val TAG = "FmController"
        // a frequency the internet had nothing for is not asked again for a few days (the owner can pick a picture by hand)
        private const val SEARCH_AGAIN_AFTER_MS = 5L * 24 * 60 * 60 * 1000
        // a blurred logo whose search was cut short is looked for again the next day
        private const val RETRY_OUTDATED_MS = 20L * 60 * 60 * 1000
        private const val PREFETCH_EVERY_MS = 24L * 60 * 60 * 1000

        @Volatile private var instance: FmController? = null

        /** One controller for the whole app: the screen and the widget share the frequency and the logo. */
        fun get(context: Context): FmController =
            instance ?: synchronized(this) { instance ?: FmController(context.applicationContext).also { instance = it } }

        const val TUNER_PKG = "com.acloud.stub.extradio"
        const val ACTION_FREQ_UPDATE = "action.send.to.launcher.update.freq"
        const val EXTRA_FREQ = "com.android.radio.widget.freq_volue"

        fun formatMhz(khz: Int): String = "%.1f".format(java.util.Locale.US, khz / 1000.0)

        // the tuner may send kHz (95900), 10 kHz units (9590), MHz as float/string (95.9) - normalise all
        private fun toKhz(v: Any): Int {
            val d = when (v) {
                is Number -> v.toDouble()
                is String -> v.replace(Regex("[^0-9.]"), "").toDoubleOrNull() ?: return 0
                else -> return 0
            }
            return when {
                d >= 50_000 -> d.toInt()
                d >= 5_000 -> (d * 10).toInt()
                d in 60.0..110.0 -> (d * 1000).toInt()
                else -> 0
            }
        }
    }
}
