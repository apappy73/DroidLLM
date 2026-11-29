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
}
