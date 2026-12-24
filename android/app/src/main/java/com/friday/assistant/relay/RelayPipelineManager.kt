package com.friday.assistant.relay

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.friday.assistant.actions.RootActionExecutor
import com.friday.assistant.core.NativeMemoryPurger
import com.friday.assistant.model.FridayCommand
import com.friday.assistant.model.FridayState
import com.friday.assistant.nlu.AppCatalogIndex
import com.friday.assistant.nlu.DeterministicCommandRouter
import com.friday.assistant.util.ChimePlayer
import com.friday.assistant.util.MemoryMonitor
import com.friday.assistant.util.VadHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Sequential Memory Relay Pipeline Manager
 *
 * Enforces strict <= 200 MB target RAM (300 MB ceiling) through deterministic step-by-step loading:
 * 1. Step 1 (ASR): Load sherpa-onnx Streaming Zipformer INT8 -> Transcribe -> Release
 * 2. Step 2 (Brain): Deterministic Router (0 MB) -> fallback 18M Brain GGUF (~11 MB) -> Release
 * 3. Step 3 (Action): Execute Action via RootActionExecutor / AccessibilityService
 * 4. Step 4 (Feedback): Record JSONL usage/correction log (TTS deferred for v1)
 * 5. Multi-Turn Loop: If status == INCOMPLETE, keep state & record follow-up without wake word.
 */
class RelayPipelineManager(private val context: Context) {
    private val TAG = "RelayPipelineManager"
    private val relayMutex = Mutex()
    private val rootExecutor = RootActionExecutor(context)
    private val appCatalog = AppCatalogIndex(context)
    private val deterministicRouter = DeterministicCommandRouter(appCatalog)

    init {
        NativeMemoryPurger.initAllocatorPolicy()
    }

    // Saved state for multi-turn dialogues
    @Volatile
    private var currentState: FridayState? = null

    suspend fun processAudioPipeline(initialAudioPcm: ShortArray, onComplete: ((FridayCommand) -> Unit)? = null) = withContext(Dispatchers.IO) {
        relayMutex.withLock {
            Log.i(TAG, "=== Starting Sequential Memory Relay Pipeline ===")
            MemoryMonitor.logPhase(context, "PIPELINE_START")

            var currentPcm = initialAudioPcm
            var loopCount = 0
            val maxTurns = 3

            while (loopCount < maxTurns) {
                loopCount++
                Log.i(TAG, "--- Relay Turn $loopCount (Current State: $currentState) ---")

                // =========================================================================
                // STAGE 1: Automatic Speech Recognition (sherpa-onnx Zipformer 20M INT8)
                // =========================================================================
                val transcript: String
                run {
                    val asrEngine = SherpaAsrEngine(context)
                    try {
                        asrEngine.initialize(numThreads = 2)
                        transcript = asrEngine.transcribe(currentPcm)
                    } finally {
                        asrEngine.release()
                        NativeMemoryPurger.purgeAll()
                    }
                }

                Log.i(TAG, "Stage 1 ASR Completed. Transcript: \"$transcript\"")
                MemoryMonitor.logPhase(context, "AFTER_STAGE_1_ASR_RELEASED")

                if (transcript.isBlank()) {
                    Log.w(TAG, "Empty transcript — skipping Brain inference to prevent hallucination.")
                    val emptyCmd = FridayCommand(
                        intent = "OUT_OF_CONTEXT",
                        status = "COMPLETE",
                        reply = "Didn't catch that — try speaking a bit closer."
                    )
                    currentState = null
                    onComplete?.invoke(emptyCmd)
                    break
                }

                // =========================================================================
                // STAGE 2: Tier 1 Deterministic Router -> Stage 2 18M Brain Fallback
                // =========================================================================
                val normalizedTranscript = transcript.trim().lowercase()
                val deterministicMatch = deterministicRouter.route(normalizedTranscript, currentState)
                val command: FridayCommand = if (deterministicMatch != null) {
                    Log.i(TAG, "Tier 1 Deterministic Router matched: intent=${deterministicMatch.intent}")
                    deterministicMatch
                } else {
                    val brainEngine = FridayBrainEngine(context)
                    try {
                        brainEngine.initialize()
                        brainEngine.infer(currentState, normalizedTranscript)
                    } finally {
                        brainEngine.release() // FORCE llama_free & llama_model_free
                        NativeMemoryPurger.purgeAll()
                    }
                }

                Log.i(TAG, "Stage 2 NLU Completed. Intent: ${command.intent}, Status: ${command.status}")
                MemoryMonitor.logPhase(context, "AFTER_STAGE_2_BRAIN_RELEASED")

                // Record turn in Zero-RAM FeedbackLogger (auto-logs OUT_OF_CONTEXT or invalid JSON)
                com.friday.assistant.feedback.FeedbackLogger.recordTurn(
                    audioPcm = currentPcm,
                    transcript = transcript,
                    stateJson = currentState?.let { com.google.gson.Gson().toJson(it) } ?: "{}",
                    command = command
                )

                // =========================================================================
                // STAGE 3: Action Execution & Verification (Root su -c / Intents / APIs)
                // =========================================================================
                val actionResult = rootExecutor.executeAndVerify(command)
                MemoryMonitor.logPhase(context, "AFTER_STAGE_3_ACTION_COMPLETED")

                val replyText = if (command.status == "INCOMPLETE" || command.intent == "OUT_OF_CONTEXT") {
                    command.reply ?: "Done."
                } else {
                    actionResult.spokenFeedback.ifBlank { command.reply ?: "Done." }
                }

                // =========================================================================
                // STAGE 4: TTS deferred for v1 (saves ~25-50 MB disk & RAM on Galaxy A20)
                // =========================================================================
                Log.i(TAG, "Stage 4 reply (visual/log only): \"$replyText\"")
                ChimePlayer.playActivationChime()
                MemoryMonitor.logPhase(context, "AFTER_STAGE_4_NO_TTS")

                // =========================================================================
                // MULTI-TURN RESOLUTION
                // =========================================================================
                if (command.status == "INCOMPLETE") {
                    Log.i(TAG, "Command status is INCOMPLETE. Storing dialog state and opening follow-up microphone...")
                    currentState = FridayState(
                        intent = command.intent,
                        missing = command.missing,
                        task = command.task,
                        app = command.app,
                        label = command.label
                    )

                    // Skip wake word, immediately capture next 5 seconds of audio
                    val followUpPcm = captureFollowUpSpeech(maxDurationMs = 5000L)
                    if (followUpPcm != null && followUpPcm.isNotEmpty()) {
                        currentPcm = followUpPcm
                        continue // Loop next turn
                    } else {
                        Log.i(TAG, "Follow-up speech capture timed out. Clearing state.")
                        currentState = null
                        break
                    }
                } else {
                    // Status == COMPLETE (or OUT_OF_CONTEXT): Clear multi-turn state
                    currentState = null
                    onComplete?.invoke(command)
                    break
                }
            }

            MemoryMonitor.logPhase(context, "PIPELINE_FINISHED_IDLE")
            Log.i(TAG, "=== Sequential Memory Relay Pipeline Finished ===")
        }
    }

    /**
     * Directly processes text (e.g. for manual text testing in MainActivity)
     */
    suspend fun processTextDirect(text: String): FridayCommand = withContext(Dispatchers.IO) {
        relayMutex.withLock {
            val deterministicMatch = deterministicRouter.route(text, currentState)
            val command = if (deterministicMatch != null) {
                deterministicMatch
            } else {
                val brainEngine = FridayBrainEngine(context)
                try {
                    brainEngine.initialize()
                    brainEngine.infer(currentState, text)
                } finally {
                    brainEngine.release()
                    NativeMemoryPurger.purgeAll()
                }
            }

            // Record turn for manual text tests
            com.friday.assistant.feedback.FeedbackLogger.recordTurn(
                audioPcm = null,
                transcript = text,
                stateJson = currentState?.let { com.google.gson.Gson().toJson(it) } ?: "{}",
                command = command
            )

            val actionResult = rootExecutor.executeAndVerify(command)
            val replyText = if (command.status == "INCOMPLETE" || command.intent == "OUT_OF_CONTEXT") {
                command.reply ?: "Done."
            } else {
                actionResult.spokenFeedback.ifBlank { command.reply ?: "Done." }
            }

            // TTS deferred for v1 — return reply text to UI & JSONL log
            Log.i(TAG, "Direct text reply: \"$replyText\"")

            if (command.status == "COMPLETE") {
                currentState = null
            } else {
                currentState = FridayState(intent = command.intent, missing = command.missing)
            }
            return@withLock command
        }
    }

    /**
     * Reopens AudioRecord for 5 seconds without requiring wake word for multi-turn answers.
     */
    private fun captureFollowUpSpeech(maxDurationMs: Long): ShortArray? {
        val sampleRate = 16000
        val bufferSize = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )

        var audioRecord: AudioRecord? = null
        return try {
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize * 2
            )

            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                return null
            }

            audioRecord.startRecording()
            val vad = VadHelper(silenceTimeoutMs = 1200L, maxSpeechDurationMs = maxDurationMs)
            val audioBuffer = mutableListOf<Short>()
            val chunk = ShortArray(640)
            val startTime = System.currentTimeMillis()

            while (System.currentTimeMillis() - startTime < maxDurationMs) {
                val read = audioRecord.read(chunk, 0, chunk.size)
                if (read > 0) {
                    for (i in 0 until read) audioBuffer.add(chunk[i])
                    val vadResult = vad.processFrame(chunk, read)
                    if (vadResult == VadHelper.VadResult.COMPLETED_SILENCE ||
                        vadResult == VadHelper.VadResult.COMPLETED_MAX_DURATION) {
                        break
                    }
                }
            }

            audioRecord.stop()
            audioBuffer.toShortArray()
        } catch (e: Exception) {
            Log.e(TAG, "Error in captureFollowUpSpeech", e)
            null
        } finally {
            audioRecord?.release()
        }
    }
}
