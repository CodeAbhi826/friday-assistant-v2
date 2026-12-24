package com.friday.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.friday.assistant.actions.RootActionExecutor
import com.friday.assistant.databinding.ActivityMainBinding
import com.friday.assistant.relay.RelayPipelineManager
import com.friday.assistant.service.WakeWordService
import com.friday.assistant.util.MemoryMonitor
import com.friday.assistant.util.VadHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var relayManager: RelayPipelineManager
    private var isServiceRunning = false
    @Volatile
    private var isRecording = false
    private var activeAudioRecord: AudioRecord? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        relayManager = RelayPipelineManager(this)

        setupListeners()
        checkPermissions()
        startMemoryPolling()
    }

    private fun setupListeners() {
        // Tap to Speak (Bypasses Wake Word for Direct Relay Testing)
        binding.btnTapToSpeak.setOnClickListener {
            if (isRecording) {
                stopSpeechRecording()
            } else {
                startSpeechRecording()
            }
        }

        // Toggle Service Button
        binding.btnToggleService.setOnClickListener {
            if (isServiceRunning) {
                stopFridayService()
            } else {
                startFridayService()
            }
        }

        // Master ON / OFF toggle (stops wake word + releases warm STT cache to 0 MB idle)
        binding.switchMasterToggle.isChecked = WakeWordService.isServiceRunning
        binding.tvMasterStatus.text = if (WakeWordService.isServiceRunning) "On — listening hands-free" else "Off — zero mic & battery usage"
        binding.switchMasterToggle.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                startFridayService()
                binding.tvMasterStatus.text = "On — listening hands-free"
            } else {
                stopFridayService()
                com.friday.assistant.relay.SherpaAsrEngine.releaseWarmCache()
                binding.tvMasterStatus.text = "Off — zero mic & battery usage"
                updateMemoryDisplay()
            }
        }

        // Check Root Access Button
        binding.btnCheckRoot.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                val hasRoot = RootActionExecutor.isRootAvailable()
                withContext(Dispatchers.Main) {
                    binding.tvRootStatus.text = if (hasRoot) "Root: GRANTED (Active)" else "Root: NOT AVAILABLE"
                    binding.tvRootStatus.setTextColor(
                        if (hasRoot) ContextCompat.getColor(this@MainActivity, android.R.color.holo_green_light)
                        else ContextCompat.getColor(this@MainActivity, android.R.color.holo_red_light)
                    )
                    Toast.makeText(this@MainActivity, if (hasRoot) "Root access confirmed!" else "No root found.", Toast.LENGTH_SHORT).show()
                }
            }
        }

        // Manual Text Test Button
        binding.btnSendText.setOnClickListener {
            val text = binding.etTestInput.text.toString().trim()
            if (text.isEmpty()) return@setOnClickListener

            binding.tvOutputStatus.text = "Processing: \"$text\"..."
            lifecycleScope.launch(Dispatchers.IO) {
                val command = relayManager.processTextDirect(text)
                withContext(Dispatchers.Main) {
                    binding.tvOutputStatus.text = "Intent: ${command.intent}\nStatus: ${command.status}\nReply: ${command.reply}"
                    binding.etTestInput.setText("")
                }
            }
        }

        // Reset Peak RAM Tracker
        binding.btnResetPeak.setOnClickListener {
            MemoryMonitor.resetPeak()
            updateMemoryDisplay()
        }

        // Fix Last Command Feedback Logger
        binding.btnFixLastCommand.setOnClickListener {
            showFixLastCommandDialog()
        }
    }

    private fun showFixLastCommandDialog() {
        val lastTranscript = com.friday.assistant.feedback.FeedbackLogger.lastTurnTranscript
        val lastCmd = com.friday.assistant.feedback.FeedbackLogger.lastTurnCommand
        val hasAudio = com.friday.assistant.feedback.FeedbackLogger.lastTurnAudioPcm != null

        if (lastTranscript == null && !hasAudio) {
            Toast.makeText(this, "No previous command available to fix.", Toast.LENGTH_SHORT).show()
            return
        }

        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(40, 20, 40, 20)
        }

        val tvInfo = android.widget.TextView(this).apply {
            text = if (hasAudio) "Audio clip captured. Enter what you actually said:" else "Enter corrected transcript:"
            setTextColor(android.graphics.Color.WHITE)
        }
        layout.addView(tvInfo)

        val etCorrectedText = android.widget.EditText(this).apply {
            setText(lastTranscript ?: "")
            setHint("Corrected transcript")
            setTextColor(android.graphics.Color.WHITE)
        }
        layout.addView(etCorrectedText)

        val tvIntentInfo = android.widget.TextView(this).apply {
            text = "Corrected JSON (Optional):"
            setTextColor(android.graphics.Color.WHITE)
            setPadding(0, 20, 0, 0)
        }
        layout.addView(tvIntentInfo)

        val etCorrectedJson = android.widget.EditText(this).apply {
            val defaultJson = if (lastCmd != null && lastCmd.intent != "OUT_OF_CONTEXT") {
                "{\"intent\":\"${lastCmd.intent}\",\"status\":\"COMPLETE\",\"reply\":\"${lastCmd.reply}\"}"
            } else ""
            setText(defaultJson)
            setHint("{\"intent\":\"...\",\"status\":\"COMPLETE\",\"reply\":\"...\"}")
            setTextColor(android.graphics.Color.WHITE)
        }
        layout.addView(etCorrectedJson)

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Fix Last Command")
            .setView(layout)
            .setPositiveButton("Save to /sdcard/Download/friday_feedback/") { _, _ ->
                val correctedText = etCorrectedText.text.toString().trim()
                val correctedJson = etCorrectedJson.text.toString().trim()
                lifecycleScope.launch(Dispatchers.IO) {
                    val ok = com.friday.assistant.feedback.FeedbackLogger.saveCorrection(
                        applicationContext,
                        correctedText,
                        correctedJson
                    )
                    withContext(Dispatchers.Main) {
                        if (ok) {
                            Toast.makeText(this@MainActivity, "Correction & audio saved!", Toast.LENGTH_LONG).show()
                        } else {
                            Toast.makeText(this@MainActivity, "Failed to write feedback files.", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel") { _, _ ->
                com.friday.assistant.feedback.FeedbackLogger.clearTransient()
            }
            .show()
    }

    private fun startFridayService() {
        val intent = Intent(this, WakeWordService::class.java).apply {
            action = WakeWordService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        isServiceRunning = true
        binding.btnToggleService.text = "Stop F.R.I.D.A.Y. Service"
        binding.tvServiceStatus.text = "Status: ACTIVE (Listening for 'Friday')"
    }

    private fun stopFridayService() {
        val intent = Intent(this, WakeWordService::class.java).apply {
            action = WakeWordService.ACTION_STOP
        }
        startService(intent)
        isServiceRunning = false
        binding.btnToggleService.text = "Start F.R.I.D.A.Y. Service"
        binding.tvServiceStatus.text = "Status: STOPPED"
    }

    private fun startMemoryPolling() {
        lifecycleScope.launch {
            while (isActive) {
                updateMemoryDisplay()
                delay(800) // Update UI every 800ms
            }
        }
    }

    private fun updateMemoryDisplay() {
        val stats = MemoryMonitor.getMemoryStats(this)
        val peak = MemoryMonitor.peakObservedMb

        binding.tvCurrentRam.text = "Current RAM: ${String.format("%.2f", stats.totalAllocatedMb)} MB"
        binding.tvNativeHeap.text = "Native Heap: ${String.format("%.2f", stats.nativeHeapAllocatedMb)} MB"
        binding.tvJavaHeap.text = "Java Heap: ${String.format("%.2f", stats.javaHeapAllocatedMb)} MB"
        binding.tvPeakRam.text = "Peak: ${String.format("%.2f", peak)} MB (Target ≤ 200 MB)"

        if (stats.isUnderCeiling) {
            binding.tvPeakRam.setTextColor(ContextCompat.getColor(this, android.R.color.holo_green_light))
        } else {
            binding.tvPeakRam.setTextColor(ContextCompat.getColor(this, android.R.color.holo_red_light))
        }
    }

    private fun checkPermissions() {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val needed = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 101)
        }
    }

    private fun startSpeechRecording() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
            Toast.makeText(this, "Microphone permission required for speech relay.", Toast.LENGTH_SHORT).show()
            return
        }

        isRecording = true
        binding.btnTapToSpeak.text = "⏹️ Stop Recording (or pause speaking)"
        binding.btnTapToSpeak.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#FF1744"))
        binding.tvRelayStatus.text = "Listening... Speak your command now"
        binding.tvOutputStatus.text = "Listening for audio..."

        lifecycleScope.launch(Dispatchers.IO) {
            val sampleRate = 16000
            val minBufSize = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            var record: AudioRecord? = null
            val audioBuffer = mutableListOf<Short>()

            // Pause background KWS so Tap-to-Speak gets exclusive mic access on Android 15
            val wasServiceRunning = WakeWordService.isServiceRunning
            if (wasServiceRunning) {
                startService(Intent(this@MainActivity, WakeWordService::class.java).apply {
                    action = WakeWordService.ACTION_PAUSE_LISTENING
                })
                kotlinx.coroutines.delay(150L)
            }

            try {
                record = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBufSize * 2
                )

                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Failed to initialize AudioRecord.", Toast.LENGTH_SHORT).show()
                        resetTapToSpeakUi()
                    }
                    return@launch
                }

                activeAudioRecord = record
                record.startRecording()

                val vad = VadHelper(silenceTimeoutMs = 1100L, maxSpeechDurationMs = 9000L)
                val chunk = ShortArray(640)

                while (isRecording && isActive) {
                    val read = record.read(chunk, 0, chunk.size)
                    if (read > 0) {
                        for (i in 0 until read) audioBuffer.add(chunk[i])
                        val vadResult = vad.processFrame(chunk, read)
                        if (vadResult == VadHelper.VadResult.COMPLETED_SILENCE ||
                            vadResult == VadHelper.VadResult.COMPLETED_MAX_DURATION) {
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("MainActivity", "Error during AudioRecord capture", e)
            } finally {
                try {
                    record?.stop()
                    record?.release()
                } catch (ignored: Exception) {}
                activeAudioRecord = null
            }

            withContext(Dispatchers.Main) {
                isRecording = false
                if (audioBuffer.isEmpty()) {
                    binding.tvRelayStatus.text = "No audio captured. Tap to try again."
                    resetTapToSpeakUi()
                    return@withContext
                }

                binding.btnTapToSpeak.text = "⏳ Processing Relay..."
                binding.btnTapToSpeak.isEnabled = false
                binding.btnTapToSpeak.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#555555"))
                binding.tvRelayStatus.text = "Relay Active: Zipformer 20M STT → 18M Brain → Action"
                binding.tvOutputStatus.text = "Transcribing with sherpa-onnx Zipformer…"
            }

            if (audioBuffer.isNotEmpty()) {
                val pcmArray = audioBuffer.toShortArray()
                relayManager.processAudioPipeline(pcmArray) { command ->
                    lifecycleScope.launch(Dispatchers.Main) {
                        val transcript = com.friday.assistant.feedback.FeedbackLogger.lastTurnTranscript ?: "(no transcript)"
                        binding.tvOutputStatus.text = "Transcript: \"$transcript\"\nIntent: ${command.intent}\nStatus: ${command.status}\nReply: ${command.reply}"
                        binding.tvRelayStatus.text = "Relay finished! Idle RAM restored."
                        resetTapToSpeakUi()
                    }
                }
            }

            if (wasServiceRunning) {
                startService(Intent(this@MainActivity, WakeWordService::class.java).apply {
                    action = WakeWordService.ACTION_RESUME_LISTENING
                })
            }

            withContext(Dispatchers.Main) {
                resetTapToSpeakUi()
            }
        }
    }

    private fun stopSpeechRecording() {
        isRecording = false
        try {
            activeAudioRecord?.stop()
        } catch (ignored: Exception) {}
    }

    private fun resetTapToSpeakUi() {
        isRecording = false
        binding.btnTapToSpeak.isEnabled = true
        binding.btnTapToSpeak.text = "Tap to Speak"
        binding.btnTapToSpeak.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#7C9CFF"))
    }
}
