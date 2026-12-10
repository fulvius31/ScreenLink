package com.sangiorgisrl.screenlink.diagnostics

import android.content.Context
import java.io.File

/**
 * A local, opt-in crash record.
 *
 * The app deliberately ships no third-party crash SDK: a report is only sent when
 * the user taps "Send diagnostics". To make that button useful, the last crash is
 * written to an app-private file here and offered in the report. Nothing leaves
 * the phone on its own.
 *
 * The previous handler is always called, so the platform still shows its own
 * "app stopped" behaviour; this only adds the record.
 */
object CrashLogger {

    private const val FILE_NAME = "last_crash.txt"

    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val record = buildString {
                    append("at=").append(System.currentTimeMillis()).append('\n')
                    append("thread=").append(thread.name).append('\n')
                    append(error.javaClass.name)
                    error.message?.let { append(": ").append(it) }
                    append('\n')
                    append(error.stackTraceToString())
                }
                File(appContext.filesDir, FILE_NAME).writeText(record)
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** The last recorded crash, or null when none was written. */
    fun read(context: Context): String? =
        File(context.filesDir, FILE_NAME)
            .takeIf { it.isFile }
            ?.readText()
            ?.takeIf { it.isNotBlank() }

    fun clear(context: Context) {
        File(context.filesDir, FILE_NAME).delete()
    }
}
