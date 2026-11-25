package com.july.assistant

import android.content.Context
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Local-only crash record. Android's default handler still runs (the app is
 * allowed to die), but the stack trace is appended to a small file on the
 * phone so the next launch can show what happened. Nothing is uploaded.
 */
object CrashLog {
    private const val TAG = "JulyCrash"
    private const val FILE = "july_crash.log"
    private const val MAX_CHARS = 60_000

    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { write(app, thread, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    fun read(context: Context): String =
        runCatching { file(context).takeIf { it.exists() }?.readText().orEmpty() }
            .getOrDefault("")

    fun clear(context: Context) {
        runCatching { file(context).delete() }
    }

    private fun file(context: Context) = File(context.filesDir, FILE)

    private fun write(context: Context, thread: Thread, error: Throwable) {
        val writer = StringWriter()
        PrintWriter(writer).use { error.printStackTrace(it) }
        val entry = buildString {
            append(stamp.format(Date()))
            append("  thread=").append(thread.name)
            append('\n')
            append(writer.toString())
            append("\n\n")
        }
        Log.e(TAG, entry.take(4000))
        val f = file(context)
        val previous = runCatching { f.takeIf { it.exists() }?.readText().orEmpty() }
            .getOrDefault("")
        val combined = (entry + previous).take(MAX_CHARS)
        runCatching { f.writeText(combined) }
    }
}
