/*
 * FmZone.kt
 * Where the car is: used to tell stations with the same name apart (Santo Domingo / Santiago ...) when
 * the owner picks a picture for an FM frequency. The position comes from the GPS (last known fix);
 * without the permission or without a fix, the centre of Santiago de los Caballeros is used.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.fm

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.content.ContextCompat
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

object FmZone {

    class Spot(val lat: Double, val lon: Double, val fromGps: Boolean)

    class City(val name: String, val lat: Double, val lon: Double)

    /** The bigger Dominican cities: a place written as text ("Santiago, Dominican Republic") gets a distance from these. */
    val CITIES = listOf(
        City("Santiago", 19.4517, -70.6970),
        City("Santo Domingo", 18.4861, -69.9312),
        City("Puerto Plata", 19.7934, -70.6884),
        City("La Vega", 19.2209, -70.5289),
        City("Moca", 19.3939, -70.5256),
        City("San Francisco de Macoris", 19.3009, -70.2526),
        City("San Pedro de Macoris", 18.4539, -69.3086),
        City("La Romana", 18.4273, -68.9728),
        City("Higuey", 18.6150, -68.7080),
        City("San Cristobal", 18.4167, -70.1000),
        City("Bonao", 18.9420, -70.4090),
        City("Mao", 19.5520, -71.0780),
        City("Barahona", 18.2085, -71.1008),
        City("Punta Cana", 18.5820, -68.4055),
        City("Sosua", 19.7500, -70.5167),
        City("Cabarete", 19.7500, -70.4167),
        City("Jarabacoa", 19.1167, -70.6333),
        City("Constanza", 18.9094, -70.7450),
    )

    private val SANTIAGO = CITIES[0]

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** The last position the unit knows (GPS first), or Santiago when there is none or no permission. */
    @SuppressLint("MissingPermission")
    fun current(context: Context): Spot {
        if (hasPermission(context)) {
            try {
                val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                val best = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
                    .mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
                    .maxByOrNull { it.time }
                // a position older than a month says little about where the car is now
                if (best != null && System.currentTimeMillis() - best.time < 30L * 24 * 3600 * 1000) {
                    return Spot(best.latitude, best.longitude, true)
                }
            } catch (e: Exception) {
                com.jamal2367.urlradio.log.AppLog.e("FmZone", "could not read the position: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        return Spot(SANTIAGO.lat, SANTIAGO.lon, false)
    }

    /** The city nearest to the car (Santiago when the position is not known). */
    fun nearestCity(context: Context): City {
        val spot = current(context)
        return if (!spot.fromGps) SANTIAGO else CITIES.minByOrNull { km(spot.lat, spot.lon, it.lat, it.lon) } ?: SANTIAGO
    }

    /** The city of the table that [text] names (accents and case do not matter), or null. */
    fun cityIn(text: String): City? {
        val t = plain(text)
        // the longest name first, so "San Pedro de Macoris" is not taken for something shorter
        return CITIES.sortedByDescending { it.name.length }.firstOrNull { t.contains(plain(it.name)) }
    }

    /** Straight-line distance in km. */
    fun km(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return 2 * r * asin(sqrt(a))
    }

    private fun plain(s: String): String =
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase()
}
