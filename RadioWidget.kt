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

    /* Taps on the FM buttons arrive here */
    override fun onReceive(context: Context, intent: Intent) {
        val fm = FmController.get(context)
        when (intent.action) {
            ACTION_FM_PREV -> fm.scan(false)
            ACTION_FM_NEXT -> fm.scan(true)
            ACTION_FM_MINUS -> fm.step(false)
            ACTION_FM_PLUS -> fm.step(true)
            ACTION_FM_SAVE -> {
                val current = fm.freqKhz.value
                val saved = fm.favorites.value.firstOrNull { it.freqKhz == current }
                if (saved != null) fm.remove(saved) else fm.saveCurrent("")
            }
            ACTION_FM_TUNE -> {
                val khz = intent.getIntExtra(EXTRA_FREQ_KHZ, 0)
                if (khz > 0) fm.tune(khz)
            }
            else -> super.onReceive(context, intent)
        }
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

        private const val ACTION_FM_PREV = "com.jamal2367.urlradio.widget.FM_PREV"
        private const val ACTION_FM_NEXT = "com.jamal2367.urlradio.widget.FM_NEXT"
        private const val ACTION_FM_MINUS = "com.jamal2367.urlradio.widget.FM_MINUS"
        private const val ACTION_FM_PLUS = "com.jamal2367.urlradio.widget.FM_PLUS"
        private const val ACTION_FM_SAVE = "com.jamal2367.urlradio.widget.FM_SAVE"
        private const val ACTION_FM_TUNE = "com.jamal2367.urlradio.widget.FM_TUNE"
        private const val EXTRA_FREQ_KHZ = "freq_khz"

        private const val REQUEST_OPEN = 5001
        private const val REQUEST_PLAY = 5002
        private const val REQUEST_PREV = 5003
        private const val REQUEST_NEXT = 5004
        private const val REQUEST_SRC_LOCAL = 5005
        private const val REQUEST_SRC_URL = 5006
        private const val REQUEST_SRC_FM = 5007
        private const val REQUEST_FM_MINUS = 5008
        private const val REQUEST_FM_PLUS = 5009
        private const val REQUEST_FM_SAVE = 5010
        private const val REQUEST_FM_FAV = 5020          // + index
        private const val IMAGE_SIZE_PX = 700
        private const val MAX_FAVORITES = 5

        @Volatile
        private var state: WidgetState? = null


        /* ---- chosen source ---- */

        fun source(context: Context): Src =
            runCatching { Src.valueOf(prefs(context).getString(KEY_SOURCE, null).orEmpty()) }.getOrDefault(Src.URL)

        /* Remembers the source and redraws. FM stays selected while the tuner has the sound. */
        fun setSource(context: Context, src: Src) {
            prefs(context).edit().putString(KEY_SOURCE, src.name).apply()
            refresh(context)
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
            if (isPlaying) prefs(context).edit().putString(KEY_SOURCE, (if (isLocal) Src.LOCAL else Src.URL).name).apply()
            val cover: Bitmap? = (artworkData?.let { decodeBytes(it) })
                ?: artworkUri?.let { loadUri(context, it) }
                ?: if (!isLocal && station != null) loadLogo(context, station) else null
            state = WidgetState(station, isPlaying, isLocal, songTitle, localTitle, localArtist, cover)
            refresh(context)
        }

        /* Draws the widget again from what it knows (the FM frequency or the saved stations changed) */
        fun refresh(context: Context) {
            val manager: AppWidgetManager = AppWidgetManager.getInstance(context) ?: return
            val ids: IntArray = manager.getAppWidgetIds(ComponentName(context, RadioWidget::class.java))
            if (ids.isEmpty()) return
            try {
                manager.updateAppWidget(ids, buildViews(context, state ?: loadSavedState(context)))
            } catch (e: Throwable) {
                com.jamal2367.urlradio.log.AppLog.e("Widget", "update failed", e)
            }
        }

        /* After a restart of the process: the station and title that were saved */
        private fun loadSavedState(context: Context): WidgetState {
            val collection = FileHelper.readCollection(context)
            val station: Station? = collection.stations.takeIf { it.isNotEmpty() }
                ?.let { CollectionHelper.getStation(collection, PreferencesHelper.loadLastPlayedStationUuid()) }
            val playing = PreferencesHelper.loadIsPlaying()
            val title = if (playing) PreferencesHelper.loadMetadataHistory().lastOrNull().orEmpty() else ""
            return WidgetState(station, playing, false, title, "", "", station?.let { loadLogo(context, it) })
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
            val freq = fm.freqKhz.value
            val favorites = fm.favorites.value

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
                    title = if (freq > 0) "FM ${FmController.formatMhz(freq)} MHz" else "Radio FM"
                    subtitle = favorites.firstOrNull { it.freqKhz == freq }?.name?.takeIf { it != FmController.formatMhz(freq) } ?: "Radio del vehículo"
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
                Src.FM -> fm.logoFor(freq).takeIf { it.isNotEmpty() }?.let { loadUri(context, it) }
                Src.LOCAL -> if (s.isLocal) s.cover else null
                Src.URL -> if (!s.isLocal) s.cover else null
            }
            if (cover != null) {
                views.setViewVisibility(R.id.widget_logo, android.view.View.VISIBLE)
                views.setImageViewBitmap(R.id.widget_logo, cover)
            } else {
                views.setViewVisibility(R.id.widget_logo, android.view.View.GONE)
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
                views.setViewVisibility(R.id.widget_play, android.view.View.GONE)
                views.setOnClickPendingIntent(R.id.widget_prev, fmBroadcast(context, ACTION_FM_PREV, REQUEST_PREV))
                views.setOnClickPendingIntent(R.id.widget_next, fmBroadcast(context, ACTION_FM_NEXT, REQUEST_NEXT))
            } else {
                views.setViewVisibility(R.id.widget_play, android.view.View.VISIBLE)
                views.setImageViewResource(R.id.widget_play, if (active) R.drawable.ic_widget_pause_24dp else R.drawable.ic_widget_play_24dp)
                views.setOnClickPendingIntent(R.id.widget_play, serviceIntent(context, Keys.ACTION_TOGGLE_PLAYBACK, REQUEST_PLAY, !active))
                views.setOnClickPendingIntent(R.id.widget_prev, serviceIntent(context, Keys.ACTION_PREVIOUS, REQUEST_PREV, !active))
                views.setOnClickPendingIntent(R.id.widget_next, serviceIntent(context, Keys.ACTION_NEXT, REQUEST_NEXT, !active))
            }

            // ---- FM extras ----
            val fmVisibility = if (src == Src.FM) android.view.View.VISIBLE else android.view.View.GONE
            views.setViewVisibility(R.id.widget_fm_row, fmVisibility)
            views.setViewVisibility(R.id.widget_fav_row, if (src == Src.FM && favorites.isNotEmpty()) android.view.View.VISIBLE else android.view.View.GONE)
            if (src == Src.FM) {
                views.setOnClickPendingIntent(R.id.widget_fm_minus, fmBroadcast(context, ACTION_FM_MINUS, REQUEST_FM_MINUS))
                views.setOnClickPendingIntent(R.id.widget_fm_plus, fmBroadcast(context, ACTION_FM_PLUS, REQUEST_FM_PLUS))
                views.setTextViewText(R.id.widget_fm_save, if (favorites.any { it.freqKhz == freq }) "Quitar" else "Guardar")
                views.setOnClickPendingIntent(R.id.widget_fm_save, fmBroadcast(context, ACTION_FM_SAVE, REQUEST_FM_SAVE))
                val favIds = intArrayOf(R.id.widget_fav1, R.id.widget_fav2, R.id.widget_fav3, R.id.widget_fav4, R.id.widget_fav5)
                for (i in 0 until MAX_FAVORITES) {
                    val fav = favorites.getOrNull(i)
                    if (fav == null) {
                        views.setViewVisibility(favIds[i], android.view.View.INVISIBLE)
                        continue
                    }
                    views.setViewVisibility(favIds[i], android.view.View.VISIBLE)
                    views.setTextViewText(favIds[i], FmController.formatMhz(fav.freqKhz))
                    markSelected(context, views, favIds[i], fav.freqKhz == freq)
                    views.setOnClickPendingIntent(
                        favIds[i],
                        fmBroadcast(context, ACTION_FM_TUNE, REQUEST_FM_FAV + i) { putExtra(EXTRA_FREQ_KHZ, fav.freqKhz) }
                    )
                }
            }

            // ---- source selector ----
            markSelected(context, views, R.id.widget_src_local, src == Src.LOCAL)
            markSelected(context, views, R.id.widget_src_url, src == Src.URL)
            markSelected(context, views, R.id.widget_src_fm, src == Src.FM)
            views.setOnClickPendingIntent(R.id.widget_src_local, serviceIntent(context, Keys.ACTION_SOURCE_LOCAL, REQUEST_SRC_LOCAL, true))
            views.setOnClickPendingIntent(R.id.widget_src_url, serviceIntent(context, Keys.ACTION_SOURCE_URL, REQUEST_SRC_URL, true))
            // FM needs an activity: it opens the vendor tuner, which a plain broadcast could not do from the background
            views.setOnClickPendingIntent(
                R.id.widget_src_fm,
                PendingIntent.getActivity(
                    context, REQUEST_SRC_FM, Intent(context, FmLaunchActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            return views
        }

        private fun markSelected(context: Context, views: RemoteViews, id: Int, selected: Boolean) {
            views.setInt(id, "setBackgroundResource", if (selected) R.drawable.widget_src_on_dark else R.drawable.widget_src_off_dark)
            views.setTextColor(id, if (selected) 0xFF16171C.toInt() else 0xFFFFFFFF.toInt())
        }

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

        private fun fmBroadcast(context: Context, action: String, requestCode: Int, extras: (Intent.() -> Unit)? = null): PendingIntent {
            val intent = Intent(context, RadioWidget::class.java).setAction(action)
            extras?.invoke(intent)
            return PendingIntent.getBroadcast(context, requestCode, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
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
                }
            } catch (e: Exception) {
                null
            }
        }

        private fun loadLogo(context: Context, station: Station): Bitmap? =
            loadUri(context, station.image.ifEmpty { station.smallImage })

        private fun sampleFor(bounds: BitmapFactory.Options): Int {
            // at most IMAGE_SIZE_PX on each side: a widget update carries the bitmap and must stay small
            var sample = 1
            while (bounds.outWidth / sample > IMAGE_SIZE_PX || bounds.outHeight / sample > IMAGE_SIZE_PX) sample *= 2
            return sample
        }
    }
}
