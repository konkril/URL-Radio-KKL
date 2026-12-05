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

data class FmFavorite(val name: String, val freqKhz: Int)

class FmController(private val context: Context) {

    private val prefs = context.getSharedPreferences("fm_favorites", Context.MODE_PRIVATE)

    private val _freqKhz = MutableStateFlow(0)
    /** Current frequency in kHz (95900 = 95.9 MHz), 0 when unknown. */
    val freqKhz: StateFlow<Int> = _freqKhz.asStateFlow()

    private val _favorites = MutableStateFlow(loadFavorites())
    val favorites: StateFlow<List<FmFavorite>> = _favorites.asStateFlow()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            val extras = intent?.extras ?: return
            com.jamal2367.urlradio.log.AppLog.d(TAG, "tuner broadcast ${intent.action}: " + extras.keySet().joinToString { k -> "$k=${extras.get(k)}" })
            val raw = extras.get(EXTRA_FREQ) ?: return
            val khz = toKhz(raw)
            if (khz in 60_000..110_000) _freqKhz.value = khz
        }
    }

    private var registered = false

    fun start() {
        if (registered) return
        registered = true
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION_FREQ_UPDATE), ContextCompat.RECEIVER_EXPORTED)
    }

    fun stop() {
        if (!registered) return
        registered = false
        runCatching { context.unregisterReceiver(receiver) }
    }

    /** Opens the tuner app (also starts the tuner). Needed once, the tuner ignores commands while closed. */
    fun openTuner() {
        context.startActivity(
            Intent().setComponent(ComponentName(TUNER_PKG, "$TUNER_PKG.QtActivity")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /** Next / previous station that has a signal. */
    fun scan(next: Boolean) = send(if (next) "xy.android.fm_scan_next" else "xy.android.fm_scan_prev")

    /** One 100 kHz step. */
    fun step(next: Boolean) = send(if (next) "xy.android.seek_next" else "xy.android.seek_prev")

    /** Tunes straight to a frequency. */
    fun tune(freqKhz: Int) {
        send("xy.setfm.freq") { putExtra("frequency", freqKhz) }
        _freqKhz.value = freqKhz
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
        val list = _favorites.value.filterNot { it.freqKhz == f } + FmFavorite(name.ifBlank { formatMhz(f) }, f)
        persist(list.sortedBy { it.freqKhz })
    }

    fun remove(fav: FmFavorite) = persist(_favorites.value.filterNot { it == fav })

    private fun persist(list: List<FmFavorite>) {
        _favorites.value = list
        prefs.edit().putString("list", list.joinToString("\n") { "${it.freqKhz}|${it.name.replace("\n", " ")}" }).apply()
    }

    private fun loadFavorites(): List<FmFavorite> =
        prefs.getString("list", "").orEmpty().lines().mapNotNull {
            val p = it.split("|", limit = 2)
            val f = p.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
            FmFavorite(p.getOrElse(1) { "" }.ifBlank { formatMhz(f) }, f)
        }

    companion object {
        private const val TAG = "FmController"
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
