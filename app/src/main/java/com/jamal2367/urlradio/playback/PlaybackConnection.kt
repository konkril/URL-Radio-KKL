/*
 * PlaybackConnection.kt
 * Owns the MediaController connection to PlayerService and exposes playback as a StateFlow
 *
 * This replaces the controller handling that used to live in PlayerFragment, including the
 * Handler-driven 500 ms sleep timer poll. The poll now runs as a coroutine that is tied to
 * the connection, so it cannot outlive the screen.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.playback

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.jamal2367.urlradio.Keys
import com.jamal2367.urlradio.PlayerService
import com.jamal2367.urlradio.core.Station
import com.jamal2367.urlradio.helpers.CollectionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

/** How often the sleep timer remaining time is polled from the service. */
private const val SLEEP_TIMER_POLL_INTERVAL_MS = 500L

/**
 * How many poll ticks pass between two metadata refreshes. PlayerService pushes every change
 * on its own (see Keys.CMD_METADATA_UPDATED); this is only the safety net for the case where
 * the broadcast is missed, for example while the controller is reconnecting.
 */
private const val METADATA_REFRESH_EVERY_N_TICKS = 8

/*
 * androidx.annotation.OptIn (not Kotlin's) is what the UnsafeOptInUsageError lint check
 * looks for. Marking the class @UnstableApi instead would propagate the requirement to
 * every caller, which is not what an app wants.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackConnection(
    private val context: Context,
    private val scope: CoroutineScope,
) {

    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var pollJob: Job? = null

    private val controller: MediaController?
        get() = controllerFuture?.takeIf { it.isDone && !it.isCancelled }?.get()

    // what the user asked while the controller was not ready (the app was just opened, or the service had been closed)
    private var pending: ((MediaController) -> Unit)? = null

    /*
     * Runs the action at once when the controller is connected. Otherwise the last wish is kept
     * and runs as soon as the connection is ready - a tap is never lost. A connection that has
     * died (the unit closed the service) is built again.
     */
    private fun withController(what: String, action: (MediaController) -> Unit) {
        val c = controller
        if (c != null && c.isConnected) {
            action(c)
            return
        }
        com.jamal2367.urlradio.log.AppLog.d("Control", "$what: the player was not connected yet - waiting for the connection")
        pending = action
        if (c != null) release()
        connect()
    }

    private val listener = object : Player.Listener {

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            _state.update { it.copy(stationUuid = mediaItem?.mediaId.orEmpty()) }
            refreshMetadataHistory()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _state.update {
                it.copy(
                    isPlaying = isPlaying,
                    // buffering means: playback was requested but is not running yet
                    isBuffering = !isPlaying && controller?.playWhenReady == true,
                )
            }
            refreshMetadataHistory()
        }

        override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
            _state.update {
                it.copy(
                    mediaTitle = mediaMetadata.title?.toString().orEmpty(),
                    mediaArtist = mediaMetadata.artist?.toString().orEmpty(),
                    artworkData = mediaMetadata.artworkData,
                    artworkUri = mediaMetadata.artworkUri?.toString(),
                )
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            _state.update {
                it.copy(isBuffering = playWhenReady && controller?.isPlaying != true)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            _state.update {
                it.copy(
                    isPlaying = false,
                    isBuffering = false,
                    errorEvent = System.currentTimeMillis(),
                )
            }
        }
    }

    /*
     * Receives what PlayerService pushes out on its own. The metadata history used to be
     * pulled only on connect and on a play/pause change, which is why a track change during
     * playback did not reach the screen until the station was restarted.
     */
    private val sessionListener = object : MediaController.Listener {
        override fun onCustomCommand(
            controller: MediaController,
            command: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (command.customAction == Keys.CMD_RECORDING_UPDATED) {
                applyRecordingState(args)
                val savedFile: String? = args.getString(Keys.EXTRA_RECORDING_SAVED_FILE)
                val event: RecordingEvent? = when {
                    args.getBoolean(Keys.EXTRA_RECORDING_FAILED) -> RecordingEvent.Failed
                    savedFile != null -> RecordingEvent.Saved(savedFile)
                    else -> null
                }
                if (event != null) _state.update { it.copy(recordingEvent = event) }
            }
            if (command.customAction == Keys.CMD_METADATA_UPDATED) {
                val history = args.getStringArrayList(Keys.EXTRA_METADATA_HISTORY).orEmpty()
                if (history.isNotEmpty()) {
                    _state.update { it.copy(metadataHistory = history.toList()) }
                }
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
    }

    /* Connects to PlayerService. Safe to call repeatedly. */
    fun connect() {
        if (controllerFuture != null) return
        val token = SessionToken(context, ComponentName(context, PlayerService::class.java))
        val future = MediaController.Builder(context, token)
            .setListener(sessionListener)
            .buildAsync()
        controllerFuture = future
        future.addListener({ onControllerReady() }, MoreExecutors.directExecutor())
    }

    /* Releases the controller. Safe to call repeatedly. */
    fun release() {
        pollJob?.cancel()
        pollJob = null
        controller?.removeListener(listener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        _state.update { it.copy(isConnected = false) }
    }

    private fun onControllerReady() {
        val controller = this.controller ?: return
        controller.addListener(listener)
        _state.update {
            it.copy(
                isConnected = true,
                stationUuid = controller.currentMediaItem?.mediaId.orEmpty(),
                isPlaying = controller.isPlaying,
                isBuffering = controller.playWhenReady && !controller.isPlaying,
                mediaTitle = controller.mediaMetadata.title?.toString().orEmpty(),
                mediaArtist = controller.mediaMetadata.artist?.toString().orEmpty(),
                artworkData = controller.mediaMetadata.artworkData,
                artworkUri = controller.mediaMetadata.artworkUri?.toString(),
            )
        }
        refreshMetadataHistory()
        refreshRecordingState()
        startPolling()
        pending?.let {
            pending = null
            com.jamal2367.urlradio.log.AppLog.d("Control", "connected: running the tap that was waiting")
            it(controller)
        }
    }

    /*
     * Polls the sleep timer while there is something worth polling for. The old
     * implementation used a Handler that ran every 500 ms forever, including while the
     * app was idle, and was never removed on destroy.
     */
    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            var tick = 0
            while (isActive) {
                val current = _state.value
                if (current.isPlaying || current.sleepTimerRemaining > 0L) {
                    refreshSleepTimer()
                } else if (current.sleepTimerRemaining != 0L) {
                    _state.update { it.copy(sleepTimerRemaining = 0L) }
                }
                if (current.isRecording) {
                    refreshRecordingState()
                }
                if (current.isPlaying && tick % METADATA_REFRESH_EVERY_N_TICKS == 0) {
                    refreshMetadataHistory()
                }
                tick++
                delay(SLEEP_TIMER_POLL_INTERVAL_MS.milliseconds)
            }
        }
    }

    private fun refreshSleepTimer() {
        val controller = this.controller ?: return
        val future = controller.sendCustomCommand(
            SessionCommand(Keys.CMD_REQUEST_SLEEP_TIMER_REMAINING, Bundle.EMPTY),
            Bundle.EMPTY,
        )
        future.addListener({
            val remaining = runCatching {
                future.get().extras.getLong(Keys.EXTRA_SLEEP_TIMER_REMAINING)
            }.getOrDefault(0L)
            _state.update { it.copy(sleepTimerRemaining = remaining) }
        }, MoreExecutors.directExecutor())
    }

    private fun refreshRecordingState() {
        val controller = this.controller ?: return
        val future = controller.sendCustomCommand(
            SessionCommand(Keys.CMD_REQUEST_RECORDING_STATE, Bundle.EMPTY),
            Bundle.EMPTY,
        )
        future.addListener({
            runCatching { future.get().extras }.getOrNull()?.let { applyRecordingState(it) }
        }, MoreExecutors.directExecutor())
    }

    private fun applyRecordingState(extras: Bundle) {
        if (!extras.containsKey(Keys.EXTRA_RECORDING_ACTIVE)) return
        _state.update {
            it.copy(
                isRecording = extras.getBoolean(Keys.EXTRA_RECORDING_ACTIVE),
                recordingElapsed = extras.getLong(Keys.EXTRA_RECORDING_ELAPSED),
                recordingRemaining = extras.getLong(Keys.EXTRA_RECORDING_REMAINING),
            )
        }
    }

    /* Starts recording - with a duration greater than zero it stops on its own after that long. */
    fun startRecording(durationMillis: Long = 0L) {
        val controller = this.controller ?: return
        val args = Bundle().apply { putLong(Keys.EXTRA_RECORDING_DURATION, durationMillis) }
        val future = controller.sendCustomCommand(
            SessionCommand(Keys.CMD_START_RECORDING, Bundle.EMPTY),
            args,
        )
        future.addListener({
            runCatching { future.get().extras }.getOrNull()?.let { applyRecordingState(it) }
        }, MoreExecutors.directExecutor())
    }

    fun stopRecording() {
        val controller = this.controller ?: return
        controller.sendCustomCommand(
            SessionCommand(Keys.CMD_STOP_RECORDING, Bundle.EMPTY),
            Bundle.EMPTY,
        )
        _state.update { it.copy(isRecording = false, recordingElapsed = 0L, recordingRemaining = 0L) }
    }

    /* Clears the one-shot recording event after the UI has shown it. */
    fun consumeRecordingEvent() {
        _state.update { it.copy(recordingEvent = null) }
    }

    fun refreshMetadataHistory() {
        val controller = this.controller ?: return
        val future = controller.sendCustomCommand(
            SessionCommand(Keys.CMD_REQUEST_METADATA_HISTORY, Bundle.EMPTY),
            Bundle.EMPTY,
        )
        future.addListener({
            val history = runCatching {
                future.get().extras.getStringArrayList(Keys.EXTRA_METADATA_HISTORY)
            }.getOrNull().orEmpty()
            if (history.isNotEmpty()) {
                _state.update { it.copy(metadataHistory = history.toList()) }
            }
        }, MoreExecutors.directExecutor())
    }

    /* Starts playback of a station, replacing whatever was playing. */
    fun play(station: Station) = withController("play station") { controller ->
        if (controller.isPlaying) controller.pause()
        controller.setMediaItem(CollectionHelper.buildMediaItem(context, station))
        controller.prepare()
        controller.play()
    }

    fun pause() = withController("pause") { it.pause() }

    /* Plays a queue of local tracks, starting at startIndex. */
    fun playLocal(items: List<MediaItem>, startIndex: Int) {
        if (items.isEmpty()) return
        withController("play local") { controller ->
            controller.setMediaItems(items, startIndex.coerceIn(0, items.lastIndex), 0L)
            controller.prepare()
            controller.play()
        }
    }

    /* Play / pause whatever is loaded. */
    fun togglePlay() = withController("play / pause") { controller ->
        if (controller.currentMediaItem == null) {
            // nothing loaded (the app was just restarted): the service loads the last source and plays it
            val local = com.jamal2367.urlradio.widget.RadioWidget.source(context) == com.jamal2367.urlradio.widget.RadioWidget.Src.LOCAL
            androidx.core.content.ContextCompat.startForegroundService(
                context,
                android.content.Intent(context, PlayerService::class.java).setAction(if (local) Keys.ACTION_SOURCE_LOCAL else Keys.ACTION_SOURCE_URL)
            )
        } else if (controller.isPlaying || controller.playWhenReady) {
            controller.pause()
        } else {
            controller.play()
        }
    }

    /*
     * The session does not let a controller call next / previous (log: "Controller isn't allowed
     * to call command 9 / 7"), so the arrows go to the service the same way the widget's do.
     */
    fun skipToNext() = skipViaService(Keys.ACTION_NEXT, "next")

    fun skipToPrevious() = skipViaService(Keys.ACTION_PREVIOUS, "previous")

    private fun skipViaService(action: String, what: String) {
        com.jamal2367.urlradio.log.AppLog.d("Control", "arrow: $what (through the service)")
        try {
            androidx.core.content.ContextCompat.startForegroundService(
                context,
                android.content.Intent(context, PlayerService::class.java).setAction(action)
            )
        } catch (e: Exception) {
            com.jamal2367.urlradio.log.AppLog.e("Control", "arrow: $what failed: ${e.message}")
        }
    }

    /*
     * Tapping the station that is currently playing pauses it; tapping any other station
     * starts that one. Mirrors the behavior of the old onPlayButtonTapped.
     */
    fun togglePlayPause(station: Station) = withController("station tapped") { controller ->
        if (controller.isPlaying && station.uuid == _state.value.stationUuid) {
            controller.pause()
        } else {
            play(station)
        }
    }

    /* Plays a stream address that is not part of the collection. */
    fun playStreamDirectly(streamUri: String) = withController("play address") { controller ->
        val args = Bundle().apply { putString(Keys.KEY_STREAM_URI, streamUri) }
        controller.sendCustomCommand(SessionCommand(Keys.CMD_PLAY_STREAM, Bundle.EMPTY), args)
    }

    fun startSleepTimer(durationMillis: Long) {
        val controller = this.controller ?: return
        val args = Bundle().apply { putLong(Keys.SLEEP_TIMER_DURATION, durationMillis) }
        controller.sendCustomCommand(SessionCommand(Keys.CMD_START_SLEEP_TIMER, args), args)
        refreshSleepTimer()
    }

    fun cancelSleepTimer() {
        val controller = this.controller ?: return
        controller.sendCustomCommand(
            SessionCommand(Keys.CMD_CANCEL_SLEEP_TIMER, Bundle.EMPTY),
            Bundle.EMPTY,
        )
        _state.update { it.copy(sleepTimerRemaining = 0L) }
    }

    /* Clears the one-shot error flag after the UI has shown it. */
    fun consumeError() {
        _state.update { it.copy(errorEvent = null) }
    }
}
