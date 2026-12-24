package com.friday.assistant.voice

import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * Minimal RecognitionService companion required by Android's VoiceInteractionService contract.
 * Actual offline ASR runs inside RelayPipelineManager (sherpa-onnx Zipformer / Kroko 2025).
 */
class FridayRecognitionService : RecognitionService() {
    companion object {
        private const val TAG = "FridayRecognitionSvc"
    }

    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        Log.d(TAG, "onStartListening invoked")
        try {
            listener?.readyForSpeech(Bundle())
            listener?.beginningOfSpeech()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to notify recognition callback", e)
        }
    }

    override fun onCancel(listener: Callback?) {
        Log.d(TAG, "onCancel invoked")
        try {
            listener?.error(SpeechRecognizer.ERROR_CLIENT)
        } catch (_: Exception) {}
    }

    override fun onStopListening(listener: Callback?) {
        Log.d(TAG, "onStopListening invoked")
        try {
            listener?.endOfSpeech()
        } catch (_: Exception) {}
    }
}
