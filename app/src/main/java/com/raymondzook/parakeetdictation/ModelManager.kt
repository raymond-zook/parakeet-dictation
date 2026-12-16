package com.raymondzook.parakeetdictation

import android.content.Context
import android.util.Log
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Downloads and extracts the NVIDIA Parakeet TDT 0.6B v2 (int8) model from the
 * sherpa-onnx GitHub release, and stages the bundled Silero VAD model.
 *
 * Everything lives in filesDir/model. The archive is deleted after extraction.
 * Download supports HTTP Range resume if a partial archive is present.
 */
object ModelManager {
    private const val TAG = "ModelManager"
    private const val MODEL_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
            "sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8.tar.bz2"
    private const val ARCHIVE_NAME = "parakeet-tdt-0.6b-v2-int8.tar.bz2"

    const val ENCODER = "encoder.int8.onnx"
    const val DECODER = "decoder.int8.onnx"
    const val JOINER = "joiner.int8.onnx"
    const val TOKENS = "tokens.txt"
    const val VAD_MODEL = "silero_vad.onnx"

    private val wanted = setOf(ENCODER, DECODER, JOINER, TOKENS)
    private val executor = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)

    fun modelDir(context: Context): File = File(context.filesDir, "model")

    fun encoderFile(context: Context): File = File(modelDir(context), ENCODER)
    fun decoderFile(context: Context): File = File(modelDir(context), DECODER)
    fun joinerFile(context: Context): File = File(modelDir(context), JOINER)
    fun tokensFile(context: Context): File = File(modelDir(context), TOKENS)
    fun vadFile(context: Context): File = File(modelDir(context), VAD_MODEL)
    fun hotwordsFile(context: Context): File = File(modelDir(context), "hotwords.txt")

    /**
     * True only when every model file exists and passes a minimum-size sanity
     * check, so a truncated download/extract can never be treated as ready.
     * Thresholds are deliberately a little below the real sizes.
     */
    fun isModelReady(context: Context): Boolean {
        return try {
            encoderFile(context).length() > 500L * 1024 * 1024 &&
                decoderFile(context).length() > 5L * 1024 * 1024 &&
                joinerFile(context).length() > 1L * 1024 * 1024 &&
                tokensFile(context).length() > 5L * 1024
        } catch (e: Exception) {
            Log.w(TAG, "isModelReady failed", e)
            false
        }
    }

    /** Copies silero_vad.onnx from assets to filesDir/model if missing/small. */
    fun ensureVadModel(context: Context): Boolean {
        return try {
            val dir = modelDir(context)
            if (!dir.exists()) dir.mkdirs()
            val out = vadFile(context)
            if (out.exists() && out.length() > 100 * 1024) return true
            context.assets.open(VAD_MODEL).use { input ->
                BufferedOutputStream(FileOutputStream(out)).use { output ->
                    input.copyTo(output, 64 * 1024)
                }
            }
            out.exists() && out.length() > 100 * 1024
        } catch (e: Exception) {
            Log.e(TAG, "ensureVadModel failed", e)
            false
        }
    }

    /**
     * Writes the user's hotword phrases to hotwords.txt in sherpa-onnx format
     * (one phrase per line, optional ":score" suffix). Returns the file, or
     * null when there are no hotwords. Note: for BPE models sherpa-onnx may
     * expect tokenized hotwords; DictationEngine treats hotwords as strictly
     * best-effort and falls back to plain decoding on any native error.
     */
    fun writeHotwordsFile(context: Context): File? {
        return try {
            val phrases = Prefs.hotwordPhrases(context)
            if (phrases.isEmpty()) return null
            val dir = modelDir(context)
            if (!dir.exists()) dir.mkdirs()
            val file = hotwordsFile(context)
            file.writeText(phrases.joinToString("\n") { "$it :2.0" } + "\n")
            file
        } catch (e: Exception) {
            Log.w(TAG, "writeHotwordsFile failed", e)
            null
        }
    }

    fun isBusy(): Boolean = busy.get()

    /**
     * Downloads (resuming if possible) and extracts the model on a background
     * thread. [onProgress] receives (percent 0-100 or -1, status message);
     * [onDone] receives (success, message). Callbacks run on the background
     * thread — callers must hop to the UI thread themselves.
     */
    fun downloadModel(
        context: Context,
        onProgress: (Int, String) -> Unit,
        onDone: (Boolean, String) -> Unit
    ) {
        val appContext = context.applicationContext
        if (!busy.compareAndSet(false, true)) {
            onDone(false, "Download already in progress")
            return
        }
        executor.execute {
            try {
                if (isModelReady(appContext)) {
                    ensureVadModel(appContext)
                    onDone(true, "Model already downloaded")
                    return@execute
                }
                val dir = modelDir(appContext)
                if (!dir.exists()) dir.mkdirs()
                val archive = File(dir, ARCHIVE_NAME)

                onProgress(-1, "Downloading model (~482 MB)…")
                downloadWithResume(archive) { percent ->
                    onProgress(percent, "Downloading model… $percent%")
                }

                onProgress(-1, "Extracting model…")
                extractArchive(archive, dir)
                archive.delete()

                ensureVadModel(appContext)
                if (isModelReady(appContext)) {
                    onDone(true, "Model ready")
                } else {
                    onDone(false, "Model files incomplete after extraction; try again")
                }
            } catch (e: Exception) {
                Log.e(TAG, "downloadModel failed", e)
                onDone(false, "Download failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                busy.set(false)
            }
        }
    }

    private fun downloadWithResume(archive: File, onPercent: (Int) -> Unit) {
        var existing = if (archive.exists()) archive.length() else 0L
        var connection = openConnection(existing)
        try {
            var code = connection.responseCode
            if (existing > 0 && code == HttpURLConnection.HTTP_OK) {
                // Server ignored the Range header; restart from scratch.
                existing = 0L
            } else if (code == 416) {
                // Range not satisfiable: partial file is bogus, restart.
                connection.disconnect()
                archive.delete()
                existing = 0L
                connection = openConnection(0L)
                code = connection.responseCode
            }
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                throw IllegalStateException("HTTP $code")
            }
            val remaining = connection.contentLengthLong
            val total = if (remaining > 0) existing + remaining else -1L
            var downloaded = existing
            var lastPercent = -1
            BufferedInputStream(connection.inputStream).use { input ->
                BufferedOutputStream(FileOutputStream(archive, existing > 0)).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (total > 0) {
                            val percent = ((downloaded * 100) / total).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onPercent(percent)
                            }
                        }
                    }
                }
            }
            if (total > 0 && downloaded < total) {
                throw IllegalStateException("Download truncated ($downloaded of $total bytes)")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun openConnection(rangeStart: Long): HttpURLConnection {
        val connection = URL(MODEL_URL).openConnection() as HttpURLConnection
        connection.connectTimeout = 30_000
        connection.readTimeout = 60_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "ParakeetDictation/1.0")
        if (rangeStart > 0) {
            connection.setRequestProperty("Range", "bytes=$rangeStart-")
        }
        return connection
    }

    private fun extractArchive(archive: File, dir: File) {
        val found = mutableSetOf<String>()
        BufferedInputStream(FileInputStream(archive)).use { fileIn ->
            BZip2CompressorInputStream(fileIn).use { bzIn ->
                TarArchiveInputStream(bzIn).use { tarIn ->
                    var entry = tarIn.nextEntry
                    while (entry != null) {
                        val baseName = entry.name.substringAfterLast('/')
                        if (!entry.isDirectory && baseName in wanted) {
                            val outFile = File(dir, baseName)
                            BufferedOutputStream(FileOutputStream(outFile)).use { output ->
                                tarIn.copyTo(output, 128 * 1024)
                            }
                            found.add(baseName)
                        }
                        entry = tarIn.nextEntry
                    }
                }
            }
        }
        val missing = wanted - found
        if (missing.isNotEmpty()) {
            throw IllegalStateException("Archive missing: ${missing.joinToString()}")
        }
    }
}
