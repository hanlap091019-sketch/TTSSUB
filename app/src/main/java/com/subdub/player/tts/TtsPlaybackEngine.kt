package com.subdub.player.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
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
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Coordinates subtitle AI dubbing:
 * - Pre-fetches next 4 cues via Edge Neural TTS so audio plays instantly
 * - Auto-speeds up long Vietnamese sentences (up to 1.45x) to avoid overlap
 * - Triggers smooth audio ducking on ExoPlayer
 * - Falls back automatically to Android native TextToSpeech if Edge TTS fails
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
    private val prefetchJobs = mutableMapOf<Int, Job>()

    private var lastSpokenCueIndex = -1
    private var isCurrentlyDucking = false

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = systemTts?.setLanguage(Locale("vi", "VN"))
            systemTtsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
            if (!systemTtsReady) {
                systemTts?.language = Locale.getDefault()
                systemTtsReady = true
            }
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

    fun reset() {
        lastSpokenCueIndex = -1
        lastRawText = ""
        stopCurrent()
        prefetchJobs.values.forEach { it.cancel() }
        prefetchJobs.clear()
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
        speakCue(cue)

        // Warm up the next 2 cues gently behind the active cue
        if (prefs.ttsEngine == "edge") {
            prefetchUpcoming(cues, activeIndex + 1, count = 2)
        }
    }

    private var lastRawText: String = ""

    /**
     * Speaks embedded subtitle text emitted directly by ExoPlayer's onCues callback
     * when no external .srt file is loaded (zero API key needed).
     */
    fun speakEmbeddedText(rawText: String) {
        if (!prefs.aiDubEnabled) return
        val clean = com.subdub.player.subtitle.SrtParser.cleanForSpeech(rawText)
        if (clean.isBlank() || clean == lastRawText) return
        lastRawText = clean
        val estDurationMs = (clean.length * 65L).coerceIn(1400L, 6500L)
        speakCue(
            SubtitleCue(
                index = -1,
                startMs = 0L,
                endMs = estDurationMs,
                rawText = rawText,
                cleanText = clean
            )
        )
    }

    private fun prefetchUpcoming(cues: List<SubtitleCue>, startIndex: Int, count: Int) {
        val ratePercent = ((prefs.baseSpeechRate - 1.0f) * 100f).roundToInt().coerceIn(-25, 50)
        val voice = prefs.edgeVoice

        for (i in startIndex until (startIndex + count).coerceAtMost(cues.size)) {
            if (prefetchJobs[i]?.isActive == true) continue
            val text = cues[i].cleanText
            if (text.isBlank()) continue
            prefetchJobs[i] = scope.launch(Dispatchers.IO) {
                edgeClient.synthesizeToFile(text, voice, ratePercent)
            }
        }
    }

    private fun speakCue(cue: SubtitleCue) {
        speakJob?.cancel()
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null

        val text = cue.cleanText
        if (text.isBlank()) return

        if (prefs.ttsEngine == "system") {
            speakWithSystemTts(text)
            return
        }

        speakJob = scope.launch {
            val ratePercent = ((prefs.baseSpeechRate - 1.0f) * 100f).roundToInt().coerceIn(-25, 50)
            var file = edgeClient.synthesizeToFile(text, prefs.edgeVoice, ratePercent)
            if (file == null || !file.exists()) {
                // Fallback 1: Google Translate TTS over plain HTTPS (natural VN voice, no WebSocket)
                val lang = if (prefs.edgeVoice.startsWith("en", ignoreCase = true)) "en" else "vi"
                file = edgeClient.synthesizeViaGoogleFallback(text, lang)
            }
            if (file != null && file.exists()) {
                playMp3File(file, cue.durationMs)
            } else {
                // Fallback 2: Offline Android system TTS
                val reason = edgeClient.lastError?.take(45)?.let { " ($it)" }.orEmpty()
                onStatusMessage("Edge TTS lỗi$reason -> dùng TTS máy")
                speakWithSystemTts(text)
            }
        }
    }

    private suspend fun playMp3File(file: File, targetDurationMs: Long) =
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

                    // Smart speed-up if Vietnamese line is longer than cue duration
                    val audioMs = duration.toLong().coerceAtLeast(1L)
                    val safeTarget = targetDurationMs.coerceAtLeast(800L)
                    val speed = if (audioMs > safeTarget + 250L) {
                        (audioMs.toFloat() / safeTarget.toFloat()).coerceIn(1.0f, 1.45f)
                    } else {
                        1.0f
                    }
                    runCatching {
                        playbackParams = PlaybackParams().setSpeed(speed)
                    }

                    setOnCompletionListener {
                        it.release()
                        if (mediaPlayer === it) mediaPlayer = null
                        setDucking(false)
                    }
                    setOnErrorListener { player, _, _ ->
                        player.release()
                        if (mediaPlayer === player) mediaPlayer = null
                        setDucking(false)
                        true
                    }
                }
                mediaPlayer = mp
                setDucking(true)
                mp.start()
            }.onFailure {
                setDucking(false)
            }
        }

    private fun speakWithSystemTts(text: String) {
        if (!systemTtsReady) return
        systemTts?.setSpeechRate(prefs.baseSpeechRate.coerceIn(0.8f, 1.5f))
        systemTts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
    }

    private fun setDucking(duck: Boolean) {
        if (isCurrentlyDucking == duck) return
        isCurrentlyDucking = duck
        onDuckChanged(duck)
    }

    fun release() {
        stopCurrent()
        prefetchJobs.values.forEach { it.cancel() }
        prefetchJobs.clear()
        runCatching { systemTts?.shutdown() }
        systemTts = null
        scope.cancel()
    }
}
