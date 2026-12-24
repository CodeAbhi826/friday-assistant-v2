package com.friday.assistant.core

import android.util.Log

/**
 * JNI bridge for native heap allocator tuning, explicit memory purging,
 * and file page-cache eviction between Sequential Memory Relay stages.
 */
object NativeMemoryPurger {
    private const val TAG = "NativeMemoryPurger"

    init {
        try {
            System.loadLibrary("friday_brain")
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "Failed to load libfriday_brain.so", e)
        }
    }

    @JvmStatic
    external fun initAllocatorPolicy()

    @JvmStatic
    external fun purgeAll()

    @JvmStatic
    external fun dropFilePageCache(path: String)
}
