/*
 * FmController.kt
 * Controls the head unit's own FM tuner app (com.acloud.stub.extradio) through its broadcasts
 *
 * Found by analysing the vendor APK: its MusicIntentReceiver listens for these actions.
 * The tuner app has to be open (it is started once when FM is chosen).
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class FmFavorite(val name: String, val freqKhz: Int, val logo: String = "")

class FmController(private val context: Context) {

    private val prefs = context.getSharedPreferences("fm_favorites", Context.MODE_PRIVATE)

    private val _freqKhz = MutableStateFlow(prefs.getInt("last_freq", 0))
    /** Current frequency in kHz (95900 = 95.9 MHz), 0 when unknown. */
    val freqKhz: StateFlow<Int> = _freqKhz.asStateFlow()

    private val _favorites = MutableStateFlow(loadFavorites())
    val favorites: StateFlow<List<FmFavorite>> = _favorites.asStateFlow()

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
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { context.unregisterReceiver(receiver) }
    }

    /** Opens the tuner app (also starts the tuner). Needed once, the tuner ignores commands while closed. */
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

    /** Next / previous station that has a signal. */
    fun scan(next: Boolean) = send(if (next) "xy.android.fm_scan_next" else "xy.android.fm_scan_prev")

    /** One 100 kHz step. */
    fun step(next: Boolean) = send(if (next) "xy.android.seek_next" else "xy.android.seek_prev")

    /** Tunes straight to a frequency. */
    fun tune(freqKhz: Int) {
        send("xy.setfm.freq") { putExtra("frequency", freqKhz) }
        setFreq(freqKhz)
    }

    /** Remembers the frequency (the widget shows it even when the app is not open) and refreshes the widget. */
    private fun setFreq(khz: Int) {
        if (khz == _freqKhz.value) return
        _freqKhz.value = khz
        prefs.edit().putInt("last_freq", khz).apply()
        com.jamal2367.urlradio.widget.RadioWidget.refresh(context)
    }

    private fun send(action: String, extras: (Intent.() -> Unit)? = null) {
        com.jamal2367.urlradio.log.AppLog.d(TAG, "send $action")
        val i = Intent(action).setComponent(ComponentName(TUNER_PKG, "com.radio.receiver.MusicIntentReceiver"))
        extras?.invoke(i)
        context.sendBroadcast(i)
    }

    fun saveCurrent(name: String) {
        val f = _freqKhz.value
        if (f <= 0) return
        val old = _favorites.value.firstOrNull { it.freqKhz == f }
        val list = _favorites.value.filterNot { it.freqKhz == f } + FmFavorite(name.ifBlank { old?.name ?: FmStations.nameFor(f) ?: formatMhz(f) }, f, old?.logo.orEmpty())
        persist(list.sortedBy { it.freqKhz })
    }

    /** The saved station's logo for a frequency, or "" when there is none. */
    fun logoFor(freqKhz: Int): String = _favorites.value.firstOrNull { it.freqKhz == freqKhz }?.logo.orEmpty()

    /**
     * Stores a picture as the logo of the saved station at [freqKhz]: scaled down and kept in the
     * app's own folder, so it survives the picker's temporary permission. Call off the main thread.
     */
    fun importLogo(freqKhz: Int, source: android.net.Uri) {
        try {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(source)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 512 && bounds.outHeight / (sample * 2) >= 512) sample *= 2
            val bitmap = context.contentResolver.openInputStream(source)?.use {
                android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
            } ?: return
            val dir = java.io.File(context.filesDir, "fm_logos").apply { mkdirs() }
            val file = java.io.File(dir, "$freqKhz-${System.currentTimeMillis()}.png")
            file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            // the previous picture of this station is no longer needed
            _favorites.value.firstOrNull { it.freqKhz == freqKhz }?.logo?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { java.io.File(android.net.Uri.parse(it).path.orEmpty()).delete() } }
            persist(_favorites.value.map { if (it.freqKhz == freqKhz) it.copy(logo = android.net.Uri.fromFile(file).toString()) else it })
        } catch (e: Exception) {
            com.jamal2367.urlradio.log.AppLog.e(TAG, "could not store the logo", e)
        }
    }

    fun remove(fav: FmFavorite) {
        if (fav.logo.isNotEmpty()) runCatching { java.io.File(android.net.Uri.parse(fav.logo).path.orEmpty()).delete() }
        persist(_favorites.value.filterNot { it == fav })
    }

    private fun persist(list: List<FmFavorite>) {
        _favorites.value = list
        prefs.edit().putString("list", list.joinToString("\n") { "${it.freqKhz}|${it.name.replace("\n", " ").replace("|", " ")}|${it.logo}" }).apply()
        com.jamal2367.urlradio.widget.RadioWidget.refresh(context)
    }

    private fun loadFavorites(): List<FmFavorite> =
        prefs.getString("list", "").orEmpty().lines().mapNotNull {
            val p = it.split("|", limit = 3)
            val f = p.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
            FmFavorite(p.getOrElse(1) { "" }.ifBlank { formatMhz(f) }, f, p.getOrElse(2) { "" })
        }

    companion object {
        private const val TAG = "FmController"

        @Volatile private var instance: FmController? = null

        /** One controller for the whole app: the screen and the widget share the frequency and the saved stations. */
        fun get(context: Context): FmController =
            instance ?: synchronized(this) { instance ?: FmController(context.applicationContext).also { instance = it } }

        const val TUNER_PKG = "com.acloud.stub.extradio"
        const val ACTION_FREQ_UPDATE = "action.send.to.launcher.update.freq"
        const val EXTRA_FREQ = "com.android.radio.widget.freq_volue"

        fun suggestedName(khz: Int?): String? = FmStations.nameFor(khz)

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
