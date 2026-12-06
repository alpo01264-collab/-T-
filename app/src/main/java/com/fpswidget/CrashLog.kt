package com.fpswidget

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Простой журнал падений: пишем стектрейс в filesDir/last_crash.txt.
 * Пользователь может открыть его из приложения кнопкой «Лог ошибки».
 */
object CrashLog {
    private const val FILE = "last_crash.txt"

    fun log(ctx: Context, t: Throwable) {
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
            val f = File(ctx.filesDir, FILE)
            val old = if (f.exists()) f.readText().takeLast(20_000) else ""
            f.writeText(sb.toString() + old)
        } catch (_: Throwable) {
            // нечего делать
        }
    }

    fun read(ctx: Context): String? = try {
        val f = File(ctx.filesDir, FILE)
        if (f.exists()) f.readText() else null
    } catch (_: Throwable) {
        null
    }

    fun clear(ctx: Context) {
        try {
            File(ctx.filesDir, FILE).delete()
        } catch (_: Throwable) {
        }
    }
}
