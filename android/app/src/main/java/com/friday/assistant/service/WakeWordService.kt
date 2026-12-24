package com.friday.assistant.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.friday.assistant.AssistantOverlayActivity
import com.friday.assistant.MainActivity
import com.friday.assistant.R
import com.friday.assistant.relay.RelayPipelineManager
import com.friday.assistant.relay.SherpaKwsEngine
import com.friday.assistant.util.ChimePlayer
import com.friday.assistant.util.MemoryMonitor
import com.friday.assistant.util.VadHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Always-on Foreground Service for Project F.R.I.D.A.Y. v2.
 * Uses sherpa-onnx Zipformer KWS (3.3M INT8, numThreads=1) for open-vocab wake word detection
 * via editable keywords.txt (e.g., "HEY FRIDAY", "HEY JARVIS").
 */
class WakeWordService : Service() {
    private val tag = "FridayWakeWordService"
    private val channelId = "friday_service_channel"
    private val notifId = 1001

    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private lateinit var relayManager: RelayPipelineManager
    private lateinit var kwsEngine: SherpaKwsEngine

    private var audioRecord: AudioRecord? = null
    private var listenJob: Job? = null

    @Volatile private var isRecording = false
    @Volatile private var isInitializing = false
    @Volatile private var isPausedForOverlay = false

    private val sampleRate = 16000
    private val chunkSize = 1600 // 100 ms @ 16 kHz

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val ACTION_PAUSE_LISTENING = "ACTION_PAUSE_LISTENING"
        const val ACTION_RESUME_LISTENING = "ACTION_RESUME_LISTENING"
        const val ACTION_RELOAD_KEYWORDS = "ACTION_RELOAD_KEYWORDS"

        @Volatile
        var isServiceRunning = false
            private set
    }

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        relayManager = RelayPipelineManager(applicationContext)
        kwsEngine = SherpaKwsEngine(applicationContext)
        createNotificationChannel()
        startForeground(notifId, buildNotification("Listening offline…"))
        initKwsAndListen()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopListening()
                kwsEngine.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_PAUSE_LISTENING -> {
                isPausedForOverlay = true
                stopListening()
            }
            ACTION_RESUME_LISTENING -> {
                isPausedForOverlay = false
                initKwsAndListen()
            }
            ACTION_RELOAD_KEYWORDS -> {
                stopListening()
                kwsEngine.release()
                initKwsAndListen()
            }
            else -> initKwsAndListen()
        }
        return START_STICKY
    }

    private fun initKwsAndListen() {
        if (isRecording || isInitializing || isPausedForOverlay) return
        isInitializing = true
        serviceScope.launch(Dispatchers.IO) {
            try {
                kwsEngine.initialize()
                MemoryMonitor.logPhase(applicationContext, "KWS_IDLE_READY")
                startListeningLoop()
            } catch (e: Exception) {
                Log.e(tag, "KWS initialization failed: ${e.message}", e)
                updateNotification("Wake word model missing — open app")
            } finally {
                isInitializing = false
            }
        }
    }

    private fun startListeningLoop() {
        if (isRecording) return
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf * 2, chunkSize * 4),
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(tag, "AudioRecord failed to initialize")
            recorder.release()
            return
        }

        audioRecord = recorder
        isRecording = true
        recorder.startRecording()

        listenJob = serviceScope.launch(Dispatchers.IO) {
            val buf = ShortArray(chunkSize)
            try {
                while (isActive && isRecording && !isPausedForOverlay) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        val hit = kwsEngine.acceptChunk(buf, read)
                        if (hit != null) {
                            onWakeDetected(hit)
                            break
                        }
                    }
                }
            } finally {
                stopListening()
            }
        }
    }

    private suspend fun onWakeDetected(keyword: String) {
        Log.i(tag, "Wake detected: $keyword")
        stopListening()
        // Release KWS before loading STT to keep peak RAM <= 200 MB on Galaxy A20
        kwsEngine.release()
        MemoryMonitor.logPhase(applicationContext, "WAKE_DETECTED_KWS_RELEASED")

        ChimePlayer.playActivationChime()
        launchOverlay()

        val pcm = captureCommandSpeech(maxDurationMs = 7000L)
        if (pcm != null && pcm.isNotEmpty()) {
            relayManager.processAudioPipeline(pcm)
        }
        if (!isPausedForOverlay) {
            initKwsAndListen()
        }
    }

    private fun captureCommandSpeech(maxDurationMs: Long): ShortArray? {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf * 2, chunkSize * 4),
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return null
        }

        return try {
            rec.startRecording()
            val vad = VadHelper(silenceTimeoutMs = 1100L, maxSpeechDurationMs = maxDurationMs)
            val captured = mutableListOf<Short>()
            val chunk = ShortArray(640)
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < maxDurationMs) {
                val n = rec.read(chunk, 0, chunk.size)
                if (n > 0) {
                    for (i in 0 until n) captured.add(chunk[i])
                    val state = vad.processFrame(chunk, n)
                    if (state == VadHelper.VadResult.COMPLETED_SILENCE ||
                        state == VadHelper.VadResult.COMPLETED_MAX_DURATION
                    ) {
                        break
                    }
                }
            }
            rec.stop()
            captured.toShortArray()
        } catch (e: Exception) {
            Log.e(tag, "Command capture failed", e)
            null
        } finally {
            rec.release()
        }
    }

    private fun launchOverlay() {
        val intent = Intent(this, AssistantOverlayActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(intent)
    }

    private fun stopListening() {
        isRecording = false
        listenJob?.cancel()
        listenJob = null
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Friday Listener", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun updateNotification(text: String) {
        getSystemService(NotificationManager::class.java).notify(notifId, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Friday Assistant")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isServiceRunning = false
        stopListening()
        kwsEngine.release()
        serviceScope.cancel()
        super.onDestroy()
    }
}
