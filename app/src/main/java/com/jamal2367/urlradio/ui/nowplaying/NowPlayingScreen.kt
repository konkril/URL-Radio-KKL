/*
 * NowPlayingScreen.kt
 * The main "player" screen: cover, title, big transport buttons and the source selector
 * (Local / URL Radio / FM). Built for a head unit: large touch targets, landscape first.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.ui.nowplaying

import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.launch
import com.jamal2367.urlradio.Keys
import com.jamal2367.urlradio.R
import com.jamal2367.urlradio.fm.FmController
import com.jamal2367.urlradio.playback.PlaybackUiState

private enum class Source(val label: String) { Local("Local"), Url("URL Radio"), Fm("Radio FM") }

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NowPlayingScreen(
    playback: PlaybackUiState,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onOpenMusic: () -> Unit,
    onOpenStations: () -> Unit,
    onOpenSettings: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val fm = remember { FmController.get(context) }
    val fmInfo by fm.info.collectAsState()
    val freq = fmInfo.freqKhz

    // every announcement of the tuner makes the source be read again
    val tunerSeen by fm.tunerSeen.collectAsState()
    val savedSource = remember(tunerSeen, playback.isPlaying, playback.isBuffering, playback.stationUuid) { com.jamal2367.urlradio.widget.RadioWidget.source(context) }
    val playingSource = when {
        (playback.isPlaying || playback.isBuffering) && playback.stationUuid.startsWith(Keys.LOCAL_MEDIA_PREFIX) -> Source.Local
        (playback.isPlaying || playback.isBuffering) && playback.stationUuid.isNotEmpty() -> Source.Url
        // our player is silent and the last thing was the radio: the tuner has the sound
        // (a station stays loaded in the player after a restart, which used to show URL Radio)
        savedSource == com.jamal2367.urlradio.widget.RadioWidget.Src.FM -> Source.Fm
        playback.stationUuid.startsWith(Keys.LOCAL_MEDIA_PREFIX) -> Source.Local
        playback.stationUuid.isNotEmpty() -> Source.Url
        // nothing loaded yet: the source that was used last
        else -> when (savedSource) {
            com.jamal2367.urlradio.widget.RadioWidget.Src.LOCAL -> Source.Local
            com.jamal2367.urlradio.widget.RadioWidget.Src.FM -> Source.Fm
            else -> Source.Url
        }
    }
    // the user's choice wins until something else starts playing
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val source = chosen?.let { runCatching { Source.valueOf(it) }.getOrNull() } ?: playingSource

    // what is loaded in the player matches the chosen source?
    val loadedIsLocal = playback.stationUuid.startsWith(Keys.LOCAL_MEDIA_PREFIX)
    val loadedIsUrl = playback.stationUuid.isNotEmpty() && !loadedIsLocal
    val loadedMatches = (source == Source.Local && loadedIsLocal) || (source == Source.Url && loadedIsUrl)

    /* The service loads the source: the last local track (shuffled) or the last station */
    fun startSource(s: Source) {
        val action = if (s == Source.Local) Keys.ACTION_SOURCE_LOCAL else Keys.ACTION_SOURCE_URL
        androidx.core.content.ContextCompat.startForegroundService(
            context,
            android.content.Intent(context, com.jamal2367.urlradio.PlayerService::class.java).setAction(action)
        )
    }

    fun choose(s: Source) {
        chosen = s.name
        com.jamal2367.urlradio.widget.RadioWidget.setSource(
            context,
            when (s) { Source.Local -> com.jamal2367.urlradio.widget.RadioWidget.Src.LOCAL; Source.Url -> com.jamal2367.urlradio.widget.RadioWidget.Src.URL; Source.Fm -> com.jamal2367.urlradio.widget.RadioWidget.Src.FM }
        )
        if (s == Source.Fm) {
            // the tuner takes over the sound; stop our own player first
            if (playback.isPlaying) onTogglePlay()
            fm.openTuner()
        }
    }

    // ---- FM: name and picture changed by hand (long press on the picture or the name) ----
    var fmMenu by remember { mutableStateOf(false) }
    var fmPicker by remember { mutableStateOf(false) }   // the list of pictures from the internet
    var fmAsk by remember { mutableStateOf<String?>(null) }   // "name" or "url"
    var fmText by remember { mutableStateOf("") }
    val pickImage = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null && freq > 0) {
            val bytes = runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            fm.setCustomLogo(freq, bytes, null) { ok ->
                android.widget.Toast.makeText(context, if (ok) "Imagen guardada" else "No se pudo usar esa imagen", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    fun fromDevice() {
        try { pickImage.launch("image/*") } catch (e: Exception) {
            android.widget.Toast.makeText(context, "Esta radio no tiene galería: usa la dirección de internet", android.widget.Toast.LENGTH_LONG).show()
        }
    }
    val fmLabel = if (freq > 0) "${FmController.formatMhz(freq)} MHz" else "FM"
    if (fmMenu && freq > 0) {
        AlertDialog(
            onDismissRequest = { fmMenu = false },
            title = { Text("Radio FM · $fmLabel") },
            text = {
                Column {
                    TextButton(onClick = { fmMenu = false; fmPicker = true }) { Text("Buscar imágenes en internet", fontSize = 20.sp) }
                    TextButton(onClick = { fmMenu = false; fmText = fmInfo.name; fmAsk = "name" }) { Text("Cambiar el nombre", fontSize = 20.sp) }
                    TextButton(onClick = {
                        fmMenu = false
                        fromDevice()
                    }) { Text("Elegir una imagen del equipo", fontSize = 20.sp) }
                    TextButton(onClick = { fmMenu = false; fmText = ""; fmAsk = "url" }) { Text("Imagen desde internet (dirección de la imagen o de la página)", fontSize = 20.sp) }
                    TextButton(onClick = { fmMenu = false; fm.resetCustom(freq) }) { Text("Volver al nombre y logo automáticos", fontSize = 20.sp) }
                }
            },
            confirmButton = { TextButton(onClick = { fmMenu = false }) { Text("Cerrar") } },
        )
    }
    if (fmPicker && freq > 0) {
        FmImagePicker(
            freqKhz = freq, stationName = fmInfo.name,
            onDevice = { fmPicker = false; fromDevice() },
            onMore = { fmPicker = false; fmMenu = true },
            onDismiss = { fmPicker = false },
        )
    }
    if (fmAsk != null && freq > 0) {
        val isName = fmAsk == "name"
        AlertDialog(
            onDismissRequest = { fmAsk = null },
            title = { Text(if (isName) "Nombre de la emisora ($fmLabel)" else "Dirección de la imagen o de la página ($fmLabel)") },
            text = {
                OutlinedTextField(
                    value = fmText,
                    onValueChange = { fmText = it },
                    singleLine = true,
                    placeholder = { Text(if (isName) "Por ejemplo: La 91" else "la91fm.com  o  https://.../logo.jpg") },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val text = fmText
                    fmAsk = null
                    if (isName) fm.setCustomName(freq, text)
                    else if (text.isNotBlank()) {
                        val t = text.trim()
                        val done: (Boolean) -> Unit = { ok ->
                            android.widget.Toast.makeText(context, if (ok) "Imagen guardada" else "No se pudo bajar esa imagen", android.widget.Toast.LENGTH_SHORT).show()
                        }
                        if (t.startsWith("content://") || t.startsWith("file://")) {
                            // an address of a file of the unit (as the gallery gives it), not of the internet
                            val bytes = runCatching { context.contentResolver.openInputStream(android.net.Uri.parse(t))?.use { it.readBytes() } }.getOrNull()
                            fm.setCustomLogo(freq, bytes, null, done = done)
                        } else fm.setCustomLogo(freq, null, t, done = done)
                    }
                }) { Text("Guardar") }
            },
            dismissButton = { TextButton(onClick = { fmAsk = null }) { Text("Cancelar") } },
        )
    }

    Row(
        modifier = modifier
            .fillMaxSize()
            .padding(contentPadding)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(28.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // ---- cover ----
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .aspectRatio(1f, matchHeightConstraintsFirst = true)
                .clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .combinedClickable(onClick = {}, onLongClick = { if (source == Source.Fm && freq > 0) fmMenu = true }),
            contentAlignment = Alignment.Center,
        ) {
            if (source == Source.Fm) {
                if (fmInfo.logoUri.isNotEmpty()) {
                    AsyncImage(model = fmInfo.logoUri, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                } else {
                    // no logo found: a card with the name and the frequency
                    val card = remember(fmInfo.name, freq) {
                        com.jamal2367.urlradio.fm.FmLogoFinder.card(fmInfo.name, if (freq > 0) FmController.formatMhz(freq) else "", 700).asImageBitmap()
                    }
                    androidx.compose.foundation.Image(bitmap = card, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                }
            } else {
                val model: Any? = playback.artworkData ?: playback.artworkUri
                val placeholder = painterResource(R.drawable.ic_default_station_image_72dp)
                AsyncImage(
                    model = model,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    placeholder = placeholder,
                    error = placeholder,
                    fallback = placeholder,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // ---- text, controls, sources ----
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.Center,
        ) {
            val (title, subtitle) = when (source) {
                Source.Fm -> {
                    // the name leads and the frequency is written once, small, below it
                    val mhz = if (freq > 0) "${FmController.formatMhz(freq)} MHz" else ""
                    if (fmInfo.name.isNotEmpty()) fmInfo.name to mhz
                    else (mhz.ifEmpty { "Radio FM" }) to (if (mhz.isNotEmpty()) "Radio FM" else "Radio del vehículo")
                }
                Source.Local -> playback.mediaTitle.ifEmpty { "Nada en reproducción" } to playback.mediaArtist
                Source.Url -> {
                    val song = playback.currentMetadata
                    val station = playback.mediaArtist
                    (song.ifEmpty { station.ifEmpty { "Elige una emisora" } }) to (if (song.isNotEmpty()) station else "")
                }
            }
            Text(
                title,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.combinedClickable(onClick = {}, onLongClick = { if (source == Source.Fm && freq > 0) fmMenu = true }),
            )
            if (subtitle.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(subtitle, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }

            Spacer(Modifier.height(20.dp))
            if (source == Source.Fm) {
                // the station is changed on the real radio; this only shows it
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilledTonalButton(onClick = { fm.openTuner() }) { Text("Abrir la radio FM") }
                    if (freq > 0) FilledTonalButton(onClick = { fmPicker = true }) { Text("Cambiar imagen") }
                }
                if (freq > 0) {
                    Spacer(Modifier.height(6.dp))
                    Text("Mantén pulsado el nombre para cambiarlo", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                    val tint = MaterialTheme.colorScheme.onSecondaryContainer
                    RoundTransport(MaterialTheme.colorScheme.secondaryContainer, 100.dp, {
                        if (loadedMatches) onPrevious() else startSource(source)
                    }) { GlyphIcon(Glyph.Prev, tint) }
                    RoundTransport(MaterialTheme.colorScheme.primary, 124.dp, {
                        if (loadedMatches) onTogglePlay() else startSource(source)
                    }) {
                        GlyphIcon(if (loadedMatches && (playback.isPlaying || playback.isBuffering)) Glyph.Pause else Glyph.Play, MaterialTheme.colorScheme.onPrimary)
                    }
                    RoundTransport(MaterialTheme.colorScheme.secondaryContainer, 100.dp, {
                        if (loadedMatches) onNext() else startSource(source)
                    }) { GlyphIcon(Glyph.Next, tint) }
                }
            }

            Spacer(Modifier.height(24.dp))
            // source selector
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Source.entries.forEach { s ->
                    val selected = s == source
                    val m = Modifier.weight(1f).height(72.dp)
                    if (selected) Button(onClick = { choose(s) }, modifier = m) { Text(s.label, fontSize = 20.sp) }
                    else FilledTonalButton(onClick = { choose(s) }, modifier = m) { Text(s.label, fontSize = 20.sp) }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (source != Source.Fm) {
                    OutlinedButton(onClick = if (source == Source.Local) onOpenMusic else onOpenStations) {
                        Text(if (source == Source.Local) "Elegir música" else "Elegir emisora")
                    }
                }
                OutlinedButton(onClick = onOpenSettings) { Text("Ajustes") }
                OutlinedButton(onClick = { com.jamal2367.urlradio.log.AppLog.share(context) }) { Text("Enviar registro") }
            }
        }
    }
}

@Composable
private fun RoundTransport(color: Color, size: androidx.compose.ui.unit.Dp, onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(color)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { content() }
}

private enum class Glyph { Prev, Play, Pause, Next }

@Composable
private fun GlyphIcon(kind: Glyph, color: Color) {
    Canvas(Modifier.size(48.dp)) {
        val w = size.width
        val h = size.height
        when (kind) {
            Glyph.Play -> drawPath(Path().apply { moveTo(w * .22f, h * .1f); lineTo(w * .9f, h * .5f); lineTo(w * .22f, h * .9f); close() }, color)
            Glyph.Pause -> {
                drawRect(color, Offset(w * .18f, h * .1f), Size(w * .22f, h * .8f))
                drawRect(color, Offset(w * .6f, h * .1f), Size(w * .22f, h * .8f))
            }
            Glyph.Next -> {
                drawPath(Path().apply { moveTo(w * .08f, h * .12f); lineTo(w * .68f, h * .5f); lineTo(w * .08f, h * .88f); close() }, color)
                drawRect(color, Offset(w * .74f, h * .12f), Size(w * .16f, h * .76f))
            }
            Glyph.Prev -> {
                drawPath(Path().apply { moveTo(w * .92f, h * .12f); lineTo(w * .32f, h * .5f); lineTo(w * .92f, h * .88f); close() }, color)
                drawRect(color, Offset(w * .10f, h * .12f), Size(w * .16f, h * .76f))
            }
        }
    }
}
