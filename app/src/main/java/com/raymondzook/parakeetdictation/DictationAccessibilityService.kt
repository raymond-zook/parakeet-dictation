package com.raymondzook.parakeetdictation

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import kotlin.math.abs

/**
 * Watches for the on-screen keyboard (IME window), shows a floating mic
 * bubble only while the keyboard is up, and injects dictated text into the
 * focused editable field. This is what lets dictation work on top of
 * Samsung Keyboard, whose own mic button cannot be replaced.
 *
 * No dictated text is stored, logged, or transmitted.
 */
class DictationAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "DictationA11y"

        @Volatile
        var instance: DictationAccessibilityService? = null
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var bubbleView: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null

    @Volatile
    private var keyboardOpen: Boolean = false

    private var dictatingFromBubble: Boolean = false
    private var accumulated: String = ""

    private val keyboardCheckRunnable = Runnable { updateKeyboardState() }

    // -------------------------------------------------------------- lifecycle

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        scheduleKeyboardCheck()
    }

    override fun onDestroy() {
        hideBubble()
        if (dictatingFromBubble) {
            DictationEngine.stop()
            dictatingFromBubble = false
        }
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {
        // Required override; nothing to interrupt.
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Debounce: window events arrive in bursts while the IME animates.
        scheduleKeyboardCheck()
    }

    private fun scheduleKeyboardCheck() {
        handler.removeCallbacks(keyboardCheckRunnable)
        handler.postDelayed(keyboardCheckRunnable, 150)
    }

    fun isKeyboardOpen(): Boolean {
        // Live check (used by the side-button trampoline) plus cached state.
        return try {
            windows?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
        } catch (e: Throwable) {
            Log.w(TAG, "windows check failed", e)
            keyboardOpen
        }
    }

    private fun updateKeyboardState() {
        val open = isKeyboardOpen()
        if (open == keyboardOpen) {
            if (open) showBubble() else if (!dictatingFromBubble) hideBubble()
            return
        }
        keyboardOpen = open
        if (open) {
            showBubble()
        } else if (!dictatingFromBubble) {
            hideBubble()
        }
    }

    // ---------------------------------------------------------------- bubble

    private fun showBubble() {
        if (bubbleView != null) return
        val wm = windowManager ?: return
        try {
            val bubble = TextView(this).apply {
                text = "🎤"
                textSize = 22f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                background = bubbleBackground(recording = false)
                setPadding(28, 20, 28, 20)
                contentDescription = "Parakeet dictation button"
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = Prefs.bubbleX(this@DictationAccessibilityService)
                y = Prefs.bubbleY(this@DictationAccessibilityService)
            }
            attachDragAndTap(bubble, params)
            wm.addView(bubble, params)
            bubbleView = bubble
            bubbleParams = params
            updateBubbleAppearance()
        } catch (e: Throwable) {
            Log.e(TAG, "showBubble failed", e)
        }
    }

    private fun hideBubble() {
        val bubble = bubbleView ?: return
        try {
            windowManager?.removeView(bubble)
        } catch (e: Throwable) {
            Log.w(TAG, "hideBubble failed", e)
        }
        bubbleView = null
        bubbleParams = null
    }

    private fun bubbleBackground(recording: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (recording) Color.parseColor("#C62828") else Color.parseColor("#1565C0"))
            setStroke(3, Color.WHITE)
        }
    }

    private fun updateBubbleAppearance() {
        val bubble = bubbleView ?: return
        val recording = DictationEngine.isRecording && dictatingFromBubble
        bubble.text = if (recording) "⏹" else "🎤"
        bubble.background = bubbleBackground(recording)
    }

    private fun attachDragAndTap(view: View, params: WindowManager.LayoutParams) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    if (moved) {
                        params.x = startX + dx
                        params.y = startY + dy
                        try {
                            windowManager?.updateViewLayout(view, params)
                        } catch (e: Throwable) {
                            Log.w(TAG, "bubble drag update failed", e)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        Prefs.setBubblePosition(this, params.x, params.y)
                    } else {
                        toggleDictation()
                    }
                    true
                }
                else -> false
            }
        }
    }

    // ------------------------------------------------------------- dictation

    /** Called by the side-button trampoline and bubble taps. */
    fun toggleDictation() {
        if (DictationEngine.isRecording) {
            stopDictation()
        } else {
            startDictation()
        }
    }

    fun startDictation() {
        if (DictationEngine.isRecording) return
        accumulated = ""
        dictatingFromBubble = true
        showBubble()
        vibrate(40)
        val started = DictationEngine.start(this, object : DictationEngine.Listener {
            override fun onSegment(text: String) {
                accumulated = DictationEngine.joinText(accumulated, text)
                injectText(text)
            }

            override fun onRecordingChanged(recording: Boolean) {
                updateBubbleAppearance()
                if (!recording) {
                    dictatingFromBubble = false
                    if (!isKeyboardOpen()) hideBubble()
                }
            }

            override fun onError(message: String) {
                Log.w(TAG, "dictation error: $message")
                dictatingFromBubble = false
                updateBubbleAppearance()
            }
        })
        if (!started) {
            dictatingFromBubble = false
        }
        updateBubbleAppearance()
    }

    fun stopDictation() {
        vibrate(25)
        DictationEngine.stop {
            dictatingFromBubble = false
            updateBubbleAppearance()
            if (!isKeyboardOpen()) hideBubble()
        }
    }

    private fun vibrate(ms: Long) {
        try {
            val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(
                    VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(ms)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "vibrate failed", e)
        }
    }

    // ---------------------------------------------------------- text inject

    /**
     * Inserts one dictated segment at the cursor of the focused editable
     * field. Retries a few times because focus can lag behind the keyboard.
     * Blank segments are ignored. Password fields get text inserted like any
     * other field (user explicitly dictated), but nothing is ever stored.
     */
    private fun injectText(segment: String) {
        if (segment.isBlank() && !segment.contains("\n")) return
        injectWithRetry(segment, attempt = 0)
    }

    private fun injectWithRetry(segment: String, attempt: Int) {
        if (tryInject(segment)) return
        val delays = longArrayOf(300, 800)
        if (attempt < delays.size) {
            handler.postDelayed({ injectWithRetry(segment, attempt + 1) }, delays[attempt])
        } else {
            Log.w(TAG, "text injection failed after retries")
        }
    }

    private fun tryInject(segment: String): Boolean {
        val node = findFocusedEditable() ?: return false
        try {
            val currentText = node.text?.toString()
            if (currentText == null) {
                // Text unreadable (some apps hide it): clipboard + paste.
                return pasteViaClipboard(node, segment)
            }
            var selStart = node.textSelectionStart
            var selEnd = node.textSelectionEnd
            if (selStart < 0 || selStart > currentText.length) selStart = currentText.length
            if (selEnd < selStart || selEnd > currentText.length) selEnd = selStart

            // Add a separating space when splicing mid-text after a word.
            var insert = segment
            if (selStart > 0 && !currentText[selStart - 1].isWhitespace() &&
                !insert.startsWith("\n") && !insert.startsWith(" ")
            ) {
                insert = " $insert"
            }
            val newText = currentText.substring(0, selStart) + insert +
                currentText.substring(selEnd)
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    newText
                )
            }
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (!ok) return pasteViaClipboard(node, segment)
            val cursor = selStart + insert.length
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
            return true
        } catch (e: Throwable) {
            Log.w(TAG, "tryInject failed", e)
            return false
        } finally {
            try {
                @Suppress("DEPRECATION")
                node.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    private fun pasteViaClipboard(node: AccessibilityNodeInfo, segment: String): Boolean {
        return try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val previous = try {
                clipboard.primaryClip
            } catch (_: Throwable) {
                null
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("dictation", segment))
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            // Restore the user's clipboard shortly after the paste lands.
            handler.postDelayed({
                try {
                    if (previous != null) {
                        clipboard.setPrimaryClip(previous)
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        clipboard.clearPrimaryClip()
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "clipboard restore failed", e)
                }
            }, 600)
            ok
        } catch (e: Throwable) {
            Log.w(TAG, "pasteViaClipboard failed", e)
            false
        }
    }

    private fun findFocusedEditable(): AccessibilityNodeInfo? {
        try {
            val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) return focused
            if (focused != null) {
                @Suppress("DEPRECATION")
                focused.recycle()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "findFocus failed", e)
        }
        try {
            val root = rootInActiveWindow ?: return null
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) return focused
            if (focused != null) {
                @Suppress("DEPRECATION")
                focused.recycle()
            }
            @Suppress("DEPRECATION")
            root.recycle()
        } catch (e: Throwable) {
            Log.w(TAG, "root findFocus failed", e)
        }
        return null
    }
}
