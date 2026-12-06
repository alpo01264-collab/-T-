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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WidgetPrefs.init(this)
        setContentView(R.layout.activity_main)
        bindUi()
        refreshPermStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshPermStatus()
        bindUi() // подтянуть актуальные значения после возврата из настроек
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
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                return@setOnClickListener
            }
            OverlayService.start(this)
            Toast.makeText(this, "Виджет включён — откройте игру", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            OverlayService.stop(this)
            Toast.makeText(this, "Виджет выключен", Toast.LENGTH_SHORT).show()
        }
    }

    private fun restartIfRunning() {
        // Если виджет уже запущен — мягко перезапустим, чтобы применить настройки
        if (OverlayService.isRunning) OverlayService.start(this)
    }

    private fun refreshPermStatus() {
        val overlay = Settings.canDrawOverlays(this)
        val notif = isNotificationListenerEnabled()
        val phone = ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        findViewById<TextView>(R.id.tvPermStatus)?.text =
            "Поверх приложений: ${if (overlay) "✅" else "❌"}   •   Уведомления: ${if (notif) "✅" else "❌"}   •   Звонки: ${if (phone) "✅" else "❌"}"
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
