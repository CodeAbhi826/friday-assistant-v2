package com.friday.assistant.nlu

import com.friday.assistant.model.FridayCommand
import com.friday.assistant.model.FridayState
import java.util.Locale

/**
 * Tier 0 Canonicalizer + Tier 1 Deterministic Slot Router.
 * Resolves high-frequency device commands with zero neural inference latency.
 * Returns null when a transcript requires Stage 2 (18M Friday Brain) fallback.
 */
class DeterministicCommandRouter(private val appCatalog: AppCatalogIndex) {

    private val numberWords = mapOf(
        "zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4,
        "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9,
        "ten" to 10, "eleven" to 11, "twelve" to 12, "thirteen" to 13,
        "fourteen" to 14, "fifteen" to 15, "twenty" to 20, "thirty" to 30,
        "forty" to 40, "forty five" to 45, "fifty" to 50, "sixty" to 60
    )

    fun route(rawTranscript: String, priorState: FridayState? = null): FridayCommand? {
        if (priorState != null) {
            return null
        }

        val text = canonicalize(rawTranscript)
        if (text.isEmpty()) return null

        routeVolume(text)?.let { return it }
        routeHardwareToggle(text)?.let { return it }
        routeMediaControl(text)?.let { return it }
        routeTimer(text)?.let { return it }
        routeAlarm(text)?.let { return it }
        routeAppSearch(text)?.let { return it }
        routeOpenApp(text)?.let { return it }

        return null
    }

    /**
     * Tier 0 Canonicalizer: strips wake words/politeness and normalizes hardware synonyms.
     */
    fun canonicalize(raw: String): String {
        var s = raw.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9:%\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        val prefixes = listOf(
            "hey friday ", "ok friday ", "okay friday ", "friday ",
            "please ", "can you ", "could you ", "would you "
        )
        var changed = true
        while (changed) {
            changed = false
            for (p in prefixes) {
                if (s.startsWith(p)) {
                    s = s.removePrefix(p).trim()
                    changed = true
                }
            }
        }
        s = s.removeSuffix(" please").trim()

        s = s.replace(Regex("\\b(torch|flash light)\\b"), "flashlight")
            .replace(Regex("\\b(wi fi|wifi)\\b"), "wifi")
            .replace(Regex("\\bdo not disturb\\b"), "dnd")
            .replace(Regex("\\bcellular data\\b"), "mobile data")
            .replace(Regex("\\bblue tooth\\b"), "bluetooth")

        return s
    }

    private fun routeVolume(text: String): FridayCommand? {
        val setMatch = Regex("""^(?:set\s+)?(?:the\s+)?volume\s+(?:to\s+)?(\d{1,3})\s*(?:%|percent)?$""")
            .find(text)
        if (setMatch != null) {
            val pct = setMatch.groupValues[1].toIntOrNull()?.coerceIn(0, 100) ?: return null
            return FridayCommand(
                intent = "MEDIA_CONTROL",
                status = "COMPLETE",
                action = "volume_set:$pct",
                reply = "Setting volume to $pct percent."
            )
        }

        return when {
            text in setOf(
                "volume up", "turn up volume", "turn up the volume",
                "turn volume up", "increase volume", "raise volume", "louder"
            ) -> FridayCommand(
                intent = "MEDIA_CONTROL",
                status = "COMPLETE",
                action = "volume_up",
                reply = "Volume up."
            )

            text in setOf(
                "volume down", "turn down volume", "turn down the volume",
                "turn volume down", "decrease volume", "lower volume", "quieter", "softer"
            ) -> FridayCommand(
                intent = "MEDIA_CONTROL",
                status = "COMPLETE",
                action = "volume_down",
                reply = "Volume down."
            )

            text in setOf("mute", "mute volume", "mute the volume", "mute audio") -> FridayCommand(
                intent = "MEDIA_CONTROL",
                status = "COMPLETE",
                action = "mute",
                reply = "Muted."
            )

            else -> null
        }
    }

    private fun routeHardwareToggle(text: String): FridayCommand? {
        val patterns = listOf(
            Regex("""^(?:turn|switch)\s+(on|off)\s+(?:the\s+)?(.+)$""") to false,
            Regex("""^(?:turn|switch)\s+(?:the\s+)?(.+?)\s+(on|off)$""") to true,
            Regex("""^(enable|disable)\s+(?:the\s+)?(.+)$""") to false,
            Regex("""^(.+?)\s+(on|off)$""") to true
        )

        for ((regex, targetFirst) in patterns) {
            val match = regex.find(text) ?: continue
            val rawState = if (targetFirst) match.groupValues[2] else match.groupValues[1]
            val rawTarget = (if (targetFirst) match.groupValues[1] else match.groupValues[2]).trim()

            val state = when (rawState) {
                "on", "enable" -> "on"
                "off", "disable" -> "off"
                else -> continue
            }

            val (settingKey, displayName) = when (rawTarget) {
                "flashlight" -> "flashlight" to "flashlight"
                "bluetooth" -> "bluetooth" to "Bluetooth"
                "wifi" -> "wifi" to "Wi-Fi"
                "mobile data", "data" -> "mobile_data" to "mobile data"
                "dnd" -> "dnd" to "Do Not Disturb"
                else -> continue
            }

            return FridayCommand(
                intent = "SYSTEM_TOGGLE",
                status = "COMPLETE",
                setting = settingKey,
                state = state,
                reply = "Turning $state $displayName."
            )
        }

        return null
    }

    private fun routeMediaControl(text: String): FridayCommand? {
        return when (text) {
            "pause", "pause music", "pause the music", "stop music", "stop the music" ->
                FridayCommand(intent = "MEDIA_CONTROL", status = "COMPLETE", action = "pause", reply = "Paused.")

            "play", "play music", "resume", "resume music", "unpause" ->
                FridayCommand(intent = "MEDIA_CONTROL", status = "COMPLETE", action = "play", reply = "Playing.")

            "next", "next song", "next track", "skip", "skip song", "skip track" ->
                FridayCommand(intent = "MEDIA_CONTROL", status = "COMPLETE", action = "next", reply = "Next track.")

            "previous", "previous song", "previous track", "last song", "go back" ->
                FridayCommand(intent = "MEDIA_CONTROL", status = "COMPLETE", action = "previous", reply = "Previous track.")

            else -> null
        }
    }

    private fun routeTimer(text: String): FridayCommand? {
        val regex = Regex("""^(?:set\s+(?:a\s+)?)?timer\s+(?:for\s+)?([a-z0-9\s]+?)\s+(seconds?|secs?|minutes?|mins?|hours?|hrs?)$""")
        val match = regex.find(text) ?: return null

        val amountRaw = match.groupValues[1].trim()
        val unitRaw = match.groupValues[2]
        val amount = amountRaw.toLongOrNull() ?: numberWords[amountRaw]?.toLong() ?: return null
        if (amount <= 0) return null

        val (seconds, unitName) = when {
            unitRaw.startsWith("sec") -> amount to if (amount == 1L) "second" else "seconds"
            unitRaw.startsWith("min") -> amount * 60L to if (amount == 1L) "minute" else "minutes"
            unitRaw.startsWith("h") -> amount * 3600L to if (amount == 1L) "hour" else "hours"
            else -> return null
        }

        return FridayCommand(
            intent = "SET_TIMER",
            status = "COMPLETE",
            seconds = seconds,
            label = "timer",
            reply = "Timer set for $amount $unitName."
        )
    }

    private fun routeAlarm(text: String): FridayCommand? {
        val regex = Regex("""^(?:set\s+(?:an\s+)?alarm\s+for|wake\s+me\s+up\s+at)\s+(\d{1,2})(?::(\d{2}))?\s*(am|pm)?$""")
        val match = regex.find(text) ?: return null

        var hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].ifEmpty { "0" }.toIntOrNull() ?: return null
        val meridiem = match.groupValues[3]

        if (minute !in 0..59) return null

        if (meridiem.isNotEmpty()) {
            if (hour !in 1..12) return null
            if (meridiem == "pm" && hour < 12) hour += 12
            if (meridiem == "am" && hour == 12) hour = 0
        } else if (hour !in 0..23) {
            return null
        }

        val displayHour = when {
            hour == 0 -> 12
            hour > 12 -> hour - 12
            else -> hour
        }
        val displayMeridiem = if (hour >= 12) "PM" else "AM"
        val displayMin = String.format(Locale.ROOT, "%02d", minute)

        return FridayCommand(
            intent = "SET_ALARM",
            status = "COMPLETE",
            hour = hour,
            minute = minute,
            label = "alarm",
            reply = "Alarm set for $displayHour:$displayMin $displayMeridiem."
        )
    }

    private fun routeAppSearch(text: String): FridayCommand? {
        val openAndSearch = Regex("""^(?:open|launch)\s+(.+?)\s+and\s+search\s+(?:for\s+)?(.+)$""").find(text)
        val searchAppFor = Regex("""^search\s+(.+?)\s+for\s+(.+)$""").find(text)
        val searchForOn = Regex("""^search\s+(?:for\s+)?(.+?)\s+(?:on|in)\s+(.+)$""").find(text)

        val (appRaw, query) = when {
            openAndSearch != null -> openAndSearch.groupValues[1].trim() to openAndSearch.groupValues[2].trim()
            searchAppFor != null -> searchAppFor.groupValues[1].trim() to searchAppFor.groupValues[2].trim()
            searchForOn != null -> searchForOn.groupValues[2].trim() to searchForOn.groupValues[1].trim()
            else -> return null
        }

        if (appRaw.isEmpty() || query.isEmpty()) return null

        return when (val match = appCatalog.resolve(appRaw)) {
            is AppMatchResult.Confident -> FridayCommand(
                intent = "APP_SEARCH",
                status = "COMPLETE",
                app = match.entry.label,
                query = query,
                reply = "Searching ${match.entry.label} for $query."
            )
            is AppMatchResult.Ambiguous -> {
                val options = match.candidates.take(2).joinToString(" or ") { it.label }
                FridayCommand(
                    intent = "OUT_OF_CONTEXT",
                    status = "COMPLETE",
                    reply = "Did you mean $options?"
                )
            }
            is AppMatchResult.NotFound -> FridayCommand(
                intent = "OUT_OF_CONTEXT",
                status = "COMPLETE",
                reply = "$appRaw isn't installed on this device."
            )
        }
    }

    private fun routeOpenApp(text: String): FridayCommand? {
        val match = Regex("""^(?:open|launch|start)\s+(.+)$""").find(text) ?: return null
        val appRaw = match.groupValues[1].trim()
        if (appRaw.isEmpty()) return null

        return when (val result = appCatalog.resolve(appRaw)) {
            is AppMatchResult.Confident -> FridayCommand(
                intent = "OPEN_APP",
                status = "COMPLETE",
                app = result.entry.label,
                reply = "Opening ${result.entry.label}."
            )
            is AppMatchResult.Ambiguous -> {
                val options = result.candidates.take(2).joinToString(" or ") { it.label }
                FridayCommand(
                    intent = "OUT_OF_CONTEXT",
                    status = "COMPLETE",
                    reply = "Did you mean $options?"
                )
            }
            is AppMatchResult.NotFound -> FridayCommand(
                intent = "OUT_OF_CONTEXT",
                status = "COMPLETE",
                reply = "$appRaw isn't installed on this device."
            )
        }
    }
}
