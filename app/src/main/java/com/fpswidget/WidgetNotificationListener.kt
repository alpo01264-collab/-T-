package com.fpswidget

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Слушает уведомления (SMS, мессенджеры) и показывает последнее
 * в виджете. Требует доступа к уведомлениям в настройках системы.
 */
class WidgetNotificationListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        val notif = sbn?.notification ?: return
        // Игнорируем собственные уведомления
        if (sbn.packageName == packageName) return
        try {
            CrashLog.event(this, "уведомление: ${sbn.packageName}")
        } catch (_: Throwable) {
        }

        val title = notif.extras.getCharSequence("android.title")?.toString() ?: ""
        val text = notif.extras.getCharSequence("android.text")?.toString() ?: ""
        val msg = when {
            title.isNotBlank() && text.isNotBlank() -> "$title: $text"
            text.isNotBlank() -> text
            title.isNotBlank() -> title
            else -> return
        }
        OverlayService.pushMessage(msg)
    }
}
