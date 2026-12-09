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
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Button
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

@Composable
fun NowPlayingScreen(
    playback: PlaybackUiState,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    onOpenMusic: () -> Unit,
    onOpenStations: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val fm = remember { FmController.get(context) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // the logo of the saved station that is tuned right now
    val pickLogo = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            val khz = fm.freqKhz.value
            scope.launch(kotlinx.coroutines.Dispatchers.IO) { fm.importLogo(khz, uri) }
        }
    }
    var showManual by remember { mutableStateOf(false) }
    val freq by fm.freqKhz.collectAsState()
    val favorites by fm.favorites.collectAsState()

    val playingSource = when {
        playback.stationUuid.startsWith(Keys.LOCAL_MEDIA_PREFIX) -> Source.Local
        playback.stationUuid.isNotEmpty() -> Source.Url
        else -> Source.Local
    }
    // the user's choice wins until something else starts playing
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val source = chosen?.let { runCatching { Source.valueOf(it) }.getOrNull() } ?: playingSource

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

    if (showManual) {
        ManualFmDialog(
            onDismiss = { showManual = false },
            onConfirm = { khz, name ->
                showManual = false
                // the tuner opened when FM was chosen; the exact frequency is set and kept right away
                fm.tune(khz)
                fm.saveCurrent(name)
            },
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
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            val fmLogo = if (source == Source.Fm) favorites.firstOrNull { it.freqKhz == freq }?.logo.orEmpty() else ""
            if (source == Source.Fm && fmLogo.isNotEmpty()) {
                AsyncImage(model = fmLogo, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else if (source == Source.Fm) {
                Text(
                    text = if (freq > 0) FmController.formatMhz(freq) else "FM",
                    fontSize = 72.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
                Source.Fm -> (if (freq > 0) "FM ${FmController.formatMhz(freq)} MHz" else "Radio FM") to "Radio del vehículo"
                Source.Local -> playback.mediaTitle.ifEmpty { "Nada en reproducción" } to playback.mediaArtist
                Source.Url -> {
                    val song = playback.currentMetadata
                    val station = playback.mediaArtist
                    (song.ifEmpty { station.ifEmpty { "Elige una emisora" } }) to (if (song.isNotEmpty()) station else "")
                }
            }
            Text(title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(subtitle, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }

            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
                val tint = MaterialTheme.colorScheme.onSecondaryContainer
                RoundTransport(MaterialTheme.colorScheme.secondaryContainer, 84.dp, {
                    if (source == Source.Fm) fm.scan(false) else onPrevious()
                }) { GlyphIcon(Glyph.Prev, tint) }
                if (source != Source.Fm) {
                    RoundTransport(MaterialTheme.colorScheme.primary, 104.dp, onTogglePlay) {
                        GlyphIcon(if (playback.isPlaying || playback.isBuffering) Glyph.Pause else Glyph.Play, MaterialTheme.colorScheme.onPrimary)
                    }
                }
                RoundTransport(MaterialTheme.colorScheme.secondaryContainer, 84.dp, {
                    if (source == Source.Fm) fm.scan(true) else onNext()
                }) { GlyphIcon(Glyph.Next, tint) }
            }

            if (source == Source.Fm) {
                Spacer(Modifier.height(16.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalButton(onClick = { showManual = true }) { Text("Escribir frecuencia") }
                    OutlinedButton(onClick = { fm.step(false) }) { Text("− 0.1") }
                    OutlinedButton(onClick = { fm.step(true) }) { Text("+ 0.1") }
                    val saved = favorites.firstOrNull { it.freqKhz == freq }
                    if (saved == null) FilledTonalButton(onClick = { fm.saveCurrent("") }, enabled = freq > 0) { Text("Guardar emisora") }
                    else {
                        OutlinedButton(onClick = { fm.remove(saved) }) { Text("Quitar de guardadas") }
                        OutlinedButton(onClick = {
                            pickLogo.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly))
                        }) { Text(if (saved.logo.isEmpty()) "Poner logo" else "Cambiar logo") }
                    }
                }
                if (favorites.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        favorites.forEach { fav ->
                            val selected = fav.freqKhz == freq
                            val label = if (fav.name == FmController.formatMhz(fav.freqKhz)) fav.name else "${fav.name}  ${FmController.formatMhz(fav.freqKhz)}"
                            if (selected) Button(onClick = { fm.tune(fav.freqKhz) }) { Text(label) }
                            else FilledTonalButton(onClick = { fm.tune(fav.freqKhz) }) { Text(label) }
                        }
                    }
                }
            }

            Spacer(Modifier.height(24.dp))
            // source selector
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Source.entries.forEach { s ->
                    val selected = s == source
                    val m = Modifier.weight(1f).height(60.dp)
                    if (selected) Button(onClick = { choose(s) }, modifier = m) { Text(s.label, fontSize = 18.sp) }
                    else FilledTonalButton(onClick = { choose(s) }, modifier = m) { Text(s.label, fontSize = 18.sp) }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (source != Source.Fm) {
                    OutlinedButton(onClick = if (source == Source.Local) onOpenMusic else onOpenStations) {
                        Text(if (source == Source.Local) "Elegir música" else "Elegir emisora")
                    }
                }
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
    Canvas(Modifier.size(40.dp)) {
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


/* Types the frequency (e.g. 96.3): it is tuned and saved right away; the name is suggested from the list of Santiago */
@Composable
private fun ManualFmDialog(onDismiss: () -> Unit, onConfirm: (Int, String) -> Unit) {
    var text by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var nameEdited by remember { mutableStateOf(false) }
    val khz = parseMhz(text)
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Emisora FM") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                androidx.compose.material3.OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it.filter { c -> c.isDigit() || c == '.' || c == ',' }.take(6)
                        if (!nameEdited) name = FmController.suggestedName(parseMhz(text)).orEmpty()
                    },
                    label = { Text("Frecuencia en MHz, por ejemplo 96.3") },
                    singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal),
                )
                androidx.compose.material3.OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; nameEdited = true },
                    label = { Text("Nombre (opcional)") },
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(enabled = khz != null, onClick = { khz?.let { onConfirm(it, name.trim()) } }) {
                Text("Sintonizar y guardar")
            }
        },
        dismissButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

/* "96.3" or "96,3" -> 96300 kHz; null when it is not inside the FM band */
private fun parseMhz(s: String): Int? {
    val v = s.replace(',', '.').toDoubleOrNull() ?: return null
    val khz = (Math.round(v * 10) * 100).toInt()
    return khz.takeIf { it in 87_500..108_000 }
}
