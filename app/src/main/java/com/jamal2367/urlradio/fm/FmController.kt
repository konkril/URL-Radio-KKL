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

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            val extras = intent?.extras ?: return
            com.jamal2367.urlradio.log.AppLog.d(TAG, "tuner broadcast ${intent.action}: " + extras.keySet().joinToString { k -> "$k=${extras.get(k)}" })
            // the tuner sends "freq" (seen in the log); the vendor constant is kept as a fallback
            val raw = extras.get("freq") ?: extras.get(EXTRA_FREQ) ?: return
            // it announces 96299 and then 96300 for the same station: round to the 100 kHz grid
            val khz = (toKhz(raw) + 50) / 100 * 100
            if (khz in 60_000..110_000) setFreq(khz)
        }
    }

    private var registered = false

    fun start() {
        if (registered) return
        registered = true
        com.jamal2367.urlradio.log.AppLog.d(TAG, "listening to the tuner")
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

    private fun infoFor(khz: Int): FmInfo {
        if (khz <= 0) return FmInfo(0, "", "")
        val name = FmStations.nameFor(khz) ?: prefs.getString("auto_name_$khz", null).orEmpty()
        val file = logoFile(khz)
        return FmInfo(khz, name, if (file.isFile && file.length() > 0) android.net.Uri.fromFile(file).toString() else "")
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
            FmLogoFinder.find(known.name, formatMhz(khz))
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

    /* The stations of the local list get their logos in the background, so that tuning one finds it ready */
    private fun prefetchKnownLogos() {
        scope.launch {
            delay(10_000)
            for (khz in FmStations.all.keys) {
                try { fetchLogo(khz) } catch (e: Exception) { /* next one */ }
                delay(2_000)
            }
            if (_freqKhz.value > 0) {
                _info.value = infoFor(_freqKhz.value)
                com.jamal2367.urlradio.widget.RadioWidget.refresh(context)
            }
        }
    }

    companion object {
        private const val TAG = "FmController"
        private const val SEARCH_AGAIN_AFTER_MS = 12L * 60 * 60 * 1000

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
