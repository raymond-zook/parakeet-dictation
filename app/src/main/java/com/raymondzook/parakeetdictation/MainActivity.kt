package com.raymondzook.parakeetdictation

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Setup checklist + test dictation. Plain Views, programmatic layout.
 */
class MainActivity : Activity() {

    private var statusView: TextView? = null
    private var progressBar: ProgressBar? = null
    private var downloadButton: Button? = null
    private var transcriptView: TextView? = null
    private var testButton: Button? = null
    private var hotwordsEdit: EditText? = null
    private var testTranscript: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildLayout())
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshStatus()
    }

    // ------------------------------------------------------------------ UI

    private fun buildLayout(): ScrollView {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 64)
        }

        root.addView(title("Parakeet Dictation"))
        root.addView(body(
            "Fully offline voice-to-text (NVIDIA Parakeet TDT 0.6B) that works " +
                "on top of Samsung Keyboard via the side button or floating mic."
        ))

        statusView = body("")
        root.addView(statusView)

        progressBar = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
            visibility = ProgressBar.GONE
        }
        root.addView(progressBar)

        root.addView(section("1. Model"))
        downloadButton = button("Download model (~482 MB, one time)") {
            startModelDownload()
        }
        root.addView(downloadButton)

        root.addView(section("2. Permissions"))
        root.addView(button("Grant microphone permission") {
            requestPermissions(
                arrayOf(Manifest.permission.RECORD_AUDIO),
                REQUEST_MIC
            )
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    REQUEST_NOTIFICATIONS
                )
            }
        })
        root.addView(button("Enable accessibility service (bubble + typing)") {
            openSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        root.addView(button("Allow display over other apps") {
            openSettings(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        })
        root.addView(button("Enable Parakeet keyboard (voice IME)") {
            openSettings(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        })
        root.addView(button("Show keyboard picker") {
            try {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE)
                    as InputMethodManager
                imm.showInputMethodPicker()
            } catch (e: Throwable) {
                toast("Keyboard picker unavailable")
            }
        })
        root.addView(button("Allow unrestricted battery use") {
            try {
                val intent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            } catch (e: Throwable) {
                openSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        })

        root.addView(section("3. Samsung + side button setup"))
        root.addView(body(
            "Samsung Keyboard's mic button can only use Samsung or Google " +
                "voice input — no third-party app can appear in that menu. " +
                "Instead:\n\n" +
                "1. Settings → General management → Samsung Keyboard settings " +
                "→ Voice input → select \"None\" (frees the side button).\n" +
                "2. Good Lock → RegiStar → Side key long press → open app " +
                "shortcut \"Dictate\" (Parakeet Dictation).\n" +
                "3. Now: keyboard open + long-press = Parakeet dictation; " +
                "keyboard closed + long-press = Gemini, as before.\n\n" +
                "Or just tap the floating 🎤 bubble that appears whenever " +
                "the keyboard is open. Drag it to move it."
        ))

        root.addView(section("4. Custom vocabulary (hotwords)"))
        root.addView(body(
            "One name/phrase per line. These get boosted during recognition " +
                "(best-effort; takes effect next time the model loads)."
        ))
        hotwordsEdit = EditText(this).apply {
            hint = "e.g.\nNew Bloomfield\nLakepointe\nRaymond Zook"
            minLines = 3
            setText(Prefs.hotwords(this@MainActivity))
            setTextColor(Color.parseColor("#ECEFF1"))
            setHintTextColor(Color.parseColor("#78909C"))
        }
        root.addView(hotwordsEdit)
        root.addView(button("Save vocabulary") {
            Prefs.setHotwords(this, hotwordsEdit?.text?.toString() ?: "")
            toast("Saved — applies on next model load")
        })

        root.addView(section("5. Test dictation"))
        transcriptView = body("(transcript will appear here)")
        root.addView(transcriptView)
        testButton = button("🎤  Start test dictation") { toggleTestDictation() }
        root.addView(testButton)

        root.addView(section("Spoken commands"))
        root.addView(body(
            "End a sentence with \"new line\" or \"new paragraph\". " +
                "Punctuation and capitalization are automatic."
        ))

        return ScrollView(this).apply { addView(root) }
    }

    private fun title(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 26f
        setTextColor(Color.parseColor("#ECEFF1"))
        setPadding(0, 0, 0, 16)
    }

    private fun section(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 19f
        setTextColor(Color.parseColor("#4FC3F7"))
        setPadding(0, 44, 0, 12)
    }

    private fun body(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 15f
        setTextColor(Color.parseColor("#CFD8DC"))
        setPadding(0, 6, 0, 6)
    }

    private fun button(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            gravity = Gravity.CENTER
            setOnClickListener { onClick() }
        }

    // -------------------------------------------------------------- actions

    private fun refreshStatus() {
        val modelReady = ModelManager.isModelReady(this)
        val micGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val accessibilityOn = DictationAccessibilityService.instance != null
        val overlayOn = Settings.canDrawOverlays(this)
        val batteryOk = try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (e: Throwable) {
            false
        }
        val currentIme = Settings.Secure.getString(
            contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD
        ) ?: ""
        val samsungKeyboard = currentIme.contains("samsung", ignoreCase = true) ||
            currentIme.contains("honeyboard", ignoreCase = true)

        val lines = mutableListOf<String>()
        lines.add(check(modelReady) + " Model downloaded")
        lines.add(check(micGranted) + " Microphone permission")
        lines.add(check(accessibilityOn) + " Accessibility service")
        lines.add(check(overlayOn) + " Display over other apps")
        lines.add(check(batteryOk) + " Unrestricted battery")
        if (samsungKeyboard) {
            lines.add(
                "ℹ Samsung Keyboard is your keyboard. Its mic button can't " +
                    "be replaced — use the side button or floating bubble."
            )
        }
        statusView?.text = lines.joinToString("\n")
        downloadButton?.isEnabled = !modelReady && !ModelManager.isBusy()
        downloadButton?.text = if (modelReady) {
            "Model ready ✓"
        } else {
            "Download model (~482 MB, one time)"
        }
    }

    private fun check(ok: Boolean): String = if (ok) "✓" else "✗"

    private fun startModelDownload() {
        progressBar?.visibility = ProgressBar.VISIBLE
        progressBar?.progress = 0
        downloadButton?.isEnabled = false
        ModelManager.downloadModel(
            this,
            onProgress = { percent, message ->
                runOnUiThread {
                    if (percent >= 0) progressBar?.progress = percent
                    statusView?.text = message
                }
            },
            onDone = { success, message ->
                runOnUiThread {
                    progressBar?.visibility = ProgressBar.GONE
                    toast(message)
                    refreshStatus()
                    if (success) {
                        // Warm the model so first dictation is fast.
                        DictationEngine.ensureLoaded(this) { _, _ -> }
                    }
                }
            }
        )
    }

    private fun toggleTestDictation() {
        if (DictationEngine.isRecording) {
            DictationEngine.stop { updateTestButton() }
            updateTestButton()
            return
        }
        testTranscript = ""
        transcriptView?.text = "Listening… speak now"
        val started = DictationEngine.start(this, object : DictationEngine.Listener {
            override fun onSegment(text: String) {
                testTranscript = DictationEngine.joinText(testTranscript, text)
                transcriptView?.text = testTranscript
            }

            override fun onRecordingChanged(recording: Boolean) {
                updateTestButton()
            }

            override fun onError(message: String) {
                transcriptView?.text = message
                updateTestButton()
            }
        })
        if (!started) updateTestButton()
        updateTestButton()
    }

    private fun updateTestButton() {
        testButton?.text = if (DictationEngine.isRecording) {
            "⏹  Stop test dictation"
        } else {
            "🎤  Start test dictation"
        }
    }

    private fun openSettings(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: Throwable) {
            toast("Could not open settings")
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        private const val REQUEST_MIC = 1001
        private const val REQUEST_NOTIFICATIONS = 1002
    }
}
