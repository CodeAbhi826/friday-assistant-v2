package com.friday.assistant.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.friday.assistant.R
import com.friday.assistant.feedback.FeedbackLogger
import com.friday.assistant.relay.RelayPipelineManager
import com.friday.assistant.ui.FridayOrbView
import com.friday.assistant.util.ChimePlayer
import com.friday.assistant.util.VadHelper
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * VoiceInteractionSessionService that creates bottom-docked obsidian glass
 * assistant sessions without allocating a fullscreen transparent framebuffer.
 */
class FridayVoiceSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        return FridayVoiceSession(this)
    }
}

class FridayVoiceSession(context: Context) : VoiceInteractionSession(context) {
    companion object {
        private const val TAG = "FridayVoiceSession"
    }

    private var sessionScope: CoroutineScope? = null
    private var captureJob: Job? = null

    private var orbView: FridayOrbView? = null
    private var tvState: TextView? = null
    private var tvTranscript: TextView? = null
    private var tvReply: TextView? = null
    private var btnClose: MaterialButton? = null

    @Volatile
    private var isRecording = false
    private var activeRecord: AudioRecord? = null
    private var relayManager: RelayPipelineManager? = null

    override fun onCreate() {
        super.onCreate()
        relayManager = RelayPipelineManager(context.applicationContext)
    }

    override fun onCreateContentView(): View {
        val view = layoutInflater.inflate(R.layout.overlay_voice_session, null)
        orbView = view.findViewById(R.id.voiceOrbView)
        tvState = view.findViewById(R.id.tvSessionState)
        tvTranscript = view.findViewById(R.id.tvSessionTranscript)
        tvReply = view.findViewById(R.id.tvSessionReply)
        btnClose = view.findViewById(R.id.btnSessionClose)

        btnClose?.setOnClickListener {
            if (isRecording) {
                isRecording = false
                try { activeRecord?.stop() } catch (_: Exception) {}
            } else {
                finish()
            }
        }
        return view
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        configureBottomDockedWindow()

        sessionScope?.cancel()
        sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            orbView?.setMode(FridayOrbView.MODE_WARN)
            tvState?.text = "Mic permission required"
            tvTranscript?.text = "Grant microphone access in app settings."
            return
        }

        startVoiceCapture()
    }

    private fun configureBottomDockedWindow() {
        window?.window?.apply {
            setGravity(Gravity.BOTTOM)
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT
            )
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.28f)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
    }

    private fun startVoiceCapture() {
        captureJob?.cancel()
        isRecording = true

        orbView?.setMode(FridayOrbView.MODE_LISTEN)
        orbView?.setAmplitude(0.1f)
        tvState?.text = "Listening..."
        tvTranscript?.text = "Speak now..."
        tvReply?.text = "100% Offline • Moonshine + Brain + KittenTTS"
        btnClose?.text = "Done"

        captureJob = sessionScope?.launch(Dispatchers.IO) {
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
                            orbView?.post { orbView?.setAmplitude(normAmp) }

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
                    orbView?.setMode(FridayOrbView.MODE_WARN)
                    orbView?.setAmplitude(0f)
                    tvState?.text = "Cancelled"
                    tvTranscript?.text = "No speech detected."
                    delay(900)
                    finish()
                }
                return@launch
            }

            withContext(Dispatchers.Main) {
                orbView?.setMode(FridayOrbView.MODE_THINK)
                orbView?.setAmplitude(0.35f)
                tvState?.text = "Thinking..."
                tvTranscript?.text = "Transcribing & processing..."
                btnClose?.text = "Close"
            }

            relayManager?.processAudioPipeline(audioBuffer.toShortArray()) { command ->
                sessionScope?.launch(Dispatchers.Main) {
                    val transcript = FeedbackLogger.lastTurnTranscript ?: ""
                    val isWarn = command.intent == "OUT_OF_CONTEXT" || command.intent == "ERROR"
                    orbView?.setMode(if (isWarn) FridayOrbView.MODE_WARN else FridayOrbView.MODE_SPEAK)
                    orbView?.setAmplitude(0.45f)
                    tvState?.text = command.intent
                    if (transcript.isNotBlank()) {
                        tvTranscript?.text = "\"$transcript\""
                    }
                    tvReply?.text = command.reply ?: "Done."
                    delay(1600)
                    orbView?.setAmplitude(0f)
                    finish()
                }
            }
        }
    }

    override fun onHide() {
        stopCapture()
        sessionScope?.cancel()
        sessionScope = null
        super.onHide()
    }

    override fun onDestroy() {
        stopCapture()
        sessionScope?.cancel()
        sessionScope = null
        super.onDestroy()
    }

    private fun stopCapture() {
        isRecording = false
        captureJob?.cancel()
        captureJob = null
        try {
            activeRecord?.stop()
            activeRecord?.release()
        } catch (_: Exception) {}
        activeRecord = null
    }
}
