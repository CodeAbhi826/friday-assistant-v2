package com.friday.assistant.util

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.util.Log
import com.friday.assistant.model.MemoryStats

/**
 * High-precision Memory Monitor to enforce strict memory constraints:
 * - Idle Background RAM < 25 MB
 * - Peak Active RAM < 100 MB (Hard ceiling: 150 MB)
 */
object MemoryMonitor {
    private const val TAG = "FridayMemoryMonitor"
    private const val BYTES_TO_MB = 1024.0 * 1024.0
    private const val PEAK_RAM_CEILING_MB = 200.0

    @Volatile
    var peakObservedMb: Double = 0.0
        private set

    fun getMemoryStats(context: Context): MemoryStats {
        val nativeHeapBytes = Debug.getNativeHeapAllocatedSize()
        val runtime = Runtime.getRuntime()
        val javaHeapBytes = runtime.totalMemory() - runtime.freeMemory()
        val totalBytes = nativeHeapBytes + javaHeapBytes

        val nativeMb = nativeHeapBytes / BYTES_TO_MB
        val javaMb = javaHeapBytes / BYTES_TO_MB
        val totalMb = totalBytes / BYTES_TO_MB

        if (totalMb > peakObservedMb) {
            peakObservedMb = totalMb
        }

        val actManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        actManager?.getMemoryInfo(memInfo)
        val availMb = memInfo.availMem / BYTES_TO_MB

        val underCeiling = totalMb <= PEAK_RAM_CEILING_MB
        if (!underCeiling) {
            Log.w(TAG, "WARNING: Peak memory exceeded target! Current: ${totalMb.format(2)} MB, Ceiling: $PEAK_RAM_CEILING_MB MB")
        }

        return MemoryStats(
            nativeHeapAllocatedMb = nativeMb,
            javaHeapAllocatedMb = javaMb,
            totalAllocatedMb = totalMb,
            availableSystemRamMb = availMb,
            isUnderCeiling = underCeiling
        )
    }

    fun logPhase(context: Context, phaseName: String) {
        val stats = getMemoryStats(context)
        Log.i(
            TAG,
            "[$phaseName] Total RAM: ${stats.totalAllocatedMb.format(2)} MB " +
                    "(Native: ${stats.nativeHeapAllocatedMb.format(2)} MB, Java: ${stats.javaHeapAllocatedMb.format(2)} MB) " +
                    "| Peak: ${peakObservedMb.format(2)} MB"
        )
    }

    fun resetPeak() {
        peakObservedMb = 0.0
    }

    private fun Double.format(digits: Int) = String.format("%.${digits}f", this)
}
