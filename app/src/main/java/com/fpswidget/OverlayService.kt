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
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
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
 * Плавающий виджет поверх ВСЕХ приложений (игры, рабочий стол, главное меню).
 *
 * Весь интерфейс строится программно — никаких XML-макетов и тем,
 * которые могут незаметно упасть при инфлейте внутри Service.
 * Любая системная операция обёрнута в try/catch, статус пишется в журнал
 * и показывается в приложении.
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_START = "com.fpswidget.START"
        const val ACTION_STOP = "com.fpswidget.STOP"

        @Volatile var isRunning = false
        @Volatile var lastStatus: String = "виджет ещё не запускался"
        @Volatile private var instance: OverlayService? = null

        /**
         * @param fromBackground true — из BootReceiver (нужен startForegroundService)
         * @return null если старт инициирован, иначе текст ошибки
         */
        fun start(ctx: Context, fromBackground: Boolean = false): String? {
            lastStatus = "запускаю сервис…"
            return try {
                val i = Intent(ctx, OverlayService::class.java).setAction(ACTION_START)
                if (fromBackground) ContextCompat.startForegroundService(ctx, i)
                else ctx.startService(i)
                null
            } catch (t: Throwable) {
                CrashLog.log(ctx, t)
                lastStatus = "ошибка запуска сервиса: ${t.javaClass.simpleName}: ${t.message}"
                lastStatus
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, OverlayService::class.java).setAction(ACTION_STOP))
                lastStatus = "виджет выключен"
            } catch (t: Throwable) {
                CrashLog.log(ctx, t)
            }
        }

        /** Сообщение из NotificationListener (только если виджет уже запущен) */
        fun pushMessage(text: String) {
            val svc = instance ?: return
            svc.mainHandler.post { svc.showMessage(text) }
        }

        fun pushCall(number: String) {
            val svc = instance ?: return
            svc.mainHandler.post { svc.showCall(number) }
        }
    }

    private var wm: WindowManager? = null
    private var rootView: View? = null
    private var dotView: View? = null
    private var params: WindowManager.LayoutParams? = null

    private var rowFps: View? = null
    private var rowPing: View? = null
    private var rowBattery: View? = null
    private var tvFps: TextView? = null
    private var tvPing: TextView? = null
    private var tvBattery: TextView? = null
    private var tvClock: TextView? = null
    private var tvMessage: TextView? = null
    private var rowCall: View? = null
    private var tvCall: TextView? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var fpsHelper: FpsHelper? = null
    private var pingJob: Job? = null
    private var clockJob: Job? = null
    private var batteryReceiver: BroadcastReceiver? = null
    private var phoneListener: PhoneStateListener? = null
    private var telephony: TelephonyManager? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    private val cAccent = 0xFF00E676.toInt()
    private val cBlue = 0xFF00B0FF.toInt()
    private val cDim = 0xFF9AA7B4.toInt()
    private val cWhite = 0xFFFFFFFF.toInt()

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        WidgetPrefs.init(this)
        instance = this
        wm = getSystemService(WINDOW_SERVICE) as? WindowManager
        log("onCreate, Android ${Build.VERSION.SDK_INT}")
        tryStartForeground()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return try {
            if (intent?.action == ACTION_STOP) {
                WidgetPrefs.wantRunning = false
                log("команда СТОП")
                stopSelf()
                return START_NOT_STICKY
            }
            log("команда СТАРТ")
            tryStartForeground()
            if (rootView == null && dotView == null) {
                if (showWidget()) startSensors()
                else return START_NOT_STICKY
            } else {
                applyAppearance()
                applyModulesVisibility()
            }
            isRunning = true
            WidgetPrefs.wantRunning = true
            START_STICKY
        } catch (t: Throwable) {
            CrashLog.log(this, t)
            lastStatus = "ошибка: ${t.javaClass.simpleName}: ${t.message}"
            stopSelf()
            START_NOT_STICKY
        }
    }

    /** Не умираем при свайпе приложения из «недавних» */
    override fun onTaskRemoved(rootIntent: Intent?) {
        log("приложение убрали из недавних — виджет остаётся")
    }

    // ==================== уведомление ====================
    private fun tryStartForeground() {
        try {
            val chId = "fps_widget_channel"
            val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
                if (nm.getNotificationChannel(chId) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(
                            chId,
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
            val notif: Notification = NotificationCompat.Builder(this, chId)
                .setContentTitle("FPS Widget")
                .setContentText(getString(R.string.notif_text))
                .setSmallIcon(R.drawable.ic_widget)
                .setContentIntent(pi)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(1, notif)
            }
            log("foreground-сервис запущен")
        } catch (t: Throwable) {
            // Не роняем приложение: виджет работает и без шторки-уведомления
            CrashLog.log(this, t)
            log("foreground не удался: ${t.javaClass.simpleName}")
        }
    }

    // ==================== показ окна ====================
    private fun showWidget(): Boolean {
        if (rootView != null) return true

        val windowManager = wm
        if (windowManager == null) {
            lastStatus = "нет WindowManager"
            log(lastStatus)
            return false
        }

        val canOverlay = try {
            Settings.canDrawOverlays(this)
        } catch (_: Throwable) {
            false
        }
        log("canDrawOverlays=$canOverlay")

        return try {
            val view = buildWidgetView()

            val p = WindowManager.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                val (x, y) = clampPosition(WidgetPrefs.posX, WidgetPrefs.posY)
                this.x = x
                this.y = y
                screenBrightness = WidgetPrefs.brightness
                alpha = WidgetPrefs.opacity
            }

            windowManager.addView(view, p)
            params = p
            rootView = view

            lastStatus = "окно добавлено на экран ✅"
            log(lastStatus)

            // Проверка размера: если система измерила в 0 — задаём размер принудительно
            view.postDelayed({
                val w = view.width
                val h = view.height
                log("размер окна: ${w}x${h}")
                if (w <= 0 || h <= 0) {
                    try {
                        p.width = dp(200)
                        p.height = ViewGroup.LayoutParams.WRAP_CONTENT
                        windowManager.updateViewLayout(view, p)
                        log("размер был 0 — поставил фиксированную ширину 200dp")
                    } catch (t: Throwable) {
                        CrashLog.log(this, t)
                    }
                }
            }, 700)

            true
        } catch (t: Throwable) {
            CrashLog.log(this, t)
            rootView = null
            lastStatus = "не удалось показать окно: ${t.javaClass.simpleName}: ${t.message}"
            log(lastStatus)
            if (!canOverlay) {
                toast("Разрешите «Поверх других приложений»")
                openOverlaySettings()
            } else {
                toast("Ошибка окна: ${t.javaClass.simpleName}")
            }
            notifyProblem("Виджет не показался", lastStatus)
            false
        }
    }

    // ==================== построение интерфейса ====================
    private fun buildWidgetView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            minimumWidth = dp(190)
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xE60B0F14.toInt())
                setStroke(dp(1), 0x40FFFFFF)
            }
        }

        // Заголовок (за него таскаем) + кнопка свернуть
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "◉ FPS WIDGET"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(cAccent)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(cWhite)
            setPadding(dp(12), dp(2), dp(6), dp(6))
            setOnClickListener { collapseToDot() }
        }
        header.addView(title)
        header.addView(closeBtn)
        header.setOnTouchListener(DragTouchListener())
        root.addView(header, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        // FPS
        val fpsRow = makeRow("FPS")
        rowFps = fpsRow.first
        tvFps = fpsRow.second
        root.addView(fpsRow.first, rowLp(6))

        // Ping
        val pingRow = makeRow("Ping")
        rowPing = pingRow.first
        tvPing = pingRow.second
        root.addView(pingRow.first, rowLp(4))

        // Батарея
        val batRow = makeRow("🔋")
        rowBattery = batRow.first
        tvBattery = batRow.second
        tvBattery?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        root.addView(batRow.first, rowLp(4))

        // Часы
        tvClock = TextView(this).apply {
            text = "--:--"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(cBlue)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        root.addView(tvClock, rowLp(4))

        // Входящий звонок
        val callBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(0xFF2A1A1A.toInt())
            }
        }
        tvCall = TextView(this).apply {
            text = "📞 Входящий звонок"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(cWhite)
            setTypeface(typeface, Typeface.BOLD)
        }
        callBox.addView(tvCall, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        val callBtns = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        callBtns.addView(
            makeSmallButton("Ответить", 0xFF1E7F4F.toInt()) { answerCall() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { topMargin = dp(6) }
        )
        callBtns.addView(
            makeSmallButton("Отклонить", 0xFF8E2A2A.toInt()) { declineCall() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                topMargin = dp(6)
                marginStart = dp(8)
            }
        )
        callBox.addView(callBtns, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        callBox.visibility = View.GONE
        rowCall = callBox
        root.addView(callBox, rowLp(8))

        // Сообщение
        tvMessage = TextView(this).apply {
            text = ""
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(cWhite)
            maxLines = 2
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(0xFF1A2A3A.toInt())
            }
            visibility = View.GONE
        }
        root.addView(tvMessage, rowLp(6))

        applyModulesVisibility()
        return root
    }

    private fun rowLp(top: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(top) }

    /** Строка «подпись — значение», возвращает (контейнер, значение) */
    private fun makeRow(title: String): Pair<LinearLayout, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val label = TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(cDim)
        }
        val value = TextView(this).apply {
            text = "—"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(cWhite)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(label)
        row.addView(value)
        return Pair(row, value)
    }

    private fun makeSmallButton(text: String, bgColor: Int, onClick: () -> Unit): TextView =
        TextView(this).apply {
            setText(text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(cWhite)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(bgColor)
            }
            setOnClickListener { onClick() }
        }

    // ==================== внешний вид ====================
    private fun applyAppearance() {
        val v = rootView ?: return
        val p = params ?: return
        try {
            p.screenBrightness = WidgetPrefs.brightness
            p.alpha = WidgetPrefs.opacity
            v.scaleX = WidgetPrefs.scale
            v.scaleY = WidgetPrefs.scale
            wm?.updateViewLayout(v, p)
            log("внешний вид: яркость ${WidgetPrefs.brightness}, прозрачность ${WidgetPrefs.opacity}, размер ${WidgetPrefs.scale}")
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    private fun applyModulesVisibility() {
        try {
            rowFps?.visibility = if (WidgetPrefs.showFps) View.VISIBLE else View.GONE
            rowPing?.visibility = if (WidgetPrefs.showPing) View.VISIBLE else View.GONE
            rowBattery?.visibility = if (WidgetPrefs.showBattery) View.VISIBLE else View.GONE
            tvClock?.visibility = if (WidgetPrefs.showClock) View.VISIBLE else View.GONE
            if (!WidgetPrefs.showCalls) rowCall?.visibility = View.GONE
            if (!WidgetPrefs.showMessages) tvMessage?.visibility = View.GONE
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    // ==================== свернуть в точку ====================
    private fun collapseToDot() {
        val v = rootView ?: return
        val windowManager = wm ?: return
        try {
            windowManager.removeView(v)
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
        rootView = null
        log("свернул в точку")

        try {
            val size = dp(44)
            val dot = TextView(this).apply {
                text = "◉"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setTextColor(cWhite)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xCC00A152.toInt())
                    setStroke(dp(2), cAccent)
                }
                setOnClickListener { expandFromDot() }
            }
            val p = WindowManager.LayoutParams(
                size, size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                val (x, y) = clampPosition(WidgetPrefs.posX, WidgetPrefs.posY)
                this.x = x
                this.y = y
            }
            windowManager.addView(dot, p)
            dotView = dot
            lastStatus = "виджет свёрнут в точку (нажмите на неё)"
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
        log("развернул обратно")
        showWidget()
    }

    // ==================== перетаскивание ====================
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

    private fun clampPosition(x: Int, y: Int): Pair<Int, Int> {
        val dm = resources.displayMetrics
        val maxX = (dm.widthPixels - dp(60)).coerceAtLeast(0)
        val maxY = (dm.heightPixels - dp(60)).coerceAtLeast(0)
        return Pair(x.coerceIn(0, maxX), y.coerceIn(0, maxY))
    }

    // ==================== сенсоры ====================
    private fun startSensors() {
        // FPS
        try {
            fpsHelper?.stop()
            fpsHelper = FpsHelper { fps ->
                tvFps?.text = "$fps"
            }.also { it.start() }
            log("FPS-счётчик запущен")
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }

        // Ping
        try {
            pingJob?.cancel()
            pingJob = scope.launch {
                while (isActive) {
                    try {
                        if (WidgetPrefs.showPing) {
                            val ms = PingHelper.measure()
                            tvPing?.text = if (ms != null) "$ms мс" else "—"
                        }
                    } catch (t: Throwable) {
                        CrashLog.log(this@OverlayService, t)
                        tvPing?.text = "—"
                    }
                    delay(WidgetPrefs.pingIntervalMs)
                }
            }
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }

        // Часы + обновление уведомления (резервный показ данных, если окно не видно)
        try {
            clockJob?.cancel()
            clockJob = scope.launch {
                val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
                var tick = 0
                while (isActive) {
                    try {
                        if (WidgetPrefs.showClock) tvClock?.text = fmt.format(Date())
                        if (tick % 3 == 0) updateNotification()
                        tick++
                    } catch (_: Throwable) {
                    }
                    delay(1000)
                }
            }
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }

        // Батарея
        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    try {
                        if (!WidgetPrefs.showBattery) return
                        val info = BatteryHelper.read(this@OverlayService)
                        tvBattery?.text =
                            if (info.percent >= 0) "${info.percent}% • ${info.estimateText}" else "—"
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
            log("приёмник батареи зарегистрирован")
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }

        // Звонки
        try {
            if (WidgetPrefs.showCalls) {
                val tm = getSystemService(TELEPHONY_SERVICE) as? TelephonyManager
                telephony = tm
                if (tm != null) {
                    val listener = object : PhoneStateListener() {
                        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                            try {
                                when (state) {
                                    TelephonyManager.CALL_STATE_RINGING ->
                                        showCall(phoneNumber ?: "Неизвестный")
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
            CrashLog.log(this, t)
        }
    }

    /** Дублируем показания в шторку: работает даже если окно почему-то не видно */
    private fun updateNotification() {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val fps = tvFps?.text?.toString() ?: "—"
            val ping = tvPing?.text?.toString() ?: "—"
            val bat = tvBattery?.text?.toString() ?: "—"
            val notif: Notification = NotificationCompat.Builder(this, "fps_widget_channel")
                .setContentTitle("FPS $fps · Ping $ping")
                .setContentText("🔋 $bat")
                .setSmallIcon(R.drawable.ic_widget)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
            nm.notify(1, notif)
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    // ==================== звонок / сообщение ====================
    private fun showCall(number: String) {
        try {
            if (!WidgetPrefs.showCalls) return
            tvCall?.text = "📞 $number"
            rowCall?.visibility = View.VISIBLE
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    private fun hideCall() {
        try {
            rowCall?.visibility = View.GONE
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
            toast("Нет разрешения на ответ на звонок")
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

    private fun showMessage(text: String) {
        try {
            if (!WidgetPrefs.showMessages || text.isBlank()) return
            val tv = tvMessage ?: return
            tv.text = "💬 $text"
            tv.visibility = View.VISIBLE
            mainHandler.postDelayed({
                try {
                    tv.visibility = View.GONE
                } catch (_: Throwable) {
                }
            }, 8000)
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    // ==================== вспомогательное ====================
    private fun log(msg: String) {
        lastStatus = msg
        CrashLog.event(this, msg)
    }

    private fun toast(text: String) {
        try {
            Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()
        } catch (_: Throwable) {
        }
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                    .setData(android.net.Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    private fun notifyProblem(title: String, text: String) {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val chId = "fps_widget_alerts"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(chId) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(chId, "Ошибки виджета", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
            val n = NotificationCompat.Builder(this, chId)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_widget)
                .setAutoCancel(true)
                .build()
            nm.notify(2, n)
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    override fun onDestroy() {
        isRunning = false
        instance = null
        log("сервис остановлен")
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
            rootView?.let { wm?.removeView(it) }
        } catch (_: Throwable) {
        }
        try {
            dotView?.let { wm?.removeView(it) }
        } catch (_: Throwable) {
        }
        rootView = null
        dotView = null
        super.onDestroy()
    }
}
