package com.friday.assistant.util

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.sin

/**
 * Ultra-lightweight Zero-RAM Chime & Cue Player
 * Synthesizes and plays audio cues directly to AudioTrack with zero media library overhead.
 */
object ChimePlayer {
    private const val TAG = "FridayChimePlayer"
    private const val SAMPLE_RATE = 16000

    /**
     * Plays a crisp, pleasant high-tech activation chime (D5 -> A5)
     */
    suspend fun playActivationChime() = withContext(Dispatchers.IO) {
        try {
            val duration1 = 0.08
            val duration2 = 0.12
            val numSamples1 = (SAMPLE_RATE * duration1).toInt()
            val numSamples2 = (SAMPLE_RATE * duration2).toInt()
            val totalSamples = numSamples1 + numSamples2
            val pcm = ShortArray(totalSamples)

            // Tone 1: 587.33 Hz (D5) with exponential fade out
            for (i in 0 until numSamples1) {
                val t = i.toDouble() / SAMPLE_RATE
                val envelope = 1.0 - (i.toDouble() / numSamples1) * 0.3
                pcm[i] = (sin(2.0 * Math.PI * 587.33 * t) * 16000 * envelope).toInt().toShort()
            }

            // Tone 2: 880.00 Hz (A5) with bell decay
            for (i in 0 until numSamples2) {
                val t = i.toDouble() / SAMPLE_RATE
                val envelope = Math.exp(-t * 15.0)
                pcm[numSamples1 + i] = (sin(2.0 * Math.PI * 880.0 * t) * 20000 * envelope).toInt().toShort()
            }

            playPcmBuffer(pcm)
        } catch (e: Exception) {
            Log.e(TAG, "Error playing activation chime", e)
        }
    }

    /**
     * Plays pre-rendered "Yes?" audio cue (Zero TTS RAM invocation!)
     */
    suspend fun playYesPrompt() = withContext(Dispatchers.IO) {
        try {
            // Harmonic rising formant simulation for "Yes?" prompt (~300ms)
            val duration = 0.30
            val numSamples = (SAMPLE_RATE * duration).toInt()
            val pcm = ShortArray(numSamples)

            for (i in 0 until numSamples) {
                val t = i.toDouble() / SAMPLE_RATE
                val progress = i.toDouble() / numSamples
                // Rising pitch from 220Hz to 350Hz (inflection for question "Yes?")
                val freq = 220.0 + (progress * 130.0)
                val envelope = sin(Math.PI * progress) // smooth window
                val sampleVal = (sin(2.0 * Math.PI * freq * t) + 0.5 * sin(2.0 * Math.PI * (freq * 2.2) * t))
                pcm[i] = (sampleVal * 12000 * envelope).toInt().toShort()
            }

            playPcmBuffer(pcm)
        } catch (e: Exception) {
            Log.e(TAG, "Error playing Yes prompt", e)
        }
    }

    private fun playPcmBuffer(pcm: ShortArray) {
        val minBufferSize = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = maxOf(minBufferSize, pcm.size * 2)

        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()

        audioTrack.write(pcm, 0, pcm.size)
        audioTrack.play()

        // Wait until playback ends, then release native audio track immediately
        Thread.sleep(((pcm.size.toDouble() / SAMPLE_RATE) * 1000).toLong() + 30)
        audioTrack.stop()
        audioTrack.release()
    }
}
