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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Coordinates subtitle AI dubbing:
 * - Synthesizes and plays the active cue FIRST (never starved by background prefetch!)
 * - Prefetches the next cue only AFTER the active cue has started playing
 * - Starts MediaPlayer BEFORE applying PlaybackParams speed adjustment (prevents OEM silent failures)
 * - Supports Edge Neural TTS, Google Translate TTS HTTPS, and specific Android System TTS Vietnamese voices
 */
class TtsPlaybackEngine(
    context: Context,
    private val prefs: PrefsManager,
    private val onDuckChanged: (Boolean) -> Unit,
    private val onStatusMessage: (String) -> Unit
) : TextToSpeech.OnInitListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val edgeClient = EdgeTtsClient(context.cacheDir)
    private var systemTts: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    private var systemTtsReady = false

    private var mediaPlayer: MediaPlayer? = null
    private var speakJob: Job? = null
    private var prefetchJob: Job? = null

    private var lastSpokenCueIndex = -1
    private var lastRawText: String = ""
    private var isCurrentlyDucking = false
    private var announcedSpeaking = false

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            systemTtsReady = true
            applySystemVoice()
            systemTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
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
        prefetchJob?.cancel()
        prefetchJob = null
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
        val nextCue = cues.getOrNull(activeIndex + 1)
        speakCue(cue, nextCue)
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
            nextCue = null
        )
    }

    private fun schedulePrefetchNext(nextCue: SubtitleCue?) {
        val nextText = nextCue?.cleanText?.takeIf { it.isNotBlank() } ?: return
        val engine = prefs.ttsEngine
        if (engine != "edge" && engine != "google") return

        prefetchJob?.cancel()
        val ratePercent = ((prefs.baseSpeechRate - 1.0f) * 100f).roundToInt().coerceIn(-25, 50)
        val voice = prefs.edgeVoice
        prefetchJob = scope.launch(Dispatchers.IO) {
            // Brief yield so active playback stays completely smooth
            delay(200L)
            if (engine == "google") {
                edgeClient.synthesizeViaGoogleFallback(nextText, "vi")
            } else {
                edgeClient.synthesizeToFile(nextText, voice, ratePercent)
            }
        }
    }

    private fun speakCue(cue: SubtitleCue, nextCue: SubtitleCue?) {
        speakJob?.cancel()
        prefetchJob?.cancel()
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null

        val text = cue.cleanText
        if (text.isBlank()) return

        if (prefs.ttsEngine == "system") {
            announceOnce("TTS máy Android")
            speakWithSystemTts(text)
            return
        }

        speakJob = scope.launch {
            if (prefs.ttsEngine == "google") {
                val file = edgeClient.synthesizeViaGoogleFallback(text, "vi")
                if (file != null && file.exists()) {
                    announceOnce("Google TTS")
                    val played = playMp3File(file, cue.durationMs, baseSpeed = prefs.baseSpeechRate)
                    if (played) {
                        schedulePrefetchNext(nextCue)
                    } else {
                        speakWithSystemTts(text)
                    }
                } else {
                    val reason = edgeClient.lastError?.take(45)?.let { " ($it)" }.orEmpty()
                    onStatusMessage("Google TTS lỗi$reason -> dùng TTS máy")
                    speakWithSystemTts(text)
                }
                return@launch
            }

            // Default: Edge Neural AI
            val ratePercent = ((prefs.baseSpeechRate - 1.0f) * 100f).roundToInt().coerceIn(-25, 50)
            var usedGoogleFallback = false
            var file = edgeClient.synthesizeToFile(text, prefs.edgeVoice, ratePercent)
            if (file == null || !file.exists()) {
                usedGoogleFallback = true
                file = edgeClient.synthesizeViaGoogleFallback(text, "vi")
            }
            if (file != null && file.exists()) {
                announceOnce(if (usedGoogleFallback) "Google TTS (dự phòng)" else "Edge AI")
                val baseSpeed = if (usedGoogleFallback) prefs.baseSpeechRate else 1.0f
                val played = playMp3File(file, cue.durationMs, baseSpeed = baseSpeed)
                if (played) {
                    schedulePrefetchNext(nextCue)
                } else {
                    speakWithSystemTts(text)
                }
            } else {
                val reason = edgeClient.lastError?.take(45)?.let { " ($it)" }.orEmpty()
                onStatusMessage("Edge TTS lỗi$reason -> dùng TTS máy")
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
        prefetchJob?.cancel()
        prefetchJob = null
        runCatching { systemTts?.shutdown() }
        systemTts = null
        scope.cancel()
    }
}
