package com.raymondzook.parakeetdictation

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Singleton offline dictation engine: AudioRecord -> Silero VAD segmentation ->
 * NVIDIA Parakeet TDT 0.6B v2 (int8) via sherpa-onnx, one decode per speech
 * segment on a single-thread executor (order preserved).
 *
 * Battery design:
 * - No wakelock except a timed PARTIAL_WAKE_LOCK during an active session.
 * - No polling anywhere; audio thread blocks on AudioRecord.read.
 * - Recognizer + VAD are released after 3 minutes idle to free ~700 MB RAM
 *   and let the process be cached/killed by the system.
 * - Decode uses 4 threads: finishing faster (race-to-idle) uses less energy
 *   than a long single-thread decode. VAD is tiny and uses 1 thread.
 */
object DictationEngine {
    private const val TAG = "DictationEngine"
    private const val SAMPLE_RATE = 16000
    private const val VAD_WINDOW = 512
    private const val IDLE_UNLOAD_MS = 3 * 60 * 1000L
    private const val WAKELOCK_TIMEOUT_MS = 10 * 60 * 1000L

    interface Listener {
        /** One finalized speech segment, already post-processed. */
        fun onSegment(text: String)
        fun onRecordingChanged(recording: Boolean)
        fun onError(message: String)
    }

    @Volatile
    var isRecording: Boolean = false
        private set

    @Volatile
    private var recognizer: OfflineRecognizer? = null

    @Volatile
    private var vad: Vad? = null

    @Volatile
    private var hotwordsEnabled: Boolean = false

    @Volatile
    private var listener: Listener? = null

    /** Incremented on every start/stop; aborts a pending beginRecording. */
    @Volatile
    private var sessionGeneration: Int = 0

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var audioThread: Thread? = null

    private val loading = AtomicBoolean(false)
    private val decodeExecutor = Executors.newSingleThreadExecutor()
    private val loadExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var wakeLock: PowerManager.WakeLock? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var appContext: Context? = null

    private val idleUnloadRunnable = Runnable { unloadModels() }

    // ------------------------------------------------------------------ load

    fun isLoaded(): Boolean = recognizer != null && vad != null

    /**
     * Loads recognizer + VAD on a background thread if needed.
     * [onReady] is called on the main thread with (success, message).
     */
    fun ensureLoaded(context: Context, onReady: (Boolean, String) -> Unit) {
        val ctx = context.applicationContext
        appContext = ctx
        if (isLoaded()) {
            scheduleIdleUnload()
            mainHandler.post { onReady(true, "Ready") }
            return
        }
        if (!ModelManager.isModelReady(ctx)) {
            mainHandler.post { onReady(false, "Model not downloaded yet") }
            return
        }
        if (!loading.compareAndSet(false, true)) {
            // Another load is in flight; poll-free retry shortly.
            mainHandler.postDelayed({ ensureLoaded(ctx, onReady) }, 500)
            return
        }
        loadExecutor.execute {
            var ok = false
            var message = "Ready"
            try {
                ModelManager.ensureVadModel(ctx)
                val hotwordsFile = ModelManager.writeHotwordsFile(ctx)
                val rec = createRecognizer(ctx, useHotwords = hotwordsFile != null)
                val v = createVad(ctx)
                recognizer = rec
                vad = v
                hotwordsEnabled = hotwordsFile != null
                ok = true
            } catch (e: Throwable) {
                Log.e(TAG, "Model load failed", e)
                message = "Model load failed: ${e.message ?: e.javaClass.simpleName}"
                releaseModelsQuietly()
            } finally {
                loading.set(false)
            }
            if (ok) scheduleIdleUnload()
            mainHandler.post { onReady(ok, message) }
        }
    }

    private fun createRecognizer(context: Context, useHotwords: Boolean): OfflineRecognizer {
        val transducer = OfflineTransducerModelConfig(
            encoder = ModelManager.encoderFile(context).absolutePath,
            decoder = ModelManager.decoderFile(context).absolutePath,
            joiner = ModelManager.joinerFile(context).absolutePath
        )
        val modelConfig = OfflineModelConfig(
            transducer = transducer,
            numThreads = 4,
            provider = "cpu",
            modelType = "nemo_transducer",
            tokens = ModelManager.tokensFile(context).absolutePath
        )
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = modelConfig,
            decodingMethod = if (useHotwords) "modified_beam_search" else "greedy_search",
            maxActivePaths = 4,
            hotwordsFile = if (useHotwords) {
                ModelManager.hotwordsFile(context).absolutePath
            } else {
                ""
            },
            hotwordsScore = 2.0f
        )
        return OfflineRecognizer(assetManager = null, config = config)
    }

    private fun createVad(context: Context): Vad {
        val silero = SileroVadModelConfig(
            model = ModelManager.vadFile(context).absolutePath,
            threshold = 0.5f,
            minSilenceDuration = 0.4f,
            minSpeechDuration = 0.25f,
            windowSize = VAD_WINDOW,
            maxSpeechDuration = 28f
        )
        val config = VadModelConfig(
            sileroVadModelConfig = silero,
            sampleRate = SAMPLE_RATE,
            numThreads = 1
        )
        return Vad(assetManager = null, config = config)
    }

    private fun scheduleIdleUnload() {
        mainHandler.removeCallbacks(idleUnloadRunnable)
        if (!isRecording) {
            mainHandler.postDelayed(idleUnloadRunnable, IDLE_UNLOAD_MS)
        }
    }

    private fun unloadModels() {
        if (isRecording) {
            scheduleIdleUnload()
            return
        }
        loadExecutor.execute {
            if (!isRecording) releaseModelsQuietly()
        }
    }

    private fun releaseModelsQuietly() {
        try {
            recognizer?.release()
        } catch (e: Throwable) {
            Log.w(TAG, "recognizer release failed", e)
        }
        try {
            vad?.release()
        } catch (e: Throwable) {
            Log.w(TAG, "vad release failed", e)
        }
        recognizer = null
        vad = null
        hotwordsEnabled = false
    }

    // --------------------------------------------------------------- session

    /**
     * Starts a dictation session. Only one session at a time; returns false
     * (and reports via listener) if already recording, permission is missing,
     * or the model is not ready. Loads the model first if needed.
     */
    fun start(context: Context, newListener: Listener): Boolean {
        val ctx = context.applicationContext
        appContext = ctx
        if (isRecording) {
            newListener.onError("Already recording")
            return false
        }
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            newListener.onError("Microphone permission not granted")
            return false
        }
        listener = newListener
        val generation = ++sessionGeneration
        mainHandler.removeCallbacks(idleUnloadRunnable)
        ensureLoaded(ctx) { ok, message ->
            if (generation != sessionGeneration) {
                // Stopped (or superseded) while the model was loading.
                return@ensureLoaded
            }
            if (!ok) {
                listener?.onError(message)
                listener = null
                return@ensureLoaded
            }
            beginRecording(ctx)
        }
        return true
    }

    private fun beginRecording(context: Context) {
        if (isRecording) return
        val v = vad
        if (v == null || recognizer == null) {
            listener?.onError("Model not loaded")
            return
        }
        try {
            v.reset()
        } catch (e: Throwable) {
            Log.w(TAG, "vad reset failed", e)
        }

        requestAudioFocus(context)
        acquireWakeLock(context)

        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            listener?.onError("AudioRecord not supported on this device")
            cleanupSessionResources(context)
            return
        }
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, SAMPLE_RATE) // ~0.5 s of 16-bit mono audio
            )
        } catch (e: Throwable) {
            Log.e(TAG, "AudioRecord creation failed", e)
            listener?.onError("Could not open microphone")
            cleanupSessionResources(context)
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            try {
                record.release()
            } catch (_: Throwable) {
            }
            listener?.onError("Microphone unavailable")
            cleanupSessionResources(context)
            return
        }

        audioRecord = record
        isRecording = true
        try {
            record.startRecording()
        } catch (e: Throwable) {
            Log.e(TAG, "startRecording failed", e)
            isRecording = false
            listener?.onError("Could not start microphone")
            cleanupSessionResources(context)
            return
        }
        listener?.onRecordingChanged(true)

        val thread = Thread({ audioLoop(record) }, "parakeet-audio")
        thread.isDaemon = true
        audioThread = thread
        thread.start()
    }

    private fun audioLoop(record: AudioRecord) {
        val v = vad ?: return
        val shortBuffer = ShortArray(VAD_WINDOW * 4)
        val pending = ArrayList<Float>(VAD_WINDOW * 2)
        try {
            while (isRecording) {
                val read = try {
                    record.read(shortBuffer, 0, shortBuffer.size)
                } catch (e: Throwable) {
                    Log.w(TAG, "AudioRecord.read failed", e)
                    -1
                }
                if (read <= 0) {
                    if (!isRecording) break
                    continue
                }
                for (i in 0 until read) {
                    pending.add(shortBuffer[i] / 32768.0f)
                }
                while (pending.size >= VAD_WINDOW) {
                    val chunk = FloatArray(VAD_WINDOW)
                    for (i in 0 until VAD_WINDOW) chunk[i] = pending[i]
                    pending.subList(0, VAD_WINDOW).clear()
                    try {
                        v.acceptWaveform(chunk)
                        drainVadSegments(v)
                    } catch (e: Throwable) {
                        Log.w(TAG, "VAD accept failed", e)
                    }
                }
            }
        } finally {
            // Flush whatever speech remains so the last sentence is not lost.
            try {
                if (pending.isNotEmpty()) {
                    val chunk = FloatArray(VAD_WINDOW)
                    for (i in pending.indices) {
                        if (i < VAD_WINDOW) chunk[i] = pending[i]
                    }
                    v.acceptWaveform(chunk)
                }
                v.flush()
                drainVadSegments(v)
            } catch (e: Throwable) {
                Log.w(TAG, "VAD flush failed", e)
            }
        }
    }

    private fun drainVadSegments(v: Vad) {
        while (true) {
            val empty = try {
                v.empty()
            } catch (e: Throwable) {
                Log.w(TAG, "vad.empty failed", e)
                true
            }
            if (empty) break
            val samples = try {
                v.front().samples
            } catch (e: Throwable) {
                Log.w(TAG, "vad.front failed", e)
                null
            }
            try {
                v.pop()
            } catch (e: Throwable) {
                Log.w(TAG, "vad.pop failed", e)
            }
            if (samples != null && samples.isNotEmpty()) {
                val copy = samples.copyOf()
                decodeExecutor.execute { decodeSegment(copy) }
            }
        }
    }

    private fun decodeSegment(samples: FloatArray) {
        val rec = recognizer ?: return
        var text = ""
        var stream: com.k2fsa.sherpa.onnx.OfflineStream? = null
        try {
            stream = if (hotwordsEnabled) {
                try {
                    rec.createStream(hotwordsString())
                } catch (e: Throwable) {
                    Log.w(TAG, "createStream(hotwords) failed, plain stream", e)
                    rec.createStream()
                }
            } else {
                rec.createStream()
            }
            stream.acceptWaveform(samples, SAMPLE_RATE)
            rec.decode(stream)
            text = rec.getResult(stream).text ?: ""
        } catch (e: Throwable) {
            // Any native failure (e.g. hotwords tokenization) must never crash
            // dictation: retry once with a plain stream.
            Log.w(TAG, "decode failed, retrying plain", e)
            try {
                stream?.release()
            } catch (_: Throwable) {
            }
            stream = null
            try {
                val retry = rec.createStream()
                stream = retry
                retry.acceptWaveform(samples, SAMPLE_RATE)
                rec.decode(retry)
                text = rec.getResult(retry).text ?: ""
            } catch (e2: Throwable) {
                Log.e(TAG, "decode retry failed", e2)
                text = ""
            }
        } finally {
            try {
                stream?.release()
            } catch (_: Throwable) {
            }
        }
        val processed = postProcess(text)
        if (processed.isNotEmpty()) {
            val current = listener
            if (current != null) {
                mainHandler.post { current.onSegment(processed) }
            }
        }
    }

    private fun hotwordsString(): String {
        val ctx = appContext ?: return ""
        return Prefs.hotwordPhrases(ctx).joinToString("\n")
    }

    /**
     * Parakeet already emits punctuation + capitalization. We only handle
     * explicit spoken layout commands at the end of a segment, and trim.
     */
    internal fun postProcess(raw: String): String {
        var text = raw.trim()
        if (text.isEmpty()) return ""
        val lower = text.lowercase()
        val commands = listOf(
            "new paragraph" to "\n\n",
            "new line" to "\n",
            "newline" to "\n"
        )
        for ((phrase, replacement) in commands) {
            // Match "... new line", "... new line." etc. at segment end.
            val stripped = lower.trimEnd('.', '!', '?', ',', ' ')
            if (stripped == phrase) {
                return replacement
            }
            if (stripped.endsWith(" $phrase")) {
                val cut = text.length - (lower.length - stripped.length) - phrase.length
                if (cut > 0) {
                    text = text.substring(0, cut).trimEnd() + replacement
                    return text
                }
            }
        }
        return text
    }

    /**
     * Joins a new segment onto accumulated text: single space separator,
     * unless either side already ends/starts with a newline.
     */
    fun joinText(existing: String, segment: String): String {
        if (existing.isEmpty()) return segment
        if (segment.isEmpty()) return existing
        return if (existing.endsWith("\n") || segment.startsWith("\n")) {
            existing + segment
        } else {
            "$existing $segment"
        }
    }

    /**
     * Stops recording, flushes the VAD, and calls [onFinished] on the main
     * thread after every queued segment has been delivered to the listener.
     */
    fun stop(onFinished: (() -> Unit)? = null) {
        sessionGeneration++
        if (!isRecording) {
            if (onFinished != null) mainHandler.post { onFinished() }
            return
        }
        isRecording = false
        val record = audioRecord
        audioRecord = null
        try {
            record?.stop()
        } catch (e: Throwable) {
            Log.w(TAG, "AudioRecord.stop failed", e)
        }
        val thread = audioThread
        audioThread = null
        val ctx = appContext
        // Teardown off the main thread: join audio thread (it flushes VAD and
        // queues final decodes), then a barrier task on the decode executor
        // guarantees all segments were emitted before onFinished.
        Thread({
            try {
                thread?.join(3000)
            } catch (_: InterruptedException) {
            }
            try {
                record?.release()
            } catch (_: Throwable) {
            }
            decodeExecutor.execute {
                mainHandler.post {
                    listener?.onRecordingChanged(false)
                    if (ctx != null) cleanupSessionResources(ctx)
                    scheduleIdleUnload()
                    onFinished?.invoke()
                }
            }
        }, "parakeet-stop").start()
    }

    private fun cleanupSessionResources(context: Context) {
        abandonAudioFocus(context)
        releaseWakeLock()
    }

    // --------------------------------------------------------- audio focus

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        ) {
            if (isRecording) stop()
        }
    }

    private fun requestAudioFocus(context: Context) {
        try {
            val audioManager =
                context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val request = AudioFocusRequest.Builder(
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
                .build()
            audioFocusRequest = request
            audioManager.requestAudioFocus(request)
        } catch (e: Throwable) {
            Log.w(TAG, "requestAudioFocus failed", e)
        }
    }

    private fun abandonAudioFocus(context: Context) {
        try {
            val audioManager =
                context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } catch (e: Throwable) {
            Log.w(TAG, "abandonAudioFocus failed", e)
        }
        audioFocusRequest = null
    }

    // -------------------------------------------------------------- wakelock

    private fun acquireWakeLock(context: Context) {
        try {
            if (wakeLock?.isHeld == true) return
            val powerManager =
                context.getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "ParakeetDictation:session"
            )
            lock.setReferenceCounted(false)
            lock.acquire(WAKELOCK_TIMEOUT_MS)
            wakeLock = lock
        } catch (e: Throwable) {
            Log.w(TAG, "acquireWakeLock failed", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Throwable) {
            Log.w(TAG, "releaseWakeLock failed", e)
        }
        wakeLock = null
    }
}
