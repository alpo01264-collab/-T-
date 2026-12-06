package com.fpswidget

import android.app.Application

/**
 * Точка входа процесса: инициализируем настройки ДО любого сервиса
 * и ставим перехватчик падений, чтобы писать лог в файл.
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        WidgetPrefs.init(this)
        installCrashHandler()
    }

    private fun installCrashHandler() {
        val def = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                CrashLog.log(this, throwable)
            } catch (_: Throwable) {
            }
            try {
                OverlayService.isRunning = false
            } catch (_: Throwable) {
            }
            def?.uncaughtException(thread, throwable)
        }
    }
}
