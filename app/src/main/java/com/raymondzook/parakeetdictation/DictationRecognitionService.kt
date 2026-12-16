package com.raymondzook.parakeetdictation

import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * System speech-recognition provider. Any app/keyboard using Android's
 * standard SpeechRecognizer API gets on-device Parakeet transcription when
 * this is selected as the default voice recognizer.
 *
 * Exactly one terminal callback (results or error) is delivered per session.
 */
class DictationRecognitionService : RecognitionService() {

    companion object {
        private const val TAG = "RecognitionSvc"
    }

    private var callback: Callback? = null
    private var accumulated: String = ""
    private val terminalDelivered = AtomicBoolean(true)

    override fun onStartListening(recognizerIntent: Intent?, callback: Callback?) {
        // Cancel any previous session first.
        if (DictationEngine.isRecording) {
            deliverError(SpeechRecognizer.ERROR_CLIENT)
            DictationEngine.stop()
        }
        this.callback = callback
        accumulated = ""
        terminalDelivered.set(false)

        safeCallback { it.readyForSpeech(Bundle()) }
        safeCallback { it.beginningOfSpeech() }

        val started = DictationEngine.start(this, object : DictationEngine.Listener {
            override fun onSegment(text: String) {
                accumulated = DictationEngine.joinText(accumulated, text)
                val partial = Bundle().apply {
                    putStringArrayList(
                        SpeechRecognizer.RESULTS_RECOGNITION,
                        arrayListOf(accumulated)
                    )
                }
                safeCallback { it.partialResults(partial) }
            }

            override fun onRecordingChanged(recording: Boolean) {
                // Terminal delivery happens in stop/cancel paths.
            }

            override fun onError(message: String) {
                Log.w(TAG, "engine error: $message")
                deliverError(mapError(message))
            }
        })
        if (!started) {
            deliverError(SpeechRecognizer.ERROR_CLIENT)
        }
    }

    override fun onStopListening(callback: Callback?) {
        if (callback != null) this.callback = callback
        safeCallback { it.endOfSpeech() }
        DictationEngine.stop {
            deliverResults()
        }
    }

    override fun onCancel(callback: Callback?) {
        if (callback != null) this.callback = callback
        DictationEngine.stop {
            deliverError(SpeechRecognizer.ERROR_CLIENT)
        }
    }

    override fun onDestroy() {
        if (DictationEngine.isRecording) DictationEngine.stop()
        super.onDestroy()
    }

    private fun deliverResults() {
        if (!terminalDelivered.compareAndSet(false, true)) return
        val text = accumulated.trim()
        if (text.isEmpty()) {
            safeCallback { it.error(SpeechRecognizer.ERROR_NO_MATCH) }
            return
        }
        val results = Bundle().apply {
            putStringArrayList(
                SpeechRecognizer.RESULTS_RECOGNITION,
                arrayListOf(text)
            )
            putFloatArray(
                SpeechRecognizer.CONFIDENCE_SCORES,
                floatArrayOf(0.9f)
            )
        }
        safeCallback { it.results(results) }
    }

    private fun deliverError(code: Int) {
        if (!terminalDelivered.compareAndSet(false, true)) return
        safeCallback { it.error(code) }
    }

    private fun mapError(message: String): Int {
        val lower = message.lowercase()
        return when {
            "permission" in lower -> SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
            "microphone" in lower || "audio" in lower -> SpeechRecognizer.ERROR_AUDIO
            "model" in lower -> SpeechRecognizer.ERROR_SERVER
            else -> SpeechRecognizer.ERROR_CLIENT
        }
    }

    private inline fun safeCallback(block: (Callback) -> Unit) {
        val cb = callback ?: return
        try {
            block(cb)
        } catch (e: Throwable) {
            Log.w(TAG, "callback failed", e)
        }
    }
}
