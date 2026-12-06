package com.fpswidget

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import kotlin.math.abs

/**
 * Батарея: процент + оценка, на сколько примерно хватит.
 *
 * Оценка: ведём историю (время, уровень). Скорость разряда (%/час)
 * = Δуровень / Δвремя. Остаток = уровень / скорость.
 * При зарядке — оценка времени до 100%.
 */
object BatteryHelper {

    data class BatteryInfo(
        val percent: Int,
        val isCharging: Boolean,
        val estimateText: String,   // "≈ 5 ч 20 мин" или "зарядка…"
        val estimateMinutes: Long?  // null если оценить нельзя
    )

    private data class Sample(val timeMs: Long, val percent: Int)

    private val history = ArrayDeque<Sample>()
    private const val MAX_SAMPLES = 60

    fun read(ctx: Context): BatteryInfo {
        val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val percent = if (level >= 0 && scale > 0) (level * 100 / scale) else -1

        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val now = System.currentTimeMillis()
        if (percent >= 0) {
            // Сбрасываем историю при смене направления (начали заряжать)
            val last = history.lastOrNull()
            if (last != null && ((last.percent < percent && !isCharging) || (last.percent > percent && isCharging))) {
                history.clear()
            }
            if (last == null || last.percent != percent || now - last.timeMs > 30_000) {
                history.addLast(Sample(now, percent))
                while (history.size > MAX_SAMPLES) history.removeFirst()
            }
        }

        val minutes = estimateMinutes(isCharging, percent)
        val text = when {
            percent < 0 -> "—"
            isCharging -> if (minutes != null) "до 100%: ≈ ${format(minutes)}" else "зарядка…"
            minutes != null -> "≈ ${format(minutes)}"
            else -> "оценка…"
        }
        return BatteryInfo(percent, isCharging, text, minutes)
    }

    private fun estimateMinutes(isCharging: Boolean, percent: Int): Long? {
        if (history.size < 2 || percent < 0) return null
        val first = history.first()
        val last = history.last()
        val dtHours = (last.timeMs - first.timeMs) / 3_600_000.0
        if (dtHours < 0.02) return null // меньше ~1 минуты наблюдений — рано оценивать
        val dPercent = abs(last.percent - first.percent).toDouble()
        if (dPercent < 1.0) return null // изменение <1% — шум
        val ratePerHour = dPercent / dtHours // % в час
        if (ratePerHour <= 0.01) return null
        val remainingPercent = if (isCharging) (100 - percent) else percent
        return (remainingPercent / ratePerHour * 60).toLong()
    }

    private fun format(totalMinutes: Long): String {
        val h = totalMinutes / 60
        val m = totalMinutes % 60
        return if (h > 0) "$h ч $m мин" else "$m мин"
    }
}
