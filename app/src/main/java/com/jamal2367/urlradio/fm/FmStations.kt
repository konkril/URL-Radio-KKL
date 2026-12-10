/*
 * FmStations.kt
 * Suggested names for FM frequencies in Santiago de los Caballeros (Dominican Republic)
 *
 * Collected from public radio directories (Streema, TuneIn, myTuner), which do not always agree,
 * so this is only a suggestion: the name can be edited when saving a station.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.fm

object FmStations {

    // frequency in kHz -> name
    private val santiago: Map<Int, String> = mapOf(
        88_100 to "Primera 88.1",
        88_500 to "Comando 88.5",
        89_300 to "Radio Disney",
        89_500 to "Éxtasis 89.5",
        90_700 to "Musican FM",
        92_700 to "Salsa 92.7",
        93_100 to "Concierto 93.1",
        96_300 to "La Kalle 96.3",
        96_700 to "Pura Vida",
        98_300 to "Turbo 98.3",
        98_500 to "Radio Tele Milenaire",
        99_100 to "Mortal 99.1",
        100_300 to "Monumental FM",
        101_100 to "Premium 101.1",
        101_900 to "Dale FM",
        103_500 to "La N 103.5",
        104_700 to "Matrix 104",
        105_700 to "Durísima 105.7",
        105_900 to "La Bakana",
        106_900 to "La Nueva 106.9",
        107_300 to "Suave 107",
    )

    /** All known frequencies (kHz) with their names. */
    val all: Map<Int, String> get() = santiago

    /** Suggested name for a frequency in kHz, or null when none is known. */
    fun nameFor(freqKhz: Int?): String? = freqKhz?.let { santiago[it] }
}
