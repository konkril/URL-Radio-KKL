/*
 * FmImagePicker.kt
 * The list of pictures the owner picks the logo of an FM frequency from. The pictures come from TuneIn,
 * Radio Browser and Wikipedia, with the station's name and place, the nearest to the car first (GPS).
 * The internet is used only while this list is open; the picture that is picked is kept on the unit.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.ui.nowplaying

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jamal2367.urlradio.fm.FmController
import com.jamal2367.urlradio.fm.FmLogoFinder
import com.jamal2367.urlradio.fm.FmZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

@Composable
fun FmImagePicker(freqKhz: Int, stationName: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val fm = remember { FmController.get(context) }
    val mhz = FmController.formatMhz(freqKhz)

    // the GPS permission: asked once when the list opens; the list is made again after the answer
    var gpsOk by remember { mutableStateOf(FmZone.hasPermission(context)) }
    val gpsLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted -> gpsOk = granted }
    var asked by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!gpsOk && !asked) {
            asked = true
            runCatching { gpsLauncher.launch(android.Manifest.permission.ACCESS_FINE_LOCATION) }
        }
    }

    // what the sources offer (null while looking; failed = no source answered)
    var failed by remember { mutableStateOf(false) }
    var zoneText by remember { mutableStateOf("") }
    val list by produceState<List<FmLogoFinder.Candidate>?>(null, gpsOk, freqKhz) {
        value = null
        failed = false
        val spot = FmZone.current(context)
        zoneText = if (spot.fromGps) "Cerca de tu posición (GPS)" else "Cerca de Santiago (sin GPS)"
        com.jamal2367.urlradio.log.AppLog.d("FmPicker", "list for $mhz '$stationName': zone ${if (spot.fromGps) "GPS" else "Santiago"} " +
            "%.4f, %.4f".format(spot.lat, spot.lon))
        value = try {
            withContext(Dispatchers.IO) { FmLogoFinder.candidates(stationName, mhz, spot.lat, spot.lon) }
        } catch (e: Exception) {
            com.jamal2367.urlradio.log.AppLog.e("FmPicker", "no list: ${e.javaClass.simpleName}: ${e.message}")
            failed = true
            emptyList()
        }
    }

    // the pictures already downloaded for the list: the one that is picked is saved from here, no second download
    val bytesOf = remember { ConcurrentHashMap<String, ByteArray>() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Imagen de $mhz MHz") },
        text = {
            Column {
                if (zoneText.isNotEmpty()) {
                    Text(zoneText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!gpsOk) {
                    TextButton(onClick = { runCatching { gpsLauncher.launch(android.Manifest.permission.ACCESS_FINE_LOCATION) } }) {
                        Text("Permitir el GPS para ordenar por cercanía", fontSize = 16.sp)
                    }
                }
                Spacer(Modifier.size(6.dp))
                val shown = list
                when {
                    shown == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                    shown.isEmpty() -> Text(
                        if (failed) "No hay conexión a internet o ninguna fuente respondió." else "No se encontró ninguna imagen para esta frecuencia.",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    else -> LazyColumn(modifier = Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(shown, key = { it.imageUrl }) { c ->
                            CandidateRow(c, bytesOf) {
                                val bytes = bytesOf[c.imageUrl]
                                fm.setCustomLogo(freqKhz, bytes, if (bytes == null) c.imageUrl else null) { ok ->
                                    android.widget.Toast.makeText(
                                        context,
                                        if (ok) "Imagen guardada" else "No se pudo usar esa imagen",
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                }
                                onDismiss()
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cerrar") } },
    )
}

@Composable
private fun CandidateRow(c: FmLogoFinder.Candidate, bytesOf: ConcurrentHashMap<String, ByteArray>, onPick: () -> Unit) {
    // the thumbnail is downloaded only when the row is shown
    val bmp by produceState<Bitmap?>(null, c.imageUrl) {
        value = withContext(Dispatchers.IO) {
            val bytes = bytesOf[c.imageUrl] ?: FmLogoFinder.fetch(c.imageUrl)?.also { bytesOf[c.imageUrl] = it }
            bytes?.let {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(it, 0, it.size, o)
                var sample = 1
                while (o.outWidth / (sample * 2) >= 160) sample *= 2
                BitmapFactory.decodeByteArray(it, 0, it.size, BitmapFactory.Options().apply { inSampleSize = sample })
            }
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onPick)
            .padding(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(72.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            val b = bmp
            if (b != null) Image(bitmap = b.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.size(72.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(c.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val where = buildString {
                if (c.place.isNotBlank()) append(c.place)
                c.distanceKm?.let { if (isNotEmpty()) append(" · "); append("a ${it.toInt()} km") }
            }
            if (where.isNotEmpty()) Text(where, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(c.source, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
