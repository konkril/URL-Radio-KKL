/*
 * FmLaunchActivity.kt
 * Invisible stop-over for the widget's "FM" button: our own player pauses, the vendor tuner opens.
 * An activity is needed because Android 10 does not let a background receiver open another app.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.widget

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.jamal2367.urlradio.Keys
import com.jamal2367.urlradio.PlayerService
import com.jamal2367.urlradio.fm.FmController
import com.jamal2367.urlradio.helpers.PreferencesHelper
import com.jamal2367.urlradio.log.AppLog

class FmLaunchActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            RadioWidget.setSource(this, RadioWidget.Src.FM)
            // the tuner takes over the sound: our own player stops first
            if (PreferencesHelper.loadIsPlaying()) {
                startService(Intent(this, PlayerService::class.java).setAction(Keys.ACTION_PAUSE))
            }
            FmController.get(this).openTuner()
        } catch (e: Exception) {
            AppLog.e("FmLaunch", "could not open the tuner", e)
        }
        finish()
    }
}
