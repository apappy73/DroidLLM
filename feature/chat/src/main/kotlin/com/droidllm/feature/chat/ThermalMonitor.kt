package com.droidllm.feature.chat

import com.droidllm.core.model.ThermalPressure
import kotlinx.coroutines.flow.StateFlow

/**
 * Reports the device's thermal and battery condition so the chat can hold back when the SoC is hot or
 * the battery is low (`docs/08-improvement-plan.md` §4.3 C3). The Android-backed implementation lives
 * in `:app`, keeping this feature free of framework types.
 */
interface ThermalMonitor {
    /** The current condition; the value changes as thermal status and battery state change. */
    val pressure: StateFlow<ThermalPressure>
}
