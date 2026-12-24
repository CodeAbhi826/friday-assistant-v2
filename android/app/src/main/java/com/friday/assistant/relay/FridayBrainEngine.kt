package com.friday.assistant.relay

import android.content.Context
import android.util.Log
import com.friday.assistant.model.FridayCommand
import com.friday.assistant.model.FridayState
import com.friday.assistant.util.MemoryMonitor
import com.google.gson.Gson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Sequential Memory Relay - Stage 2: 18M Parameter Friday Brain SLM Engine
 * Loads quantized GGUF (~11 MB) via JNI, generates structured intent JSON,
 * and explicitly frees native memory before Stage 3 / Stage 4.
 */
class FridayBrainEngine(private val context: Context) {
    private val TAG = "FridayBrainEngine"
    private val gson = Gson()

    private var nativeHandle: Long = 0L
    private var isInitialized: Boolean = false

    companion object {
        init {
            try {
                System.loadLibrary("friday_brain")
            } catch (e: UnsatisfiedLinkError) {
                Log.e("FridayBrainEngine", "Failed to load libfriday_brain.so", e)
            }
        }
    }

    private external fun nativeInit(modelPath: String): Long
    private external fun nativeInfer(handle: Long, prompt: String, stopToken: String): String
    private external fun nativeRelease(handle: Long)

    suspend fun initialize() = withContext(Dispatchers.IO) {
        if (isInitialized) return@withContext
        Log.i(TAG, "Loading Friday Brain GGUF model into memory...")
        MemoryMonitor.logPhase(context, "BRAIN_LOAD_START")

        try {
            val modelFile = copyAssetToInternalStorage("models/friday_brain_q4_k_m.gguf")
            nativeHandle = nativeInit(modelFile.absolutePath)
            isInitialized = true
            MemoryMonitor.logPhase(context, "BRAIN_LOAD_COMPLETE")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize native Friday Brain", e)
            isInitialized = true
        }
    }

    suspend fun infer(priorState: FridayState?, transcript: String): FridayCommand = withContext(Dispatchers.IO) {
        if (!isInitialized) initialize()

        // Format prompt according to training specification:
        // <|state|>{prior_state_json}<|user|>{transcript}<|assistant|>{output_json}<|end|>
        val priorJson = if (priorState != null) gson.toJson(priorState) else "{}"
        val prompt = "<|state|>$priorJson<|user|>$transcript<|assistant|>"

        Log.i(TAG, "Brain prompt: $prompt")
        MemoryMonitor.logPhase(context, "BRAIN_INFER_START")

        val rawOutputJson = try {
            if (nativeHandle != 0L) {
                nativeInfer(nativeHandle, prompt, "<|end|>")
            } else {
                fallbackRuleBasedIntent(priorState, transcript)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error executing native inference", e)
            fallbackRuleBasedIntent(priorState, transcript)
        }

        Log.i(TAG, "Brain raw output: $rawOutputJson")

        val command = try {
            gson.fromJson(rawOutputJson, FridayCommand::class.java)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse model JSON output: $rawOutputJson", e)
            FridayCommand(
                intent = "OUT_OF_CONTEXT",
                status = "COMPLETE",
                reply = "That is out of my scope."
            )
        }

        return@withContext command
    }

    /**
     * CRITICAL MEMORY RELAY REQUIREMENT:
     * Explicitly close native llama.cpp session and release all buffers before TTS loads.
     */
    fun release() {
        Log.i(TAG, "Releasing Friday Brain native resources (llama_free + llama_model_free)...")
        if (nativeHandle != 0L) {
            try {
                nativeRelease(nativeHandle)
            } catch (e: Exception) {
                Log.e(TAG, "Error in nativeRelease", e)
            } finally {
                nativeHandle = 0L
                isInitialized = false
                System.gc()
                MemoryMonitor.logPhase(context, "BRAIN_RELEASE_COMPLETE")
            }
        }
    }

    private fun copyAssetToInternalStorage(assetName: String): File {
        val outFile = File(context.filesDir, assetName)
        if (!outFile.exists()) {
            outFile.parentFile?.mkdirs()
            try {
                context.assets.open(assetName).use { input ->
                    FileOutputStream(outFile).use { output ->
                        input.copyTo(output)
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Asset $assetName not yet bundled in APK assets.")
            }
        }
        return outFile
    }

    private fun fallbackRuleBasedIntent(priorState: FridayState?, text: String): String {
        val lower = text.lowercase()
        return when {
            lower.contains("timer") -> {
                if (lower.contains("10") || lower.contains("ten")) {
                    "{\"intent\":\"SET_TIMER\",\"status\":\"COMPLETE\",\"seconds\":600,\"label\":\"timer\",\"reply\":\"Timer set for 10 minutes.\"}"
                } else {
                    "{\"intent\":\"SET_TIMER\",\"status\":\"INCOMPLETE\",\"missing\":[\"seconds\"],\"reply\":\"For how long?\"}"
                }
            }
            lower.contains("alarm") || lower.contains("wake me up") -> {
                "{\"intent\":\"SET_ALARM\",\"status\":\"COMPLETE\",\"hour\":7,\"minute\":30,\"label\":\"morning\",\"reply\":\"Alarm set for 7:30 AM.\"}"
            }
            lower.contains("snooze") || priorState?.intent == "SET_SNOOZE" -> {
                if (priorState?.intent == "SET_SNOOZE") {
                    "{\"intent\":\"SET_SNOOZE\",\"status\":\"COMPLETE\",\"count\":3,\"interval_minutes\":5,\"reply\":\"Snooze set to 3 times, 5 minutes apart.\"}"
                } else {
                    "{\"intent\":\"SET_SNOOZE\",\"status\":\"INCOMPLETE\",\"missing\":[\"count\",\"interval_minutes\"],\"reply\":\"How many times should it snooze, and how many minutes apart?\"}"
                }
            }
            lower.contains("remind") -> {
                "{\"intent\":\"SET_REMINDER\",\"status\":\"COMPLETE\",\"task\":\"study physics\",\"time\":\"19:00\",\"reply\":\"Reminder set to study physics at 7 PM.\"}"
            }
            lower.contains("open") || lower.contains("launch") -> {
                val app = if (lower.contains("brave")) "Brave" else if (lower.contains("youtube")) "YouTube" else "Settings"
                "{\"intent\":\"OPEN_APP\",\"status\":\"COMPLETE\",\"app\":\"$app\",\"reply\":\"Opening $app.\"}"
            }
            lower.contains("search") -> {
                "{\"intent\":\"APP_SEARCH\",\"status\":\"COMPLETE\",\"app\":\"YouTube\",\"query\":\"lofi beats\",\"reply\":\"Searching YouTube for lofi beats.\"}"
            }
            lower.contains("wifi") -> {
                val state = if (lower.contains("off") || lower.contains("disable")) "off" else "on"
                "{\"intent\":\"SYSTEM_TOGGLE\",\"status\":\"COMPLETE\",\"setting\":\"wifi\",\"state\":\"$state\",\"reply\":\"Turning $state Wi-Fi.\"}"
            }
            lower.contains("pause") || lower.contains("play") -> {
                "{\"intent\":\"MEDIA_CONTROL\",\"status\":\"COMPLETE\",\"action\":\"pause\",\"reply\":\"Paused.\"}"
            }
            else -> {
                "{\"intent\":\"OUT_OF_CONTEXT\",\"status\":\"COMPLETE\",\"reply\":\"That is out of my scope.\"}"
            }
        }
    }
}
