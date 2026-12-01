package com.droidllm.app

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Debug
import com.droidllm.core.model.DeviceProfile

/**
 * Reads the device facts the router needs (`docs/02-router.md` §1) from the framework.
 *
 * [DeviceProfile.availableRamBytes] is the budget the memory estimator is checked against. llama.cpp
 * allocates natively, so the ART heap class is informational; instead the free system memory has the
 * app's own resident footprint subtracted, since both compete for the same device RAM.
 *
 * The acceleration flags (the capability ladder of `docs/08-improvement-plan.md` §2 A3) come from the
 * framework, not from this build's compile flags.
 */
internal object AndroidDeviceProfile {

    fun read(context: Context): DeviceProfile {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also(activityManager::getMemoryInfo)
        return DeviceProfile(
            totalRamBytes = memory.totalMem,
            availableRamBytes = (memory.availMem - processFootprintBytes()).coerceAtLeast(0L),
            memoryClassMb = activityManager.memoryClass,
            hasVulkan = hasVulkan(context),
            hexagonVersion = hexagonVersion(),
            abi = Build.SUPPORTED_ABIS.firstOrNull(),
        )
    }

    private fun processFootprintBytes(): Long = runCatching {
        val info = Debug.MemoryInfo()
        Debug.getMemoryInfo(info)
        info.totalPss.toLong() * 1024
    }.getOrDefault(0L)

    private fun hasVulkan(context: Context): Boolean = runCatching {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION)
    }.getOrDefault(false)

    /**
     * There is no public API for the Hexagon/HTP version and the NPU tier (Tier 3) is not built yet,
     * so this stays unknown; the runtime screen keeps "NPU" unavailable until it can be detected.
     */
    private fun hexagonVersion(): Int? = null
}
