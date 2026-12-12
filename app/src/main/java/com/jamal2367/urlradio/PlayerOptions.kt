/*
 * PlayerOptions.kt
 * The few settings of the car player: online covers, online FM logos, shuffled local music
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio

import android.content.Context

object PlayerOptions {

    private const val PREFS = "player_options"

    /** Look for covers of local songs and radio songs on the internet. */
    @Volatile var coversOnline: Boolean = true
        private set

    /** Look for the logos of FM stations on the internet. */
    @Volatile var fmLogosOnline: Boolean = true
        private set

    /** Local music always plays in random order. */
    @Volatile var localShuffle: Boolean = true
        private set

    /** Animation of the visualizer widget while the FM radio plays: auto, ticker, eq, wave, pulse. */
    @Volatile var fmAnimation: String = "auto"
        private set

    val fmAnimations: List<String> = listOf("auto", "ticker", "eq", "wave", "pulse")

    fun init(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        coversOnline = p.getBoolean("covers_online", true)
        fmLogosOnline = p.getBoolean("fm_logos_online", true)
        localShuffle = p.getBoolean("local_shuffle", true)
        fmAnimation = p.getString("fm_animation", "auto") ?: "auto"
    }

    fun setFmAnimation(context: Context, value: String) {
        fmAnimation = value
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("fm_animation", value).apply()
    }

    fun setCoversOnline(context: Context, value: Boolean) { coversOnline = value; save(context, "covers_online", value) }
    fun setFmLogosOnline(context: Context, value: Boolean) { fmLogosOnline = value; save(context, "fm_logos_online", value) }
    fun setLocalShuffle(context: Context, value: Boolean) { localShuffle = value; save(context, "local_shuffle", value) }

    private fun save(context: Context, key: String, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(key, value).apply()
    }
}
