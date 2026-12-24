package com.friday.assistant.feedback

import android.content.Context
import android.os.Environment
import android.util.Log
import com.friday.assistant.model.FridayCommand
import com.google.gson.JsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Zero-RAM Dual Feedback Logger
 * Writes directly to /sdcard/Download/friday_feedback/ without holding persistent objects in memory:
 * 1. brain_corrections.jsonl: logs state, transcript, predicted_json, and corrected_json.
 * 2. asr_clips/clip_XXX.wav + asr_metadata.csv: logs 16kHz mono audio clips and transcript corrections for Moonshine accent fine-tuning.
 */
object FeedbackLogger {
    private const val TAG = "FeedbackLogger"

    // Transient references to the last turn (cleared immediately upon logging to ensure 0 MB leak)
    @Volatile
    var lastTurnAudioPcm: ShortArray? = null
    @Volatile
    var lastTurnTranscript: String? = null
    @Volatile
    var lastTurnStateJson: String? = null
    @Volatile
    var lastTurnCommand: FridayCommand? = null

    private fun getFeedbackDir(context: Context): File {
        val publicDownloads = File("/sdcard/Download/friday_feedback")
        if (publicDownloads.exists() || publicDownloads.mkdirs()) {
            return publicDownloads
        }
        val fallback = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "friday_feedback")
        if (fallback.exists() || fallback.mkdirs()) {
            return fallback
        }
        val appSpecific = File(context.getExternalFilesDir(null), "friday_feedback")
        appSpecific.mkdirs()
        return appSpecific
    }

    /**
     * Records turn context in transient memory so the user can fix it if desired.
     */
    fun recordTurn(audioPcm: ShortArray?, transcript: String, stateJson: String, command: FridayCommand) {
        lastTurnAudioPcm = audioPcm?.clone()
        lastTurnTranscript = transcript
        lastTurnStateJson = stateJson
        lastTurnCommand = command

        // Auto-log if Brain output is OUT_OF_CONTEXT or invalid
        if (command.intent == "OUT_OF_CONTEXT") {
            logBrainCorrection(
                stateJson = stateJson,
                transcript = transcript,
                predictedJson = "{\"intent\":\"OUT_OF_CONTEXT\",\"status\":\"COMPLETE\",\"reply\":\"${command.reply}\"}",
                correctedJson = ""
            )
        }
    }

    /**
     * Appends a record to brain_corrections.jsonl without persistent memory allocation.
     */
    fun logBrainCorrection(
        stateJson: String,
        transcript: String,
        predictedJson: String,
        correctedJson: String,
        context: Context? = null
    ) {
        try {
            var dir = File("/sdcard/Download/friday_feedback")
            if ((!dir.exists() && !dir.mkdirs()) || !dir.canWrite()) {
                dir = if (context != null) {
                    File(context.filesDir, "friday_feedback").apply { mkdirs() }
                } else {
                    File("/data/data/com.friday.assistant.debug/files/friday_feedback").apply { mkdirs() }
                }
            }
            val file = File(dir, "brain_corrections.jsonl")

            val obj = JsonObject().apply {
                addProperty("state", if (stateJson.isBlank()) "{}" else stateJson)
                addProperty("transcript", transcript)
                addProperty("predicted_json", predictedJson)
                addProperty("corrected_json", correctedJson)
                addProperty("timestamp", System.currentTimeMillis())
            }

            FileOutputStream(file, true).bufferedWriter().use { writer ->
                writer.write(obj.toString())
                writer.newLine()
                writer.flush()
            }
            Log.i(TAG, "Logged brain correction to ${file.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to log brain correction", e)
        }
    }

    /**
     * Saves the last turn's 16kHz audio clip as a WAV file, appends metadata to asr_metadata.csv,
     * and logs the corrected brain JSON to brain_corrections.jsonl.
     * Clears all transient memory afterwards.
     */
    suspend fun saveCorrection(
        context: Context,
        correctedTranscript: String,
        correctedJson: String
    ): Boolean = withContext(Dispatchers.IO) {
        val pcm = lastTurnAudioPcm
        val origTranscript = lastTurnTranscript ?: ""
        val stateJson = lastTurnStateJson ?: "{}"
        val cmd = lastTurnCommand

        try {
            val baseDir = getFeedbackDir(context)
            val asrClipsDir = File(baseDir, "asr_clips").apply { mkdirs() }
            val timestamp = System.currentTimeMillis()
            val clipName = "clip_${timestamp}.wav"
            val wavFile = File(asrClipsDir, clipName)

            // 1. Write 16kHz mono WAV file if PCM audio is available
            if (pcm != null && pcm.isNotEmpty()) {
                writeWavFile(wavFile, pcm, 16000)
                Log.i(TAG, "Saved ASR audio clip: ${wavFile.absolutePath} (${wavFile.length()} bytes)")

                // 2. Append to asr_metadata.csv: clip_name,corrected_transcript
                val metaFile = File(baseDir, "asr_metadata.csv")
                val isNew = !metaFile.exists() || metaFile.length() == 0L
                FileOutputStream(metaFile, true).bufferedWriter().use { writer ->
                    if (isNew) {
                        writer.write("clip_path,transcript")
                        writer.newLine()
                    }
                    val safeTranscript = correctedTranscript.replace("\"", "\"\"")
                    writer.write("${clipName},\"${safeTranscript}\"")
                    writer.newLine()
                    writer.flush()
                }
                Log.i(TAG, "Appended to ${metaFile.absolutePath}")
            }

            // 3. Append to brain_corrections.jsonl
            val predictedJson = if (cmd != null) {
                "{\"intent\":\"${cmd.intent}\",\"status\":\"${cmd.status}\",\"reply\":\"${cmd.reply}\"}"
            } else "{}"

            logBrainCorrection(
                stateJson = stateJson,
                transcript = if (correctedTranscript.isNotBlank()) correctedTranscript else origTranscript,
                predictedJson = predictedJson,
                correctedJson = correctedJson
            )

            // 4. Zero persistent RAM: Clear transient references immediately
            clearTransient()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error saving feedback correction", e)
            clearTransient()
            false
        }
    }

    fun clearTransient() {
        lastTurnAudioPcm = null
        lastTurnTranscript = null
        lastTurnStateJson = null
        lastTurnCommand = null
    }

    /**
     * Converts raw 16-bit PCM ShortArray to standard 16kHz mono RIFF/WAV format.
     */
    private fun writeWavFile(file: File, pcm: ShortArray, sampleRate: Int) {
        val numChannels = 1
        val bitsPerSample = 16
        val byteRate = sampleRate * numChannels * bitsPerSample / 8
        val blockAlign = numChannels * bitsPerSample / 8
        val dataSize = pcm.size * 2
        val chunkSize = 36 + dataSize

        FileOutputStream(file).use { out ->
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray())
                putInt(chunkSize)
                put("WAVE".toByteArray())
                put("fmt ".toByteArray())
                putInt(16) // Subchunk1Size for PCM
                putShort(1) // AudioFormat 1 = PCM
                putShort(numChannels.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort(blockAlign.toShort())
                putShort(bitsPerSample.toShort())
                put("data".toByteArray())
                putInt(dataSize)
            }
            out.write(header.array())

            // Write PCM data
            val dataBuffer = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (s in pcm) {
                dataBuffer.putShort(s)
            }
            out.write(dataBuffer.array())
            out.flush()
        }
    }
}
