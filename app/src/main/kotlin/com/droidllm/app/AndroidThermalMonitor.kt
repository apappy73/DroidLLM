package com.droidllm.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import com.droidllm.core.model.ThermalPressure
import com.droidllm.core.model.ThermalState
import com.droidllm.feature.chat.ThermalMonitor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Reads the device's thermal status and battery condition from the framework
 * (`docs/08-improvement-plan.md` §4.3 C3).
 *
 * A thermal-status listener handles the SoC heat; a sticky `ACTION_BATTERY_CHANGED` receiver keeps the
 * level-and-charging flags current. Both are app-lifetime, matching the container that owns this.
 */
internal class AndroidThermalMonitor(context: Context) : ThermalMonitor {

    private val appContext = context.applicationContext
    private val power = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager

    // Seeded neutrally; the sticky battery broadcast below fills the real values on registration.
    private val _pressure = MutableStateFlow(ThermalPressure(state = ThermalState.NONE))
    override val pressure: StateFlow<ThermalPressure> = _pressure.asStateFlow()

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val low = level >= 0 && scale > 0 && level * 100 / scale <= LOW_BATTERY_PERCENT
            _pressure.value = _pressure.value.copy(batteryLow = low, charging = charging)
        }
    }

    init {
        runCatching {
            power.addThermalStatusListener { status ->
                _pressure.value = _pressure.value.copy(state = status.toThermalState())
            }
        }
        runCatching {
            appContext.registerReceiver(
                batteryReceiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                Context.RECEIVER_NOT_EXPORTED,
            )
        }
    }

    private companion object {
        /** Level at or below which an unplugged device counts as power-strapped. */
        const val LOW_BATTERY_PERCENT = 20
    }
}

/** Maps `PowerManager`'s thermal-status codes onto the app's [ThermalState]. */
private fun Int.toThermalState(): ThermalState = when (this) {
    PowerManager.THERMAL_STATUS_NONE -> ThermalState.NONE
    PowerManager.THERMAL_STATUS_LIGHT -> ThermalState.LIGHT
    PowerManager.THERMAL_STATUS_MODERATE -> ThermalState.MODERATE
    PowerManager.THERMAL_STATUS_SEVERE -> ThermalState.SEVERE
    PowerManager.THERMAL_STATUS_CRITICAL -> ThermalState.CRITICAL
    PowerManager.THERMAL_STATUS_EMERGENCY -> ThermalState.EMERGENCY
    PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalState.SHUTDOWN
    else -> ThermalState.UNKNOWN
}
