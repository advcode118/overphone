package dev.droidkit.pocketharness.agent

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class VoiceCommandController(
    private val context: Context,
    var speechFeedbackEnabled: Boolean = false,
    private val recognizerFactory: (Context) -> SpeechRecognizer = { SpeechRecognizer.createSpeechRecognizer(it) }
) {
    private val mainHandler = Handler(context.mainLooper)
    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    var onFinalCommand: ((String) -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onListeningStateChanged: ((Boolean) -> Unit)? = null

    private var recognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSummary: String? = null
    private var released = false

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) = Unit
        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() = Unit

        override fun onError(error: Int) {
            setListening(false)
            onError?.invoke(errorDescription(error))
        }

        override fun onResults(results: Bundle?) {
            setListening(false)
            val transcript = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
            val command = stripWakePhrase(transcript)
            if (command.isNotBlank()) {
                onFinalCommand?.invoke(command)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) = Unit
        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    fun startListening() {
        mainHandler.post {
            if (released || _isListening.value) return@post
            val speechRecognizer = recognizer ?: recognizerFactory(context).also {
                it.setRecognitionListener(recognitionListener)
                recognizer = it
            }
            setListening(true)
            speechRecognizer.startListening(recognitionIntent())
        }
    }

    fun stopListening() {
        mainHandler.post {
            if (released) return@post
            recognizer?.stopListening()
            setListening(false)
        }
    }

    fun cancelListening() {
        mainHandler.post {
            recognizer?.cancel()
            setListening(false)
        }
    }

    fun speakSummary(summary: String) {
        if (!speechFeedbackEnabled || summary.isBlank()) return
        mainHandler.post {
            if (released) return@post
            ensureTextToSpeech()
            if (ttsReady) {
                textToSpeech?.speak(summary, TextToSpeech.QUEUE_FLUSH, null, "droidkit-summary")
            } else {
                pendingSummary = summary
            }
        }
    }

    fun release() {
        mainHandler.post {
            released = true
            recognizer?.destroy()
            recognizer = null
            textToSpeech?.stop()
            textToSpeech?.shutdown()
            textToSpeech = null
            setListening(false)
        }
    }

    private fun recognitionIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        putExtra(RecognizerIntent.EXTRA_PROMPT, "Say a DroidKit command")
    }

    private fun ensureTextToSpeech() {
        if (textToSpeech != null) return
        textToSpeech = TextToSpeech(context) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                textToSpeech?.setLanguage(Locale.getDefault())
                pendingSummary?.let {
                    textToSpeech?.speak(it, TextToSpeech.QUEUE_FLUSH, null, "droidkit-summary")
                    pendingSummary = null
                }
            }
        }
    }

    private fun setListening(value: Boolean) {
        if (_isListening.value == value) return
        _isListening.value = value
        onListeningStateChanged?.invoke(value)
    }

    private fun errorDescription(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
        SpeechRecognizer.ERROR_CLIENT -> "Speech recognition client error"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required"
        SpeechRecognizer.ERROR_NETWORK -> "Speech recognition network error"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech recognition network timed out"
        SpeechRecognizer.ERROR_NO_MATCH -> "No speech was recognized"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer is busy"
        SpeechRecognizer.ERROR_SERVER -> "Speech recognition service error"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech input detected"
        else -> "Speech recognition error $error"
    }

    companion object {
        private val wakePhraseRegex = Regex(
            pattern = "^\\s*hey[\\s,.;:!-]+(?:harness|droidkit)(?:[\\s,.;:!-]+|$)",
            option = RegexOption.IGNORE_CASE
        )

        fun stripWakePhrase(transcript: String): String =
            transcript.replaceFirst(wakePhraseRegex, "").trim()

        fun hasWakePhrase(transcript: String): Boolean =
            wakePhraseRegex.containsMatchIn(transcript)
    }
}
