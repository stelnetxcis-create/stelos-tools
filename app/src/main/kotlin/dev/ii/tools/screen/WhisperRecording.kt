package dev.ii.tools.screen

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object WhisperNative {
    init { System.loadLibrary("ii_dictation") }
    external fun languages(): String
    external fun open(file: String): Long
    external fun close(handle: Long)
    external fun decode(id: Long, handle: Long, language: String, pcm: ShortArray, count: Int): ByteArray?
    external fun cancel(id: Long)
}

/** One utterance. PCM stays in memory, and only one model can be resident at a time. */
internal class WhisperRecording {
    private companion object {
        const val RATE = 16000
        const val FRAME = RATE / 50
        val ids = AtomicLong()
        val inference = Mutex()
    }

    private val id = ids.incrementAndGet()
    @Volatile private var finished = false
    @Volatile private var decoding = 0L

    fun finish() {
        finished = true
        if (decoding == -id) WhisperNative.cancel(-id)
    }

    fun cancel() {
        finished = true
        val active = decoding
        if (active != 0L) WhisperNative.cancel(active)
    }

    suspend fun run(
        path: String,
        language: String,
        listening: () -> Unit,
        processing: () -> Unit,
        preview: (String, Boolean) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        inference.withLock {
            val pcm = ShortArray(RATE * 60)
            var handle = 0L
            var partial: Job? = null
            suspend fun decode(samples: ShortArray, count: Int, token: Long): String {
                val engine = WhisperNative
                if (handle == 0L) handle = engine.open(path)
                check(handle != 0L)
                decoding = token
                try {
                    currentCoroutineContext().ensureActive()
                    if (token < 0 && finished) return ""
                    val bytes = engine.decode(token, handle, language, samples, count)
                    currentCoroutineContext().ensureActive()
                    if (token < 0 && bytes == null) return ""
                    return checkNotNull(bytes).decodeToString().trim()
                } finally {
                    decoding = 0L
                }
            }
            try {
                // Never queue inference or block AudioRecord on a slow phone.
                val count = coroutineScope {
                    val n = record(pcm, listening) { end ->
                        val enoughSpeech = !language.startsWith("auto,") || end >= RATE * 3
                        if (enoughSpeech && partial?.isActive != true && !finished) {
                            val window = pcm.copyOfRange(maxOf(0, end - RATE * 8), end)
                            partial = launch {
                                val text = decode(window, window.size, -id)
                                if (text.isNotBlank() && !finished) withContext(Dispatchers.Main.immediate) {
                                    if (!finished) preview(text, end > window.size)
                                }
                            }
                        }
                    }
                    finish()
                    withContext(Dispatchers.Main.immediate) { processing() }
                    n
                }
                if (count == 0) "" else decode(pcm, count, id)
            } finally {
                if (handle != 0L) WhisperNative.close(handle)
            }
        }
    }

    @SuppressLint("MissingPermission") // ScreenDictation checks RECORD_AUDIO before starting.
    private suspend fun record(pcm: ShortArray, listening: () -> Unit, snapshot: (Int) -> Unit): Int {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val min = AudioRecord.getMinBufferSize(RATE, channel, format)
        check(min > 0)
        val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, channel, format, maxOf(min * 2, RATE / 2))
        try {
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            withContext(Dispatchers.Main.immediate) { listening() }
            var count = 0
            var lastSpeech = 0
            var voiced = 0
            var next = RATE * 3 / 2
            while (!finished && count < pcm.size) {
                currentCoroutineContext().ensureActive()
                val n = mic.read(pcm, count, minOf(FRAME, pcm.size - count))
                check(n > 0)
                var amplitude = 0
                for (i in count until count + n) amplitude += abs(pcm[i].toInt())
                count += n
                if (count >= next && voiced >= RATE / 4 && lastSpeech == count) {
                    snapshot(count)
                    next = count + RATE * 3 / 2
                }
                // Ignore brief taps. Stop after 1.5 s of quiet, or 8 s without speech.
                if (amplitude / n >= 160) {
                    lastSpeech = count
                    voiced += n
                }
                if (voiced >= RATE / 8 && count - lastSpeech >= RATE * 3 / 2) break
                if (voiced < RATE / 8 && count >= RATE * 8) break
            }
            return if (voiced < RATE / 8) 0 else count
        } finally {
            mic.release()
        }
    }
}
