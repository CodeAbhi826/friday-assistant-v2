package com.friday.assistant.relay

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/**
 * Open-vocabulary Keyword Spotting (wake word) via sherpa-onnx Zipformer 3.3M INT8.
 * Configurable at runtime via keywords.txt (e.g. "HEY FRIDAY", "HEY JARVIS") with zero retraining.
 * Uses numThreads = 1 for ultra-low idle RAM/CPU on Galaxy A20.
 */
class SherpaKwsEngine(private val context: Context) {
    private val tag = "SherpaKwsEngine"
    private var spotter: KeywordSpotter? = null
    private var stream: OnlineStream? = null

    fun resolveModelDir(): File {
        val externalDir = File(context.getExternalFilesDir(null), "models/sherpa/kws")
        if (externalDir.exists() && File(externalDir, "tokens.txt").exists()) {
            return externalDir
        }
        return File(context.filesDir, "models/sherpa/kws")
    }

    private fun pickFile(dir: File, prefix: String): String {
        val int8 = File(dir, "$prefix.int8.onnx")
        if (int8.exists()) return int8.absolutePath
        return File(dir, "$prefix.onnx").absolutePath
    }

    fun initialize(keywordsThreshold: Float = 0.35f, keywordsScore: Float = 1.5f) {
        if (spotter != null) return
        val dir = resolveModelDir()
        require(dir.exists()) { "Missing sherpa-onnx KWS models at ${dir.absolutePath}" }

        val keywordsFile = File(dir, "keywords.txt")
        require(keywordsFile.exists()) { "Missing keywords.txt at ${keywordsFile.absolutePath}" }

        val modelConfig = OnlineModelConfig(
            transducer = OnlineTransducerModelConfig(
                encoder = pickFile(dir, "encoder"),
                decoder = pickFile(dir, "decoder"),
                joiner = pickFile(dir, "joiner"),
            ),
            tokens = File(dir, "tokens.txt").absolutePath,
            numThreads = 1,
            provider = "cpu",
            debug = false,
            modelType = "", // auto-detect zipformer/zipformer2 from ONNX metadata
        )
        val config = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = modelConfig,
            keywordsFile = keywordsFile.absolutePath,
            keywordsScore = keywordsScore,
            keywordsThreshold = keywordsThreshold,
            maxActivePaths = 4,
            numTrailingBlanks = 1,
        )
        spotter = KeywordSpotter(assetManager = null, config = config)
        stream = spotter?.createStream()
        Log.i(tag, "Initialized sherpa-onnx KWS (Zipformer 3.3M INT8) from ${dir.absolutePath}")
    }

    /**
     * Feeds a 16 kHz mono PCM16 chunk and returns the matched keyword string (or null).
     */
    fun acceptChunk(pcm16: ShortArray, count: Int = pcm16.size): String? {
        val kws = spotter ?: return null
        val s = stream ?: return null
        if (count <= 0) return null

        val samples = FloatArray(count) { i -> pcm16[i] / 32768.0f }
        s.acceptWaveform(samples, sampleRate = 16000)
        while (kws.isReady(s)) {
            kws.decode(s)
            val result = kws.getResult(s)
            if (result.keyword.isNotBlank()) {
                Log.i(tag, "Wake word detected: ${result.keyword}")
                kws.reset(s)
                return result.keyword
            }
        }
        return null
    }

    fun release() {
        try {
            stream?.release()
            spotter?.release()
        } catch (e: Exception) {
            Log.w(tag, "Error releasing KeywordSpotter", e)
        } finally {
            stream = null
            spotter = null
        }
    }
}
