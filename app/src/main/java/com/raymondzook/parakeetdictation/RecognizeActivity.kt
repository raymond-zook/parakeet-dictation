package com.raymondzook.parakeetdictation

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Handles android.speech.action.RECOGNIZE_SPEECH: dictate, tap Done,
 * transcript returns via RecognizerIntent.EXTRA_RESULTS.
 */
class RecognizeActivity : Activity() {

    private var transcriptView: TextView? = null
    private var accumulated: String = ""
    private val handler = Handler(Looper.getMainLooper())
    private var finished = false

    private val timeoutRunnable = Runnable { finishWithResult() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(56, 56, 56, 56)
        }
        val title = TextView(this).apply {
            text = "🎤 Parakeet Dictation"
            textSize = 20f
            setTextColor(Color.parseColor("#ECEFF1"))
            gravity = Gravity.CENTER
        }
        transcriptView = TextView(this).apply {
            text = "Listening… speak now"
            textSize = 17f
            setTextColor(Color.parseColor("#B0BEC5"))
            gravity = Gravity.CENTER
            setPadding(0, 40, 0, 40)
        }
        val doneButton = Button(this).apply {
            text = "Done"
            textSize = 18f
            setOnClickListener { finishWithResult() }
        }
        val cancelButton = Button(this).apply {
            text = "Cancel"
            setOnClickListener {
                finished = true
                handler.removeCallbacks(timeoutRunnable)
                DictationEngine.stop()
                setResult(RESULT_CANCELED)
                finish()
            }
        }
        layout.addView(title)
        layout.addView(transcriptView)
        layout.addView(doneButton)
        layout.addView(cancelButton)
        setContentView(layout)

        val started = DictationEngine.start(this, object : DictationEngine.Listener {
            override fun onSegment(text: String) {
                accumulated = DictationEngine.joinText(accumulated, text)
                transcriptView?.text = accumulated
            }

            override fun onRecordingChanged(recording: Boolean) {
                // UI is driven by Done/Cancel/timeout.
            }

            override fun onError(message: String) {
                transcriptView?.text = message
            }
        })
        if (!started) {
            transcriptView?.text = "Could not start dictation"
        }
        // Safety timeout so the mic is never held indefinitely.
        handler.postDelayed(timeoutRunnable, 120_000)
    }

    override fun onDestroy() {
        handler.removeCallbacks(timeoutRunnable)
        if (!finished && DictationEngine.isRecording) {
            DictationEngine.stop()
        }
        super.onDestroy()
    }

    private fun finishWithResult() {
        if (finished) return
        finished = true
        handler.removeCallbacks(timeoutRunnable)
        DictationEngine.stop {
            val text = accumulated.trim()
            if (text.isEmpty()) {
                setResult(RESULT_CANCELED)
            } else {
                val result = Intent().apply {
                    putStringArrayListExtra(
                        RecognizerIntent.EXTRA_RESULTS,
                        arrayListOf(text)
                    )
                    putExtra(
                        RecognizerIntent.EXTRA_CONFIDENCE_SCORES,
                        floatArrayOf(0.9f)
                    )
                }
                setResult(RESULT_OK, result)
            }
            finish()
        }
    }
}
