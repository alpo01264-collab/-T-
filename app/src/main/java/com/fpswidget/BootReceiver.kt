package com.fpswidget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * Автозапуск виджета: после перезагрузки телефона и после обновления приложения,
 * если пользователь его включал. Никаких падений: всё в try/catch и только
 * при выданном разрешении «поверх других приложений».
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        val ctx = context ?: return
        try {
            WidgetPrefs.init(ctx)
            val canOverlay = try {
                Settings.canDrawOverlays(ctx)
            } catch (_: Throwable) {
                false
            }
            if (WidgetPrefs.wantRunning && canOverlay) {
                OverlayService.start(ctx, fromBackground = true)
            }
        } catch (t: Throwable) {
            CrashLog.log(ctx, t)
        }
    }
}
