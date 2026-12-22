package com.subdub.player.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.subdub.player.data.PrefsManager
import com.subdub.player.model.SubtitleCue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Coordinates subtitle AI dubbing:
 * - Binds directly to Google Speech Services ("com.google.android.tts") when installed (supports Northern VN voices!)
 * - Uses deduplicated 3-cue ahead prefetch via EdgeTtsClient so upcoming lines are ALREADY cached on disk (0ms start)
 * - Never cancels an already in-flight prefetch when the next cue becomes active
 * - Fast 3.5s timeout on Edge TTS with instant HTTPS Google Translate / System TTS fallback so no line is ever skipped
 * - Starts MediaPlayer BEFORE applying PlaybackParams speed adjustment
 */
class TtsPlaybackEngine(
    context: Context,
    private val prefs: PrefsManager,
    private val onDuckChanged: (Boolean) -> Unit,
    private val onStatusMessage: (String) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val edgeClient = EdgeTtsClient(context.cacheDir)
    private var systemTts: TextToSpeech? = null
    private var systemTtsReady = false
    private var systemEngineLabel = "TTS máy"

    private var mediaPlayer: MediaPlayer? = null
    private var speakJob: Job? = null

    private var lastSpokenCueIndex = -1
    private var lastRawText: String = ""
    private var isCurrentlyDucking = false
    private var announcedSpeaking = false

    init {
        systemTts = SystemTtsHelper.create(context) { tts, label, success ->
            systemTts = tts
            systemEngineLabel = label
            systemTtsReady = success
            if (success) {
                applySystemVoice()
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        scope.launch { setDucking(true) }
                    }

                    override fun onDone(utteranceId: String?) {
                        scope.launch { setDucking(false) }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        scope.launch { setDucking(false) }
                    }
                })
            }
        }
    }

    fun reloadVoice() {
        announcedSpeaking = false
        applySystemVoice()
        reset()
    }

    private fun applySystemVoice() {
        val tts = systemTts ?: return
        if (!systemTtsReady) return
        val desiredName = prefs.systemTtsVoice
        if (desiredName.isNotBlank()) {
            val matched = runCatching {
                tts.voices?.firstOrNull { it.name == desiredName }
            }.getOrNull()
            if (matched != null) {
                tts.voice = matched
                return
            }
        }
        val res = tts.setLanguage(Locale("vi", "VN"))
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
            tts.language = Locale.getDefault()
        }
    }

    fun reset() {
        lastSpokenCueIndex = -1
        lastRawText = ""
        stopCurrent()
    }

    fun stopCurrent() {
        speakJob?.cancel()
        speakJob = null
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
        runCatching { systemTts?.stop() }
        setDucking(false)
    }

    /**
     * Called on every player sync tick (~120ms) when video is playing.
     */
    fun onCueActive(cues: List<SubtitleCue>, activeIndex: Int) {
        if (!prefs.aiDubEnabled || activeIndex < 0 || activeIndex >= cues.size) return
        if (activeIndex == lastSpokenCueIndex) return
        lastSpokenCueIndex = activeIndex

        val cue = cues[activeIndex]
        val upcoming = buildList {
            for (i in 1..3) {
                cues.getOrNull(activeIndex + i)?.let { add(it) }
            }
        }
        speakCue(cue, upcoming)
    }

    /**
     * Speaks embedded subtitle text emitted directly by ExoPlayer's onCues callback
     * when no external .srt file is loaded.
     */
    fun speakEmbeddedText(rawText: String) {
        if (!prefs.aiDubEnabled) return
        val clean = com.subdub.player.subtitle.SrtParser.cleanForSpeech(rawText)
        if (clean.isBlank() || clean == lastRawText) return
        lastRawText = clean
        val estDurationMs = (clean.length * 65L).coerceIn(1400L, 6500L)
        speakCue(
            cue = SubtitleCue(
                index = -1,
                startMs = 0L,
                endMs = estDurationMs,
                rawText = rawText,
                cleanText = clean
            ),
            upcoming = emptyList()
        )
    }

    private fun triggerAheadPrefetch(upcoming: List<SubtitleCue>) {
        if (upcoming.isEmpty()) return
        val engine = prefs.ttsEngine
        if (engine != "edge" && engine != "google") return
        val ratePercent = ((prefs.baseSpeechRate - 1.0f) * 100f).roundToInt().coerceIn(-25, 50)
        val voice = prefs.edgeVoice

        for (nextCue in upcoming) {
            val nextText = nextCue.cleanText
            if (nextText.isBlank()) continue
            if (engine == "google") {
                edgeClient.prefetchGoogle(nextText, "vi")
            } else {
                edgeClient.prefetch(nextText, voice, ratePercent)
            }
        }
    }

    private fun speakCue(cue: SubtitleCue, upcoming: List<SubtitleCue>) {
        speakJob?.cancel()
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null

        val text = cue.cleanText
        if (text.isBlank()) return

        if (prefs.ttsEngine == "system") {
            announceOnce(systemEngineLabel)
            speakWithSystemTts(text)
            return
        }

        speakJob = scope.launch {
            if (prefs.ttsEngine == "google") {
                val file = withTimeoutOrNull(3500L) {
                    edgeClient.synthesizeViaGoogleFallback(text, "vi")
                }
                triggerAheadPrefetch(upcoming)
                if (file != null && file.exists()) {
                    announceOnce("Google TTS")
                    val played = playMp3File(file, cue.durationMs, baseSpeed = prefs.baseSpeechRate)
                    if (!played) speakWithSystemTts(text)
                } else {
                    speakWithSystemTts(text)
                }
                return@launch
            }

            // Default: Edge Neural AI (awaits already-prefetched Deferred if in-flight!)
            val ratePercent = ((prefs.baseSpeechRate - 1.0f) * 100f).roundToInt().coerceIn(-25, 50)
            var usedGoogleFallback = false
            var file = withTimeoutOrNull(3500L) {
                edgeClient.synthesizeToFile(text, prefs.edgeVoice, ratePercent)
            }
            // Start ahead-prefetch for the next 3 cues immediately (never cancels in-flight!)
            triggerAheadPrefetch(upcoming)

            if (file == null || !file.exists()) {
                // Fast HTTPS fallback so this line is NEVER skipped in silence
                usedGoogleFallback = true
                file = withTimeoutOrNull(3000L) {
                    edgeClient.synthesizeViaGoogleFallback(text, "vi")
                }
            }

            if (file != null && file.exists()) {
                announceOnce(if (usedGoogleFallback) "Google TTS (dự phòng)" else "Edge AI")
                val baseSpeed = if (usedGoogleFallback) prefs.baseSpeechRate else 1.0f
                val played = playMp3File(file, cue.durationMs, baseSpeed = baseSpeed)
                if (!played) speakWithSystemTts(text)
            } else {
                speakWithSystemTts(text)
            }
        }
    }

    private fun announceOnce(engineLabel: String) {
        if (!announcedSpeaking) {
            announcedSpeaking = true
            onStatusMessage("🔊 AI đang đọc ($engineLabel)")
        }
    }

    private suspend fun playMp3File(
        file: File,
        targetDurationMs: Long,
        baseSpeed: Float = 1.0f
    ): Boolean =
        withContext(Dispatchers.Main.immediate) {
            runCatching {
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(file.absolutePath)
                    prepare()
                    setVolume(1.0f, 1.0f)

                    setOnCompletionListener {
                        it.release()
                        if (mediaPlayer === it) mediaPlayer = null
                        setDucking(false)
                    }
                    setOnErrorListener { player, what, extra ->
                        player.release()
                        if (mediaPlayer === player) mediaPlayer = null
                        setDucking(false)
                        onStatusMessage("Lỗi phát audio TTS ($what/$extra)")
                        true
                    }
                }
                mediaPlayer = mp
                setDucking(true)
                mp.start()

                // Apply speed adjustment ONLY AFTER start() so OEM MediaPlayers never stall or mute
                val audioMs = mp.duration.toLong().coerceAtLeast(1L)
                val safeTarget = targetDurationMs.coerceAtLeast(900L)
                val safeBase = baseSpeed.coerceIn(0.75f, 1.6f)
                val effectiveAudioMs = (audioMs / safeBase).toLong()
                val speed = if (effectiveAudioMs > safeTarget + 250L) {
                    (audioMs.toFloat() / safeTarget.toFloat()).coerceIn(safeBase, 1.55f)
                } else {
                    safeBase
                }
                if (abs(speed - 1.0f) > 0.04f) {
                    runCatching {
                        mp.playbackParams = mp.playbackParams.setSpeed(speed)
                    }
                }
                true
            }.getOrElse { e ->
                setDucking(false)
                onStatusMessage("Lỗi MediaPlayer TTS: ${e.message ?: "không rõ"}")
                false
            }
        }

    private fun speakWithSystemTts(text: String) {
        if (!systemTtsReady) {
            onStatusMessage("TTS máy chưa sẵn sàng — hãy kiểm tra Cài đặt TTS Android")
            return
        }
        applySystemVoice()
        systemTts?.setSpeechRate(prefs.baseSpeechRate.coerceIn(0.75f, 1.6f))
        systemTts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
    }

    private fun setDucking(duck: Boolean) {
        if (isCurrentlyDucking == duck) return
        isCurrentlyDucking = duck
        onDuckChanged(duck)
    }

    fun release() {
        stopCurrent()
        edgeClient.close()
        runCatching { systemTts?.shutdown() }
        systemTts = null
        scope.cancel()
    }
}
