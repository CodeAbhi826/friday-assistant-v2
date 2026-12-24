package com.friday.assistant.util

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Adaptive Voice Activity Detection (VAD) for 16 kHz mono PCM16.
 * Fixes Galaxy A20 quiet-mic dropouts (old hardcoded 1200 RMS missed normal speech)
 * and noisy-room hangs by calibrating the ambient noise floor on the first ~280 ms.
 */
class VadHelper(
    private val minSpeechThreshold: Double = 260.0,
    private val maxSpeechThreshold: Double = 1400.0,
    private val noiseMultiplier: Double = 2.8,
    private val silenceTimeoutMs: Long = 950L,
    private val maxSpeechDurationMs: Long = 7000L,
) {
    private var speechDetected: Boolean = false
    private var speechStartTime: Long = 0L
    private var lastSpeechTime: Long = 0L
    private var noiseFloor: Double = 120.0
    private var calibFrames: Int = 0
    private var calibSum: Double = 0.0

    fun reset() {
        speechDetected = false
        speechStartTime = 0L
        lastSpeechTime = 0L
        noiseFloor = 120.0
        calibFrames = 0
        calibSum = 0.0
    }

    fun calculateRms(buffer: ShortArray, readSize: Int): Double {
        if (readSize <= 0) return 0.0
        var sumSquares = 0.0
        for (i in 0 until readSize) {
            val s = buffer[i].toDouble()
            sumSquares += s * s
        }
        return sqrt(sumSquares / readSize)
    }

    fun currentThreshold(): Double =
        min(maxSpeechThreshold, max(minSpeechThreshold, noiseFloor * noiseMultiplier))

    fun processFrame(buffer: ShortArray, readSize: Int): VadResult {
        val now = System.currentTimeMillis()
        val rms = calculateRms(buffer, readSize)

        // Calibrate ambient noise floor on first ~7 frames (~280 ms @ 40 ms chunks)
        if (!speechDetected && calibFrames < 7) {
            calibSum += rms
            calibFrames++
            noiseFloor = calibSum / calibFrames
            return VadResult.LISTENING_FOR_SPEECH
        }

        val threshold = currentThreshold()
        val isSpeech = rms >= threshold

        if (isSpeech) {
            if (!speechDetected) {
                speechDetected = true
                speechStartTime = now
            }
            lastSpeechTime = now
        } else if (!speechDetected) {
            // Slowly track ambient drift while waiting for speech
            noiseFloor = noiseFloor * 0.92 + rms * 0.08
        }

        if (speechDetected) {
            if (now - lastSpeechTime >= silenceTimeoutMs) {
                return VadResult.COMPLETED_SILENCE
            }
            if (now - speechStartTime >= maxSpeechDurationMs) {
                return VadResult.COMPLETED_MAX_DURATION
            }
            return VadResult.IN_PROGRESS
        }

        return VadResult.LISTENING_FOR_SPEECH
    }

    enum class VadResult {
        LISTENING_FOR_SPEECH,
        IN_PROGRESS,
        COMPLETED_SILENCE,
        COMPLETED_MAX_DURATION,
    }
}
