/*
 * LocalMusicScreen.kt
 * Implements the screen that plays music stored on the radio / USB stick
 *
 * Big buttons on purpose: it is meant to be used in a car.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.ui.music

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.jamal2367.urlradio.Keys
import com.jamal2367.urlradio.playback.PlaybackUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One audio file found on the device. */
data class LocalTrack(
    val id: Long,
    val title: String,
    val artist: String,
    val uri: Uri,
    val albumArt: Uri?,
    /** Artist guessed from the folder (Artist/Album/file) when the file has no artist tag; only a search hint. */
    val guessedArtist: String = "",
    val album: String = "",
)

/* How many tracks are put in the play queue at once (a longer queue could exceed IPC limits). */
private const val MAX_QUEUE_SIZE = 200

@Composable
fun LocalMusicScreen(
    playback: PlaybackUiState,
    onPlay: (List<MediaItem>, Int) -> Unit,
    onTogglePlay: () -> Unit,
    onNext: () -> Unit,
    onPrevious: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val permission: String = if (Build.VERSION.SDK_INT >= 33) {
        Manifest.permission.READ_MEDIA_AUDIO
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted = it }

    var tracks by remember { mutableStateOf<List<LocalTrack>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }

    LaunchedEffect(granted) {
        if (granted) {
            loading = true
            tracks = withContext(Dispatchers.IO) { queryTracks(context) }
            loading = false
        }
    }

    val visible: List<LocalTrack> = remember(tracks, filter) {
        val term = filter.trim().lowercase()
        if (term.isEmpty()) tracks
        else tracks.filter { it.title.lowercase().contains(term) || it.artist.lowercase().contains(term) }
    }

    val localPlaying = playback.stationUuid.startsWith(Keys.LOCAL_MEDIA_PREFIX)

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(top = contentPadding.calculateTopPadding(), bottom = contentPadding.calculateBottomPadding())
            .padding(horizontal = 16.dp),
    ) {
        if (!granted) {
            Text(
                text = "Para reproducir tu música la app necesita permiso para leer los archivos de audio.",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(vertical = 16.dp),
            )
            Button(
                onClick = { permissionLauncher.launch(permission) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(64.dp),
            ) { Text("Dar permiso") }
            return@Column
        }

        // now playing + big controls
        Text(
            text = if (localPlaying && playback.mediaTitle.isNotEmpty()) playback.mediaTitle else "Elige una canción",
            style = MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 8.dp),
        )
        Text(
            text = if (localPlaying) playback.mediaArtist else "",
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
        ) {
            Button(
                onClick = onPrevious,
                modifier = Modifier
                    .weight(1f)
                    .height(64.dp),
            ) { Text("Anterior") }
            Button(
                onClick = onTogglePlay,
                modifier = Modifier
                    .weight(1f)
                    .height(64.dp),
            ) { Text(if (playback.isPlaying) "Pausa" else "Play") }
            Button(
                onClick = onNext,
                modifier = Modifier
                    .weight(1f)
                    .height(64.dp),
            ) { Text("Siguiente") }
        }

        OutlinedTextField(
            value = filter,
            onValueChange = { filter = it },
            singleLine = true,
            label = { Text("Buscar canción o artista") },
            modifier = Modifier.fillMaxWidth(),
        )

        when {
            loading -> Text("Cargando música…", modifier = Modifier.padding(16.dp))
            visible.isEmpty() -> Text(
                text = "No se encontró música en el almacenamiento.",
                modifier = Modifier.padding(16.dp),
            )
            else -> LazyColumn(modifier = Modifier.fillMaxSize()) {
                itemsIndexed(visible, key = { _, t -> t.id }) { index, track ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val queue = visible.drop(index).take(MAX_QUEUE_SIZE).map { toMediaItem(it) }
                                onPlay(queue, 0)
                            }
                            .padding(vertical = 14.dp),
                    ) {
                        Text(
                            text = track.title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = track.artist,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

/* Builds the item the player service plays; the prefix keeps it apart from radio stations. */
internal fun toMediaItem(track: LocalTrack): MediaItem {
    // the artist of the tags, or else the one guessed from the folder name; the title without its track number
    val artist = track.artist.ifEmpty { com.jamal2367.urlradio.cover.CoverArtFinder.cleanArtist(track.guessedArtist) }
    return MediaItem.Builder()
        .setMediaId(Keys.LOCAL_MEDIA_PREFIX + track.id)
        .setUri(track.uri)
        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(track.uri).build())
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(com.jamal2367.urlradio.cover.CoverArtFinder.displayTitle(track.title))
                .setArtist(artist.ifEmpty { null })
                .setAlbumArtist(artist.ifEmpty { null })
                .setAlbumTitle(track.album.ifEmpty { null })
                .setIsPlayable(true)
                .build()
        )
        .build()
}

/* Reads every music file the system has indexed. */
internal fun queryTracks(context: Context): List<LocalTrack> {
    val result = mutableListOf<LocalTrack>()
    val projection = arrayOf(
        MediaStore.Audio.Media._ID,
        MediaStore.Audio.Media.TITLE,
        MediaStore.Audio.Media.ARTIST,
        MediaStore.Audio.Media.ALBUM_ID,
        MediaStore.Audio.Media.ALBUM,
        MediaStore.Audio.Media.DATA,
    )
    val albumArtBase: Uri = Uri.parse("content://media/external/audio/albumart")
    try {
        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.Audio.Media.IS_MUSIC} != 0",
            null,
            "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC",
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
            val albumNameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val artist = cursor.getString(artistCol).orEmpty()
                val album = cursor.getString(albumNameCol).orEmpty().let { if (it == "<unknown>") "" else it }
                // /storage/xxxx/Music/Artist/Album/01 - Song.mp3  ->  "Artist"
                val parts = cursor.getString(dataCol).orEmpty().split('/')
                val guessed = parts.getOrNull(parts.size - 3).orEmpty().takeIf {
                    parts.size >= 6 && it.lowercase() !in setOf("music", "musica", "download", "downloads", "audio", "media", "0", "emulated", "storage", "sdcard")
                }.orEmpty()
                result.add(
                    LocalTrack(
                        id = id,
                        title = cursor.getString(titleCol).orEmpty().ifEmpty { "Sin título" },
                        artist = if (artist == "<unknown>") "" else artist,
                        uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id),
                        albumArt = ContentUris.withAppendedId(albumArtBase, cursor.getLong(albumCol)),
                        guessedArtist = guessed,
                        album = album,
                    )
                )
            }
        }
    } catch (e: Exception) {
        // permission revoked or storage not available: the screen shows "no music found"
    }
    return result
}
