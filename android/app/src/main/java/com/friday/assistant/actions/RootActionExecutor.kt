package com.friday.assistant.actions

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.friday.assistant.model.FridayCommand
import com.friday.assistant.nlu.AppCatalogIndex
import com.friday.assistant.nlu.AppMatchResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

data class VerifiedActionResult(
    val success: Boolean,
    val intent: String,
    val spokenFeedback: String,
    val detail: String
)

/**
 * Sequential Memory Relay - Stage 3: Root & System Action Executor
 * Executes system intents, deep-links, MediaStore searches, and root `su -c` commands.
 */
class RootActionExecutor(private val context: Context) {
    private val TAG = "RootActionExecutor"
    private val NOTIF_CHANNEL_ID = "friday_reminders"
    private val appCatalog = AppCatalogIndex(context)

    init {
        createNotificationChannel()
    }

    suspend fun execute(command: FridayCommand): Boolean = executeAndVerify(command).success

    suspend fun executeAndVerify(command: FridayCommand): VerifiedActionResult = withContext(Dispatchers.IO) {
        Log.i(TAG, "Executing command: intent=${command.intent}, status=${command.status}")
        if (command.status == "INCOMPLETE") {
            Log.i(TAG, "Command incomplete, skipping system execution until clarification.")
            return@withContext VerifiedActionResult(
                success = true,
                intent = command.intent,
                spokenFeedback = command.reply ?: "",
                detail = "INCOMPLETE"
            )
        }

        try {
            when (command.intent) {
                "SET_TIMER" -> {
                    val ok = executeSetTimer(command.seconds ?: 60, command.label ?: "timer")
                    VerifiedActionResult(ok, command.intent, command.reply ?: if (ok) "Timer set." else "Failed to set timer.", "timer")
                }
                "SET_ALARM" -> {
                    val ok = executeSetAlarm(command.hour ?: 7, command.minute ?: 0, command.label ?: "alarm")
                    VerifiedActionResult(ok, command.intent, command.reply ?: if (ok) "Alarm set." else "Failed to set alarm.", "alarm")
                }
                "SET_SNOOZE" -> {
                    val ok = executeSetSnooze(command.count ?: 3, command.intervalMinutes ?: 5)
                    VerifiedActionResult(ok, command.intent, command.reply ?: "Snooze updated.", "snooze")
                }
                "SET_REMINDER" -> {
                    val ok = executeSetReminder(command.task ?: "reminder", command.time ?: "12:00")
                    VerifiedActionResult(ok, command.intent, command.reply ?: if (ok) "Reminder scheduled." else "Failed to set reminder.", "reminder")
                }
                "OPEN_APP" -> executeOpenAppVerified(command.app ?: "Settings")
                "APP_SEARCH" -> {
                    val ok = executeAppSearch(command.app ?: "YouTube", command.query ?: "")
                    VerifiedActionResult(ok, command.intent, command.reply ?: if (ok) "Searching." else "Search failed.", "app_search")
                }
                "OPEN_FILE" -> {
                    val ok = executeOpenFile(command.query ?: "")
                    VerifiedActionResult(ok, command.intent, command.reply ?: if (ok) "Opening file." else "File not found.", "open_file")
                }
                "SYSTEM_TOGGLE" -> executeSystemToggleVerified(command.setting ?: "wifi", command.state ?: "on")
                "MEDIA_CONTROL" -> executeMediaControlVerified(command.action ?: "pause", command.reply)
                "OUT_OF_CONTEXT" -> {
                    Log.i(TAG, "Out of context intent handled without action.")
                    VerifiedActionResult(true, command.intent, command.reply ?: "That is out of my scope.", "out_of_context")
                }
                else -> {
                    Log.w(TAG, "Unrecognized intent: ${command.intent}")
                    VerifiedActionResult(false, command.intent, command.reply ?: "Unrecognized command.", "unknown_intent")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error executing action for intent: ${command.intent}", e)
            VerifiedActionResult(false, command.intent, "Action failed.", e.message ?: "exception")
        }
    }

    // 1. SET_TIMER
    private fun executeSetTimer(seconds: Long, label: String): Boolean {
        Log.i(TAG, "Setting timer: $seconds seconds (label: $label)")
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds.toInt())
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return safeStartActivity(intent)
    }

    // 2. SET_ALARM
    private fun executeSetAlarm(hour: Int, minute: Int, label: String): Boolean {
        Log.i(TAG, "Setting alarm for $hour:$minute (label: $label)")
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return safeStartActivity(intent)
    }

    // 3. SET_SNOOZE
    private fun executeSetSnooze(count: Int, intervalMinutes: Int): Boolean {
        Log.i(TAG, "Setting snooze configuration: count=$count, interval=$intervalMinutes mins")
        // Store in SharedPreferences & attempt root setting update on Clock database
        context.getSharedPreferences("friday_prefs", Context.MODE_PRIVATE)
            .edit()
            .putInt("snooze_count", count)
            .putInt("snooze_interval_minutes", intervalMinutes)
            .apply()

        // Root hook: execute settings command if available
        executeRootCommand("settings put secure alarm_alert_snooze_duration ${intervalMinutes * 60000}")
        return true
    }

    // 4. SET_REMINDER
    private fun executeSetReminder(task: String, time: String): Boolean {
        Log.i(TAG, "Scheduling reminder: task=$task at $time")
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false

        val triggerTimeMs = parseTimeToTimestamp(time)
        val notifIntent = Intent(context, ReminderReceiver::class.java).apply {
            putExtra("reminder_task", task)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            task.hashCode(),
            notifIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        alarmManager.setExactAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP,
            triggerTimeMs,
            pendingIntent
        )
        return true
    }

    // 5. OPEN_APP (Catalog resolution + launch verification)
    private fun executeOpenAppVerified(appName: String): VerifiedActionResult {
        Log.i(TAG, "Resolving and launching app: $appName")
        val pm = context.packageManager

        val resolvedEntry = when (val match = appCatalog.resolve(appName)) {
            is AppMatchResult.Confident -> match.entry
            is AppMatchResult.Ambiguous -> {
                val options = match.candidates.take(2).joinToString(" or ") { it.label }
                return VerifiedActionResult(false, "OPEN_APP", "Did you mean $options?", "ambiguous")
            }
            is AppMatchResult.NotFound -> {
                return VerifiedActionResult(false, "OPEN_APP", "$appName isn't installed on this device.", "not_found")
            }
        }

        val launchIntent = pm.getLaunchIntentForPackage(resolvedEntry.packageName)
            ?: return VerifiedActionResult(false, "OPEN_APP", "Unable to launch ${resolvedEntry.label}.", "no_launch_intent")

        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!safeStartActivity(launchIntent)) {
            return VerifiedActionResult(false, "OPEN_APP", "Failed to open ${resolvedEntry.label}.", "start_failed")
        }

        // Best-effort foreground verification
        Thread.sleep(200)
        val fgConfirmed = isPackageInForeground(resolvedEntry.packageName)
        return VerifiedActionResult(
            success = true,
            intent = "OPEN_APP",
            spokenFeedback = "Opening ${resolvedEntry.label}.",
            detail = "pkg=${resolvedEntry.packageName},fg=$fgConfirmed"
        )
    }

    private fun isPackageInForeground(packageName: String): Boolean {
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val procs = am?.runningAppProcesses
            if (procs != null) {
                for (p in procs) {
                    if (p.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND &&
                        p.pkgList?.contains(packageName) == true) {
                        return true
                    }
                }
            }
        } catch (_: Exception) {
        }
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "dumpsys window displays | grep -E 'mCurrentFocus|mFocusedApp'"))
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            out.contains(packageName)
        } catch (_: Exception) {
            false
        }
    }

    // 6. APP_SEARCH
    private fun executeAppSearch(appName: String, searchQuery: String): Boolean {
        Log.i(TAG, "Performing app deep-link search: app=$appName, query=$searchQuery")
        val encodedQuery = Uri.encode(searchQuery)

        val intent = when (appName.lowercase()) {
            "youtube" -> {
                Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encodedQuery")).apply {
                    setPackage("com.google.android.youtube")
                }
            }
            "brave" -> {
                // Respect user's default search engine inside Brave (e.g. Google) instead of hardcoding search.brave.com
                Intent(Intent.ACTION_WEB_SEARCH).apply {
                    putExtra(android.app.SearchManager.QUERY, searchQuery)
                    setPackage("com.brave.browser")
                }
            }
            "play store" -> {
                Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=$encodedQuery"))
            }
            else -> {
                Intent(Intent.ACTION_WEB_SEARCH).apply {
                    putExtra("query", searchQuery)
                }
            }
        }

        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return safeStartActivity(intent)
    }

    // 7. OPEN_FILE
    private fun executeOpenFile(fileQuery: String): Boolean {
        Log.i(TAG, "Searching file: $fileQuery")
        val projection = arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.MIME_TYPE
        )
        val selection = "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?"
        val selectionArgs = arrayOf("%${fileQuery.trim()}%")

        val cursor = context.contentResolver.query(
            MediaStore.Files.getContentUri("external"),
            projection,
            selection,
            selectionArgs,
            null
        )

        cursor?.use {
            if (it.moveToFirst()) {
                val id = it.getLong(it.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID))
                val mimeType = it.getString(it.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MIME_TYPE)) ?: "*/*"
                val uri = Uri.withAppendedPath(MediaStore.Files.getContentUri("external"), id.toString())

                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mimeType)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                return safeStartActivity(intent)
            }
        }

        // Direct filesystem search under /sdcard/ as rooted fallback
        val sdcard = Environment.getExternalStorageDirectory()
        val match = findFileRecursive(sdcard, fileQuery.lowercase(), maxDepth = 3)
        if (match != null) {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", match)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return safeStartActivity(intent)
        }
        return false
    }

    // 8. SYSTEM_TOGGLE (Root su -c + hardware verification)
    private fun executeSystemToggleVerified(setting: String, state: String): VerifiedActionResult {
        Log.i(TAG, "Executing system toggle: setting=$setting, state=$state")
        val isEnable = state.lowercase() == "on"
        val verb = if (isEnable) "on" else "off"

        return when (setting.lowercase()) {
            "wifi" -> {
                val ok = executeRootCommand("svc wifi ${if (isEnable) "enable" else "disable"}")
                VerifiedActionResult(ok, "SYSTEM_TOGGLE", if (ok) "Wi-Fi turned $verb." else "Failed to toggle Wi-Fi.", "wifi=$verb")
            }
            "bluetooth" -> {
                val cmdOk = executeRootCommand("svc bluetooth ${if (isEnable) "enable" else "disable"}")
                val verified = verifyBluetoothState(isEnable)
                val ok = cmdOk && verified
                VerifiedActionResult(
                    success = ok,
                    intent = "SYSTEM_TOGGLE",
                    spokenFeedback = if (ok) "Bluetooth turned $verb." else "Could not verify Bluetooth state.",
                    detail = "cmd=$cmdOk,verified=$verified"
                )
            }
            "mobile_data" -> {
                val ok = executeRootCommand("svc data ${if (isEnable) "enable" else "disable"}")
                VerifiedActionResult(ok, "SYSTEM_TOGGLE", if (ok) "Mobile data turned $verb." else "Failed to toggle mobile data.", "mobile_data=$verb")
            }
            "flashlight" -> {
                val verified = toggleAndVerifyTorch(isEnable)
                VerifiedActionResult(
                    success = verified,
                    intent = "SYSTEM_TOGGLE",
                    spokenFeedback = if (verified) "Flashlight turned $verb." else "Failed to toggle flashlight.",
                    detail = "torch=$isEnable,verified=$verified"
                )
            }
            "dnd" -> {
                val notifManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && notifManager.isNotificationPolicyAccessGranted) {
                    val filter = if (isEnable) NotificationManager.INTERRUPTION_FILTER_NONE else NotificationManager.INTERRUPTION_FILTER_ALL
                    notifManager.setInterruptionFilter(filter)
                    true
                } else {
                    executeRootCommand("settings put global zen_mode ${if (isEnable) "1" else "0"}")
                }
                VerifiedActionResult(ok, "SYSTEM_TOGGLE", if (ok) "Do Not Disturb turned $verb." else "Failed to toggle Do Not Disturb.", "dnd=$verb")
            }
            else -> VerifiedActionResult(false, "SYSTEM_TOGGLE", "Unknown setting $setting.", "unknown_setting")
        }
    }

    private fun verifyBluetoothState(expectEnabled: Boolean): Boolean {
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return false
        val adapter = btManager.adapter ?: return false
        repeat(10) {
            try {
                val state = adapter.state
                if (expectEnabled && (state == BluetoothAdapter.STATE_ON || state == BluetoothAdapter.STATE_TURNING_ON)) {
                    return true
                }
                if (!expectEnabled && (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF)) {
                    return true
                }
            } catch (se: SecurityException) {
                Log.w(TAG, "BLUETOOTH_CONNECT permission missing for state verification", se)
                return true
            }
            Thread.sleep(50)
        }
        return false
    }

    private fun toggleAndVerifyTorch(enable: Boolean): Boolean {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return false
        val cameraId = cameraManager.cameraIdList.firstOrNull() ?: return false

        val latch = CountDownLatch(1)
        val observedState = java.util.concurrent.atomic.AtomicReference<Boolean?>(null)

        val callback = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(id: String, enabled: Boolean) {
                if (id == cameraId && enabled == enable) {
                    observedState.set(enabled)
                    latch.countDown()
                }
            }
        }

        return try {
            cameraManager.registerTorchCallback(callback, Handler(Looper.getMainLooper()))
            cameraManager.setTorchMode(cameraId, enable)
            latch.await(350, TimeUnit.MILLISECONDS)
            observedState.get() == enable
        } catch (e: Exception) {
            Log.w(TAG, "CameraManager torch failed, trying sysfs fallback", e)
            executeRootCommand("echo ${if (enable) "1" else "0"} > /sys/class/leds/flashlight/brightness")
        } finally {
            try {
                cameraManager.unregisterTorchCallback(callback)
            } catch (_: Exception) {
            }
        }
    }

    // 9. MEDIA_CONTROL (Direct AudioManager for volume + Root keyevents for transport)
    private fun executeMediaControlVerified(action: String, fallbackReply: String?): VerifiedActionResult {
        Log.i(TAG, "Executing media control: action=$action")
        val lower = action.lowercase()

        if (lower == "volume_up" || lower == "volume_down" || lower == "mute" || lower.startsWith("volume_set:")) {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return VerifiedActionResult(false, "MEDIA_CONTROL", "Audio service unavailable.", "no_audio_manager")

            val stream = AudioManager.STREAM_MUSIC
            val maxVol = audioManager.getStreamMaxVolume(stream)

            when {
                lower == "volume_up" -> audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, 0)
                lower == "volume_down" -> audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, 0)
                lower == "mute" -> audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
                lower.startsWith("volume_set:") -> {
                    val pct = lower.substringAfter("volume_set:").toIntOrNull()?.coerceIn(0, 100) ?: 50
                    val targetIdx = ((pct / 100.0) * maxVol).roundToInt().coerceIn(0, maxVol)
                    audioManager.setStreamVolume(stream, targetIdx, 0)
                }
            }

            val actualVol = audioManager.getStreamVolume(stream)
            val actualPct = if (maxVol > 0) ((actualVol * 100.0) / maxVol).roundToInt() else 0
            val feedback = if (lower == "mute" || actualVol == 0) "Muted." else "Volume at $actualPct percent."
            return VerifiedActionResult(true, "MEDIA_CONTROL", feedback, "vol=$actualVol/$maxVol ($actualPct%)")
        }

        val keycode = when (lower) {
            "play", "pause", "toggle" -> 85 // KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> 87 // KEYCODE_MEDIA_NEXT
            "previous" -> 88 // KEYCODE_MEDIA_PREVIOUS
            else -> 85
        }
        val ok = executeRootCommand("input keyevent $keycode")
        return VerifiedActionResult(ok, "MEDIA_CONTROL", fallbackReply ?: if (ok) "Done." else "Media control failed.", "keyevent=$keycode")
    }

    private fun executeRootCommand(cmd: String): Boolean {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            val exitCode = process.waitFor()
            Log.d(TAG, "Executed root cmd: [$cmd] -> exit: $exitCode")
            exitCode == 0
        } catch (e: Exception) {
            Log.w(TAG, "Root execution failed for: $cmd", e)
            false
        }
    }

    private fun safeStartActivity(intent: Intent): Boolean {
        return try {
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start activity for intent: $intent", e)
            false
        }
    }

    private fun findFileRecursive(dir: File, query: String, maxDepth: Int): File? {
        if (maxDepth <= 0 || !dir.isDirectory || !dir.canRead()) return null
        val files = dir.listFiles() ?: return null
        for (f in files) {
            if (f.isFile && f.name.lowercase().contains(query)) {
                return f
            } else if (f.isDirectory && !f.name.startsWith(".")) {
                val found = findFileRecursive(f, query, maxDepth - 1)
                if (found != null) return found
            }
        }
        return null
    }

    private fun parseTimeToTimestamp(timeStr: String): Long {
        val parts = timeStr.split(":")
        val hour = parts.getOrNull(0)?.toIntOrNull() ?: 12
        val minute = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val cal = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, hour)
            set(java.util.Calendar.MINUTE, minute)
            set(java.util.Calendar.SECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) {
                add(java.util.Calendar.DAY_OF_YEAR, 1)
            }
        }
        return cal.timeInMillis
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = "Friday Reminders"
            val importance = NotificationManager.IMPORTANCE_HIGH
            val channel = NotificationChannel(NOTIF_CHANNEL_ID, name, importance)
            val notifManager = context.getSystemService(NotificationManager::class.java)
            notifManager?.createNotificationChannel(channel)
        }
    }

    companion object {
        fun isRootAvailable(): Boolean {
            return try {
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", "id"))
                val exit = p.waitFor()
                exit == 0
            } catch (e: Exception) {
                false
            }
        }
    }
}

/**
 * BroadcastReceiver for local exact alarms/reminders.
 */
class ReminderReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val task = intent.getStringExtra("reminder_task") ?: "Reminder"
        val notifManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(context, "friday_reminders")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Friday Reminder")
            .setContentText(task)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        notifManager.notify(task.hashCode(), notif)
    }
}
