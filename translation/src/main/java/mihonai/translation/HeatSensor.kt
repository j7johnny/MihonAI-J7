package mihonai.translation

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.getSystemService

/**
 * 整話翻譯該不該因為電量停下來：沒插電，而且電量低於 [minimum]（0 是不看電量）。
 * 插著電就不停：電量只會往上。讀不到電量也不停；讀不到有沒有插電當成沒插。
 */
fun batteryTooLow(level: Int?, charging: Boolean?, minimum: Int): Boolean =
    minimum > 0 && charging != true && level != null && level < minimum

/** 讀手機現在有多熱、還有多少電：電池溫度、電量和系統的溫度狀態。讀不到的項目留空，不會丟例外。 */
class HeatSensor(private val context: Context) {

    private fun battery(): Intent? = try {
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    } catch (_: RuntimeException) {
        null
    }

    /** 電池溫度（攝氏）。 */
    fun batteryC(): Float? {
        val tenths = battery()?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        return if (tenths > 0) tenths / 10f else null
    }

    /** 是不是插著電：邊充電電池本來就比較熱，看溫度時要知道。 */
    fun charging(): Boolean? {
        val plugged = battery()?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1
        return if (plugged >= 0) plugged != 0 else null
    }

    /** 電量，0 到 100。 */
    fun level(): Int? {
        val battery = battery() ?: return null
        val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level >= 0 && scale > 0) level * 100 / scale else null
    }

    /** 整話翻譯現在該不該因為電量停下來（見 [batteryTooLow]）。 */
    fun tooLow(minimum: Int) = batteryTooLow(level(), charging(), minimum)

    /** 發熱指數問得太頻繁時系統不給，所以只要電池溫度的地方用 [batteryC]。 */
    fun read(): HeatReading {
        val power = context.getSystemService<PowerManager>()
        val status = try {
            if (power != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) power.currentThermalStatus else 0
        } catch (_: RuntimeException) {
            0
        }
        val headroom = try {
            // 不給的時候回 NaN
            if (power != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) power.getThermalHeadroom(0) else null
        } catch (_: RuntimeException) {
            null
        }
        return HeatReading(batteryC(), status, headroom?.takeIf { it > 0 })
    }
}
