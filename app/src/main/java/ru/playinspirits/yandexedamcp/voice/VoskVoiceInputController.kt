package ru.playinspirits.yandexedamcp.voice

import android.content.Context
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService

/**
 * 100% on-device streaming Russian speech recognition powered by Vosk.
 * Audio and intermediate hypotheses stay strictly on the smartphone and are never transmitted.
 */
class VoskVoiceInputController(
    private val context: Context,
    private val onStateChanged: (state: State, message: String?) -> Unit,
    private val onPartialText: (partial: String) -> Unit,
    private val onFinalSegment: (segment: String) -> Unit
) {
    enum class State {
        UNINITIALIZED,
        LOADING_MODEL,
        READY,
        LISTENING,
        ERROR
    }

    private var model: Model? = null
    private var speechService: SpeechService? = null
    var state: State = State.UNINITIALIZED
        private set

    fun initModelAsync() {
        if (state == State.LOADING_MODEL || state == State.READY || state == State.LISTENING) return
        setState(State.LOADING_MODEL, "Загрузка локальной русской модели речи...")
        StorageService.unpack(
            context,
            "model-ru",
            "vosk-model-ru",
            { unpackedModel ->
                model = unpackedModel
                setState(State.READY, "Локальный голос готов (офлайн)")
            },
            { exception ->
                setState(State.ERROR, "Ошибка модели речи: ${exception.message}")
            }
        )
    }

    fun toggleListening(): Boolean {
        return if (state == State.LISTENING) {
            stopListening()
            false
        } else {
            startListening()
        }
    }

    fun startListening(): Boolean {
        val activeModel = model
        if (activeModel == null) {
            initModelAsync()
            return false
        }
        stopListening()
        return try {
            val recognizer = Recognizer(activeModel, 16000.0f)
            val service = SpeechService(recognizer, 16000.0f)
            speechService = service
            service.startListening(object : RecognitionListener {
                override fun onPartialResult(hypothesis: String?) {
                    val text = extractField(hypothesis, "partial")
                    if (text.isNotBlank()) {
                        onPartialText(text)
                    }
                }

                override fun onResult(hypothesis: String?) {
                    val text = extractField(hypothesis, "text")
                    if (text.isNotBlank()) {
                        onFinalSegment(text)
                    }
                }

                override fun onFinalResult(hypothesis: String?) {
                    val text = extractField(hypothesis, "text")
                    if (text.isNotBlank()) {
                        onFinalSegment(text)
                    }
                    setState(State.READY, null)
                }

                override fun onError(exception: Exception?) {
                    stopListening()
                    setState(State.ERROR, "Микрофон недоступен: ${exception?.message ?: "ошибка аудио"}")
                }

                override fun onTimeout() {
                    stopListening()
                }
            })
            setState(State.LISTENING, "Слушаю локально (офлайн)...")
            true
        } catch (e: Exception) {
            setState(State.ERROR, "Не удалось запустить микрофон: ${e.message}")
            false
        }
    }

    fun stopListening() {
        val svc = speechService
        speechService = null
        if (svc != null) {
            try {
                svc.stop()
                svc.shutdown()
            } catch (_: Exception) {
            }
        }
        if (model != null) {
            setState(State.READY, null)
        }
    }

    fun release() {
        stopListening()
        try {
            model?.close()
        } catch (_: Exception) {
        }
        model = null
        state = State.UNINITIALIZED
    }

    private fun setState(newState: State, msg: String?) {
        state = newState
        onStateChanged(newState, msg)
    }

    private fun extractField(jsonStr: String?, key: String): String {
        if (jsonStr.isNullOrBlank()) return ""
        return try {
            JSONObject(jsonStr).optString(key, "").trim()
        } catch (_: Exception) {
            ""
        }
    }
}
