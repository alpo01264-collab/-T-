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
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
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
 * Плавающий виджет поверх всех приложений и игр.
 *
 * - TYPE_APPLICATION_OVERLAY → виден поверх игр
 * - Яркость окна (screenBrightness) → настройка яркости виджета
 * - Перетаскивание за шапку, позиция сохраняется
 * - Свернуть по ОДНОМУ нажатию на ✕ → маленькая точка, не мешает в игре
 * - FPS / Ping / Батарея+оценка / Часы / Звонок / Сообщение
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_START = "com.fpswidget.START"
        const val ACTION_STOP = "com.fpswidget.STOP"
        const val ACTION_MESSAGE = "com.fpswidget.MESSAGE"
        const val ACTION_CALL = "com.fpswidget.CALL"

        @Volatile var isRunning = false

        @Volatile private var instance: OverlayService? = null

        fun start(ctx: Context) {
            val i = Intent(ctx, OverlayService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, OverlayService::class.java).setAction(ACTION_STOP))
        }

        /** Вызывается из NotificationListener: показать сообщение в виджете */
        fun pushMessage(ctx: Context, text: String) {
            // Если сервис уже работает — обновляем напрямую (без старта FGS из фона)
            val svc = instance
            if (svc != null) {
                svc.mainHandler.post { svc.showMessage(text) }
                return
            }
            val i = Intent(ctx, OverlayService::class.java)
                .setAction(ACTION_MESSAGE)
                .putExtra("text", text)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun pushCall(ctx: Context, number: String) {
            val svc = instance
            if (svc != null) {
                svc.mainHandler.post { svc.showCall(number) }
                return
            }
            val i = Intent(ctx, OverlayService::class.java)
                .setAction(ACTION_CALL)
                .putExtra("number", number)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }

    private lateinit var wm: WindowManager
    private var widgetView: View? = null
    private var dotView: View? = null
    private var params: WindowManager.LayoutParams? = null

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
        WidgetPrefs.init(this)
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        startForegroundWithNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_MESSAGE -> {
                val text = intent.getStringExtra("text") ?: ""
                showMessage(text)
            }
            ACTION_CALL -> {
                val number = intent.getStringExtra("number") ?: "Неизвестный"
                showCall(number)
            }
            else -> {
                // START или повторный старт (применение настроек)
                if (!isRunning) {
                    isRunning = true
                    showWidget()
                    startSensors()
                } else {
                    applyAppearance() // обновить яркость/прозрачность/размер без пересоздания
                    applyModulesVisibility()
                }
            }
        }
        return START_STICKY
    }

    // ---------- Foreground notification ----------
    private fun startForegroundWithNotification() {
        val channelId = "fps_widget_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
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
            .build()
        startForeground(1, notif)
    }

    // ---------- Виджет ----------
    private fun showWidget() {
        if (widgetView != null) return
        val inflater = LayoutInflater.from(this)
        val view = inflater.inflate(R.layout.widget_overlay, null)

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = WidgetPrefs.posX
            y = WidgetPrefs.posY
        }
        applyAppearanceToParams(params!!)
        wm.addView(view, params)
        widgetView = view

        // Перетаскивание за шапку
        val header = view.findViewById<View>(R.id.widgetHeader)
        header.setOnTouchListener(DragTouchListener())
        // Свернуть по ОДНОМУ нажатию на ✕ (не нужно два)
        view.findViewById<View>(R.id.btnCollapse).setOnClickListener { collapseToDot() }
        // Кнопки звонка
        view.findViewById<View>(R.id.btnAnswer)?.setOnClickListener { answerCall() }
        view.findViewById<View>(R.id.btnDecline)?.setOnClickListener { declineCall() }

        applyModulesVisibility()
        applyAppearance()
    }

    private fun applyAppearanceToParams(p: WindowManager.LayoutParams) {
        // Яркость виджета: screenBrightness окна 0.05..1.0
        p.screenBrightness = WidgetPrefs.brightness
        // Прозрачность: alpha окна
        p.alpha = WidgetPrefs.opacity
    }

    private fun applyAppearance() {
        val v = widgetView ?: return
        val p = params ?: return
        applyAppearanceToParams(p)
        // Масштаб
        v.scaleX = WidgetPrefs.scale
        v.scaleY = WidgetPrefs.scale
        wm.updateViewLayout(v, p)
    }

    private fun applyModulesVisibility() {
        val v = widgetView ?: return
        v.findViewById<View>(R.id.rowFps)?.visibility = if (WidgetPrefs.showFps) View.VISIBLE else View.GONE
        v.findViewById<View>(R.id.rowPing)?.visibility = if (WidgetPrefs.showPing) View.VISIBLE else View.GONE
        v.findViewById<View>(R.id.rowBattery)?.visibility = if (WidgetPrefs.showBattery) View.VISIBLE else View.GONE
        v.findViewById<View>(R.id.tvClock)?.visibility = if (WidgetPrefs.showClock) View.VISIBLE else View.GONE
        // Звонок/сообщение управляются событиями, но если выключены — прячем
        if (!WidgetPrefs.showCalls) hideCall()
        if (!WidgetPrefs.showMessages) v.findViewById<View>(R.id.tvMessage)?.visibility = View.GONE
    }

    // ---------- Свернуть в точку по одному нажатию ----------
    private fun collapseToDot() {
        val v = widgetView ?: return
        wm.removeView(v)
        widgetView = null

        val dot = TextView(this).apply {
            text = "◉"
            textSize = 22f
            setTextColor(0xFF00E676.toInt())
            setPadding(24, 24, 24, 24)
        }
        val dp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = WidgetPrefs.posX
            y = WidgetPrefs.posY
            screenBrightness = WidgetPrefs.brightness
            alpha = WidgetPrefs.opacity
        }
        // Одно нажатие на точку — развернуть обратно
        dot.setOnClickListener {
            wm.removeView(dot)
            dotView = null
            showWidget()
        }
        wm.addView(dot, dp)
        dotView = dot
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
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX.toInt(); startY = event.rawY.toInt()
                    initX = p.x; initY = p.y
                    moved = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX.toInt() - startX
                    val dy = event.rawY.toInt() - startY
                    if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > 8) moved = true
                    p.x = initX + dx
                    p.y = initY + dy
                    wm.updateViewLayout(widgetView!!, p)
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

    // ---------- Сенсоры: FPS / Ping / Батарея / Часы / Звонки ----------
    private fun startSensors() {
        // FPS
        fpsHelper = FpsHelper { fps ->
            widgetView?.findViewById<TextView>(R.id.tvFps)?.text = "$fps"
        }.also { it.start() }

        // Ping (периодически)
        pingJob = scope.launch {
            while (isActive) {
                if (WidgetPrefs.showPing) {
                    val ms = PingHelper.measure()
                    widgetView?.findViewById<TextView>(R.id.tvPing)?.text =
                        if (ms != null) "$ms мс" else "—"
                }
                delay(WidgetPrefs.pingIntervalMs)
            }
        }

        // Часы
        clockJob = scope.launch {
            val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
            while (isActive) {
                if (WidgetPrefs.showClock) {
                    widgetView?.findViewById<TextView>(R.id.tvClock)?.text = fmt.format(Date())
                }
                delay(1000)
            }
        }

        // Батарея (sticky broadcast)
        batteryReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (!WidgetPrefs.showBattery) return
                val info = BatteryHelper.read(this@OverlayService)
                widgetView?.findViewById<TextView>(R.id.tvBattery)?.text =
                    "${info.percent}% • ${info.estimateText}"
            }
        }
        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

        // Звонки: входящий вызов → показать в виджете
        if (WidgetPrefs.showCalls) {
            try {
                telephony = getSystemService(TELEPHONY_SERVICE) as TelephonyManager
                phoneListener = object : PhoneStateListener() {
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        if (state == TelephonyManager.CALL_STATE_RINGING) {
                            showCall(phoneNumber ?: "Неизвестный")
                        } else if (state == TelephonyManager.CALL_STATE_IDLE) {
                            hideCall()
                        }
                    }
                }
                @Suppress("DEPRECATION")
                telephony?.listen(phoneListener, PhoneStateListener.LISTEN_CALL_STATE)
            } catch (_: SecurityException) {
                // Нет разрешения — звонки просто не покажем
            }
        }
    }

    private fun showCall(number: String) {
        val v = widgetView ?: return
        if (!WidgetPrefs.showCalls) return
        v.findViewById<TextView>(R.id.tvCall)?.text = "📞 $number"
        v.findViewById<View>(R.id.rowCall)?.visibility = View.VISIBLE
    }

    private fun answerCall() {
        // Принять входящий: нужно разрешение ANSWER_PHONE_CALLS
        try {
            val tm = getSystemService(TELECOM_SERVICE) as? android.telecom.TelecomManager
            @Suppress("DEPRECATION")
            tm?.acceptRingingCall()
        } catch (_: Exception) {
            // Нет разрешения — откроем системный экран вызова
            try {
                startActivity(Intent(Intent.ACTION_MAIN)
                    .setClassName("com.android.phone", "com.android.phone.InCallScreen")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {}
        }
        hideCall()
    }

    private fun declineCall() {
        try {
            val tm = getSystemService(TELECOM_SERVICE) as? android.telecom.TelecomManager
            tm?.endCall() // обычно требует системного разрешения — просто прячем при ошибке
        } catch (_: Exception) {}
        hideCall()
    }

    private fun hideCall() {
        widgetView?.findViewById<View>(R.id.rowCall)?.visibility = View.GONE
    }

    private fun showMessage(text: String) {
        val v = widgetView ?: return
        if (!WidgetPrefs.showMessages) return
        val tv = v.findViewById<TextView>(R.id.tvMessage)
        tv.text = "💬 $text"
        tv.visibility = View.VISIBLE
        // Автоскрыть через 8 секунд
        mainHandler.postDelayed({ tv.visibility = View.GONE }, 8000)
    }

    // ---------- Очистка ----------
    override fun onDestroy() {
        isRunning = false
        instance = null
        fpsHelper?.stop()
        pingJob?.cancel()
        clockJob?.cancel()
        scope.cancel()
        try { batteryReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try {
            @Suppress("DEPRECATION")
            telephony?.listen(phoneListener, PhoneStateListener.LISTEN_NONE)
        } catch (_: Exception) {}
        try { widgetView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { dotView?.let { wm.removeView(it) } } catch (_: Exception) {}
        widgetView = null
        dotView = null
        super.onDestroy()
    }
}
