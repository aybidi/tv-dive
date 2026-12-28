package dev.tvdive

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * A small in-memory log that the phone page can show (/log).
 * The box has no easy way to read logcat without a computer, so this is how problems get reported.
 * Never pass an API key in here.
 */
object AppLog {
    private const val MAX_LINES = 600
    private val lines = ArrayDeque<String>()
    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun add(tag: String, message: String) {
        lines.addLast(stamp.format(Date()) + " [" + tag + "] " + message)
        while (lines.size > MAX_LINES) lines.removeFirst()
        try {
            Log.i("TvDive", "[$tag] $message")
        } catch (ignored: Throwable) {
            // android.util.Log is not available in plain JVM unit tests.
        }
    }

    @Synchronized
    fun dump(): String = lines.joinToString("\n")
}
