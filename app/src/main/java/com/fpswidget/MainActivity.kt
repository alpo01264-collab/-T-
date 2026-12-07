package com.fpswidget

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial

/**
 * Экран кастомизации (само приложение, не виджет):
 * разрешения, пресеты, модули, яркость/прозрачность/размер,
 * сворачивание по одному нажатию, старт/стоп виджета.
 */
class MainActivity : AppCompatActivity() {

    private val REQ_PHONE = 1001
    private val REQ_NOTIF = 1002

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WidgetPrefs.init(this)
        setContentView(R.layout.activity_main)
        bindUi()
        refreshPermStatus()
    }

    private val statusTicker = object : Runnable {
        override fun run() {
            updateStatusLine()
            handler.postDelayed(this, 1000)
        }
    }
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onResume() {
        super.onResume()
        refreshPermStatus()
        bindUi() // подтянуть актуальные значения после возврата из настроек
        handler.removeCallbacks(statusTicker)
        handler.post(statusTicker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(statusTicker)
    }

    private fun updateStatusLine() {
        val tv = findViewById<TextView>(R.id.tvWidgetStatus) ?: return
        val run = if (OverlayService.isRunning) "включён" else "выключен"
        tv.text = "Виджет: $run — ${OverlayService.lastStatus}"
    }

    private fun bindUi() {
        // Модули
        findViewById<SwitchMaterial>(R.id.swFps).apply {
            isChecked = WidgetPrefs.showFps
            setOnCheckedChangeListener { _, v -> WidgetPrefs.showFps = v; restartIfRunning() }
        }
        findViewById<SwitchMaterial>(R.id.swPing).apply {
            isChecked = WidgetPrefs.showPing
            setOnCheckedChangeListener { _, v -> WidgetPrefs.showPing = v; restartIfRunning() }
        }
        findViewById<SwitchMaterial>(R.id.swBattery).apply {
            isChecked = WidgetPrefs.showBattery
            setOnCheckedChangeListener { _, v -> WidgetPrefs.showBattery = v; restartIfRunning() }
        }
        findViewById<SwitchMaterial>(R.id.swClock).apply {
            isChecked = WidgetPrefs.showClock
            setOnCheckedChangeListener { _, v -> WidgetPrefs.showClock = v; restartIfRunning() }
        }
        findViewById<SwitchMaterial>(R.id.swCalls).apply {
            isChecked = WidgetPrefs.showCalls
            setOnCheckedChangeListener { _, v -> WidgetPrefs.showCalls = v; restartIfRunning() }
        }
        findViewById<SwitchMaterial>(R.id.swMessages).apply {
            isChecked = WidgetPrefs.showMessages
            setOnCheckedChangeListener { _, v -> WidgetPrefs.showMessages = v; restartIfRunning() }
        }
        findViewById<SwitchMaterial>(R.id.swSingleTap).apply {
            isChecked = WidgetPrefs.closeOnSingleTap
            setOnCheckedChangeListener { _, v -> WidgetPrefs.closeOnSingleTap = v }
        }

        // Слайдеры
        val tvB = findViewById<TextView>(R.id.tvBrightnessVal)
        findViewById<Slider>(R.id.sliderBrightness).apply {
            value = WidgetPrefs.brightness
            tvB.text = "Яркость виджета: ${(value * 100).toInt()}%"
            addOnChangeListener { _, v, _ ->
                WidgetPrefs.brightness = v
                tvB.text = "Яркость виджета: ${(v * 100).toInt()}%"
                restartIfRunning()
            }
        }
        val tvO = findViewById<TextView>(R.id.tvOpacityVal)
        findViewById<Slider>(R.id.sliderOpacity).apply {
            value = WidgetPrefs.opacity
            tvO.text = "Прозрачность: ${(value * 100).toInt()}%"
            addOnChangeListener { _, v, _ ->
                WidgetPrefs.opacity = v
                tvO.text = "Прозрачность: ${(v * 100).toInt()}%"
                restartIfRunning()
            }
        }
        val tvS = findViewById<TextView>(R.id.tvScaleVal)
        findViewById<Slider>(R.id.sliderScale).apply {
            value = WidgetPrefs.scale
            tvS.text = "Размер: ${(value * 100).toInt()}%"
            addOnChangeListener { _, v, _ ->
                WidgetPrefs.scale = v
                tvS.text = "Размер: ${(v * 100).toInt()}%"
                restartIfRunning()
            }
        }

        // Пресеты
        findViewById<Button>(R.id.btnPresetGame).setOnClickListener {
            WidgetPrefs.applyPreset("game"); bindUi(); restartIfRunning()
            Toast.makeText(this, "Пресет: Игровой", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnPresetMin).setOnClickListener {
            WidgetPrefs.applyPreset("minimal"); bindUi(); restartIfRunning()
            Toast.makeText(this, "Пресет: Минимальный", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnPresetFull).setOnClickListener {
            WidgetPrefs.applyPreset("full"); bindUi(); restartIfRunning()
            Toast.makeText(this, "Пресет: Полный", Toast.LENGTH_SHORT).show()
        }

        // Разрешения
        findViewById<Button>(R.id.btnOverlayPerm).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } else {
                Toast.makeText(this, "Поверх приложений: уже разрешено", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<Button>(R.id.btnNotifPerm).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        findViewById<Button>(R.id.btnPhonePerm).setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.READ_PHONE_STATE, Manifest.permission.ANSWER_PHONE_CALLS),
                    REQ_PHONE
                )
            } else {
                Toast.makeText(this, "Звонки: уже разрешено", Toast.LENGTH_SHORT).show()
            }
        }

        // Старт / стоп
        findViewById<Button>(R.id.btnStart).setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Сначала разрешите «поверх приложений»", Toast.LENGTH_LONG).show()
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } catch (_: Exception) {
                }
                return@setOnClickListener
            }
            askNotificationPermission()
            // Запуск не бросает исключений: при проблеме вернётся текст ошибки
            val err = OverlayService.start(this)
            val status = findViewById<TextView>(R.id.tvWidgetStatus)
            if (err == null) {
                status.text = "Виджет: включён ✅ — виден поверх игр и на рабочем столе"
                Toast.makeText(this, "Виджет включён. Смотрите строку статуса ниже.", Toast.LENGTH_SHORT).show()
            } else {
                status.text = "Виджет: ошибка — $err"
                Toast.makeText(this, "Не удалось включить: $err", Toast.LENGTH_LONG).show()
            }
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            OverlayService.stop(this)
            findViewById<TextView>(R.id.tvWidgetStatus)?.text = "Виджет: выключен"
            Toast.makeText(this, "Виджет выключен", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnCrashLog)?.setOnClickListener { showCrashLog() }
    }

    private fun restartIfRunning() {
        // Если виджет уже запущен — мягко перезапустим, чтобы применить настройки
        if (OverlayService.isRunning) OverlayService.start(this)
    }

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQ_NOTIF
                )
            }
        }
    }

    /** Показывает сохранённый лог падений (если приложение вылетало) */
    private fun showCrashLog() {
        val events = CrashLog.readEvents(this)
        val crash = CrashLog.read(this) ?: "падений не было 👍"
        val txt = "— СОБЫТИЯ —\n$events\n— ПАДЕНИЯ —\n$crash"
        val tv = TextView(this).apply {
            text = txt
            textSize = 11f
            setPadding(32, 32, 32, 32)
            setTextIsSelectable(true)
        }
        val scroll = androidx.core.widget.NestedScrollView(this).apply { addView(tv) }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Журнал виджета")
            .setView(scroll)
            .setPositiveButton("Закрыть", null)
            .setNeutralButton("Очистить") { _, _ -> CrashLog.clear(this) }
            .show()
    }

    private fun refreshPermStatus() {
        val overlay = Settings.canDrawOverlays(this)
        val notif = isNotificationListenerEnabled()
        val phone = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        findViewById<TextView>(R.id.tvPermStatus)?.text =
            "Поверх приложений: ${if (overlay) "✅" else "❌"}   •   Уведомления: ${if (notif) "✅" else "❌"}   •   Звонки: ${if (phone) "✅" else "❌"}"
        updateStatusLine()
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
        return enabled.contains(packageName)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        refreshPermStatus()
    }
}
