package com.fpswidget

import android.content.Context
import android.content.SharedPreferences

/**
 * Все настройки кастомизации виджета.
 * Меняются в MainActivity, читаются в OverlayService.
 */
object WidgetPrefs {
    private const val FILE = "fps_widget_prefs"
    private const val DEFAULT_TODOS = "0|Проверить сеть\n0|Зарядить телефон"

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    // --- Модули виджета ---
    var showFps: Boolean
        get() = prefs(requireCtx()).getBoolean("show_fps", true)
        set(v) = prefs(requireCtx()).edit().putBoolean("show_fps", v).apply()

    var showPing: Boolean
        get() = prefs(requireCtx()).getBoolean("show_ping", true)
        set(v) = prefs(requireCtx()).edit().putBoolean("show_ping", v).apply()

    var showBattery: Boolean
        get() = prefs(requireCtx()).getBoolean("show_battery", true)
        set(v) = prefs(requireCtx()).edit().putBoolean("show_battery", v).apply()

    var showClock: Boolean
        get() = prefs(requireCtx()).getBoolean("show_clock", false)
        set(v) = prefs(requireCtx()).edit().putBoolean("show_clock", v).apply()

    var showCalls: Boolean
        get() = prefs(requireCtx()).getBoolean("show_calls", true)
        set(v) = prefs(requireCtx()).edit().putBoolean("show_calls", v).apply()

    var showMessages: Boolean
        get() = prefs(requireCtx()).getBoolean("show_messages", true)
        set(v) = prefs(requireCtx()).edit().putBoolean("show_messages", v).apply()

    // --- Внешний вид ---
    /** Яркость виджета 0.05..1.0 (screenBrightness окна) */
    var brightness: Float
        get() = prefs(requireCtx()).getFloat("brightness", 0.85f)
        set(v) = prefs(requireCtx()).edit().putFloat("brightness", v.coerceIn(0.05f, 1f)).apply()

    /** Прозрачность фона 0..1 (1 = непрозрачный) */
    var opacity: Float
        get() = prefs(requireCtx()).getFloat("opacity", 0.75f)
        set(v) = prefs(requireCtx()).edit().putFloat("opacity", v.coerceIn(0.1f, 1f)).apply()

    /** Масштаб виджета 0.7..1.5 */
    var scale: Float
        get() = prefs(requireCtx()).getFloat("scale", 1f)
        set(v) = prefs(requireCtx()).edit().putFloat("scale", v.coerceIn(0.7f, 1.5f)).apply()

    /** Пользователь включил виджет — поднимаем его и после перезагрузки */
    var wantRunning: Boolean
        get() = prefs(requireCtx()).getBoolean("want_running", false)
        set(v) = prefs(requireCtx()).edit().putBoolean("want_running", v).apply()

    /** Закрытие/сворачивание по ОДНОМУ нажатию (а не по двум) */
    var closeOnSingleTap: Boolean
        get() = prefs(requireCtx()).getBoolean("close_single_tap", true)
        set(v) = prefs(requireCtx()).edit().putBoolean("close_single_tap", v).apply()

    /** Интервал обновления FPS, мс */
    var fpsIntervalMs: Long
        get() = prefs(requireCtx()).getLong("fps_interval", 500L)
        set(v) = prefs(requireCtx()).edit().putLong("fps_interval", v).apply()

    /** Интервал пинга, мс */
    var pingIntervalMs: Long
        get() = prefs(requireCtx()).getLong("ping_interval", 2000L)
        set(v) = prefs(requireCtx()).edit().putLong("ping_interval", v).apply()

    /** Позиция виджета (сохраняется после перетаскивания) */
    var posX: Int
        get() = prefs(requireCtx()).getInt("pos_x", 40)
        set(v) = prefs(requireCtx()).edit().putInt("pos_x", v).apply()

    var posY: Int
        get() = prefs(requireCtx()).getInt("pos_y", 300)
        set(v) = prefs(requireCtx()).edit().putInt("pos_y", v).apply()

    /** Список дел в виджете: строки вида "1|текст" (1 — отмечено) */
    var todosRaw: String
        get() = prefs(requireCtx()).getString("todos", DEFAULT_TODOS) ?: DEFAULT_TODOS
        set(v) = prefs(requireCtx()).edit().putString("todos", v).apply()

    // --- Пресеты ---
    fun applyPreset(name: String) {
        when (name) {
            "game" -> { // Игровой: FPS + ping + батарея
                showFps = true; showPing = true; showBattery = true
                showClock = false; showCalls = false; showMessages = false
                brightness = 0.9f; opacity = 0.65f; scale = 1f
            }
            "minimal" -> { // Минимальный: только FPS
                showFps = true; showPing = false; showBattery = false
                showClock = false; showCalls = false; showMessages = false
                brightness = 0.7f; opacity = 0.5f; scale = 0.85f
            }
            "full" -> { // Полный: всё включено
                showFps = true; showPing = true; showBattery = true
                showClock = true; showCalls = true; showMessages = true
                brightness = 0.85f; opacity = 0.75f; scale = 1f
            }
        }
    }

    // Application context holder (инициализируется из MainActivity / Service)
    @Volatile private var _appContext: Context? = null
    fun init(ctx: Context) { _appContext = ctx.applicationContext }
    private fun requireCtx(): Context =
        _appContext ?: throw IllegalStateException("WidgetPrefs.init() не вызван")
}
