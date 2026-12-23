/*
 * FmStations.kt
 * Names for FM frequencies in Santiago de los Caballeros (Dominican Republic)
 *
 * Sources: the Santiago list of worldradiomap.com (stations heard from Loma El Mogote), the regulator's
 * list of commercial names (INDOTEL) for the gaps, and what the owner hears and confirmed himself
 * (La 91, Raíces, Flow). The name is the final text to show: it has no frequency in it, because the
 * screen and the widget write the frequency once, small.
 *
 * It is inside the app, so the name shows at once, with no internet. A name changed by hand
 * (see FmController) wins over this table.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.fm

object FmStations {

    // frequency in kHz -> name
    private val santiago: Map<Int, String> = mapOf(
        88_100 to "Primera",
        88_500 to "Comando",
        88_900 to "Disco 89",
        89_100 to "Mega 89",
        89_300 to "Radio Disney",
        89_500 to "Éxtasis",
        89_700 to "CDN Radio",
        90_100 to "Flow",
        90_500 to "Éxitos 90",
        90_700 to "Musican FM",
        90_900 to "Radio Amanecer",
        91_300 to "La 91",
        91_700 to "Contacto",
        91_900 to "La Patrona",
        92_300 to "Jumbo 92",
        92_700 to "Salsa",
        92_900 to "La Tuya",
        93_100 to "Concierto",
        93_700 to "Radio Luz",
        94_100 to "Full",
        94_700 to "KV",
        95_100 to "Raíces",
        95_500 to "Digital FM",
        95_700 to "La Llave del Amor",
        95_900 to "Clave FM",
        96_300 to "La Kalle",
        96_700 to "Pura Vida",
        97_100 to "Mix",
        97_500 to "Top Latina",
        98_300 to "Turbo",
        98_500 to "Radio Tele Milenaire",
        98_900 to "Moca FM",
        99_100 to "Mortal",
        99_500 to "Radio Ideal",
        100_300 to "Monumental",
        100_700 to "Super K",
        101_100 to "Premium",
        101_500 to "Z101",
        101_900 to "Dale",
        102_300 to "H-102",
        102_500 to "Oxígeno",
        102_700 to "HIFA",
        103_100 to "Super 103",
        103_500 to "La N",
        103_900 to "Super Regional",
        104_100 to "Tropicalísima 104",
        104_300 to "Sonido HD",
        104_700 to "Matrix",
        105_100 to "Canal 105",
        105_500 to "Ke Buena",
        105_700 to "Durísima",
        105_900 to "La Bakana",
        106_100 to "Criolla",
        106_500 to "Radio Educativa",
        106_900 to "La Nueva",
        107_300 to "Suave",
        107_500 to "Radio Hispaniola",
        107_900 to "Original",
    )

    /** All known frequencies (kHz) with their names: their logos are looked for in the background. */
    val all: Map<Int, String> get() = santiago

    /** Name for a frequency in kHz, or null when none is known. */
    fun nameFor(freqKhz: Int?): String? = freqKhz?.let { santiago[it] }

    /**
     * A name found on the internet often ends with the frequency ("La Kalle 96.3", "Premium 101.1 FM"):
     * that is cut off when it is this very frequency, because the frequency is written once, apart.
     */
    fun display(name: String, freqKhz: Int): String {
        val mhz = "%.1f".format(java.util.Locale.US, freqKhz / 1000.0)
        val cut = name.replace(Regex("[\\s\\-]*" + Regex.escape(mhz) + "(\\s*(FM|MHz))?\\s*$", RegexOption.IGNORE_CASE), "").trim()
        return cut.ifEmpty { name.trim() }
    }
}
