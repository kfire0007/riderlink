package com.riderlink.intercom

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The app's ride, pairing and Wi-Fi log: logcat, and in debug builds also `files/app.log`, because
 * some phones (vivo) drop an app's logcat lines. That file keeps about the last 2 MB (one older
 * copy as `app.log.1`). Pull it with `adb exec-out run-as com.riderlink.intercom cat files/app.log`.
 */
object AppLog {
    private const val TAG = "RiderLink"
    private const val MAX_BYTES = 1_000_000L
    private val lock = Any()
    private val clock = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    @Volatile private var file: File? = null

    fun init(context: Context) {
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            file = File(context.filesDir, "app.log")
        }
    }

    fun i(message: String) { Log.i(TAG, message); write("I", message) }

    fun w(message: String) { Log.w(TAG, message); write("W", message) }

    private fun write(level: String, message: String) {
        val f = file ?: return
        synchronized(lock) {
            runCatching {
                if (f.length() > MAX_BYTES) f.renameTo(File(f.parentFile, "app.log.1"))
                f.appendText("${clock.format(Date())} $level $message\n")
            }
        }
    }
}
