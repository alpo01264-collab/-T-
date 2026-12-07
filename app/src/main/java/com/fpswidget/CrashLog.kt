package com.fpswidget

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Журнал: падения (last_crash.txt) и события работы виджета (events.txt).
 * Показывается в приложении — можно понять, почему виджет не появился.
 */
object CrashLog {
    private const val CRASH_FILE = "last_crash.txt"
    private const val EVENTS_FILE = "events.txt"

    private fun stamp(): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    /** Событие жизненного цикла виджета */
    fun event(ctx: Context?, msg: String) {
        val c = ctx ?: return
        try {
            val f = File(c.filesDir, EVENTS_FILE)
            val old = if (f.exists()) f.readText().takeLast(6000) else ""
            val line = "${stamp()}  $msg\n"
            f.writeText(line + old)
        } catch (_: Throwable) {
        }
    }

    fun readEvents(ctx: Context): String = try {
        val f = File(ctx.filesDir, EVENTS_FILE)
        if (f.exists()) f.readText() else "Событий пока нет"
    } catch (_: Throwable) {
        "нет данных"
    }

    fun log(ctx: Context?, t: Throwable) {
        val c = ctx ?: return
        try {
            val sb = StringBuilder()
            sb.append("=== ")
                .append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
                .append(" ===\n")
            sb.append("Android ").append(android.os.Build.VERSION.SDK_INT)
                .append(" / ").append(android.os.Build.MANUFACTURER)
                .append(" ").append(android.os.Build.MODEL).append("\n")
            sb.append(t.javaClass.name).append(": ").append(t.message ?: "").append("\n")
            sb.append(android.util.Log.getStackTraceString(t)).append("\n\n")
            val f = File(c.filesDir, CRASH_FILE)
            val old = if (f.exists()) f.readText().takeLast(20_000) else ""
            f.writeText(sb.toString() + old)
            event(c, "ОШИБКА: ${t.javaClass.simpleName}: ${t.message}")
        } catch (_: Throwable) {
        }
    }

    fun read(ctx: Context): String? = try {
        val f = File(ctx.filesDir, CRASH_FILE)
        if (f.exists()) f.readText() else null
    } catch (_: Throwable) {
        null
    }

    fun clear(ctx: Context) {
        try {
            File(ctx.filesDir, CRASH_FILE).delete()
            File(ctx.filesDir, EVENTS_FILE).delete()
        } catch (_: Throwable) {
        }
    }
}
