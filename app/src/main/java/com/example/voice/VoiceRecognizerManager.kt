package com.example.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.example.data.repository.TranslationRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class VoiceSessionState(
    val isListening: Boolean = false,
    val isContinuousActive: Boolean = false,
    val isReadyForSpeech: Boolean = false,
    val isSpeechDetected: Boolean = false,
    val rmsLevel: Float = 0f,
    val partialText: String = "",
    val finalText: String? = null,
    val completedSegmentText: String? = null,
    val elapsedSeconds: Int = 0,
    val errorMessage: String? = null,
    val isRecognitionAvailable: Boolean = true,
    val isOnDeviceSpeechSupported: Boolean = false
)

class VoiceRecognizerManager(
    context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        private const val RESTART_DELAY_MS = 260L
        private const val BUSY_RESTART_DELAY_MS = 650L
        private const val MAX_CONSECUTIVE_SILENT_ERRORS = 8
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var timerJob: Job? = null
    private var activeSessionId: Long = 0L
    private var stopRequestedForActiveSession: Boolean = false
    private var isContinuousSessionActive: Boolean = false
    private var activeLocaleTag: String = "id-ID"
    private var activePreferOffline: Boolean = false
    private var accumulatedPrefix: String = ""
    private var currentSegmentPartial: String = ""
    private var consecutiveSilentErrors: Int = 0
    private var pendingRestartRunnable: Runnable? = null

    @Volatile
    private var isReleased: Boolean = false

    private val _state = MutableStateFlow(
        VoiceSessionState(
            isRecognitionAvailable = SpeechRecognizer.isRecognitionAvailable(appContext),
            isOnDeviceSpeechSupported = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
            } else {
                false
            }
        )
    )
    val state: StateFlow<VoiceSessionState> = _state.asStateFlow()

    fun startListening(
        localeTag: String,
        preferOffline: Boolean,
        continuous: Boolean = false
    ) {
        if (isReleased) return
        mainHandler.post {
            if (isReleased) return@post

            val hasPermission = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasPermission) {
                _state.update {
                    it.copy(
                        isListening = false,
                        isContinuousActive = false,
                        errorMessage = "Izin mikrofon belum diberikan."
                    )
                }
                return@post
            }

            val standardAvailable = SpeechRecognizer.isRecognitionAvailable(appContext)
            val onDeviceAvailable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
            } else {
                false
            }

            if (!standardAvailable && !(preferOffline && onDeviceAvailable)) {
                _state.update {
                    it.copy(
                        isListening = false,
                        isContinuousActive = false,
                        isRecognitionAvailable = false,
                        errorMessage = "Layanan pengenalan suara tidak tersedia di perangkat ini. Anda tetap dapat mengetik teks secara manual."
                    )
                }
                return@post
            }

            cancelPendingRestart()
            activeLocaleTag = localeTag
            activePreferOffline = preferOffline
            isContinuousSessionActive = continuous
            accumulatedPrefix = ""
            currentSegmentPartial = ""
            consecutiveSilentErrors = 0

            _state.update {
                it.copy(
                    isListening = true,
                    isContinuousActive = continuous,
                    isReadyForSpeech = false,
                    isSpeechDetected = false,
                    rmsLevel = 0.08f,
                    partialText = "",
                    finalText = null,
                    completedSegmentText = null,
                    elapsedSeconds = 0,
                    errorMessage = null,
                    isRecognitionAvailable = true,
                    isOnDeviceSpeechSupported = onDeviceAvailable
                )
            }

            startTimer()
            beginRecognitionCycle()
        }
    }

    private fun beginRecognitionCycle() {
        if (isReleased) return
        val sessionId = ++activeSessionId
        stopRequestedForActiveSession = false
        currentSegmentPartial = ""
        destroyRecognizerInternal()

        val onDeviceAvailable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
        } else {
            false
        }

        val recognizer = if (activePreferOffline && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && onDeviceAvailable) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
        } else {
            SpeechRecognizer.createSpeechRecognizer(appContext)
        }

        recognizer.setRecognitionListener(createListener(sessionId))
        speechRecognizer = recognizer

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, activeLocaleTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, activeLocaleTag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
            if (activePreferOffline) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }

        _state.update {
            it.copy(
                isListening = true,
                isContinuousActive = isContinuousSessionActive,
                isReadyForSpeech = false,
                isSpeechDetected = false
            )
        }

        recognizer.startListening(intent)
    }

    private fun scheduleContinuousRestart(delayMs: Long) {
        if (isReleased || !isContinuousSessionActive) return
        cancelPendingRestart()
        val expectedSession = activeSessionId
        val runnable = Runnable {
            pendingRestartRunnable = null
            if (!isReleased && isContinuousSessionActive && activeSessionId == expectedSession) {
                beginRecognitionCycle()
            }
        }
        pendingRestartRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelPendingRestart() {
        pendingRestartRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRestartRunnable = null
    }

    fun stopListening() {
        if (isReleased) return
        mainHandler.post {
            if (isReleased) return@post
            val wasContinuous = isContinuousSessionActive
            isContinuousSessionActive = false
            cancelPendingRestart()
            stopTimer()

            val snapshot = _state.value
            val waitingBetweenCycles = speechRecognizer == null
            if (waitingBetweenCycles || (!snapshot.isReadyForSpeech && currentSegmentPartial.isBlank())) {
                activeSessionId++
                stopRequestedForActiveSession = false
                speechRecognizer?.cancel()
                destroyRecognizerInternal()
                val trailing = if (!wasContinuous) snapshot.partialText.trim() else ""
                _state.update {
                    it.copy(
                        isListening = false,
                        isContinuousActive = false,
                        isReadyForSpeech = false,
                        isSpeechDetected = false,
                        rmsLevel = 0f,
                        finalText = trailing.ifEmpty { null }
                    )
                }
            } else {
                stopRequestedForActiveSession = true
                speechRecognizer?.stopListening()
                _state.update {
                    it.copy(
                        isListening = false,
                        isContinuousActive = false,
                        isReadyForSpeech = false,
                        rmsLevel = 0f
                    )
                }
            }
        }
    }

    fun cancelListening() {
        mainHandler.post {
            isContinuousSessionActive = false
            cancelPendingRestart()
            activeSessionId++
            stopRequestedForActiveSession = false
            stopTimer()
            speechRecognizer?.cancel()
            destroyRecognizerInternal()
            _state.update {
                it.copy(
                    isListening = false,
                    isContinuousActive = false,
                    isReadyForSpeech = false,
                    isSpeechDetected = false,
                    rmsLevel = 0f,
                    elapsedSeconds = 0
                )
            }
        }
    }

    fun clearError() {
        _state.update { it.copy(errorMessage = null) }
    }

    fun consumeFinalText() {
        _state.update { it.copy(finalText = null) }
    }

    fun consumeCompletedSegment() {
        _state.update { it.copy(completedSegmentText = null) }
    }

    private fun startTimer() {
        timerJob?.cancel()
        timerJob = scope.launch(Dispatchers.Main) {
            var seconds = _state.value.elapsedSeconds
            while (isActive && !isReleased && _state.value.isListening) {
                delay(1000L)
                if (!isActive || isReleased || !_state.value.isListening) break
                seconds++
                _state.update { it.copy(elapsedSeconds = seconds) }
            }
        }
    }

    private fun stopTimer() {
        timerJob?.cancel()
        timerJob = null
    }

    private fun createListener(sessionId: Long): RecognitionListener = object : RecognitionListener {
        private var sessionTerminated = false

        private fun isStale(): Boolean = isReleased || sessionId != activeSessionId || sessionTerminated

        override fun onReadyForSpeech(params: Bundle?) {
            if (isStale()) return
            _state.update { it.copy(isReadyForSpeech = true, errorMessage = null) }
        }

        override fun onBeginningOfSpeech() {
            if (isStale()) return
            consecutiveSilentErrors = 0
            _state.update { it.copy(isSpeechDetected = true) }
        }

        override fun onRmsChanged(rmsdB: Float) {
            if (isStale()) return
            val normalized = ((rmsdB + 2f) / 12f).coerceIn(0.05f, 1f)
            _state.update { current ->
                if (current.isListening) current.copy(rmsLevel = normalized) else current
            }
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            if (isStale()) return
            if (!isContinuousSessionActive) {
                stopTimer()
            }
            _state.update {
                it.copy(
                    isListening = isContinuousSessionActive,
                    isSpeechDetected = false,
                    rmsLevel = if (isContinuousSessionActive) 0.08f else 0f
                )
            }
        }

        override fun onError(error: Int) {
            if (isStale()) return
            sessionTerminated = true

            // If user tapped STOP and the recognizer aborted with ERROR_CLIENT after capturing partial text,
            // finalize that partial text instead of losing the spoken sentence.
            if (error == SpeechRecognizer.ERROR_CLIENT && stopRequestedForActiveSession) {
                stopTimer()
                val trailingSegment = currentSegmentPartial.trim()
                val combined = joinTranscript(accumulatedPrefix, trailingSegment)
                _state.update {
                    it.copy(
                        isListening = false,
                        isContinuousActive = false,
                        isReadyForSpeech = false,
                        isSpeechDetected = false,
                        rmsLevel = 0f,
                        partialText = combined,
                        finalText = trailingSegment.ifEmpty { null },
                        errorMessage = null
                    )
                }
                destroyRecognizerInternal()
                return
            }

            // In Continuous Mode, treat natural silence / pause / busy as recoverable up to circuit breaker limit
            val isRecoverableSilence = error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY

            if (isContinuousSessionActive && !stopRequestedForActiveSession && isRecoverableSilence) {
                consecutiveSilentErrors++
                destroyRecognizerInternal()
                if (consecutiveSilentErrors < MAX_CONSECUTIVE_SILENT_ERRORS) {
                    val delayMs = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                        BUSY_RESTART_DELAY_MS
                    } else {
                        RESTART_DELAY_MS
                    }
                    _state.update {
                        it.copy(
                            isListening = true,
                            isContinuousActive = true,
                            isReadyForSpeech = false,
                            isSpeechDetected = false,
                            rmsLevel = 0.08f
                        )
                    }
                    scheduleContinuousRestart(delayMs)
                    return
                } else {
                    // Circuit breaker tripped after extended silence
                    isContinuousSessionActive = false
                    stopTimer()
                    _state.update {
                        it.copy(
                            isListening = false,
                            isContinuousActive = false,
                            isReadyForSpeech = false,
                            isSpeechDetected = false,
                            rmsLevel = 0f,
                            errorMessage = "Tidak ada ucapan terdeteksi dalam beberapa saat. Ketuk mikrofon untuk melanjutkan."
                        )
                    }
                    return
                }
            }

            isContinuousSessionActive = false
            cancelPendingRestart()
            stopTimer()

            val message = when (error) {
                SpeechRecognizer.ERROR_AUDIO -> "Gagal mengakses audio mikrofon."
                SpeechRecognizer.ERROR_CLIENT -> null
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Izin mikrofon belum diberikan."
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                    "Koneksi suara bermasalah. Aktifkan Mode Offline atau ketik teks secara manual."
                SpeechRecognizer.ERROR_NO_MATCH ->
                    "Suara tidak terdengar jelas. Silakan ketuk mikrofon dan coba lagi."
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                    "Pengenal suara sedang sibuk, tunggu sebentar."
                SpeechRecognizer.ERROR_SERVER ->
                    "Layanan suara sedang tidak tersedia. Coba Mode Offline atau input manual."
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                    "Tidak ada ucapan terdeteksi. Ketuk mikrofon untuk mulai berbicara."
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                    "Paket pengenalan suara offline untuk bahasa ini belum terpasang di sistem perangkat."
                else -> "Terjadi kendala pengenalan suara (kode $error)."
            }
            _state.update {
                it.copy(
                    isListening = false,
                    isContinuousActive = false,
                    isReadyForSpeech = false,
                    isSpeechDetected = false,
                    rmsLevel = 0f,
                    errorMessage = message
                )
            }
            destroyRecognizerInternal()
        }

        override fun onResults(results: Bundle?) {
            if (isStale()) return
            sessionTerminated = true

            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val best = matches?.firstOrNull()?.trim().orEmpty()
            val resolvedSegment = best.ifEmpty { currentSegmentPartial.trim() }
            val combined = joinTranscript(accumulatedPrefix, resolvedSegment)

            if (resolvedSegment.isNotEmpty()) {
                consecutiveSilentErrors = 0
            }

            destroyRecognizerInternal()

            val reachedCap = combined.length >= TranslationRepository.MAX_TRANSLATE_CHARS
            if (isContinuousSessionActive && !stopRequestedForActiveSession && !reachedCap) {
                accumulatedPrefix = combined
                currentSegmentPartial = ""
                _state.update {
                    it.copy(
                        isListening = true,
                        isContinuousActive = true,
                        isReadyForSpeech = false,
                        isSpeechDetected = false,
                        rmsLevel = 0.08f,
                        partialText = combined,
                        completedSegmentText = resolvedSegment.ifEmpty { null }
                    )
                }
                scheduleContinuousRestart(RESTART_DELAY_MS)
            } else {
                isContinuousSessionActive = false
                cancelPendingRestart()
                stopTimer()
                _state.update {
                    it.copy(
                        isListening = false,
                        isContinuousActive = false,
                        isReadyForSpeech = false,
                        isSpeechDetected = false,
                        rmsLevel = 0f,
                        partialText = combined,
                        finalText = resolvedSegment.ifEmpty { null },
                        errorMessage = if (reachedCap) {
                            "Batas panjang transkrip tercapai. Ketuk mikrofon untuk sesi baru."
                        } else {
                            it.errorMessage
                        }
                    )
                }
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (isStale()) return
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val partial = matches?.firstOrNull()?.trim().orEmpty()
            if (partial.isNotEmpty()) {
                consecutiveSilentErrors = 0
                currentSegmentPartial = partial
                val combined = joinTranscript(accumulatedPrefix, partial)
                _state.update { it.copy(partialText = combined) }
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private fun joinTranscript(prefix: String, nextSegment: String): String {
        val cleanPrefix = prefix.trim()
        val cleanNext = nextSegment.trim()
        val joined = when {
            cleanPrefix.isEmpty() -> cleanNext
            cleanNext.isEmpty() -> cleanPrefix
            else -> "$cleanPrefix $cleanNext"
        }
        return joined.take(TranslationRepository.MAX_TRANSLATE_CHARS)
    }

    private fun destroyRecognizerInternal() {
        speechRecognizer?.destroy()
        speechRecognizer = null
    }

    fun release() {
        isReleased = true
        isContinuousSessionActive = false
        activeSessionId++
        mainHandler.post {
            cancelPendingRestart()
            stopTimer()
            destroyRecognizerInternal()
        }
    }
}
