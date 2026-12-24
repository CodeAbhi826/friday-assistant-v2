package com.friday.assistant.relay

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.FeatureConfig
import java.io.File

/**
 * Offline Streaming Zipformer INT8 ASR via sherpa-onnx.
 * Replaces broken Moonshine Tiny INT8 encoder-decoder.
 *
 * Uses strict sequential lifecycle: initialize() -> transcribe(pcm16) -> release()
 * Tuned for Samsung Galaxy A20 (Exynos 7884, 3 GB RAM): numThreads = 2, greedy_search.
 */
class SherpaAsrEngine(private val context: Context) {
    private val tag = "SherpaAsrEngine"
    private var recognizer: OnlineRecognizer? = null

    fun resolveModelDir(): File {
        val externalDir = File(context.getExternalFilesDir(null), "models/sherpa/stt")
        if (externalDir.exists() && File(externalDir, "tokens.txt").exists()) {
            return externalDir
        }
        return File(context.filesDir, "models/sherpa/stt")
    }

    private fun pickFile(dir: File, prefix: String): String {
        val int8 = File(dir, "$prefix.int8.onnx")
        if (int8.exists()) return int8.absolutePath
        return File(dir, "$prefix.onnx").absolutePath
    }

    fun initialize(numThreads: Int = 2) {
        if (recognizer != null) return
        val dir = resolveModelDir()
        require(dir.exists()) { "Missing sherpa-onnx STT models at ${dir.absolutePath}" }

        val transducer = OnlineTransducerModelConfig(
            encoder = pickFile(dir, "encoder"),
            decoder = pickFile(dir, "decoder"),
            joiner = pickFile(dir, "joiner"),
        )
        val modelConfig = OnlineModelConfig(
            transducer = transducer,
            tokens = File(dir, "tokens.txt").absolutePath,
            numThreads = numThreads,
            provider = "cpu",
            debug = false,
            modelType = "", // auto-detect zipformer/zipformer2 from ONNX metadata
        )
        val config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = modelConfig,
            enableEndpoint = true,
            decodingMethod = "greedy_search",
        )
        recognizer = OnlineRecognizer(assetManager = null, config = config)
        Log.i(tag, "Initialized Streaming Zipformer INT8 from ${dir.absolutePath} (threads=$numThreads)")
    }

    fun transcribe(pcm16: ShortArray): String {
        val rec = recognizer ?: throw IllegalStateException("SherpaAsrEngine not initialized")
        if (pcm16.isEmpty()) return ""

        val durationMs = (pcm16.size * 1000L) / 16000L
        var peakAbs = 0
        for (s in pcm16) {
            val a = kotlin.math.abs(s.toInt())
            if (a > peakAbs) peakAbs = a
        }
        Log.i(tag, "Transcribing ${pcm16.size} samples (${durationMs} ms), peakAbs=$peakAbs")

        val samples = FloatArray(pcm16.size) { i -> pcm16[i] / 32768.0f }
        val stream = rec.createStream()
        return try {
            // Feed in ~200 ms chunks for streaming encoder parity
            val chunkSize = 3200
            var offset = 0
            while (offset < samples.size) {
                val end = minOf(offset + chunkSize, samples.size)
                stream.acceptWaveform(samples.copyOfRange(offset, end), sampleRate = 16000)
                while (rec.isReady(stream)) {
                    rec.decode(stream)
                }
                offset = end
            }
            // Flush tail with 0.4s silence so final token commits cleanly
            stream.acceptWaveform(FloatArray(6400), sampleRate = 16000)
            stream.inputFinished()
            while (rec.isReady(stream)) {
                rec.decode(stream)
            }
            val result = rec.getResult(stream).text.trim()
            Log.i(tag, "Transcript: \"$result\"")
            result
        } finally {
            stream.release()
        }
    }

    fun release() {
        try {
            recognizer?.release()
        } catch (e: Exception) {
            Log.w(tag, "Error releasing OnlineRecognizer", e)
        } finally {
            recognizer = null
        }
    }
}
