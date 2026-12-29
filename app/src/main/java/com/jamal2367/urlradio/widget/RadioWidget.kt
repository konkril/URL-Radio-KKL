/*
 * RadioWidget.kt
 * The home screen widget: the player of the app, for the head unit's launcher.
 * Cover, title, back / play / next, FM extras and the source selector (Local / URL Radio / FM).
 *
 * PlayerService pushes every change through update(); the FM controller calls refresh()
 * when the tuner's frequency or the saved stations change. When the launcher asks on its
 * own - the widget was just placed, or the device restarted - the widget reads the same
 * from the saved player state.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.RemoteViews
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import com.jamal2367.urlradio.Keys
import com.jamal2367.urlradio.MainActivity
import com.jamal2367.urlradio.PlayerService
import com.jamal2367.urlradio.R
import com.jamal2367.urlradio.core.Station
import com.jamal2367.urlradio.fm.FmController
import com.jamal2367.urlradio.helpers.CollectionHelper
import com.jamal2367.urlradio.helpers.FileHelper
import com.jamal2367.urlradio.helpers.PreferencesHelper


@androidx.annotation.OptIn(UnstableApi::class)
class RadioWidget : AppWidgetProvider() {

    /* The source buttons arrive here (not at the service): the tap is logged and the widget changes at once */
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_PICK_SOURCE) {
            val src = runCatching { Src.valueOf(intent.getStringExtra(EXTRA_SRC).orEmpty()) }.getOrNull()
            if (src != null) pickSource(context, src)
            return
        }
        super.onReceive(context, intent)
    }

    /* The launcher asks for content: the widget was placed, resized, or the device restarted */
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        com.jamal2367.urlradio.log.AppLog.d("Widget", "launcher asks for content: ${appWidgetIds.joinToString()}")
        try {
            appWidgetManager.updateAppWidget(appWidgetIds, buildViews(context, state ?: loadSavedState(context)))
        } catch (e: Throwable) {
            com.jamal2367.urlradio.log.AppLog.e("Widget", "onUpdate failed", e)
        }
    }

    /* Resized: the layout adapts by itself, the content is simply drawn again */
    override fun onAppWidgetOptionsChanged(context: Context, appWidgetManager: AppWidgetManager, appWidgetId: Int, newOptions: android.os.Bundle?) {
        appWidgetManager.updateAppWidget(appWidgetId, buildViews(context, state ?: loadSavedState(context)))
    }

    enum class Src { LOCAL, URL, FM }

    /* What the service last told the widget */
    private class WidgetState(
        val station: Station?,
        val isPlaying: Boolean,
        val isLocal: Boolean,
        val songTitle: String,        // radio: the current "Artist - Title" line
        val localTitle: String,
        val localArtist: String,
        val cover: Bitmap?,
    )


    companion object {

        private val tag: String = RadioWidget::class.java.simpleName

        private const val PREFS = "widget_state"
        private const val KEY_SOURCE = "source"
        private const val KEY_LAST_LOCAL = "last_local_id"
        private const val KEY_FM_CHOSEN_AT = "fm_chosen_at"
        // after choosing FM, our own player starting by itself (restart of the app, media keys) does not take the widget out of FM
        private const val FM_STICKY_MS = 45_000L


        private const val REQUEST_OPEN = 5001
        private const val REQUEST_PLAY = 5002
        private const val REQUEST_PREV = 5003
        private const val REQUEST_NEXT = 5004
        private const val REQUEST_SRC_LOCAL = 5005
        private const val REQUEST_SRC_URL = 5006
        private const val REQUEST_SRC_FM = 5007
        // at most this many pixels per side: a widget update carries the bitmap, and the launcher has a memory limit for it
        private const val IMAGE_SIZE_PX = 480
        private const val CARD_SIZE_PX = 400
        private const val ACTION_PICK_SOURCE = "com.jamal2367.urlradio.action.WIDGET_PICK_SOURCE"
        private const val EXTRA_SRC = "src"
        private const val REDRAW_DELAY_MS = 120L

        @Volatile
        private var state: WidgetState? = null


        /* ---- chosen source ---- */

        fun source(context: Context): Src =
            runCatching { Src.valueOf(prefs(context).getString(KEY_SOURCE, null).orEmpty()) }.getOrDefault(Src.URL)

        /* Remembers the source and redraws. FM stays selected while the tuner has the sound. */
        fun setSource(context: Context, src: Src) {
            prefs(context).edit()
                .putString(KEY_SOURCE, src.name)
                .putLong(KEY_FM_CHOSEN_AT, if (src == Src.FM) System.currentTimeMillis() else 0L)
                .apply()
            com.jamal2367.urlradio.log.AppLog.d("Widget", "source chosen: $src")
            refresh(context)
        }

        /* True while our own player is asked to play (buffering and reconnecting included) */
        fun ourPlayerActive(): Boolean = state?.isPlaying == true

        /* The head unit's tuner announced a frequency. If our player is silent, the radio has the sound:
           the source becomes FM (also after the car was switched off with the FM playing). */
        fun tunerAnnounced(context: Context) {
            if (ourPlayerActive()) return
            if (source(context) == Src.FM) return
            // the tuner repeats its frequency when it is silenced: the source just chosen by hand stays
            if (System.currentTimeMillis() - pickedAt < 10_000L) return
            com.jamal2367.urlradio.log.AppLog.d("Widget", "the tuner announced a frequency while our player is silent: source is FM")
            setSource(context, Src.FM)
        }

        fun lastLocalId(context: Context): String = prefs(context).getString(KEY_LAST_LOCAL, "").orEmpty()

        private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)


        /* ---- updates ---- */

        /* Shows what the player holds - called by PlayerService on every change */
        fun update(
            context: Context,
            station: Station?,
            isPlaying: Boolean,
            songTitle: String,
            mediaId: String?,
            localTitle: String,
            localArtist: String,
            artworkData: ByteArray?,
            artworkUri: String?,
        ) {
            val isLocal = mediaId?.startsWith(Keys.LOCAL_MEDIA_PREFIX) == true
            if (isLocal && mediaId != null) prefs(context).edit().putString(KEY_LAST_LOCAL, mediaId.removePrefix(Keys.LOCAL_MEDIA_PREFIX)).apply()
            // whatever really plays decides the source; while paused the user's choice stays
            if (isPlaying) {
                val wanted = if (isLocal) Src.LOCAL else Src.URL
                val fmAge = System.currentTimeMillis() - prefs(context).getLong(KEY_FM_CHOSEN_AT, 0L)
                if (source(context) == Src.FM && fmAge < FM_STICKY_MS) {
                    com.jamal2367.urlradio.log.AppLog.d("Widget", "our player started $fmAge ms after choosing FM: staying in FM")
                } else if (source(context) != wanted && System.currentTimeMillis() - pickedAt < 1_500L) {
                    // the old source is still being stopped: the choice just made stays
                } else {
                    if (source(context) != wanted) com.jamal2367.urlradio.log.AppLog.d("Widget", "source is now $wanted (the player plays)")
                    prefs(context).edit().putString(KEY_SOURCE, wanted.name).apply()
                }
            }
            val cover: Bitmap? = (artworkData?.let { decodeBytes(it) })
                ?: artworkUri?.let { loadUri(context, it) }
                ?: if (!isLocal && station != null) loadLogo(context, station) else null
            state = WidgetState(station, isPlaying, isLocal, songTitle, localTitle, localArtist, cover)
            refresh(context)
        }

        // when Local / URL Radio was last chosen by hand
        @Volatile private var pickedAt = 0L

        /* A tap on Local / URL Radio only moves there: what sounds stops, and nothing starts until play is pressed */
        fun pickSource(context: Context, src: Src) {
            val before = source(context)
            val s = state
            val otherPlays = s != null && s.isPlaying && s.isLocal != (src == Src.LOCAL)
            pickedAt = System.currentTimeMillis()
            com.jamal2367.urlradio.log.AppLog.d("Widget", "tap: $src")
            setSource(context, src)
            try {
                if (otherPlays) context.startService(Intent(context, PlayerService::class.java).setAction(Keys.ACTION_PAUSE))
                else if (before == Src.FM && s?.isPlaying != true) FmController.get(context).silenceTuner()
            } catch (e: Throwable) {
                com.jamal2367.urlradio.log.AppLog.e("Widget", "tap $src: what sounds could not be stopped: ${e.javaClass.simpleName}: ${e.message}")
            }
        }

        /* The player stopped (the service was closed): the widget must offer play, not pause */
        fun markStopped(context: Context) {
            val s = state ?: return
            if (!s.isPlaying) return
            state = WidgetState(s.station, false, s.isLocal, s.songTitle, s.localTitle, s.localArtist, s.cover)
            refresh(context)
        }

        private val handler = Handler(Looper.getMainLooper())
        @Volatile private var redrawPending = false
        @Volatile private var lastSignature = ""

        /* Draws the widget again from what it knows (the FM frequency or the saved stations changed).
           Several changes close together (the tuner repeats every frequency) make one drawing. */
        fun refresh(context: Context) {
            if (redrawPending) return
            redrawPending = true
            val app = context.applicationContext
            handler.postDelayed({
                redrawPending = false
                draw(app)
            }, REDRAW_DELAY_MS)
        }

        private fun draw(context: Context) {
            // the visualizer follows the chosen source (FM reads the general output)
            try { VisualizerEngine.evaluate(context) } catch (_: Throwable) {}
            val manager: AppWidgetManager = AppWidgetManager.getInstance(context) ?: return
            val ids: IntArray = manager.getAppWidgetIds(ComponentName(context, RadioWidget::class.java))
            if (ids.isEmpty()) return
            val t0 = System.currentTimeMillis()
            try {
                manager.updateAppWidget(ids, buildViews(context, state ?: loadSavedState(context)))
                val took = System.currentTimeMillis() - t0
                if (took > 250) com.jamal2367.urlradio.log.AppLog.d("Widget", "drawing took $took ms")
            } catch (e: Throwable) {
                com.jamal2367.urlradio.log.AppLog.e("Widget", "update failed: ${e.javaClass.simpleName}: ${e.message}", e)
            }
        }

        /* After a restart of the process: the station and title that were saved */
        private fun loadSavedState(context: Context): WidgetState {
            val collection = FileHelper.readCollection(context)
            val station: Station? = collection.stations.takeIf { it.isNotEmpty() }
                ?.let { CollectionHelper.getStation(collection, PreferencesHelper.loadLastPlayedStationUuid()) }
            // a restarted process plays nothing yet: the saved "playing" flag is from before it was closed,
            // so the widget offers play (the service tells it as soon as something really plays)
            return WidgetState(station, false, false, "", "", "", station?.let { loadLogo(context, it) })
        }


        /* ---- drawing ---- */

        /* Never lets a drawing problem reach the launcher: it is logged and a plain widget is shown instead */
        private fun buildViews(context: Context, s: WidgetState): RemoteViews =
            try {
                buildFullViews(context, s)
            } catch (e: Throwable) {
                com.jamal2367.urlradio.log.AppLog.e("Widget", "could not draw the widget", e)
                RemoteViews(context.packageName, R.layout.widget_player).apply {
                    setTextViewText(R.id.widget_title, "URL Radio")
                    setTextViewText(R.id.widget_station, "Toca para abrir")
                    setOnClickPendingIntent(
                        R.id.widget_root,
                        PendingIntent.getActivity(context, REQUEST_OPEN, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                    )
                }
            }

        private fun buildFullViews(context: Context, s: WidgetState): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_player)
            val src = source(context)
            val fm = FmController.get(context)
            val fmInfo = fm.info.value
            val freq = fmInfo.freqKhz

            // tap on the cover / text opens the app
            val openApp = PendingIntent.getActivity(
                context, REQUEST_OPEN, Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            views.setOnClickPendingIntent(R.id.widget_root, openApp)
            views.setOnClickPendingIntent(R.id.widget_logo, openApp)
            views.setOnClickPendingIntent(R.id.widget_freq, openApp)
            views.setOnClickPendingIntent(R.id.widget_title, openApp)
            views.setOnClickPendingIntent(R.id.widget_station, openApp)

            // ---- text and cover ----
            val title: String
            val subtitle: String
            when (src) {
                Src.FM -> {
                    val mhz = if (freq > 0) "${FmController.formatMhz(freq)} MHz" else ""
                    if (fmInfo.name.isNotEmpty()) {
                        title = fmInfo.name
                        subtitle = mhz
                    } else {
                        title = mhz.ifEmpty { "Radio FM" }
                        subtitle = if (mhz.isNotEmpty()) "Radio FM" else "Radio del vehículo"
                    }
                }
                Src.LOCAL -> {
                    title = if (s.isLocal) s.localTitle.ifEmpty { "Música local" } else "Música local"
                    subtitle = if (s.isLocal) s.localArtist else "Pulsa ▶ para empezar"
                }
                Src.URL -> {
                    val stationName = s.station?.let { CollectionHelper.nameWithoutTags(it.name) }.orEmpty()
                    val song = s.songTitle.trim().takeIf { s.isPlaying && !s.isLocal && it.isNotEmpty() && it != "null" && it != stationName }.orEmpty()
                    title = song.ifEmpty { stationName.ifEmpty { "Elige una emisora" } }
                    subtitle = if (song.isNotEmpty()) stationName else ""
                }
            }
            views.setTextViewText(R.id.widget_title, title)
            views.setTextViewText(R.id.widget_station, subtitle)

            // the cover is the background of the whole widget; without one the dark base shows
            val cover: Bitmap? = when (src) {
                Src.FM -> fmInfo.logoUri.takeIf { it.isNotEmpty() }?.let { loadUri(context, it) }
                    ?: com.jamal2367.urlradio.fm.FmLogoFinder.card(fmInfo.name, if (freq > 0) FmController.formatMhz(freq) else "", CARD_SIZE_PX)
                Src.LOCAL -> if (s.isLocal) s.cover else null
                Src.URL -> if (!s.isLocal) s.cover else null
            }
            if (cover != null) {
                // behind: the enlarged picture, dimmed; in front: the whole picture above the buttons
                views.setViewVisibility(R.id.widget_logo, android.view.View.VISIBLE)
                views.setImageViewBitmap(R.id.widget_logo, cover)
                views.setInt(R.id.widget_logo, "setImageAlpha", 153)
                views.setViewVisibility(R.id.widget_art, android.view.View.VISIBLE)
                views.setImageViewBitmap(R.id.widget_art, cover)
            } else {
                views.setViewVisibility(R.id.widget_logo, android.view.View.GONE)
                views.setViewVisibility(R.id.widget_art, android.view.View.GONE)
            }
            // FM without a logo: the big frequency
            if (src == Src.FM && cover == null) {
                views.setViewVisibility(R.id.widget_freq, android.view.View.VISIBLE)
                views.setTextViewText(R.id.widget_freq, if (freq > 0) FmController.formatMhz(freq) else "FM")
            } else {
                views.setViewVisibility(R.id.widget_freq, android.view.View.GONE)
            }

            // ---- transport ----
            val active = s.isPlaying && src != Src.FM
            if (src == Src.FM) {
                // the station is changed on the real radio: nothing to press here
                views.setViewVisibility(R.id.widget_prev, android.view.View.GONE)
                views.setViewVisibility(R.id.widget_play, android.view.View.GONE)
                views.setViewVisibility(R.id.widget_next, android.view.View.GONE)
            } else {
                views.setViewVisibility(R.id.widget_prev, android.view.View.VISIBLE)
                views.setViewVisibility(R.id.widget_next, android.view.View.VISIBLE)
                views.setViewVisibility(R.id.widget_play, android.view.View.VISIBLE)
                views.setImageViewResource(R.id.widget_play, if (active) R.drawable.ic_widget_pause_24dp else R.drawable.ic_widget_play_24dp)
                views.setOnClickPendingIntent(R.id.widget_play, serviceIntent(context, Keys.ACTION_TOGGLE_PLAYBACK, REQUEST_PLAY, !active))
                views.setOnClickPendingIntent(R.id.widget_prev, serviceIntent(context, Keys.ACTION_PREVIOUS, REQUEST_PREV, !active))
                views.setOnClickPendingIntent(R.id.widget_next, serviceIntent(context, Keys.ACTION_NEXT, REQUEST_NEXT, !active))
            }

            // the FM rows of earlier versions are gone
            views.setViewVisibility(R.id.widget_fm_row, android.view.View.GONE)
            views.setViewVisibility(R.id.widget_fav_row, android.view.View.GONE)

            // ---- source selector ----
            markSelected(context, views, R.id.widget_src_local, src == Src.LOCAL)
            markSelected(context, views, R.id.widget_src_url, src == Src.URL)
            markSelected(context, views, R.id.widget_src_fm, src == Src.FM)
            views.setOnClickPendingIntent(R.id.widget_src_local, pickIntent(context, Src.LOCAL, REQUEST_SRC_LOCAL))
            views.setOnClickPendingIntent(R.id.widget_src_url, pickIntent(context, Src.URL, REQUEST_SRC_URL))
            // FM needs an activity: it opens the vendor tuner, which a plain broadcast could not do from the background
            views.setOnClickPendingIntent(
                R.id.widget_src_fm,
                PendingIntent.getActivity(
                    context, REQUEST_SRC_FM, Intent(context, FmLaunchActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            val signature = "$src|$title|${cover?.allocationByteCount ?: 0}|${s.isPlaying}"
            if (signature != lastSignature) {
                lastSignature = signature
                com.jamal2367.urlradio.log.AppLog.d("Widget", "drawn: $src, '${title.take(40)}', picture ${cover?.let { "${it.width}x${it.height}" } ?: "none"}, ${if (active) "pause" else "play"} button")
            }
            return views
        }

        private fun markSelected(context: Context, views: RemoteViews, id: Int, selected: Boolean) {
            views.setInt(id, "setBackgroundResource", if (selected) R.drawable.widget_src_on_dark else R.drawable.widget_src_off_dark)
            views.setTextColor(id, if (selected) 0xFF16171C.toInt() else 0xFFFFFFFF.toInt())
        }

        private fun pickIntent(context: Context, src: Src, requestCode: Int): PendingIntent =
            PendingIntent.getBroadcast(
                context, requestCode,
                Intent(context, RadioWidget::class.java).setAction(ACTION_PICK_SOURCE).putExtra(EXTRA_SRC, src.name),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

        /* A command for PlayerService. A stopped service has to come up as a foreground service, which a tap on a widget may do. */
        private fun serviceIntent(context: Context, action: String, requestCode: Int, mayStart: Boolean): PendingIntent {
            val intent = Intent(context, PlayerService::class.java).setAction(action)
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            return if (mayStart && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(context, requestCode, intent, flags)
            } else {
                PendingIntent.getService(context, requestCode, intent, flags)
            }
        }

        /* ---- images, scaled down: a widget update must stay small ---- */

        private fun decodeBytes(bytes: ByteArray): Bitmap? = try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sampleFor(bounds) })
        } catch (e: Exception) {
            Log.w(tag, "Unable to decode the widget cover: $e")
            null
        }

        private fun loadUri(context: Context, image: String): Bitmap? {
            if (image.startsWith("http")) return null      // downloading on the service's main thread is not an option
            return try {
                val uri = image.toUri()
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth <= 0) return null
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sampleFor(bounds) })
                }?.let { fit(it) }
            } catch (e: Exception) {
                null
            }
        }

        private fun loadLogo(context: Context, station: Station): Bitmap? =
            loadUri(context, station.image.ifEmpty { station.smallImage })

        private fun sampleFor(bounds: BitmapFactory.Options): Int {
            // only halved while it stays at least IMAGE_SIZE_PX: the exact size is made by fit(). Halving below it
            // turned a logo of 600 px into one of 300, which looked blurred
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= IMAGE_SIZE_PX) sample *= 2
            return sample
        }

        /* At most IMAGE_SIZE_PX on each side: a widget update carries the bitmap and must stay small */
        private fun fit(b: Bitmap): Bitmap {
            val side = maxOf(b.width, b.height)
            if (side <= IMAGE_SIZE_PX) return b
            val f = IMAGE_SIZE_PX.toFloat() / side
            return Bitmap.createScaledBitmap(b, maxOf(1, (b.width * f).toInt()), maxOf(1, (b.height * f).toInt()), true)
        }
    }
}
