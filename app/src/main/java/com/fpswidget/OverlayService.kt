package com.fpswidget

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Плавающий виджет поверх ВСЕХ приложений: игры, рабочий стол (главное меню),
 * настройки, браузер — везде, потому что это отдельное окно
 * TYPE_APPLICATION_OVERLAY, а не виджет лаунчера.
 *
 * Всё, что может упасть (добавление окна, разрешения, приёмники),
 * обёрнуто в try/catch: сервис никогда не роняет приложение,
 * а внятно сообщает, чего не хватает.
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_START = "com.fpswidget.START"
        const val ACTION_STOP = "com.fpswidget.STOP"

        @Volatile var isRunning = false

        @Volatile private var instance: OverlayService? = null

        /** Пробуем запустить; если нельзя — вернём причину, но не упадём. */
        fun start(ctx: Context): String? {
            return try {
                val i = Intent(ctx, OverlayService::class.java).setAction(ACTION_START)
                ContextCompat.startForegroundService(ctx, i)
                null
            } catch (t: Throwable) {
                CrashLog.log(ctx, t)
                t.message ?: t.javaClass.simpleName
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, OverlayService::class.java).setAction(ACTION_STOP))
            } catch (t: Throwable) {
                CrashLog.log(ctx, t)
            }
        }

        /**
         * Сообщение из NotificationListener.
         * Если виджет не запущен — просто игнорируем: запускать foreground-сервис
         * из фона нельзя (Android 12+ бросит ForegroundServiceStartNotAllowedException).
         */
        fun pushMessage(ctx: Context, text: String) {
            val svc = instance ?: return
            svc.mainHandler.post { svc.showMessage(text) }
        }

        fun pushCall(ctx: Context, number: String) {
            val svc = instance ?: return
            svc.mainHandler.post { svc.showCall(number) }
        }
    }

    private var wm: WindowManager? = null
    private var widgetView: View? = null
    private var dotView: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var collapsed = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var fpsHelper: FpsHelper? = null
    private var pingJob: Job? = null
    private var clockJob: Job? = null
    private var batteryReceiver: BroadcastReceiver? = null
    private var phoneListener: PhoneStateListener? = null
    private var telephony: TelephonyManager? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            WidgetPrefs.init(this)
            wm = getSystemService(WINDOW_SERVICE) as? WindowManager
            instance = this
            safeStartForeground()
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return try {
            when (intent?.action) {
                ACTION_STOP -> {
                    try {
                        WidgetPrefs.wantRunning = false
                    } catch (_: Throwable) {
                    }
                    stopSelf()
                    START_NOT_STICKY
                }
                else -> {
                    // ACTION_START, повторный запуск системы или null intent после kill
                    ensureForeground()
                    if (!ensureOverlayPermission()) return START_NOT_STICKY
                    if (widgetView == null && dotView == null) {
                        if (!showWidget()) return START_NOT_STICKY
                        startSensors()
                    } else {
                        applyAppearance()
                        applyModulesVisibility()
                    }
                    isRunning = true
                    try {
                        WidgetPrefs.wantRunning = true
                    } catch (_: Throwable) {
                    }
                    START_STICKY
                }
            }
        } catch (t: Throwable) {
            CrashLog.log(this, t)
            toast("Виджет: ошибка запуска (${t.javaClass.simpleName}). Лог сохранён.")
            stopSelf()
            START_NOT_STICKY
        }
    }

    /** Сервис не должен умирать при свайпе приложения из «недавних» */
    override fun onTaskRemoved(rootIntent: Intent?) {
        // ничего: виджет остаётся висеть поверх всех окон
    }

    // ---------- Уведомление foreground-сервиса ----------
    private fun safeStartForeground() {
        try {
            ensureForeground()
        } catch (t: Throwable) {
            // На Android 14+ может не хватать типа/разрешения — логируем, но не падаем
            CrashLog.log(this, t)
        }
    }

    private fun ensureForeground() {
        val channelId = "fps_widget_channel"
        val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            if (nm.getNotificationChannel(channelId) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        channelId,
                        getString(R.string.channel_name),
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("FPS Widget")
            .setContentText(getString(R.string.notif_text))
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(pi)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        try {
            startForeground(1, notif)
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    // ---------- Проверка разрешения «поверх приложений» ----------
    private fun ensureOverlayPermission(): Boolean {
        val ok = try {
            Settings.canDrawOverlays(this)
        } catch (_: Throwable) {
            false
        }
        if (ok) return true
        toast("Нужно разрешение «Поверх других приложений»")
        notifyProblem(
            "Нет разрешения «Поверх других приложений»",
            "Нажмите, чтобы открыть настройки и разрешить."
        )
        try {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                    .setData(android.net.Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
        stopSelf()
        return false
    }

    // ---------- Виджет ----------
    /** @return true если окно реально добавлено */
    private fun showWidget(): Boolean {
        if (widgetView != null) return true
        val windowManager = wm ?: run {
            toast("Система не дала WindowManager")
            return false
        }
        return try {
            val view = LayoutInflater.from(this).inflate(R.layout.widget_overlay, null)

            val p = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                val (x, y) = clampPosition(WidgetPrefs.posX, WidgetPrefs.posY)
                this.x = x
                this.y = y
            }
            applyAppearanceToParams(p)
            windowManager.addView(view, p)

            params = p
            widgetView = view
            collapsed = false

            view.findViewById<View>(R.id.widgetHeader)?.setOnTouchListener(DragTouchListener())
            view.findViewById<View>(R.id.btnCollapse)?.setOnClickListener { collapseToDot() }
            view.findViewById<View>(R.id.btnAnswer)?.setOnClickListener { answerCall() }
            view.findViewById<View>(R.id.btnDecline)?.setOnClickListener { declineCall() }

            applyModulesVisibility()
            true
        } catch (t: Throwable) {
            CrashLog.log(this, t)
            widgetView = null
            toast("Не удалось показать виджет: ${t.javaClass.simpleName}")
            notifyProblem(
                "Виджет не запустился",
                "Проверьте разрешение «Поверх других приложений» и запустите снова."
            )
            false
        }
    }

    private fun applyAppearanceToParams(p: WindowManager.LayoutParams) {
        // Яркость и прозрачность — свойства окна виджета
        p.screenBrightness = WidgetPrefs.brightness
        p.alpha = WidgetPrefs.opacity
    }

    private fun applyAppearance() {
        val v = widgetView ?: return
        val p = params ?: return
        try {
            applyAppearanceToParams(p)
            v.scaleX = WidgetPrefs.scale
            v.scaleY = WidgetPrefs.scale
            wm?.updateViewLayout(v, p)
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    private fun applyModulesVisibility() {
        val v = widgetView ?: return
        try {
            v.findViewById<View>(R.id.rowFps)?.visibility =
                if (WidgetPrefs.showFps) View.VISIBLE else View.GONE
            v.findViewById<View>(R.id.rowPing)?.visibility =
                if (WidgetPrefs.showPing) View.VISIBLE else View.GONE
            v.findViewById<View>(R.id.rowBattery)?.visibility =
                if (WidgetPrefs.showBattery) View.VISIBLE else View.GONE
            v.findViewById<View>(R.id.tvClock)?.visibility =
                if (WidgetPrefs.showClock) View.VISIBLE else View.GONE
            if (!WidgetPrefs.showCalls) hideCall()
            if (!WidgetPrefs.showMessages) v.findViewById<View>(R.id.tvMessage)?.visibility = View.GONE
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    // ---------- Свернуть/развернуть ----------
    private fun collapseToDot() {
        val v = widgetView ?: return
        val windowManager = wm ?: return
        try {
            windowManager.removeView(v)
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
        widgetView = null
        collapsed = true

        try {
            val dot = TextView(this).apply {
                text = "◉"
                textSize = 22f
                setTextColor(0xFF00E676.toInt())
                setPadding(32, 32, 32, 32)
                setOnClickListener { expandFromDot() }
            }
            val dp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                val (x, y) = clampPosition(WidgetPrefs.posX, WidgetPrefs.posY)
                this.x = x
                this.y = y
                screenBrightness = WidgetPrefs.brightness
                alpha = WidgetPrefs.opacity
            }
            windowManager.addView(dot, dp)
            dotView = dot
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    private fun expandFromDot() {
        val d = dotView
        if (d != null) {
            try {
                wm?.removeView(d)
            } catch (t: Throwable) {
                CrashLog.log(this, t)
            }
            dotView = null
        }
        collapsed = false
        showWidget()
    }

    // ---------- Перетаскивание ----------
    private inner class DragTouchListener : View.OnTouchListener {
        private var startX = 0
        private var startY = 0
        private var initX = 0
        private var initY = 0
        private var moved = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val p = params ?: return false
            val windowManager = wm ?: return false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX.toInt()
                    startY = event.rawY.toInt()
                    initX = p.x
                    initY = p.y
                    moved = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX.toInt() - startX
                    val dy = event.rawY.toInt() - startY
                    if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > 8) moved = true
                    val (nx, ny) = clampPosition(initX + dx, initY + dy)
                    p.x = nx
                    p.y = ny
                    try {
                        windowManager.updateViewLayout(v, p)
                    } catch (t: Throwable) {
                        CrashLog.log(this@OverlayService, t)
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        WidgetPrefs.posX = p.x
                        WidgetPrefs.posY = p.y
                    }
                    return true
                }
            }
            return false
        }
    }

    /** Не даём утащить виджет за пределы экрана (и «потерять» его) */
    private fun clampPosition(x: Int, y: Int): Pair<Int, Int> {
        val dm = resources.displayMetrics
        val maxX = (dm.widthPixels - 60).coerceAtLeast(0)
        val maxY = (dm.heightPixels - 60).coerceAtLeast(0)
        return Pair(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
    }

    // ---------- Сенсоры ----------
    private fun startSensors() {
        try {
            fpsHelper?.stop()
            fpsHelper = FpsHelper { fps ->
                widgetView?.findViewById<TextView>(R.id.tvFps)?.text = "$fps"
            }.also { it.start() }
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }

        try {
            pingJob?.cancel()
            pingJob = scope.launch {
                while (isActive) {
                    try {
                        if (WidgetPrefs.showPing) {
                            val ms = PingHelper.measure()
                            widgetView?.findViewById<TextView>(R.id.tvPing)?.text =
                                if (ms != null) "$ms мс" else "—"
                        }
                    } catch (t: Throwable) {
                        CrashLog.log(this@OverlayService, t)
                        widgetView?.findViewById<TextView>(R.id.tvPing)?.text = "—"
                    }
                    delay(WidgetPrefs.pingIntervalMs)
                }
            }
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }

        try {
            clockJob?.cancel()
            clockJob = scope.launch {
                val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
                while (isActive) {
                    try {
                        if (WidgetPrefs.showClock) {
                            widgetView?.findViewById<TextView>(R.id.tvClock)?.text = fmt.format(Date())
                        }
                    } catch (_: Throwable) {
                    }
                    delay(1000)
                }
            }
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }

        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    try {
                        if (!WidgetPrefs.showBattery) return
                        val info = BatteryHelper.read(this@OverlayService)
                        val text = if (info.percent >= 0)
                            "${info.percent}% • ${info.estimateText}" else "—"
                        widgetView?.findViewById<TextView>(R.id.tvBattery)?.text = text
                    } catch (t: Throwable) {
                        CrashLog.log(this@OverlayService, t)
                    }
                }
            }
            batteryReceiver = receiver
            ContextCompat.registerReceiver(
                this, receiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }

        try {
            if (WidgetPrefs.showCalls) {
                val tm = getSystemService(TELEPHONY_SERVICE) as? TelephonyManager
                telephony = tm
                if (tm != null) {
                    val listener = object : PhoneStateListener() {
                        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                            try {
                                when (state) {
                                    TelephonyManager.CALL_STATE_RINGING -> showCall(phoneNumber ?: "Неизвестный")
                                    TelephonyManager.CALL_STATE_IDLE -> hideCall()
                                }
                            } catch (t: Throwable) {
                                CrashLog.log(this@OverlayService, t)
                            }
                        }
                    }
                    phoneListener = listener
                    @Suppress("DEPRECATION")
                    tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                }
            }
        } catch (t: Throwable) {
            // нет разрешения на телефон — просто без модуля звонков
            CrashLog.log(this, t)
        }
    }

    // ---------- Звонок ----------
    private fun showCall(number: String) {
        val v = widgetView ?: return
        try {
            if (!WidgetPrefs.showCalls) return
            v.findViewById<TextView>(R.id.tvCall)?.text = "📞 $number"
            v.findViewById<View>(R.id.rowCall)?.visibility = View.VISIBLE
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    private fun hideCall() {
        try {
            widgetView?.findViewById<View>(R.id.rowCall)?.visibility = View.GONE
        } catch (_: Throwable) {
        }
    }

    private fun answerCall() {
        try {
            val tm = getSystemService(TELECOM_SERVICE) as? android.telecom.TelecomManager
            @Suppress("DEPRECATION")
            tm?.acceptRingingCall()
        } catch (t: Throwable) {
            CrashLog.log(this, t)
            toast("Нет разрешения на ответ. Разрешите «Телефон» в настройках.")
        }
        hideCall()
    }

    private fun declineCall() {
        try {
            val tm = getSystemService(TELECOM_SERVICE) as? android.telecom.TelecomManager
            tm?.endCall()
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
        hideCall()
    }

    // ---------- Сообщение ----------
    private fun showMessage(text: String) {
        val v = widgetView ?: return
        try {
            if (!WidgetPrefs.showMessages || text.isBlank()) return
            val tv = v.findViewById<TextView>(R.id.tvMessage) ?: return
            tv.text = "💬 $text"
            tv.visibility = View.VISIBLE
            mainHandler.removeCallbacksAndMessages(tv)
            mainHandler.postDelayed({ tv.visibility = View.GONE }, 8000)
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    // ---------- Мелочи ----------
    private fun toast(text: String) {
        try {
            Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()
        } catch (_: Throwable) {
        }
    }

    private fun notifyProblem(title: String, text: String) {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val chId = "fps_widget_alerts"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                nm.getNotificationChannel(chId) == null
            ) {
                nm.createNotificationChannel(
                    NotificationChannel(chId, "Ошибки виджета", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
            val n = NotificationCompat.Builder(this, chId)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setAutoCancel(true)
                .build()
            nm.notify(2, n)
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    // ---------- Очистка ----------
    override fun onDestroy() {
        isRunning = false
        instance = null
        try {
            fpsHelper?.stop()
        } catch (_: Throwable) {
        }
        pingJob?.cancel()
        clockJob?.cancel()
        scope.cancel()
        try {
            batteryReceiver?.let { unregisterReceiver(it) }
        } catch (_: Throwable) {
        }
        try {
            @Suppress("DEPRECATION")
            telephony?.listen(phoneListener, PhoneStateListener.LISTEN_NONE)
        } catch (_: Throwable) {
        }
        try {
            widgetView?.let { wm?.removeView(it) }
        } catch (_: Throwable) {
        }
        try {
            dotView?.let { wm?.removeView(it) }
        } catch (_: Throwable) {
        }
        widgetView = null
        dotView = null
        super.onDestroy()
    }
}
