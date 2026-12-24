/*
 * FmImagePicker.kt
 * The pictures the owner picks the logo of an FM frequency from: the known ones, the radio directories and an
 * image search, all in one grid; the words of the search can be changed. The internet is used only while this
 * is open (small versions), and the picture that is picked is kept on the unit.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.ui.nowplaying

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.jamal2367.urlradio.fm.FmController
import com.jamal2367.urlradio.fm.FmLogoFinder
import com.jamal2367.urlradio.fm.FmZone
import com.jamal2367.urlradio.log.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

// below this width a picture looks blurred on the unit
private const val SMALL_PX = 250

@Composable
fun FmImagePicker(freqKhz: Int, stationName: String, onDevice: () -> Unit, onMore: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val fm = remember { FmController.get(context) }
    val mhz = FmController.formatMhz(freqKhz)

    // the words of the image search: the station's own at first, with the city the car is in
    var words by remember { mutableStateOf(FmLogoFinder.webQuery(stationName, mhz, FmZone.nearestCity(context).name)) }
    // null = the first list (known pictures, directories and the search); then what the owner asked for
    var asked by remember { mutableStateOf<String?>(null) }
    var google by remember { mutableStateOf(false) }

    var failed by remember { mutableStateOf(false) }
    val list by produceState<List<FmLogoFinder.Candidate>?>(null, asked, freqKhz) {
        value = null
        failed = false
        val query = asked
        value = try {
            withContext(Dispatchers.IO) { FmLogoFinder.candidates(freqKhz, stationName, mhz, query) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.e("FmPicker", "no list: ${e.javaClass.simpleName}: ${e.message}")
            failed = true
            emptyList()
        }
    }

    // the small pictures of the grid, as they were downloaded
    val bytesOf = remember { ConcurrentHashMap<String, ByteArray>() }

    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    // a picture that turned out small: the owner decides before it is stored
    var smallOne by remember { mutableStateOf<ByteArray?>(null) }

    fun store(bytes: ByteArray) {
        fm.setCustomLogo(freqKhz, bytes, null) { ok ->
            Toast.makeText(context, if (ok) "Imagen guardada" else "Esa imagen no se pudo usar, prueba otra", Toast.LENGTH_SHORT).show()
        }
        onDismiss()
    }

    fun use(url: String, small: ByteArray?) {
        if (saving) return
        saving = true
        scope.launch {
            val full = withContext(Dispatchers.IO) {
                try { FmLogoFinder.download(url) } catch (e: Exception) {
                    AppLog.e("FmPicker", "the big picture did not download: ${e.javaClass.simpleName}: ${e.message}")
                    null
                }
            }
            saving = false
            val bytes = full ?: small
            when {
                bytes == null -> Toast.makeText(context, "Esa imagen no se pudo bajar, prueba otra", Toast.LENGTH_SHORT).show()
                FmLogoFinder.widthOfPicture(bytes) < SMALL_PX -> smallOne = bytes
                else -> store(bytes)
            }
        }
    }

    smallOne?.let { bytes ->
        AlertDialog(
            onDismissRequest = { smallOne = null },
            title = { Text("Esta imagen es pequeña") },
            text = { Text("Mide ${FmLogoFinder.widthOfPicture(bytes)} píxeles de ancho y se verá borrosa.", fontSize = 18.sp) },
            confirmButton = { TextButton(onClick = { smallOne = null }) { Text("Elegir otra", fontSize = 18.sp) } },
            dismissButton = { TextButton(onClick = { smallOne = null; store(bytes) }) { Text("Guardar igual", fontSize = 18.sp) } },
        )
    }

    if (google) {
        FmGoogleImages(words = words, onPicked = { google = false; use(it, null) }, onDismiss = { google = false })
        return
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier.fillMaxSize().padding(16.dp),
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        (if (stationName.isNotBlank()) "$stationName · " else "") + "$mhz MHz: toca la imagen que quieras",
                        style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onMore) { Text("Más opciones", fontSize = 18.sp) }
                    TextButton(onClick = onDismiss) { Text("Cerrar", fontSize = 18.sp) }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(value = words, onValueChange = { words = it }, singleLine = true, modifier = Modifier.weight(1f))
                    Button(onClick = { if (words.isNotBlank()) asked = words.trim() }) { Text("Buscar", fontSize = 18.sp) }
                    FilledTonalButton(onClick = { google = true }) { Text("Google Imágenes", fontSize = 18.sp) }
                    FilledTonalButton(onClick = onDevice) { Text("Del equipo", fontSize = 18.sp) }
                }
                Spacer(Modifier.height(10.dp))
                val shown = list
                when {
                    shown == null || saving -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    shown.isEmpty() -> Text(
                        if (failed) "No hay conexión a internet." else "No salió ninguna imagen. Cambia las palabras o usa Google Imágenes.",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    else -> LazyVerticalGrid(
                        columns = GridCells.Adaptive(150.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(shown, key = { it.imageUrl }) { c ->
                            CandidateCell(c, bytesOf) { use(c.imageUrl, bytesOf[c.thumbUrl]) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CandidateCell(c: FmLogoFinder.Candidate, bytesOf: ConcurrentHashMap<String, ByteArray>, onPick: () -> Unit) {
    var broken by remember(c.thumbUrl) { mutableStateOf(false) }
    var size by remember(c.imageUrl) { mutableStateOf(if (c.width > 0 && c.height > 0) "${c.width} x ${c.height}" else "") }
    // downloaded only when the cell is shown
    val bmp by produceState<Bitmap?>(null, c.thumbUrl) {
        value = withContext(Dispatchers.IO) {
            val bytes = bytesOf[c.thumbUrl] ?: FmLogoFinder.fetch(c.thumbUrl)?.also { bytesOf[c.thumbUrl] = it }
            bytes?.let {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(it, 0, it.size, o)
                // here the list shows the very picture that would be stored: its size is known now
                if (size.isEmpty() && c.imageUrl == c.thumbUrl && o.outWidth > 0) size = "${o.outWidth} x ${o.outHeight}"
                var sample = 1
                while (o.outWidth / (sample * 2) >= 240) sample *= 2
                BitmapFactory.decodeByteArray(it, 0, it.size, BitmapFactory.Options().apply { inSampleSize = sample })
            }
        }
        broken = value == null
    }
    Column(Modifier.clip(RoundedCornerShape(12.dp)).clickable(enabled = !broken, onClick = onPick)) {
        Box(
            modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp))
                .background(if (bmp != null) Color.White else MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            val b = bmp
            when {
                b != null -> Image(bitmap = b.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                broken -> Text("No disponible", style = MaterialTheme.typography.bodySmall)
                else -> CircularProgressIndicator()
            }
        }
        Text(c.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(if (size.isEmpty()) c.source else "$size · ${c.source}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}
