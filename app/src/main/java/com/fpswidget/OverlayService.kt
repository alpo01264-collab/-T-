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
import android.content.res.ColorStateList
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
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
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
 * Плавающий виджет-«Монитор» поверх всех приложений.
 *
 * Свёрнуто — круг с шестернёй. Нажали на круг — открылась панель:
 * FPS, PING, Батарея, Яркость, Список дел, Удалить виджет.
 * Шестерня в шапке панели открывает настройки размера.
 *
 * Всё строится кодом, любая системная операция в try/catch.
 */
class OverlayService : Service() {

    companion object {
        const val ACTION_START = "com.fpswidget.START"
        const val ACTION_STOP = "com.fpswidget.STOP"

        @Volatile var isRunning = false
        @Volatile var lastStatus: String = "виджет ещё не запускался"
        @Volatile private var instance: OverlayService? = null

        fun start(ctx: Context, fromBackground: Boolean = false): String? {
            lastStatus = "запускаю сервис…"
            return try {
                val i = Intent(ctx, OverlayService::class.java).setAction(ACTION_START)
                if (fromBackground) ContextCompat.startForegroundService(ctx, i)
                else ctx.startService(i)
                null
            } catch (t: Throwable) {
                CrashLog.log(ctx, t)
                lastStatus = "ошибка запуска: ${t.javaClass.simpleName}: ${t.message}"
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

        fun pushMessage(text: String) {
            val svc = instance ?: return
            svc.mainHandler.post { svc.showMessage(text) }
        }

        fun pushCall(number: String) {
            val svc = instance ?: return
            svc.mainHandler.post { svc.showCall(number) }
        }
    }

    // ---------- цвета дизайна ----------
    private val cBg = 0xFFFFFFFF.toInt()
    private val cText = 0xFF111827.toInt()
    private val cSub = 0xFF6B7280.toInt()
    private val cBorder = 0xFFE5E7EB.toInt()
    private val cBlue = 0xFF2563EB.toInt()
    private val cRed = 0xFFDC2626.toInt()
    private val cGrayBtn = 0xFFEEF1F5.toInt()

    private var wm: WindowManager? = null
    private var rootView: View? = null
    private var dotView: View? = null
    private var params: WindowManager.LayoutParams? = null
    private var dotParams: WindowManager.LayoutParams? = null

    // элементы панели
    private var tvFpsBadge: TextView? = null
    private var tvClockBadge: TextView? = null
    private var tvFps: TextView? = null
    private var tvPing: TextView? = null
    private var tvBatteryPercent: TextView? = null
    private var tvBatteryEst: TextView? = null
    private var tvBrightnessValue: TextView? = null
    private var tvScaleValue: TextView? = null
    private var settingsBox: LinearLayout? = null
    private var listBox: LinearLayout? = null
    private var etNew: EditText? = null
    private var cardFps: View? = null
    private var cardPing: View? = null
    private var tvMessage: TextView? = null
    private var tvCall: TextView? = null
    private var rowCall: View? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var fpsHelper: FpsHelper? = null
    private var pingJob: Job? = null
    private var clockJob: Job? = null
    private var batteryReceiver: BroadcastReceiver? = null
    private var phoneListener: PhoneStateListener? = null
    private var telephony: TelephonyManager? = null

    private val mainHandler = Handler(Looper.getMainLooper())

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
                if (showWidget()) startSensors() else return START_NOT_STICKY
            } else {
                applyAppearance()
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

    override fun onTaskRemoved(rootIntent: Intent?) {
        log("приложение убрали из недавних — виджет остался")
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
        } catch (t: Throwable) {
            CrashLog.log(this, t)
            log("foreground не удался: ${t.javaClass.simpleName}")
        }
    }

    /** Показания в шторке — работают даже если окно перекрыто */
    private fun updateNotification() {
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val fps = tvFps?.text?.toString() ?: "—"
            val ping = tvPing?.text?.toString() ?: "—"
            val bat = tvBatteryPercent?.text?.toString() ?: "—"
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

    // ==================== показ панели ====================
    private fun showWidget(): Boolean {
        if (rootView != null) return true
        val windowManager = wm
        if (windowManager == null) {
            lastStatus = "нет WindowManager"
            return false
        }
        val canOverlay = try {
            Settings.canDrawOverlays(this)
        } catch (_: Throwable) {
            false
        }
        log("canDrawOverlays=$canOverlay")

        return try {
            val view = buildPanel()

            val width = minOf(dp(336), resources.displayMetrics.widthPixels - dp(8))
            val p = WindowManager.LayoutParams(
                width,
                ViewGroup.LayoutParams.WRAP_CONTENT,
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
            windowManager.addView(view, p)
            params = p
            rootView = view
            applyAppearance()
            lastStatus = "панель показана ✅"
            log(lastStatus)

            // не даём панели вылезти за экран по высоте
            view.postDelayed({
                try {
                    val maxH = (resources.displayMetrics.heightPixels * 0.82f).toInt()
                    if (view.height > maxH) {
                        p.height = maxH
                        windowManager.updateViewLayout(view, p)
                        log("высота панели ограничена ${maxH}px")
                    }
                    log("размер панели: ${view.width}x${view.height}")
                } catch (t: Throwable) {
                    CrashLog.log(this, t)
                }
            }, 400)
            true
        } catch (t: Throwable) {
            CrashLog.log(this, t)
            rootView = null
            lastStatus = "не удалось показать: ${t.javaClass.simpleName}: ${t.message}"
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

    // ==================== дизайн панели ====================
    private fun roundRect(color: Int, radius: Int, stroke: Int = 0, strokeColor: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(radius).toFloat()
            setColor(color)
            if (stroke > 0) setStroke(dp(stroke), strokeColor)
        }

    private fun label(text: String, size: Float, color: Int, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun buildPanel(): View {
        // внешний контейнер с отступом под тень
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        val scroll = ScrollView(this).apply {
            background = roundRect(cBg, 26)
            elevation = dp(10).toFloat()
            clipToOutline = true
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
        }

        // ---------- шапка ----------
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(
            label("Монитор", 22f, cText, true),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        tvClockBadge = label("", 13f, cSub)
        header.addView(tvClockBadge, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(10) })
        tvFpsBadge = label("— FPS", 16f, cSub)
        header.addView(tvFpsBadge, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(10) })

        val gear = label("⚙", 20f, cText).apply {
            gravity = Gravity.CENTER
            background = roundRect(cGrayBtn, 14)
            setOnClickListener { toggleSettings() }
        }
        header.addView(gear, LinearLayout.LayoutParams(dp(42), dp(42)))
        header.setOnTouchListener(DragTouchListener())
        content.addView(header, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        content.addView(divider(dp(14)))

        // ---------- FPS / PING ----------
        val cards = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        cardFps = buildStatCard("FPS", false, true)
        cards.addView(cardFps, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(10)
        })
        cardPing = buildStatCard("PING", true, false)
        cards.addView(cardPing, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(cards, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })

        // ---------- Батарея ----------
        val batCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundRect(cBg, 16, 1, cBorder)
        }
        batCard.addView(label("Батарея", 12f, cSub))
        val batRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        tvBatteryPercent = label("—", 26f, cText, true)
        batRow.addView(tvBatteryPercent)
        tvBatteryEst = label("", 13f, cSub)
        batRow.addView(tvBatteryEst, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(6); bottomMargin = dp(3) })
        batCard.addView(batRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(2) })
        content.addView(batCard, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        // ---------- Яркость ----------
        content.addView(buildBrightnessRow(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) })

        // ---------- Список ----------
        content.addView(label("Список", 16f, cText, true), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })

        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content.addView(listBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })

        content.addView(buildAddRow(), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        // ---------- Удалить виджет ----------
        val del = label("Удалить виджет", 15f, cRed).apply {
            gravity = Gravity.CENTER
            background = roundRect(0x00000000, 14, 1, cRed)
            setOnClickListener { deleteWidget() }
        }
        content.addView(del, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
        ).apply { topMargin = dp(14) })

        // ---------- Настройки размера (по шестерне) ----------
        settingsBox = buildSettingsBox()
        content.addView(settingsBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        // ---------- Звонок / сообщение ----------
        val callBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundRect(0xFFFEF2F2.toInt(), 14, 1, 0xFFFCA5A5.toInt())
            visibility = View.GONE
        }
        tvCall = label("📞 Входящий звонок", 14f, cText, true)
        callBox.addView(tvCall)
        val callBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val answer = label("Ответить", 13f, cBg, true).apply {
            gravity = Gravity.CENTER
            background = roundRect(0xFF16A34A.toInt(), 12)
            setOnClickListener { answerCall() }
            setPadding(0, dp(8), 0, dp(8))
        }
        val decline = label("Отклонить", 13f, cBg, true).apply {
            gravity = Gravity.CENTER
            background = roundRect(cRed, 12)
            setOnClickListener { declineCall() }
            setPadding(0, dp(8), 0, dp(8))
        }
        callBtns.addView(answer, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            topMargin = dp(8)
            rightMargin = dp(6)
        })
        callBtns.addView(decline, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            topMargin = dp(8)
        })
        callBox.addView(callBtns)
        rowCall = callBox
        content.addView(callBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        tvMessage = label("", 13f, cText).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundRect(0xFFEFF6FF.toInt(), 12, 1, 0xFFBFDBFE.toInt())
            visibility = View.GONE
        }
        content.addView(tvMessage, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        scroll.addView(content, ScrollView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        wrapper.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        refreshList()
        applyModulesVisibility()
        return wrapper
    }

    private fun divider(top: Int): View = View(this).apply {
        setBackgroundColor(0xFFF1F5F9.toInt())
    }.also { v ->
        // высота задаётся через LayoutParams при добавлении не нужна — задаём здесь
        v.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(top)
            bottomMargin = dp(2)
        }
    }

    private fun buildStatCard(title: String, withUnit: Boolean, isFps: Boolean): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundRect(cBg, 16, 1, cBorder)
        }
        card.addView(label(title, 12f, cSub))
        val valueRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val value = label("—", 30f, cText, true)
        if (isFps) tvFps = value else tvPing = value
        valueRow.addView(value)
        if (withUnit) {
            valueRow.addView(label("мс", 12f, cSub).apply {
                setPadding(dp(4), 0, 0, dp(6))
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.BOTTOM })
        }
        card.addView(valueRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        return card
    }

    private fun buildBrightnessRow(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(label("Яркость", 13f, cSub), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(10) })

        val seek = SeekBar(this).apply {
            max = 100
            progress = (WidgetPrefs.brightness * 100).toInt().coerceIn(5, 100)
            progressTintList = ColorStateList.valueOf(cBlue)
            progressBackgroundTintList = ColorStateList.valueOf(cBorder)
            thumbTintList = ColorStateList.valueOf(cBlue)
        }
        tvBrightnessValue = label("${seek.progress}%", 13f, cSub)
        tvBrightnessValue?.gravity = Gravity.END

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                tvBrightnessValue?.text = "$progress%"
                if (fromUser) {
                    WidgetPrefs.brightness = progress / 100f
                    applyAppearance()
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        row.addView(seek, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(tvBrightnessValue, LinearLayout.LayoutParams(dp(46), ViewGroup.LayoutParams.WRAP_CONTENT))
        return row
    }

    private fun buildSettingsBox(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
            background = roundRect(0xFFF8FAFC.toInt(), 14, 1, cBorder)
            visibility = View.GONE
        }
        box.addView(label("Размер виджета", 13f, cSub, true))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val seek = SeekBar(this).apply {
            max = 80
            progress = ((WidgetPrefs.scale - 0.7f) / 0.8f * 80).toInt().coerceIn(0, 80)
            progressTintList = ColorStateList.valueOf(cBlue)
            progressBackgroundTintList = ColorStateList.valueOf(cBorder)
            thumbTintList = ColorStateList.valueOf(cBlue)
        }
        tvScaleValue = label("${(WidgetPrefs.scale * 100).toInt()}%", 13f, cSub)
        tvScaleValue?.gravity = Gravity.END
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val scale = 0.7f + progress / 80f * 0.8f
                tvScaleValue?.text = "${(scale * 100).toInt()}%"
                if (fromUser) {
                    WidgetPrefs.scale = scale
                    applyAppearance()
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        row.addView(seek, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(tvScaleValue, LinearLayout.LayoutParams(dp(46), ViewGroup.LayoutParams.WRAP_CONTENT))
        box.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))

        val collapseBtn = label("Свернуть в круг", 13f, cText).apply {
            gravity = Gravity.CENTER
            background = roundRect(cGrayBtn, 12)
            setOnClickListener { collapseToDot() }
        }
        box.addView(collapseBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { topMargin = dp(8) })

        return box
    }

    private fun toggleSettings() {
        val box = settingsBox ?: return
        box.visibility = if (box.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    // ---------- список дел ----------
    private data class Todo(val done: Boolean, val text: String)

    private fun readTodos(): MutableList<Todo> {
        val raw = WidgetPrefs.todosRaw
        val list = mutableListOf<Todo>()
        for (line in raw.split("\n")) {
            if (line.isBlank()) continue
            val parts = line.split("|", limit = 2)
            if (parts.size < 2) continue
            list.add(Todo(parts[0] == "1", parts[1]))
        }
        return list
    }

    private fun writeTodos(list: List<Todo>) {
        WidgetPrefs.todosRaw = list.joinToString("\n") { (if (it.done) "1" else "0") + "|" + it.text }
    }

    private fun refreshList() {
        val box = listBox ?: return
        try {
            box.removeAllViews()
            val items = readTodos()
            for ((index, item) in items.withIndex()) {
                box.addView(buildTodoRow(index, item), LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ))
            }
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    private fun buildTodoRow(index: Int, item: Todo): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val cb = CheckBox(this).apply {
            isChecked = item.done
            buttonTintList = ColorStateList.valueOf(if (item.done) cBlue else 0xFF9CA3AF.toInt())
            setOnCheckedChangeListener { _, checked ->
                try {
                    val list = readTodos()
                    if (index in list.indices) {
                        list[index] = Todo(checked, list[index].text)
                        writeTodos(list)
                    }
                } catch (t: Throwable) {
                    CrashLog.log(this@OverlayService, t)
                }
            }
        }
        row.addView(cb, LinearLayout.LayoutParams(dp(36), dp(36)))

        val text = label(item.text, 15f, if (item.done) cSub else cText)
        row.addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(4)
        })

        val remove = label("✕", 16f, cSub).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener {
                try {
                    val list = readTodos()
                    if (index in list.indices) {
                        list.removeAt(index)
                        writeTodos(list)
                        refreshList()
                    }
                } catch (t: Throwable) {
                    CrashLog.log(this@OverlayService, t)
                }
            }
        }
        row.addView(remove, LinearLayout.LayoutParams(dp(34), dp(34)))

        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        wrap.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        wrap.addView(View(this).apply { setBackgroundColor(0xFFF1F5F9.toInt()) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
        return wrap
    }

    private fun buildAddRow(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        etNew = EditText(this).apply {
            hint = "Новый пункт"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(cText)
            setHintTextColor(0xFF9CA3AF.toInt())
            setSingleLine(true)
            background = roundRect(cBg, 12, 1, cBorder)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        // как только поле получает фокус — разрешаем окну принимать ввод с клавиатуры
        etNew?.setOnFocusChangeListener { _, hasFocus -> setKeyboardMode(hasFocus) }

        val add = label("+", 22f, cBg, true).apply {
            gravity = Gravity.CENTER
            background = roundRect(cBlue, 12)
            setOnClickListener { addTodo() }
        }
        row.addView(etNew, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(add, LinearLayout.LayoutParams(dp(48), dp(44)).apply { leftMargin = dp(8) })
        return row
    }

    private fun addTodo() {
        try {
            val text = etNew?.text?.toString()?.trim().orEmpty()
            if (text.isEmpty()) {
                toast("Введите пункт")
                return
            }
            val list = readTodos()
            list.add(Todo(false, text))
            writeTodos(list)
            etNew?.setText("")
            etNew?.clearFocus()
            setKeyboardMode(false)
            refreshList()
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    /** Окно поверх игр по умолчанию не принимает ввод — включаем только на время ввода текста */
    private fun setKeyboardMode(enabled: Boolean) {
        val p = params ?: return
        val v = rootView ?: return
        try {
            if (enabled) {
                p.flags = p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                p.softInputMode =
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            } else {
                p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
                val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(v.windowToken, 0)
            }
            wm?.updateViewLayout(v, p)
            if (enabled) {
                v.post {
                    try {
                        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                        imm?.showSoftInput(etNew, InputMethodManager.SHOW_IMPLICIT)
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    private fun deleteWidget() {
        try {
            WidgetPrefs.wantRunning = false
            log("удаление виджета по кнопке")
            stopSelf()
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    // ==================== внешний вид ====================
    private fun applyAppearance() {
        val v = rootView ?: return
        val p = params ?: return
        try {
            v.scaleX = WidgetPrefs.scale
            v.scaleY = WidgetPrefs.scale
            p.screenBrightness = WidgetPrefs.brightness.coerceIn(0.05f, 1f)
            wm?.updateViewLayout(v, p)
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    private fun applyModulesVisibility() {
        try {
            cardFps?.visibility = if (WidgetPrefs.showFps) View.VISIBLE else View.GONE
            cardPing?.visibility = if (WidgetPrefs.showPing) View.VISIBLE else View.GONE
            tvClockBadge?.visibility = if (WidgetPrefs.showClock) View.VISIBLE else View.GONE
            if (!WidgetPrefs.showCalls) rowCall?.visibility = View.GONE
            if (!WidgetPrefs.showMessages) tvMessage?.visibility = View.GONE
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    // ==================== свёрнуто в круг ====================
    private fun collapseToDot() {
        val v = rootView
        val windowManager = wm ?: return
        if (v != null) {
            try {
                windowManager.removeView(v)
            } catch (t: Throwable) {
                CrashLog.log(this, t)
            }
            rootView = null
        }
        log("свернул в круг")

        try {
            val size = dp(54)
            val dot = TextView(this).apply {
                text = "⚙"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setTextColor(cText)
                gravity = Gravity.CENTER
                elevation = dp(8).toFloat()
                background = roundRect(cBg, 27, 1, cBorder)
                setOnClickListener { expandPanel() }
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
            dot.setOnTouchListener(DotTouchListener(p))
            windowManager.addView(dot, p)
            dotView = dot
            dotParams = p
            lastStatus = "свёрнуто в круг — нажмите на шестерню"
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }
    }

    private fun expandPanel() {
        val d = dotView
        if (d != null) {
            try {
                wm?.removeView(d)
            } catch (t: Throwable) {
                CrashLog.log(this, t)
            }
            dotView = null
            dotParams = null
        }
        log("открываю панель")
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
                        windowManager.updateViewLayout(rootView ?: v, p)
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

    private inner class DotTouchListener(private val p: WindowManager.LayoutParams) : View.OnTouchListener {
        private var startX = 0f
        private var startY = 0f
        private var initX = 0
        private var initY = 0
        private var moved = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    initX = p.x
                    initY = p.y
                    moved = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startX
                    val dy = event.rawY - startY
                    if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > 12) moved = true
                    if (moved) {
                        val (nx, ny) = clampPosition(initX + dx.toInt(), initY + dy.toInt())
                        p.x = nx
                        p.y = ny
                        try {
                            wm?.updateViewLayout(v, p)
                        } catch (t: Throwable) {
                            CrashLog.log(this@OverlayService, t)
                        }
                        return true
                    }
                    return false
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        WidgetPrefs.posX = p.x
                        WidgetPrefs.posY = p.y
                    } else {
                        v.performClick()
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
        try {
            fpsHelper?.stop()
            fpsHelper = FpsHelper { fps ->
                tvFps?.text = "$fps"
                tvFpsBadge?.text = "$fps FPS"
            }.also { it.start() }
        } catch (t: Throwable) {
            CrashLog.log(this, t)
        }

        try {
            pingJob?.cancel()
            pingJob = scope.launch {
                while (isActive) {
                    try {
                        val ms = PingHelper.measure()
                        tvPing?.text = if (ms != null) "$ms" else "—"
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

        try {
            clockJob?.cancel()
            clockJob = scope.launch {
                val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
                var tick = 0
                while (isActive) {
                    try {
                        if (WidgetPrefs.showClock) tvClockBadge?.text = fmt.format(Date())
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

        try {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    try {
                        val info = BatteryHelper.read(this@OverlayService)
                        tvBatteryPercent?.text = if (info.percent >= 0) "${info.percent}%" else "—"
                        tvBatteryEst?.text = when {
                            info.percent < 0 -> ""
                            info.isCharging && info.estimateMinutes != null ->
                                "· до 100% ${fmtDur(info.estimateMinutes)}"
                            info.isCharging -> "· зарядка…"
                            info.estimateMinutes != null -> "· хватит на ${fmtDur(info.estimateMinutes)}"
                            else -> "· оценка…"
                        }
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

    private fun fmtDur(min: Long): String {
        val h = min / 60
        val m = min % 60
        return if (h > 0) "$h ч $m мин" else "$m мин"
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
