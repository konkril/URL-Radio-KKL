/*
 * VisualizerEngine.kt
 * Reads the sound that plays (android.media.audiofx.Visualizer), turns it into bars, draws them
 * into a bitmap and pushes it to the visualizer widgets on the home screen.
 *
 * Our own player is read through its audio session; while the FM tuner has the sound, the
 * general output (session 0) is read. Needs the microphone permission: Android asks for it
 * for any app that reads the audio output. Nothing is recorded or stored.
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.widget

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.audiofx.Visualizer
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import com.jamal2367.urlradio.R
import com.jamal2367.urlradio.log.AppLog
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt


object VisualizerEngine {

    private const val TAG = "Visualizer"
    private const val BARS = 32
    private const val ROWS = 12
    private const val BMP_W = 512
    private const val BMP_H = 160
    private const val PUSH_INTERVAL_MS = 90L

    private var appContext: Context? = null
    private var visualizer: Visualizer? = null
    private var attachedTo: Int = -1

    // what the service last told us
    @Volatile private var sessionId: Int = 0
    @Volatile private var playing: Boolean = false

    private val levels = FloatArray(BARS)
    private val peaks = FloatArray(BARS)
    private var lastPush = 0L
    private var idleDrawn = false

    private val bitmap: Bitmap by lazy { Bitmap.createBitmap(BMP_W, BMP_H, Bitmap.Config.ARGB_8888) }
    private val canvas: Canvas by lazy { Canvas(bitmap) }
    private val brick = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()


    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun widgetIds(context: Context): IntArray =
        AppWidgetManager.getInstance(context)?.getAppWidgetIds(ComponentName(context, VisualizerWidget::class.java)) ?: IntArray(0)


    /* PlayerService: the audio session of our player and whether it plays */
    fun update(context: Context, audioSessionId: Int, isPlaying: Boolean) {
        sessionId = audioSessionId
        playing = isPlaying
        evaluate(context)
    }

    /* Decides what to read now: our player, the general output (FM) or nothing */
    @Synchronized
    fun evaluate(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (widgetIds(ctx).isEmpty()) {
            release()
            stopAnimation()
            return
        }
        val target: Int = when {
            playing && sessionId != 0 -> sessionId
            RadioWidget.source(ctx) == RadioWidget.Src.FM -> -2   // the FM sound does not pass through Android: an animation instead
            else -> -1
        }
        if (target == -2) {
            release()
            startAnimation()
            return
        }
        stopAnimation()
        // reading the audio needs the microphone permission; the animation for FM does not
        if (!hasPermission(ctx)) {
            release()
            return
        }
        if (target == attachedTo && visualizer != null) return
        release()
        if (target < 0) {
            drawAndPush(ctx, true)
            return
        }
        attach(ctx, target)
    }

    /* ---- animation for FM ---- */

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var animating = false
    private var frame = 0
    private var modeIndex = 0
    private var modeFrames = 0
    private var tickerX = BMP_W.toFloat()
    private val autoModes = listOf("ticker", "eq", "wave", "ticker", "pulse")
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isFakeBoldText = true
        textSize = BMP_H * 0.52f
    }
    private var textGradientReady = false

    private fun startAnimation() {
        if (animating) return
        animating = true
        idleDrawn = false
        tickerX = BMP_W.toFloat()
        handler.post(animationTick)
    }

    private fun stopAnimation() {
        animating = false
        handler.removeCallbacks(animationTick)
    }

    private val animationTick = object : Runnable {
        override fun run() {
            val ctx = appContext
            if (!animating || ctx == null) return
            if (widgetIds(ctx).isEmpty()) { animating = false; return }
            try {
                frame++
                val chosen = com.jamal2367.urlradio.PlayerOptions.fmAnimation
                val mode = if (chosen == "auto") autoModes[modeIndex % autoModes.size] else chosen
                modeFrames++
                var modeDone = false
                when (mode) {
                    "ticker" -> modeDone = drawTicker(ctx)
                    "eq" -> { fakeEq(); draw() }
                    "wave" -> { fakeWave(); draw() }
                    else -> { fakePulse(); draw() }
                }
                if (chosen == "auto" && (modeDone || (mode != "ticker" && modeFrames > 130))) {
                    modeIndex++
                    modeFrames = 0
                    tickerX = BMP_W.toFloat()
                }
                push(ctx)
            } catch (e: Throwable) {
                AppLog.e(TAG, "animation failed", e)
            }
            if (animating) handler.postDelayed(this, 100)
        }
    }

    private fun fakeEq() {
        for (i in 0 until BARS) {
            val speed = 0.11f + (i % 5) * 0.045f
            val v = 0.28f + 0.5f * kotlin.math.abs(kotlin.math.sin(frame * speed + i * 1.7f))
            levels[i] = v
            peaks[i] = max(peaks[i] - 0.02f, v)
        }
    }

    private fun fakeWave() {
        for (i in 0 until BARS) {
            val v = 0.5f + 0.42f * kotlin.math.sin(frame * 0.22f - i * 0.33f)
            levels[i] = v
            peaks[i] = max(peaks[i] - 0.02f, v)
        }
    }

    private fun fakePulse() {
        val pos = (frame * 0.45f) % (BARS + 8)
        for (i in 0 until BARS) {
            val d = i - pos
            val v = 0.12f + 0.88f * kotlin.math.exp(-(d * d) / 9f)
            levels[i] = v
            peaks[i] = max(peaks[i] - 0.03f, v)
        }
    }

    /* The sign: "FM 91.3 · station" runs from right to left. Returns true when it has run through once. */
    private fun drawTicker(ctx: Context): Boolean {
        val info = com.jamal2367.urlradio.fm.FmController.get(ctx).info.value
        val freq = if (info.freqKhz > 0) "FM " + com.jamal2367.urlradio.fm.FmController.formatMhz(info.freqKhz) + " MHz" else "Radio FM"
        val text = if (info.name.isNotBlank()) "$freq   \u2022   ${info.name}   \u2022   " else "$freq   \u2022   "
        val w = textPaint.measureText(text)
        if (!textGradientReady) {
            textPaint.shader = android.graphics.LinearGradient(
                0f, 0f, BMP_W.toFloat(), 0f,
                intArrayOf(Color.parseColor("#1DE9B6"), Color.parseColor("#FFEB3B"), Color.parseColor("#FF5252")),
                null, android.graphics.Shader.TileMode.CLAMP
            )
            textGradientReady = true
        }
        canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
        val baseline = BMP_H / 2f - (textPaint.ascent() + textPaint.descent()) / 2f
        // the text repeats, so there is never an empty sign
        var x = tickerX
        while (x < BMP_W) {
            canvas.drawText(text, x, baseline, textPaint)
            x += w
        }
        tickerX -= 7f
        if (tickerX < -w) { tickerX += w; return true }
        return false
    }

    private fun attach(ctx: Context, session: Int) {
        try {
            val v = Visualizer(session)
            val range = Visualizer.getCaptureSizeRange()
            v.captureSize = min(range[1], 1024)
            v.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(vis: Visualizer?, waveform: ByteArray?, samplingRate: Int) {}
                override fun onFftDataCapture(vis: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                    if (fft != null) onFft(fft)
                }
            }, min(Visualizer.getMaxCaptureRate(), 14000), false, true)
            v.enabled = true
            visualizer = v
            attachedTo = session
            idleDrawn = false
            AppLog.d(TAG, "reading the audio of session $session")
        } catch (e: Throwable) {
            visualizer = null
            attachedTo = -1
            AppLog.e(TAG, "could not read the audio of session $session", e)
        }
    }

    /* The last visualizer widget was removed */
    fun shutdown() {
        release()
        stopAnimation()
    }

    @Synchronized
    fun release() {
        try {
            visualizer?.enabled = false
            visualizer?.release()
        } catch (_: Throwable) {
        }
        visualizer = null
        attachedTo = -1
    }


    /* FFT bytes -> 32 log-spaced bars, fast attack and slow decay, drawn and pushed */
    private fun onFft(fft: ByteArray) {
        val bins = fft.size / 2
        if (bins < 8) return
        for (i in 0 until BARS) {
            // from about 60 Hz to 12 kHz, logarithmic
            val lo = max(1, (bins * Math.pow(0.0025, 1.0 - i.toDouble() / BARS) * 1.0).toInt())
            val hi = max(lo + 1, (bins * Math.pow(0.0025, 1.0 - (i + 1).toDouble() / BARS) * 1.0).toInt())
            var sum = 0f
            var n = 0
            for (b in lo until min(hi, bins)) {
                val re = fft[2 * b].toInt().toFloat()
                val im = fft[2 * b + 1].toInt().toFloat()
                sum += sqrt(re * re + im * im)
                n++
            }
            val mag = if (n > 0) sum / n else 0f
            // dB-like scale; higher bars get a small lift so the treble is visible
            val v = (log10(1f + mag) / 2.1f * (0.85f + 0.5f * i / BARS)).coerceIn(0f, 1f)
            levels[i] = if (v > levels[i]) v else levels[i] * 0.80f + v * 0.20f
            peaks[i] = if (levels[i] > peaks[i]) levels[i] else max(0f, peaks[i] - 0.025f)
        }
        val ctx = appContext ?: return
        val now = System.currentTimeMillis()
        if (now - lastPush < PUSH_INTERVAL_MS) return
        lastPush = now
        drawAndPush(ctx, false)
    }

    private fun drawAndPush(ctx: Context, idle: Boolean) {
        if (idle) {
            if (idleDrawn) return
            for (i in 0 until BARS) { levels[i] = 0f; peaks[i] = 0f }
            idleDrawn = true
        }
        draw()
        push(ctx)
    }

    private fun draw() {
        canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
        // bricks like Arkanoid: bass in the middle, treble at the sides, so the bars form a pyramid
        val cols = BARS
        val slot = BMP_W.toFloat() / cols
        val gapX = slot * 0.16f
        val rows = ROWS
        val rowH = BMP_H.toFloat() / rows
        val gapY = rowH * 0.18f
        for (c in 0 until cols) {
            // mirrored: column c reads band 'band' (0 = lowest) - center columns take the lowest bands
            val d = kotlin.math.abs(c - (cols - 1) / 2f)          // distance from the center, 0..~15.5
            val band = ((d / ((cols - 1) / 2f)) * (BARS - 1)).toInt().coerceIn(0, BARS - 1)
            val lit = (levels[band] * rows).toInt().coerceIn(0, rows)
            val peakRow = (peaks[band] * rows).toInt().coerceIn(0, rows)
            val x = c * slot + gapX / 2
            for (r in 0 until rows) {
                val top = BMP_H - (r + 1) * rowH + gapY / 2
                rect.set(x, top, x + slot - gapX, top + rowH - gapY)
                val on = r < lit
                val isPeak = r == peakRow - 1 && peakRow > lit
                if (!on && !isPeak) {
                    brick.color = Color.argb(28, 255, 255, 255)
                } else {
                    brick.color = rowColor(r, rows)
                    if (isPeak) brick.alpha = 200
                }
                canvas.drawRoundRect(rect, 3f, 3f, brick)
            }
        }
    }

    /* green at the bottom, yellow, orange, red at the top */
    private fun rowColor(r: Int, rows: Int): Int {
        val t = r.toFloat() / (rows - 1)
        return when {
            t < 0.5f -> blend(Color.parseColor("#1DE9B6"), Color.parseColor("#FFEB3B"), t / 0.5f)
            else -> blend(Color.parseColor("#FFEB3B"), Color.parseColor("#FF5252"), (t - 0.5f) / 0.5f)
        }
    }

    private fun blend(a: Int, b: Int, t: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt()
    )

    private fun push(ctx: Context) {
        try {
            val manager = AppWidgetManager.getInstance(ctx) ?: return
            val ids = widgetIds(ctx)
            if (ids.isEmpty()) { release(); return }
            val views = RemoteViews(ctx.packageName, R.layout.widget_visualizer)
            views.setImageViewBitmap(R.id.visualizer_image, bitmap)
            manager.partiallyUpdateAppWidget(ids, views)
        } catch (e: Throwable) {
            AppLog.e(TAG, "could not push the bars", e)
        }
    }
}
