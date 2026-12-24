package com.friday.assistant.voice

import android.service.voice.VoiceInteractionService
import android.util.Log

/**
 * System-level VoiceInteractionService enabling Project F.R.I.D.A.Y.
 * as a true Default Digital Assistant replacement (power-button / swipe-corner gesture).
 */
class FridayVoiceInteractionService : VoiceInteractionService() {
    companion object {
        private const val TAG = "FridayVoiceService"
    }

    override fun onReady() {
        super.onReady()
        Log.i(TAG, "FridayVoiceInteractionService ready.")
    }

    override fun onShutdown() {
        Log.i(TAG, "FridayVoiceInteractionService shutting down.")
        super.onShutdown()
    }
}
