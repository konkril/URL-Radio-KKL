/*
 * VisualizerWidget.kt
 * Home screen widget with the music visualizer: colored bars that move with the sound.
 * It can be placed, moved and resized in the launcher on its own, apart from the player widget.
 * The drawing is done by VisualizerEngine.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.jamal2367.urlradio.MainActivity
import com.jamal2367.urlradio.R


class VisualizerWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val views = RemoteViews(context.packageName, R.layout.widget_visualizer)
        views.setOnClickPendingIntent(
            R.id.visualizer_root,
            PendingIntent.getActivity(context, 5101, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        )
        appWidgetManager.updateAppWidget(appWidgetIds, views)
        VisualizerEngine.evaluate(context)
    }

    override fun onEnabled(context: Context) {
        VisualizerEngine.evaluate(context)
    }

    override fun onDisabled(context: Context) {
        VisualizerEngine.shutdown()
    }
}
