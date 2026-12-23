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
        // the station that was on last time: its logo may still be missing
        if (_freqKhz.value > 0) searchLogo(_freqKhz.value)
        prefetchKnownLogos()
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { context.unregisterReceiver(receiver) }
    }

    /** Opens the tuner app, the real radio. */
    fun openTuner() {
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
        return FmInfo(khz, name, if (file.isFile && file.length() > 0) android.net.Uri.fromFile(file).toString() else "")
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
    fun setCustomLogo(khz: Int, bytes: ByteArray?, fromUrl: String?, done: (Boolean) -> Unit) {
        scope.launch {
            val ok = try {
                val data = bytes ?: fromUrl?.let { FmLogoFinder.download(it) }
                val bmp = data?.let { shrink(it) }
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
        prefs.edit().remove("custom_name_$khz").remove("auto_name_$khz").remove("tried_$khz").apply()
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
        if (_info.value.freqKhz == khz && _info.value.logoUri.isNotEmpty()) return
        searchJob = scope.launch {
            delay(400)   // somebody turning the dial passes many frequencies
            if (fetchLogo(khz) && _freqKhz.value == khz) {
                _info.value = infoFor(khz)
                com.jamal2367.urlradio.widget.RadioWidget.refresh(context)
            }
        }
    }

    /* Downloads and stores the logo of a frequency; true when there is a new one. Blocking: call from IO. */
    private fun fetchLogo(khz: Int): Boolean {
        if (!com.jamal2367.urlradio.PlayerOptions.fmLogosOnline) return false
        val triedAt = prefs.getLong("tried_$khz", 0L)
        if (System.currentTimeMillis() - triedAt < SEARCH_AGAIN_AFTER_MS) return false
        val known = infoFor(khz)
        if (known.logoUri.isNotEmpty()) return false
        val result = try {
            // the name to look for: the owner's, the table's, or the one an earlier search found
            val searchName = prefs.getString("custom_name_$khz", null)?.takeIf { it.isNotBlank() }
                ?: FmStations.nameFor(khz)
                ?: prefs.getString("auto_name_$khz", null).orEmpty()
            FmLogoFinder.find(searchName, formatMhz(khz))
        } catch (e: Exception) {
            com.jamal2367.urlradio.log.AppLog.e(TAG, "logo search failed", e)
            return false
        }
        val found = result.found
        if (found == null) {
            // the internet answered and has nothing: do not ask again for a while
            if (result.reachable) {
                prefs.edit().putLong("tried_$khz", System.currentTimeMillis()).apply()
                com.jamal2367.urlradio.log.AppLog.d(TAG, "no logo found for ${formatMhz(khz)}")
            }
            return false
        }
        return try {
            val file = logoFile(khz)
            file.parentFile?.mkdirs()
            file.writeBytes(found.bytes)
            found.stationName?.takeIf { it.isNotBlank() }?.let { prefs.edit().putString("auto_name_$khz", it.trim()).apply() }
            com.jamal2367.urlradio.log.AppLog.d(TAG, "logo for ${formatMhz(khz)}: ${found.bytes.size} bytes")
            true
        } catch (e: Exception) {
            com.jamal2367.urlradio.log.AppLog.e(TAG, "could not store the logo", e)
            false
        }
    }

    /*
     * The stations of the local list get their logos in the background, so that tuning one finds it ready.
     * To spend as little internet as possible: at most once a day, only the frequencies that have no logo yet
     * (the logos are kept on the unit), and a small batch each time.
     */
    private fun prefetchKnownLogos() {
        if (!com.jamal2367.urlradio.PlayerOptions.fmLogosOnline) return
        val last = prefs.getLong("prefetch_at", 0L)
        if (System.currentTimeMillis() - last < PREFETCH_EVERY_MS) return
        scope.launch {
            delay(20_000)
            prefs.edit().putLong("prefetch_at", System.currentTimeMillis()).apply()
            var lookups = 0
            for (khz in FmStations.all.keys) {
                if (infoFor(khz).logoUri.isNotEmpty()) continue
                if (System.currentTimeMillis() - prefs.getLong("tried_$khz", 0L) < SEARCH_AGAIN_AFTER_MS) continue
                if (lookups >= PREFETCH_BATCH) break
                lookups++
                try { fetchLogo(khz) } catch (e: Exception) { /* next one */ }
                delay(2_000)
            }
            com.jamal2367.urlradio.log.AppLog.d(TAG, "logos: $lookups looked up today")
            if (_freqKhz.value > 0) {
                _info.value = infoFor(_freqKhz.value)
                com.jamal2367.urlradio.widget.RadioWidget.refresh(context)
            }
        }
    }

    companion object {
        private const val TAG = "FmController"
        // a frequency the internet had nothing for is not asked again for two weeks (the owner can pick a picture by hand)
        private const val SEARCH_AGAIN_AFTER_MS = 14L * 24 * 60 * 60 * 1000
        private const val PREFETCH_EVERY_MS = 24L * 60 * 60 * 1000
        private const val PREFETCH_BATCH = 15

        @Volatile private var instance: FmController? = null

        /** One controller for the whole app: the screen and the widget share the frequency and the logo. */
        fun get(context: Context): FmController =
            instance ?: synchronized(this) { instance ?: FmController(context.applicationContext).also { instance = it } }

        const val TUNER_PKG = "com.acloud.stub.extradio"
        const val ACTION_FREQ_UPDATE = "action.send.to.launcher.update.freq"
        const val EXTRA_FREQ = "com.android.radio.widget.freq_volue"

        fun formatMhz(khz: Int): String = "%.1f".format(khz / 1000.0)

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
