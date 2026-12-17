package dev.ii.tools.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.ii.tools.R
import dev.ii.tools.mic.Mic
import dev.ii.tools.mic.MicPhase
import dev.ii.tools.screen.DictationModel
import dev.ii.tools.screen.WhisperRecording
import dev.ii.tools.screen.ScreenSession
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import dev.ii.tools.screen.DictatedText
import kotlinx.coroutines.delay

@Composable
internal fun rememberScreenDictation(token: String, session: () -> ScreenSession?): ScreenDictation {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember(token) { mutableStateOf<ScreenDictation?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        val request = pending
        pending = null
        if (it) request?.start() else request?.fail(R.string.mic_err_permission)
    }
    val dictation = remember(token) {
        ScreenDictation(context, scope, session) {
            pending = it
            permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    LifecycleResumeEffect(dictation) {
        onPauseOrDispose { dictation.cancel() }
    }
    LaunchedEffect(dictation, dictation.status) {
        val status = dictation.status ?: return@LaunchedEffect
        delay(when (status) {
            R.string.second_listening -> 62_000L
            R.string.second_transcribing -> if (dictation.usingWhisper) 120_000L else 10_000L
            else -> 10_000L
        })
        dictation.fail(R.string.second_dictation_failed)
    }
    return dictation
}

internal class ScreenDictation(
    private val context: Context,
    private val scope: CoroutineScope,
    private val session: () -> ScreenSession?,
    private val requestPermission: (ScreenDictation) -> Unit,
) {
    var status by mutableStateOf<Int?>(null)
        private set
    var preview by mutableStateOf("")
        private set
    var finalText by mutableStateOf("")
        private set
    private var recognizer: SpeechRecognizer? = null

    private var transcript: DictatedText? = null
    private var recording: WhisperRecording? = null
    private var job: Job? = null
    val usingWhisper get() = recording != null

    fun toggle() {
        when (status) {
            null -> start()
            R.string.second_transcribing -> cancel()
            else -> {
                status = R.string.second_transcribing
                recording?.finish()
                runCatching { recognizer?.stopListening() }.onFailure { fail(R.string.second_dictation_failed) }
            }
        }
    }

    fun cancel() {
        transcript = null
        job?.cancel()
        recording?.cancel()
        recording = null
        job = null
        status = null
        preview = ""
        finalText = ""
        val old = recognizer ?: return
        recognizer = null
        old.cancel()
        old.destroy()
    }

    fun fail(message: Int) {
        cancel()
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    private fun partial(target: ScreenSession, text: String, rolling: Boolean = false) {
        if (session() !== target) return cancel()
        preview = text
        transcript?.update(text, final = false, rolling = rolling)
    }

    private fun complete(target: ScreenSession, text: String) {
        if (session() !== target) return cancel()
        val output = transcript ?: return cancel()
        output.update(text, final = true)
        cancel()
        if (output.inserted.isBlank()) return fail(R.string.second_no_speech)
        finalText = output.inserted
        val result = finalText
        scope.launch {
            delay(3500)
            if (finalText == result) finalText = ""
        }
    }

    private fun whisper(target: ScreenSession, path: String, language: String) {
        transcript = DictatedText(target::text)
        val capture = WhisperRecording()
        recording = capture
        status = R.string.second_preparing_voice
        job = scope.launch {
            try {
                val result = capture.run(path, language, listening = {
                    if (status == R.string.second_preparing_voice) status = R.string.second_listening
                }, processing = { status = R.string.second_transcribing }, preview = { text, rolling -> partial(target, text, rolling) })
                if (recording === capture) complete(target, result)
            } catch (e: CancellationException) {
                throw e
            } catch (_: LinkageError) {
                if (recording === capture) fail(R.string.second_dictation_failed)
            } catch (_: Exception) {
                if (recording === capture) fail(R.string.second_dictation_failed)
            }
        }
    }

    fun start() {
        val target = session() ?: return
        if (status != null) return
        if (Mic.status.value.phase in listOf(MicPhase.STARTING, MicPhase.LIVE)) return fail(R.string.mic_err_mic)
        finalText = ""
        val model = DictationModel.get(context)
        val settings = model.settings.value
        val language = settings.language.ifEmpty { Locale.getDefault().toLanguageTag() }
        if (settings.whisper) {
            if (!Mic.hasPermission(context)) return requestPermission(this)
            fun code(iso: String) = when (iso) {
                "iw" -> "he"
                "in" -> "id"
                "yi", "ji" -> "yi"
                "jv" -> "jw"
                "nb" -> "no"
                else -> iso
            }
            val locales = android.content.res.Resources.getSystem().configuration.locales
            val requested = if (language == "auto") {
                (0 until locales.size()).joinToString(",", "auto,", ",") { code(locales[it].language) }
            } else code(Locale.forLanguageTag(language).language)
            return whisper(target, model.file.absolutePath, requested)
        }
        // EXTRA_PREFER_OFFLINE alone is only a hint. Never fall back to a network recognizer.
        if (Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            return fail(R.string.second_dictation_unavailable)
        }
        if (!Mic.hasPermission(context)) return requestPermission(this)
        runCatching {
            val engine = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            recognizer = engine
            transcript = DictatedText(target::text)
            status = R.string.second_preparing_voice
            engine.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (recognizer === engine && status == R.string.second_preparing_voice) status = R.string.second_listening
                }

                override fun onEndOfSpeech() {
                    if (recognizer === engine) status = R.string.second_transcribing
                }

                override fun onResults(results: Bundle?) {
                    if (recognizer !== engine) return
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    complete(target, text.orEmpty())
                }

                override fun onError(error: Int) {
                    if (recognizer !== engine) return
                    fail(when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> R.string.mic_err_permission
                        SpeechRecognizer.ERROR_AUDIO, SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> R.string.mic_err_mic
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT, SpeechRecognizer.ERROR_NO_MATCH -> R.string.second_no_speech
                        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ->
                            R.string.second_dictation_language
                        else -> R.string.second_dictation_failed
                    })
                }

                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onPartialResults(partialResults: Bundle?) {
                    if (recognizer !== engine) return
                    partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { partial(target, it) }
                }
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            engine.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                if (language != "auto") {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                } else if (Build.VERSION.SDK_INT >= 34) {
                    putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                    putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_SWITCH, RecognizerIntent.LANGUAGE_SWITCH_BALANCED)
                }
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            })
        }.onFailure { fail(R.string.second_dictation_failed) }
    }
}
