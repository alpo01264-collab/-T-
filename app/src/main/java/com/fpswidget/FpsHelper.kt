package com.fpswidget

import android.view.Choreographer

/**
 * FPS через Choreographer: считаем кадры за интервал и делим на время.
 *
 * ВАЖНО: это FPS отрисовки экрана (частота кадров системы).
 * Для FPS конкретной игры точнее всего — `dumpsys gfxinfo <пакет>` /
 * Android GPU Inspector, но без root/ADB из приложения игры FPS напрямую
 * не прочитать. Поэтому виджет показывает FPS экрана + подсказку в UI.
 * На устройствах с 90/120 Гц виджет честно покажет 90/120.
 */
class FpsHelper(private val onFps: (Int) -> Unit) {

    private var frames = 0
    private var lastTimeNs = 0L
    private var running = false

    private val callback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            if (lastTimeNs == 0L) lastTimeNs = frameTimeNanos
            frames++
            val elapsedSec = (frameTimeNanos - lastTimeNs) / 1_000_000_000.0
            if (elapsedSec >= 0.5) {
                val fps = (frames / elapsedSec).toInt()
                onFps(fps)
                frames = 0
                lastTimeNs = frameTimeNanos
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun start() {
        if (running) return
        running = true
        frames = 0
        lastTimeNs = 0L
        Choreographer.getInstance().postFrameCallback(callback)
    }

    fun stop() {
        running = false
        Choreographer.getInstance().removeFrameCallback(callback)
    }
}
