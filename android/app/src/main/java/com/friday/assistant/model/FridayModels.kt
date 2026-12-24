package com.friday.assistant.model

import com.google.gson.annotations.SerializedName

/**
 * Strict single-line minified JSON schema data class for Friday SLM Brain.
 */
data class FridayCommand(
    @SerializedName("intent")
    val intent: String,

    @SerializedName("status")
    val status: String, // "COMPLETE" or "INCOMPLETE"

    @SerializedName("seconds")
    val seconds: Long? = null,

    @SerializedName("hour")
    val hour: Int? = null,

    @SerializedName("minute")
    val minute: Int? = null,

    @SerializedName("label")
    val label: String? = null,

    @SerializedName("count")
    val count: Int? = null,

    @SerializedName("interval_minutes")
    val intervalMinutes: Int? = null,

    @SerializedName("task")
    val task: String? = null,

    @SerializedName("time")
    val time: String? = null,

    @SerializedName("app")
    val app: String? = null,

    @SerializedName("query")
    val query: String? = null,

    @SerializedName("setting")
    val setting: String? = null,

    @SerializedName("state")
    val state: String? = null,

    @SerializedName("action")
    val action: String? = null,

    @SerializedName("missing")
    val missing: List<String>? = null,

    @SerializedName("reply")
    val reply: String? = null
)

/**
 * Prior conversation state for multi-turn clarification dialogs.
 */
data class FridayState(
    @SerializedName("intent")
    val intent: String? = null,

    @SerializedName("missing")
    val missing: List<String>? = null,

    @SerializedName("task")
    val task: String? = null,

    @SerializedName("app")
    val app: String? = null,

    @SerializedName("label")
    val label: String? = null
)

/**
 * Memory telemetry metrics.
 */
data class MemoryStats(
    val nativeHeapAllocatedMb: Double,
    val javaHeapAllocatedMb: Double,
    val totalAllocatedMb: Double,
    val availableSystemRamMb: Double,
    val isUnderCeiling: Boolean // Must be <100 MB peak
)
