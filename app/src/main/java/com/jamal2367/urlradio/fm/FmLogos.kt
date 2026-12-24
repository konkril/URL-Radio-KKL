/*
 * FmLogos.kt
 * Addresses of the logos of the FM stations of Santiago de los Caballeros, by frequency
 *
 * Collected by hand from the station lists of TuneIn (region Santiago), Streema, Online Radio Box and
 * NonStop Radio. Several per frequency: when one no longer downloads, the next one is used. Each logo is
 * downloaded once and then kept on the unit.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.fm

object FmLogos {

    /** Raise it when the table gets better pictures: the automatic logos are then downloaded again, once. */
    const val VERSION = 30

    /** From this width on a logo looks sharp on the unit: nothing better is looked for. */
    const val GOOD_PX = 300

    private fun tuneIn(id: Int) = "https://cdn-profiles.tunein.com/s$id/images/logog.jpg"
    private fun streema(hash: String, ext: String = "jpg") =
        "https://static-media.streema.com/media/cache/${hash.substring(0, 2)}/${hash.substring(2, 4)}/$hash.$ext"
    private fun orb(path: String) = "https://cdn.onlineradiobox.com/img/l/$path.png"

    // frequency in kHz -> addresses, the preferred one first
    private val table: Map<Int, List<String>> = mapOf(
        88_100 to listOf(tuneIn(344742), streema("d10e77ba814a1e68d81010eb531a964f")),
        88_500 to listOf(tuneIn(13462), streema("457b14808562c9b21ea19450b3ab9fbd")),
        88_900 to listOf(tuneIn(102451), streema("2a8a8ed1a507919a6946500c7f8603b3")),
        89_100 to listOf(tuneIn(358431)),
        89_300 to listOf(tuneIn(98626), streema("2e0e734729d3c7e532e3838cebe34409", "png")),
        89_500 to listOf(tuneIn(339312), tuneIn(347616)),
        89_700 to listOf(tuneIn(13465)),
        90_500 to listOf(tuneIn(144278)),
        90_700 to listOf(tuneIn(343953)),
        // the owner does not like TuneIn's picture of La 91: it is only offered in the list
        91_300 to listOf(orb("2/32372.v9")),
        91_700 to listOf(tuneIn(192805)),
        91_900 to listOf(tuneIn(277784)),
        92_300 to listOf(streema("30b02e6d278f65e1f123b786eaafcd27")),
        92_700 to listOf(tuneIn(333591)),
        92_900 to listOf(streema("d162ac1c81d92fc4d761b2f2c9edf2d2")),
        93_100 to listOf(tuneIn(186615), streema("24163a388ff4b1833bb1a0b45d4b0ce0"), orb("2/32292.v6")),
        93_700 to listOf(tuneIn(359180), tuneIn(102621), streema("04fedbb8bff96099ee9554b18de770c6")),
        94_100 to listOf(tuneIn(161186)),
        94_700 to listOf(tuneIn(298359)),
        95_100 to listOf(streema("a064adedcb15c2f82f7e96577912674c", "png"), streema("a92a745a8821c2710bfc00e63b827a1e", "png"), orb("7/32347.v5")),
        95_500 to listOf("https://non-stop-radio.blr1.cdn.digitaloceanspaces.com/new_images/radio/53987.jpg"),
        95_700 to listOf(tuneIn(89632)),
        96_300 to listOf(streema("2a1c2b480f8d9fb238109016ac424964", "png")),
        96_700 to listOf(tuneIn(356932)),
        97_500 to listOf(tuneIn(226453)),
        98_300 to listOf(tuneIn(96665), streema("8f1d0162896afa113df4c8bcacdb9b75"), orb("6/34356.v4")),
        98_900 to listOf(tuneIn(335244)),
        99_100 to listOf(tuneIn(344936), streema("9ac9121735eb13134afe451cb24ef9a7")),
        99_500 to listOf(tuneIn(102644)),
        100_300 to listOf(tuneIn(55038), streema("3103b28b506aa610e3dd59be047a4631", "png"), orb("5/32365.v3")),
        100_700 to listOf(tuneIn(89345), orb("8/32288.v7")),
        101_100 to listOf(tuneIn(179599), streema("4fe9bc441e1b1a5157eb7bfa7ff44d06")),
        101_500 to listOf(tuneIn(104866), orb("6/32286.v9")),
        101_900 to listOf(tuneIn(13468), streema("5c07c8b1bc4cd4289339bdce6d6f109c", "png")),
        102_300 to listOf(tuneIn(136674)),
        102_500 to listOf(tuneIn(292012)),
        103_100 to listOf(tuneIn(13470), streema("69b5ee6abc23597b93b8884b2dbcf4d5")),
        103_500 to listOf(tuneIn(13471), streema("c6a02f69f905d4b77cdf3974c7a65a55")),
        103_900 to listOf(tuneIn(1018), streema("b38d9a49b8cbe7379327bff49e1a59a9")),
        104_100 to listOf(tuneIn(143695)),
        104_300 to listOf(tuneIn(168166)),
        104_700 to listOf(tuneIn(345977)),
        105_100 to listOf(tuneIn(88551)),
        105_500 to listOf(tuneIn(96457), streema("a437934dfaeeb6d61cadfaa084b225c8", "png")),
        105_700 to listOf(tuneIn(335922), streema("bb04c642c384d5076668e314e0ff8879", "png")),
        105_900 to listOf(tuneIn(186498), streema("56507158466dd8f43f3894f092a94731")),
        106_100 to listOf(tuneIn(102450), streema("d6b54ecc3097db977130262f2545845a", "png")),
        106_900 to listOf(tuneIn(54766)),
        107_300 to listOf(tuneIn(142595), streema("9ae746efc8dcb5552474317128e7f131")),
        107_500 to listOf(tuneIn(185032)),
        107_900 to listOf(tuneIn(344790)),
    )

    // pictures that are offered in the list but never taken by themselves
    private val onlyOffered: Map<Int, List<String>> = mapOf(
        91_300 to listOf(tuneIn(13440)),
    )

    /** Frequencies whose logo of version 29 was another station's, or was taken by the frequency alone: looked for again. */
    val recheck: Set<Int> = setOf(90_100, 94_700, 96_700, 97_100, 104_100, 106_500)

    /** The ones that are heard most go first. */
    val first: List<Int> = listOf(91_300, 89_300, 90_100, 95_100, 95_500)

    /** A picture the owner does not want: it is offered in the list, but never taken by itself. */
    fun unwanted(khz: Int, url: String): Boolean = khz == 91_300 && Regex("(^|[^0-9])s13440([^0-9]|$)").containsMatchIn(url)

    /** The addresses for a frequency, best first (empty when none is known). */
    fun of(khz: Int): List<String> = table[khz].orEmpty()

    /** The same, plus the ones the owner may want to see. */
    fun offered(khz: Int): List<String> = of(khz) + onlyOffered[khz].orEmpty()
}
