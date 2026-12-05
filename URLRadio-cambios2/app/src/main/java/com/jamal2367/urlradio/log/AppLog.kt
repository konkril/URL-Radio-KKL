/*
 * AppLog.kt
 * Keeps a small log file (events + crashes) and shares it, so problems can be looked at remotely
 *
 * This file is part of URL Radio
 * Licensed under the MIT-License
 * http://opensource.org/licenses/MIT
 */

package com.jamal2367.urlradio.log

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLog {

    private const val MAX_BYTES = 300_000L
    private var dir: File? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    /** Call once from Application.onCreate: also records crashes of this process. */
    fun init(context: Context) {
        dir = File(context.applicationContext.cacheDir, "logs").apply { mkdirs() }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { write("CRASH", "thread ${t.name}\n" + Log.getStackTraceString(e)) }
            previous?.uncaughtException(t, e)
        }
        write("APP", "started")
    }

    fun d(tag: String, msg: String) {
        Log.d(tag, msg)
        write(tag, msg)
    }

    fun e(tag: String, msg: String, t: Throwable? = null) {
        Log.e(tag, msg, t)
        write(tag, msg + (t?.let { "\n" + Log.getStackTraceString(it) } ?: ""))
    }

    @Synchronized
    private fun write(tag: String, msg: String) {
        val f = File(dir ?: return, "events.txt")
        runCatching {
            if (f.length() > MAX_BYTES) f.writeText(f.readText().takeLast((MAX_BYTES / 2).toInt()))
            f.appendText("${fmt.format(Date())} $tag: $msg\n")
        }
    }

    /** Builds one text file (events + this app's recent logcat) and opens the share sheet - pick Drive there. */
    fun share(context: Context) {
        val d = dir ?: return
        val out = File(d, "urlradio-registro.txt")
        val events = runCatching { File(d, "events.txt").readText() }.getOrDefault("")
        val logcat = runCatching {
            Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "time", "-t", "1500"))
                .inputStream.bufferedReader().readText()
        }.getOrDefault("(logcat no disponible)")
        out.writeText("=== EVENTOS ===\n$events\n=== LOGCAT DE LA APP ===\n$logcat")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", out)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Registro URL Radio")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "Enviar registro a...").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
