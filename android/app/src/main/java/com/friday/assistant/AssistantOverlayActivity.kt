package com.friday.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.friday.assistant.databinding.ActivityAssistantOverlayBinding
import com.friday.assistant.feedback.FeedbackLogger
import com.friday.assistant.relay.RelayPipelineManager
import com.friday.assistant.service.WakeWordService
import com.friday.assistant.ui.FridayOrbView
import com.friday.assistant.util.ChimePlayer
import com.friday.assistant.util.VadHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Gemini / Siri-style floating bottom-sheet overlay.
 * Configures a bottom-docked WRAP_CONTENT window so no fullscreen transparent
 * framebuffer is allocated.
 */
class AssistantOverlayActivity : AppCompatActivity() {
    private val TAG = "AssistantOverlay"
    private lateinit var binding: ActivityAssistantOverlayBinding
    private lateinit var relayManager: RelayPipelineManager

    @Volatile
    private var isRecording = false
    private var activeRecord: AudioRecord? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAssistantOverlayBinding.inflate(layoutInflater)
        setContentView(binding.root)
        configureBottomDockedWindow()

        relayManager = RelayPipelineManager(applicationContext)

        binding.overlayRoot.setOnClickListener {
            stopAndFinish()
        }
        binding.overlayCard.setOnClickListener { /* consume click inside card */ }

        binding.btnOverlayStop.setOnClickListener {
            if (isRecording) {
                isRecording = false
                try { activeRecord?.stop() } catch (_: Exception) {}
            } else {
                finish()
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 201)
            binding.fridayOrb.setMode(FridayOrbView.MODE_WARN)
            binding.tvOverlayState.text = "Mic permission required"
            binding.tvOverlayTranscript.text = "Please grant microphone access."
            return
        }

        startAssistantCapture()
    }

    private fun configureBottomDockedWindow() {
        window?.apply {
            setGravity(Gravity.BOTTOM)
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT
            )
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.28f)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        setFinishOnTouchOutside(true)
    }

    private fun startAssistantCapture() {
        isRecording = true
        binding.fridayOrb.setMode(FridayOrbView.MODE_LISTEN)
        binding.fridayOrb.setAmplitude(0.1f)
        binding.tvOverlayState.text = "Listening..."
        binding.tvOverlayTranscript.text = "Speak now..."
        binding.tvOverlayReply.text = "100% Offline • Moonshine + 18M Brain + KittenTTS"

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                ChimePlayer.playActivationChime()
            } catch (_: Exception) {}

            val sampleRate = 16000
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val audioBuffer = mutableListOf<Short>()
            var record: AudioRecord? = null

            try {
                record = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf * 2, 2560)
                )
                if (record.state == AudioRecord.STATE_INITIALIZED) {
                    activeRecord = record
                    record.startRecording()
                    val vad = VadHelper(
                        energyThreshold = 1100.0,
                        silenceTimeoutMs = 1300L,
                        maxSpeechDurationMs = 9000L
                    )
                    val chunk = ShortArray(640)
                    while (isRecording && isActive) {
                        val read = record.read(chunk, 0, chunk.size)
                        if (read > 0) {
                            for (i in 0 until read) audioBuffer.add(chunk[i])
                            val rms = vad.calculateRms(chunk, read)
                            val normAmp = ((rms - 150.0) / 4500.0).toFloat().coerceIn(0.05f, 1f)
                            binding.fridayOrb.post { binding.fridayOrb.setAmplitude(normAmp) }

                            val res = vad.processFrame(chunk, read)
                            if (res == VadHelper.VadResult.COMPLETED_SILENCE ||
                                res == VadHelper.VadResult.COMPLETED_MAX_DURATION
                            ) {
                                break
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "AudioRecord capture error", e)
            } finally {
                try {
                    record?.stop()
                    record?.release()
                } catch (_: Exception) {}
                activeRecord = null
                isRecording = false
            }

            if (audioBuffer.isEmpty()) {
                withContext(Dispatchers.Main) {
                    binding.fridayOrb.setMode(FridayOrbView.MODE_WARN)
                    binding.fridayOrb.setAmplitude(0f)
                    binding.tvOverlayState.text = "Cancelled"
                    binding.tvOverlayTranscript.text = "No speech detected."
                    delay(900)
                    finish()
                }
                return@launch
            }

            withContext(Dispatchers.Main) {
                binding.fridayOrb.setMode(FridayOrbView.MODE_THINK)
                binding.fridayOrb.setAmplitude(0.35f)
                binding.tvOverlayState.text = "Thinking..."
                binding.tvOverlayTranscript.text = "Transcribing & processing..."
                binding.btnOverlayStop.text = "Close"
            }

            relayManager.processAudioPipeline(audioBuffer.toShortArray()) { command ->
                lifecycleScope.launch(Dispatchers.Main) {
                    val transcript = FeedbackLogger.lastTurnTranscript ?: ""
                    val isWarn = command.intent == "OUT_OF_CONTEXT" || command.intent == "ERROR"
                    binding.fridayOrb.setMode(if (isWarn) FridayOrbView.MODE_WARN else FridayOrbView.MODE_SPEAK)
                    binding.fridayOrb.setAmplitude(0.45f)
                    binding.tvOverlayState.text = command.intent
                    if (transcript.isNotBlank()) {
                        binding.tvOverlayTranscript.text = "\"$transcript\""
                    }
                    binding.tvOverlayReply.text = command.reply ?: "Done."
                    delay(1600)
                    binding.fridayOrb.setAmplitude(0f)
                    if (!isFinishing) finish()
                }
            }
        }
    }

    private fun stopAndFinish() {
        isRecording = false
        try { activeRecord?.stop() } catch (_: Exception) {}
        finish()
    }

    override fun onDestroy() {
        isRecording = false
        try { activeRecord?.release() } catch (_: Exception) {}
        activeRecord = null
        if (WakeWordService.isServiceRunning) {
            try {
                startService(
                    Intent(applicationContext, WakeWordService::class.java).apply {
                        action = WakeWordService.ACTION_RESUME_LISTENING
                    }
                )
            } catch (_: Exception) {}
        }
        super.onDestroy()
    }
}
