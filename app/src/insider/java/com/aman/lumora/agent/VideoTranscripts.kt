package com.aman.lumora.agent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Transcripts of what is said in a video, made on the phone with Android's on-device speech recognizer
 * (Android 13 and up). The audio never leaves the phone: Lumora decodes the video's sound to plain audio in its own
 * cache and hands it to the recognizer, which doesn't use the microphone. Off until the user turns on
 * Settings > AI agents > Transcribe videos.
 *
 * Work runs in the background, so a call that comes back "working" can be repeated to get the result.
 */
object VideoTranscripts {
    /** Longest stretch of a video that is transcribed. */
    const val MAX_AUDIO_MS = 5 * 60_000L
    private const val RATE = 16_000

    class Job(val key: String) {
        @Volatile var done = false
        @Volatile var text: String = ""
        @Volatile var error: String? = null
        @Volatile var coveredMs: Long = 0
        @Volatile var cut = false
        val finished = CompletableDeferred<Unit>()
        val started = System.currentTimeMillis()
    }

    private val jobs = ConcurrentHashMap<String, Job>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Why transcripts can't run on this phone right now, or null when they can. */
    fun unavailable(context: Context): String? {
        if (Build.VERSION.SDK_INT < 33) return "Transcripts need Android 13 or newer."
        return unavailable33(context)
    }

    @RequiresApi(33)
    private fun unavailable33(context: Context): String? = when {
        !SpeechRecognizer.isOnDeviceRecognitionAvailable(context) ->
            "This phone has no on-device speech recognizer, so Lumora can't transcribe videos without sending the sound " +
                "elsewhere, which it doesn't do."
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
            "Android's speech recognizer needs Lumora to have the microphone permission. Turn Transcribe videos off and on " +
                "again in Lumora's Settings > AI agents and allow it."
        else -> null
    }

    /** The job for [item] in [language], started if needed. Waits up to [waitMs] for it to finish. */
    suspend fun transcript(context: Context, item: AgentItem, language: String?, waitMs: Long): Job {
        val key = "${item.id}|${language.orEmpty()}"
        // Forget old results so memory stays small; a failed one can be tried again.
        val now = System.currentTimeMillis()
        jobs.entries.removeIf { (_, j) -> now - j.started > 30 * 60_000L || (j.done && j.error != null) }
        while (jobs.size > 6) jobs.keys.firstOrNull()?.let { jobs.remove(it) }
        val app = context.applicationContext
        val job = jobs.getOrPut(key) {
            Job(key).also { j -> scope.launch { run(app, item, language, j) } }
        }
        withTimeoutOrNull(waitMs) { job.finished.await() }
        return job
    }

    private suspend fun run(context: Context, item: AgentItem, language: String?, job: Job) {
        val pcm = File(context.cacheDir, "agent-transcript-${System.nanoTime()}.pcm")
        try {
            val (ms, cut) = withContext(Dispatchers.IO) { decodeToPcm(context, item, pcm) }
            job.coveredMs = ms
            job.cut = cut
            if (ms <= 0) {
                job.text = ""
                return
            }
            if (Build.VERSION.SDK_INT < 33) throw IllegalStateException("Transcripts need Android 13 or newer.")
            val timeout = ms * 2 + 60_000
            job.text = withTimeoutOrNull(timeout) { recognize(context, pcm, language) }
                ?: throw IllegalStateException("The speech recognizer didn't finish within ${timeout / 1000} seconds.")
        } catch (e: Exception) {
            job.error = e.message ?: e.javaClass.simpleName
        } finally {
            pcm.delete()
            job.done = true
            job.finished.complete(Unit)
        }
    }

    /**
     * Decodes the first audio track of [item] to 16 kHz mono 16-bit little-endian PCM in [out], at most
     * [MAX_AUDIO_MS]. Returns how many ms were written and whether the video was longer than that.
     */
    private fun decodeToPcm(context: Context, item: AgentItem, out: File): Pair<Long, Boolean> {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, item.uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            } ?: return 0L to false
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            val c = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(format, null, null, 0)
            c.start()

            var srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var floatPcm = false
            val resampler = Resampler()
            var written = 0L
            var cut = false
            val maxSamples = MAX_AUDIO_MS * RATE / 1000
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            BufferedOutputStream(FileOutputStream(out), 64 * 1024).use { sink ->
                fun emit(v: Float) {
                    if (written >= maxSamples) { cut = true; return }
                    val s = (v.coerceIn(-1f, 1f) * 32767f).toInt()
                    sink.write(s and 0xff)
                    sink.write((s shr 8) and 0xff)
                    written++
                }
                loop@ while (true) {
                    if (!inputDone) {
                        val i = c.dequeueInputBuffer(10_000)
                        if (i >= 0) {
                            val buf = c.getInputBuffer(i)!!
                            val size = extractor.readSampleData(buf, 0)
                            if (size < 0 || written >= maxSamples) {
                                c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                                if (size >= 0) cut = true
                            } else {
                                c.queueInputBuffer(i, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val o = c.dequeueOutputBuffer(info, 10_000)
                    when {
                        o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val f = c.outputFormat
                            srcRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            floatPcm = f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        }
                        o >= 0 -> {
                            val buf = c.getOutputBuffer(o)!!.order(ByteOrder.LITTLE_ENDIAN)
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            resampler.step = srcRate.toDouble() / RATE
                            if (floatPcm) {
                                val fb = buf.asFloatBuffer()
                                while (fb.remaining() >= channels) {
                                    var sum = 0f
                                    repeat(channels) { sum += fb.get() }
                                    resampler.push(sum / channels) { emit(it) }
                                }
                            } else {
                                val sb = buf.asShortBuffer()
                                while (sb.remaining() >= channels) {
                                    var sum = 0f
                                    repeat(channels) { sum += sb.get() / 32768f }
                                    resampler.push(sum / channels) { emit(it) }
                                }
                            }
                            c.releaseOutputBuffer(o, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break@loop
                        }
                    }
                }
            }
            return written * 1000 / RATE to cut
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }

    /** Linear resampling of a mono stream: [push] one source sample, get 0 or more output samples. */
    private class Resampler {
        var step = 1.0
        private var next = 0.0 // position of the next output sample, in source samples
        private var index = 0L
        private var prev = 0f

        fun push(s: Float, out: (Float) -> Unit) {
            while (next <= index) {
                val frac = (next - (index - 1)).toFloat().coerceIn(0f, 1f)
                out(prev + (s - prev) * frac)
                next += step
            }
            prev = s
            index++
        }
    }

    @RequiresApi(33)
    private suspend fun recognize(context: Context, pcm: File, language: String?): String = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val pfd = ParcelFileDescriptor.open(pcm, ParcelFileDescriptor.MODE_READ_ONLY)
            val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            val parts = ArrayList<String>()
            var finished = false
            fun finish(error: String?) {
                if (finished) return
                finished = true
                try { recognizer.destroy() } catch (_: Exception) {}
                try { pfd.close() } catch (_: Exception) {}
                if (!cont.isActive) return
                if (error != null) cont.resumeWith(Result.failure(IllegalStateException(error)))
                else cont.resume(parts.joinToString(" ").trim())
            }
            fun add(results: Bundle?) {
                results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()
                    ?.takeIf { it.isNotEmpty() }?.let { parts += it }
            }
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onSegmentResults(segmentResults: Bundle) = add(segmentResults)
                override fun onEndOfSegmentedSession() = finish(null)
                override fun onResults(results: Bundle?) {
                    add(results)
                    finish(null)
                }
                override fun onError(error: Int) {
                    // No speech at all, or silence at the end, isn't a failure.
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) finish(null)
                    else finish(errorText(error, language))
                }
            })
            cont.invokeOnCancellation { if (!finished) { finished = true; try { recognizer.destroy() } catch (_: Exception) {}; try { pfd.close() } catch (_: Exception) {} } }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                if (!language.isNullOrBlank()) putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pfd)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)
                putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            }
            try {
                recognizer.startListening(intent)
            } catch (e: Exception) {
                finish("Android's speech recognizer wouldn't start: ${e.message}")
            }
        }
    }

    private fun errorText(code: Int, language: String?): String = when (code) {
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Android's speech recognizer says Lumora lacks a permission (the microphone permission)."
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ->
            "The on-device speech recognizer doesn't support ${language ?: "the phone's language"}."
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            "On-device speech for ${language ?: "the phone's language"} isn't downloaded on this phone yet. The user can " +
                "add it in the phone's speech settings (Google's Speech Recognition and Synthesis / offline languages)."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The speech recognizer is busy; try again in a moment."
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "The speech recognizer refused: too many requests. Try again later."
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED, SpeechRecognizer.ERROR_CLIENT ->
            "The phone's speech recognizer stopped (error $code). It may not take audio from a file on this phone."
        else -> "The phone's speech recognizer failed (error $code)."
    }
}
