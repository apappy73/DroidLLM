package com.droidllm.core.model

/**
 * How hot the device is, mirroring Android's thermal-status ladder
 * (`docs/08-improvement-plan.md` §4.3 C3).
 */
enum class ThermalState {
    UNKNOWN,
    NONE,
    LIGHT,
    MODERATE,
    SEVERE,
    CRITICAL,
    EMERGENCY,
    SHUTDOWN,
    ;

    /** Whether heat at this level warrants holding the CPU back. */
    val throttled: Boolean
        get() = this == SEVERE || this == CRITICAL || this == EMERGENCY || this == SHUTDOWN
}

/**
 * The device's current thermal and power condition (`docs/08-improvement-plan.md` §4.3 C3).
 *
 * The app holds decode threads back when [throttled]: either the SoC is running [state]-hot, or the
 * battery is low while the device is running on it ([batteryLow] and not [charging]).
 */
data class ThermalPressure(
    val state: ThermalState = ThermalState.UNKNOWN,
    val batteryLow: Boolean = false,
    val charging: Boolean = false,
) {
    /** Whether the app should reduce load: serious heat, or a low battery off the charger. */
    val throttled: Boolean
        get() = state.throttled || (batteryLow && !charging)
}
