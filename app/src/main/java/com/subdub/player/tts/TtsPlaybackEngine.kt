package com.subdub.player.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.SystemClock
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
import java.io.FileInputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Coordinates subtitle AI dubbing for Edge Neural AI, Google Speech Services (TTS máy),
 * and Google Translate TTS:
 * - Uses persistent WebSocket 6-cue lookahead prefetch via EdgeTtsClient (0ms start on cached lines)
 * - Computes exact available window until the NEXT subtitle cue (borrowing silent gaps cleanly)
 * - Dynamic auto-speedup for BOTH Google Voice (system TTS, up to 2.35x with live self-calibration!)
 *   and MP3 playback (Edge/Google Translate, up to 2.15x with pitch=1.0f) so long sentences NEVER miss
 * - Smart tail protection on System TTS so the last word of a cue isn't abruptly cut off
 * - Instant zero-latency fallback to calibrated System TTS if an uncached Edge line times out
 */
class TtsPlaybackEngine(
    context: Context,
    private val prefs: PrefsManager,
    private val onDuckChanged: (Boolean) -> Unit,
    private val onStatusMessage: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val edgeClient = EdgeTtsClient(context.cacheDir)
    private var systemTts: TextToSpeech? = null
    private var systemTtsReady = false
    private var systemEngineLabel = "TTS máy"
    private var warnedZeroVolume = false

    private var mediaPlayer: MediaPlayer? = null
    private var speakJob: Job? = null

    private var lastSpokenCueIndex = -1
    private var lastRawText: String = ""
    private var isCurrentlyDucking = false
    private var announcedSpeaking = false

    // Live self-calibrating speech timing for Google Speech Services / System TTS
    private data class UtteranceMetric(
        val wordCount: Int,
        val pauseMs: Long,
        val usedRate: Float,
        @Volatile var startElapsedMs: Long = 0L,
        @Volatile var estimatedEndElapsedMs: Long = 0L
    )

    private val utteranceMetrics = ConcurrentHashMap<String, UtteranceMetric>()

    @Volatile
    private var activeSystemUtteranceId: String? = null

    @Volatile
    private var activeSystemEstimatedEndMs: Long = 0L

    // Vietnamese Google Speech default at 1.0x (~265ms/syllable); auto-calibrates via EMA on every completed line
    @Volatile
    private var calibratedMsPerWord: Float = 265f

    init {
        systemTts = SystemTtsHelper.create(context) { tts, label, success ->
            systemTts = tts
            systemEngineLabel = label
            systemTtsReady = success
            if (success) {
                applySystemVoice()
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        val now = SystemClock.elapsedRealtime()
                        if (utteranceId != null) {
                            utteranceMetrics[utteranceId]?.let { m ->
                                m.startElapsedMs = now
                                val estDur = ((m.wordCount * calibratedMsPerWord + m.pauseMs) / m.usedRate).toLong()
                                m.estimatedEndElapsedMs = now + estDur
                                activeSystemUtteranceId = utteranceId
                                activeSystemEstimatedEndMs = m.estimatedEndElapsedMs
                            }
                        }
                        scope.launch { setDucking(true) }
                    }

                    override fun onDone(utteranceId: String?) {
                        val now = SystemClock.elapsedRealtime()
                        if (utteranceId != null) {
                            val m = utteranceMetrics.remove(utteranceId)
                            if (m != null && m.startElapsedMs > 0L && m.wordCount >= 4) {
                                val actualMs = now - m.startElapsedMs
                                if (actualMs in 450L..12_000L) {
                                    val normalized1x = (actualMs * m.usedRate) - m.pauseMs
                                    val measuredPerWord = (normalized1x / m.wordCount.toFloat()).coerceIn(170f, 380f)
                                    calibratedMsPerWord = calibratedMsPerWord * 0.72f + measuredPerWord * 0.28f
                                }
                            }
                            if (activeSystemUtteranceId == utteranceId) {
                                activeSystemUtteranceId = null
                                activeSystemEstimatedEndMs = 0L
                            }
                        }
                        scope.launch {
                            if (activeSystemUtteranceId == null && mediaPlayer == null) {
                                setDucking(false)
                            }
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId != null) {
                            utteranceMetrics.remove(utteranceId)
                            if (activeSystemUtteranceId == utteranceId) {
                                activeSystemUtteranceId = null
                                activeSystemEstimatedEndMs = 0L
                            }
                        }
                        scope.launch {
                            if (activeSystemUtteranceId == null && mediaPlayer == null) {
                                setDucking(false)
                            }
                        }
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        if (utteranceId != null) {
                            utteranceMetrics.remove(utteranceId)
                            if (activeSystemUtteranceId == utteranceId) {
                                activeSystemUtteranceId = null
                                activeSystemEstimatedEndMs = 0L
                            }
                        }
                        if (!interrupted) {
                            scope.launch {
                                if (activeSystemUtteranceId == null && mediaPlayer == null) {
                                    setDucking(false)
                                }
                            }
                        }
                    }
                })
            }
        }
    }

    fun reloadVoice() {
        announcedSpeaking = false
        calibratedMsPerWord = 265f
        applySystemVoice()
        reset()
    }

    private fun applySystemVoice() {
        val tts = systemTts ?: return
        if (!systemTtsReady) return
        SystemTtsHelper.applyPlaybackAudioAttributes(tts)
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
        val prefLang = prefs.preferredSubLanguages.substringBefore(",").lowercase(Locale.US).ifBlank { "vi" }
        SystemTtsHelper.applyBestAvailableLanguage(tts, prefLang)
    }

    fun reset() {
        lastSpokenCueIndex = -1
        lastRawText = ""
        edgeClient.cancelPrefetch()
        stopCurrent()
    }

    fun stopCurrent() {
        speakJob?.cancel()
        speakJob = null
        stopMediaPlayerOnly()
        activeSystemUtteranceId = null
        activeSystemEstimatedEndMs = 0L
        utteranceMetrics.clear()
        runCatching { systemTts?.stop() }
        setDucking(false)
    }

    private fun stopMediaPlayerOnly() {
        runCatching {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        }
        mediaPlayer = null
    }

    /**
     * Pre-warms the persistent Edge/Google cache right after loading a subtitle file or seeking,
     * so even the very first upcoming cue plays with 0ms latency.
     */
    fun prewarmFrom(cues: List<SubtitleCue>, currentPositionMs: Long, offsetMs: Long) {
        if (!prefs.aiDubEnabled || cues.isEmpty()) return
        val engine = prefs.ttsEngine
        if (engine != "edge" && engine != "google") return

        val effectivePos = currentPositionMs - offsetMs
        val startIdx = cues.indexOfFirst { it.endMs >= effectivePos }.takeIf { it >= 0 } ?: return
        val upcomingTexts = buildList {
            for (i in 0 until PREFETCH_AHEAD_COUNT) {
                cues.getOrNull(startIdx + i)?.cleanText?.takeIf { it.isNotBlank() }?.let { add(it) }
            }
        }
        triggerAheadPrefetch(upcomingTexts)
    }

    /**
     * Called on every player sync tick (~120ms) when video is playing.
     */
    fun onCueActive(cues: List<SubtitleCue>, activeIndex: Int) {
        if (!prefs.aiDubEnabled || activeIndex < 0 || activeIndex >= cues.size) return
        if (activeIndex == lastSpokenCueIndex) return
        lastSpokenCueIndex = activeIndex

        val cue = cues[activeIndex]
        val availableMs = computeAvailableWindowMs(cues, activeIndex)
        val upcomingTexts = buildList {
            for (i in 1..PREFETCH_AHEAD_COUNT) {
                cues.getOrNull(activeIndex + i)?.cleanText?.takeIf { it.isNotBlank() }?.let { add(it) }
            }
        }
        speakCue(cue, availableMs, upcomingTexts)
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
        val estDurationMs = (clean.length * 62L).coerceIn(1400L, 6000L)
        speakCue(
            cue = SubtitleCue(
                index = -1,
                startMs = 0L,
                endMs = estDurationMs,
                rawText = rawText,
                cleanText = clean
            ),
            availableMs = estDurationMs,
            upcomingTexts = emptyList()
        )
    }

    /**
     * Computes how many milliseconds this cue actually has before colliding with the next cue.
     * - Tight/overlapping dialogue: strictly fits before nextCue.startMs - 160ms
     * - Dialogue with silent pause after it: borrows up to 1.3s of silence so voice stays natural
     */
    private fun computeAvailableWindowMs(cues: List<SubtitleCue>, activeIndex: Int): Long {
        val cue = cues[activeIndex]
        val cueDur = cue.durationMs.coerceAtLeast(800L)
        val nextCue = cues.getOrNull(activeIndex + 1)
        return if (nextCue != null) {
            val gapToNextStart = (nextCue.startMs - cue.startMs).coerceAtLeast(750L)
            minOf(cueDur + 1300L, gapToNextStart - 160L).coerceAtLeast(750L)
        } else {
            cueDur + 1200L
        }
    }

    private fun triggerAheadPrefetch(upcomingTexts: List<String>) {
        if (upcomingTexts.isEmpty()) return
        val engine = prefs.ttsEngine
        if (engine != "edge" && engine != "google") return
        val ratePercent = ((prefs.baseSpeechRate - 1.0f) * 100f).roundToInt().coerceIn(-25, 50)
        if (engine == "google") {
            edgeClient.updateGooglePrefetchWindow(upcomingTexts, prefs.googleTtsLang)
        } else {
            edgeClient.updateEdgePrefetchWindow(upcomingTexts, prefs.edgeVoice, ratePercent)
        }
    }

    private fun speakCue(cue: SubtitleCue, availableMs: Long, upcomingTexts: List<String>) {
        speakJob?.cancel()

        val text = cue.cleanText
        if (text.isBlank()) return

        if (prefs.ttsEngine == "system") {
            stopMediaPlayerOnly()
            announceOnce(systemEngineLabel)
            speakWithSystemTts(text, availableMs)
            return
        }

        val startedAtMs = SystemClock.elapsedRealtime()
        speakJob = scope.launch {
            if (prefs.ttsEngine == "google") {
                val gLang = prefs.googleTtsLang
                // Fast path: check disk cache first (0ms)
                var file = edgeClient.getCachedGoogleFile(text, gLang)
                if (file == null) {
                    val waitBudget = minOf(2200L, (availableMs * 0.65).toLong()).coerceIn(950L, 2200L)
                    file = withTimeoutOrNull(waitBudget) {
                        edgeClient.synthesizeViaGoogleFallback(text, gLang)
                    }
                }
                triggerAheadPrefetch(upcomingTexts)

                val elapsed = SystemClock.elapsedRealtime() - startedAtMs
                val remainingMs = (availableMs - elapsed).coerceAtLeast(700L)
                if (file != null && file.exists()) {
                    announceOnce("Google TTS ($gLang)")
                    val played = playMp3File(file, remainingMs, baseSpeed = prefs.baseSpeechRate)
                    if (!played) speakWithSystemTts(text, remainingMs)
                } else {
                    speakWithSystemTts(text, remainingMs)
                }
                return@launch
            }

            // Default: Edge Neural AI (persistent WebSocket + 6-cue lookahead cache!)
            val ratePercent = ((prefs.baseSpeechRate - 1.0f) * 100f).roundToInt().coerceIn(-25, 50)
            val voice = prefs.edgeVoice

            // Fast path: already cached on disk by our 6-cue lookahead worker -> 0ms!
            var file = edgeClient.getCachedEdgeFile(text, voice, ratePercent)
            var usedFallback = false

            if (file == null) {
                val waitBudget = minOf(2100L, (availableMs * 0.65).toLong()).coerceIn(950L, 2100L)
                file = withTimeoutOrNull(waitBudget) {
                    edgeClient.synthesizeToFile(text, voice, ratePercent, highPriority = true)
                }
            }

            // Keep the persistent WebSocket fed with the next 6 cues immediately
            triggerAheadPrefetch(upcomingTexts)

            val elapsed = SystemClock.elapsedRealtime() - startedAtMs
            val remainingMs = (availableMs - elapsed).coerceAtLeast(700L)

            if (file != null && file.exists()) {
                announceOnce("Edge AI")
                val played = playMp3File(file, remainingMs, baseSpeed = 1.0f)
                if (!played) speakWithSystemTts(text, remainingMs)
                return@launch
            }

            // Uncached Edge line missed its deadline -> instant 0ms fallback to calibrated System TTS if ready!
            if (systemTtsReady) {
                stopMediaPlayerOnly()
                announceOnce("$systemEngineLabel (fallback)")
                speakWithSystemTts(text, remainingMs)
                return@launch
            }

            // Otherwise quick HTTPS Google Translate fallback
            usedFallback = true
            val gFile = withTimeoutOrNull(1800L) {
                edgeClient.synthesizeViaGoogleFallback(text, prefs.googleTtsLang)
            }
            val elapsed2 = SystemClock.elapsedRealtime() - startedAtMs
            val remainingMs2 = (availableMs - elapsed2).coerceAtLeast(700L)
            if (gFile != null && gFile.exists()) {
                announceOnce(if (usedFallback) "Google TTS (fallback)" else "Edge AI")
                val played = playMp3File(gFile, remainingMs2, baseSpeed = prefs.baseSpeechRate)
                if (!played) speakWithSystemTts(text, remainingMs2)
            } else {
                speakWithSystemTts(text, remainingMs2)
            }
        }
    }

    private fun announceOnce(engineLabel: String) {
        if (!warnedZeroVolume && SystemTtsHelper.getMediaVolumePercent(appContext) == 0) {
            warnedZeroVolume = true
            onStatusMessage("⚠ Âm lượng TV/Media đang ở mức 0% — hãy tăng volume!")
            return
        }
        if (!announcedSpeaking) {
            announcedSpeaking = true
            onStatusMessage("🔊 AI đang đọc ($engineLabel)")
        }
    }

    private suspend fun playMp3File(
        file: File,
        availableWindowMs: Long,
        baseSpeed: Float = 1.0f
    ): Boolean =
        withContext(Dispatchers.Main.immediate) {
            runCatching {
                stopMediaPlayerOnly()
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    FileInputStream(file).use { fis ->
                        setDataSource(fis.fd)
                    }
                    prepare()
                    setVolume(1.0f, 1.0f)

                    setOnCompletionListener {
                        it.release()
                        if (mediaPlayer === it) mediaPlayer = null
                        if (activeSystemUtteranceId == null) setDucking(false)
                    }
                    setOnErrorListener { player, what, extra ->
                        player.release()
                        if (mediaPlayer === player) mediaPlayer = null
                        if (activeSystemUtteranceId == null) setDucking(false)
                        onStatusMessage("Lỗi phát audio TTS ($what/$extra)")
                        true
                    }
                }
                mediaPlayer = mp
                setDucking(true)
                mp.start()

                // Apply speed adjustment ONLY AFTER start() so OEM MediaPlayers never stall or mute.
                // Dynamically speeds up long lines up to 2.15x (keeping pitch=1.0f natural!) so nothing gets clipped.
                val audioMs = mp.duration.toLong().coerceAtLeast(1L)
                val safeWindow = availableWindowMs.coerceAtLeast(750L)
                val safeBase = baseSpeed.coerceIn(0.75f, 1.6f)
                val effectiveAudioMs = (audioMs / safeBase).toLong()
                val speed = if (effectiveAudioMs > safeWindow) {
                    ((audioMs.toFloat() / safeWindow.toFloat()) * 1.04f).coerceIn(safeBase, 2.15f)
                } else {
                    safeBase
                }
                if (abs(speed - 1.0f) > 0.04f) {
                    runCatching {
                        val params = PlaybackParams()
                            .setSpeed(speed)
                            .setPitch(1.0f)
                            .setAudioFallbackMode(PlaybackParams.AUDIO_FALLBACK_MODE_DEFAULT)
                        mp.playbackParams = params
                    }
                }
                true
            }.getOrElse { e ->
                setDucking(false)
                onStatusMessage("Lỗi MediaPlayer TTS: ${e.message ?: "không rõ"}")
                false
            }
        }

    /**
     * Speaks with Android System TTS / Google Speech Services using:
     * - Zero per-line IPC voice lookup (voice is already applied on init/reload)
     * - Self-calibrated Vietnamese speaking speed estimator
     * - Dynamic auto-speedup up to 2.35x so long sentences finish BEFORE the next subtitle cue
     * - Smart tail protection: uses QUEUE_ADD if the previous cue has <=450ms left and enough room remains
     */
    private fun speakWithSystemTts(text: String, availableWindowMs: Long) {
        val tts = systemTts
        if (!systemTtsReady || tts == null) {
            onStatusMessage("TTS máy chưa sẵn sàng — hãy kiểm tra Cài đặt TTS Android")
            return
        }

        val now = SystemClock.elapsedRealtime()
        val prevRemainingMs = if (activeSystemUtteranceId != null) {
            (activeSystemEstimatedEndMs - now).coerceAtLeast(0L)
        } else {
            0L
        }

        val useQueueAdd = prevRemainingMs in 40L..450L && (availableWindowMs - prevRemainingMs) >= 850L
        val effectiveWindowMs = if (useQueueAdd) {
            (availableWindowMs - prevRemainingMs).coerceAtLeast(750L)
        } else {
            availableWindowMs.coerceAtLeast(750L)
        }

        val stats = analyzeVietnameseSpeech(text)
        val baseRate = prefs.baseSpeechRate.coerceIn(0.75f, 1.6f)
        val estAt1xMs = (stats.wordCount * calibratedMsPerWord) + stats.pauseMs + 180f
        val estAtBaseMs = estAt1xMs / baseRate

        val finalRate = if (estAtBaseMs > effectiveWindowMs) {
            ((estAt1xMs / effectiveWindowMs.toFloat()) * 1.07f).coerceIn(baseRate, 2.35f)
        } else {
            baseRate
        }

        val utteranceId = UUID.randomUUID().toString()
        utteranceMetrics[utteranceId] = UtteranceMetric(
            wordCount = stats.wordCount,
            pauseMs = stats.pauseMs,
            usedRate = finalRate
        )
        if (!useQueueAdd) {
            activeSystemUtteranceId = utteranceId
            activeSystemEstimatedEndMs = now + (estAt1xMs / finalRate).toLong()
        }

        tts.setSpeechRate(finalRate)
        val queueMode = if (useQueueAdd) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
        val res = runCatching {
            tts.speak(text, queueMode, SystemTtsHelper.buildSpeakParams(), utteranceId)
        }.getOrDefault(TextToSpeech.ERROR)
        if (res != TextToSpeech.SUCCESS) {
            utteranceMetrics.remove(utteranceId)
            if (activeSystemUtteranceId == utteranceId) {
                activeSystemUtteranceId = null
                activeSystemEstimatedEndMs = 0L
            }
            onStatusMessage("Lỗi $systemEngineLabel: speak()=$res — kiểm tra gói giọng trong Cài đặt TTS TV")
        }
    }

    private data class SpeechStats(val wordCount: Int, val pauseMs: Long)

    private fun analyzeVietnameseSpeech(text: String): SpeechStats {
        val words = text.trim().split(Regex("""\s+""")).count { it.isNotEmpty() }.coerceAtLeast(1)
        var pauseMs = 0L
        for (ch in text) {
            when (ch) {
                ',', ';', ':', '–', '-' -> pauseMs += 110L
                '.', '!', '?', '…' -> pauseMs += 200L
            }
        }
        return SpeechStats(wordCount = words, pauseMs = pauseMs.coerceAtMost(900L))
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

    companion object {
        private const val PREFETCH_AHEAD_COUNT = 6
    }
}
