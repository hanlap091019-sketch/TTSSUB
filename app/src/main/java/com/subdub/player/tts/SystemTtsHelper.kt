package com.subdub.player.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

/**
 * Reliable Android TextToSpeech initializer (Phone + Android TV / TV Box):
 * - Prefers Google Speech Services ("com.google.android.tts") directly when installed,
 *   even if the OEM (Samsung/Xiaomi/TV Box) hasn't switched the default system TTS engine yet.
 * - Falls back seamlessly to the device's default TTS engine if Google TTS is unavailable
 *   OR binds with zero installed voices (common on TV boxes).
 * - Applies TV/HDMI-safe AudioAttributes (USAGE_MEDIA / CONTENT_TYPE_MUSIC) so TTS isn't muted.
 * - Lists installed voices across all languages (prioritizing user's preferred language first).
 */
object SystemTtsHelper {

    const val GOOGLE_TTS_PACKAGE = "com.google.android.tts"

    fun isGoogleTtsInstalled(context: Context): Boolean {
        return runCatching {
            context.packageManager.getPackageInfo(GOOGLE_TTS_PACKAGE, 0)
            true
        }.getOrDefault(false)
    }

    /**
     * Uses USAGE_MEDIA + CONTENT_TYPE_MUSIC because some Android TV / HDMI / ARC firmwares
     * mute or misroute CONTENT_TYPE_SPEECH from background/overlay TTS calls.
     */
    fun applyPlaybackAudioAttributes(tts: TextToSpeech) {
        runCatching {
            tts.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
        }
    }

    fun buildSpeakParams(): Bundle = Bundle().apply {
        putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
    }

    fun getMediaVolumePercent(context: Context): Int {
        return runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(0)
            ((cur * 100f) / max).toInt().coerceIn(0, 100)
        }.getOrDefault(100)
    }

    fun getInstalledEnginesLabel(tts: TextToSpeech?): String {
        val engines = runCatching { tts?.engines.orEmpty() }.getOrDefault(emptyList())
        if (engines.isEmpty()) return "none"
        return engines.joinToString(", ") { e ->
            e.label?.takeIf { it.isNotBlank() } ?: e.name
        }
    }

    fun create(
        context: Context,
        onResult: (tts: TextToSpeech, engineLabel: String, success: Boolean) -> Unit
    ): TextToSpeech {
        val appCtx = context.applicationContext
        if (isGoogleTtsInstalled(appCtx)) {
            lateinit var googleTts: TextToSpeech
            googleTts = TextToSpeech(appCtx, { status ->
                if (status == TextToSpeech.SUCCESS) {
                    applyPlaybackAudioAttributes(googleTts)
                    val googleVoices = countInstalledVoices(googleTts)
                    val defaultEnginePkg = runCatching { googleTts.defaultEngine }.getOrNull()
                    if (googleVoices == 0 && !defaultEnginePkg.isNullOrBlank() && defaultEnginePkg != GOOGLE_TTS_PACKAGE) {
                        // On TV boxes where Google TTS is a stub with no voice data, try the device's default engine.
                        initDefault(appCtx) { defTts, defLabel, defOk ->
                            val defVoices = if (defOk) countInstalledVoices(defTts) else 0
                            if (defOk && defVoices > 0) {
                                runCatching { googleTts.shutdown() }
                                onResult(defTts, defLabel, true)
                            } else {
                                runCatching { defTts.shutdown() }
                                onResult(googleTts, "Google Speech", true)
                            }
                        }
                    } else {
                        onResult(googleTts, "Google Speech", true)
                    }
                } else {
                    runCatching { googleTts.shutdown() }
                    initDefault(appCtx, onResult)
                }
            }, GOOGLE_TTS_PACKAGE)
            return googleTts
        }
        return initDefault(appCtx, onResult)
    }

    private fun countInstalledVoices(tts: TextToSpeech): Int {
        return runCatching {
            tts.voices?.count { !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) } ?: 0
        }.getOrDefault(0)
    }

    private fun initDefault(
        appCtx: Context,
        onResult: (tts: TextToSpeech, engineLabel: String, success: Boolean) -> Unit
    ): TextToSpeech {
        lateinit var defaultTts: TextToSpeech
        defaultTts = TextToSpeech(appCtx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                applyPlaybackAudioAttributes(defaultTts)
            }
            val pkg = runCatching { defaultTts.defaultEngine }.getOrNull().orEmpty()
            val label = when {
                pkg == GOOGLE_TTS_PACKAGE -> "Google Speech"
                pkg.isNotBlank() -> pkg.substringAfterLast('.').ifBlank { "System TTS" }
                else -> "System TTS"
            }
            onResult(defaultTts, label, status == TextToSpeech.SUCCESS)
        }
        return defaultTts
    }

    /**
     * Picks the best available language/voice fallback so TTS never silently stays on an unsupported locale.
     */
    fun applyBestAvailableLanguage(tts: TextToSpeech, preferredLangCode: String = "vi"): Boolean {
        val pref = preferredLangCode.lowercase(Locale.US).substringBefore("-").substringBefore("_")
        val candidates = listOf(
            if (pref == "vi") Locale("vi", "VN") else Locale(pref),
            Locale("vi", "VN"),
            Locale.getDefault(),
            Locale.US
        ).distinct()

        for (loc in candidates) {
            val res = runCatching { tts.setLanguage(loc) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (res >= TextToSpeech.LANG_AVAILABLE) {
                return true
            }
        }

        val firstVoice = listVoices(tts, pref).firstOrNull()
        if (firstVoice != null) {
            val ok = runCatching { tts.voice = firstVoice; true }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    fun listVoices(tts: TextToSpeech, primaryLangCode: String = "vi"): List<Voice> {
        val prefLang = primaryLangCode.lowercase(Locale.US).substringBefore("-").substringBefore("_")
        runCatching { tts.setLanguage(Locale(prefLang)) }
        val sysLang = Locale.getDefault().language.lowercase(Locale.US)
        return runCatching {
            tts.voices
                ?.filter { !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
                ?.sortedWith(
                    compareBy<Voice> { v ->
                        val lang = v.locale?.language?.lowercase(Locale.US).orEmpty()
                        when (lang) {
                            prefLang -> 0
                            "vi" -> 1
                            "en" -> 2
                            sysLang -> 3
                            else -> 4
                        }
                    }.thenBy { it.isNetworkConnectionRequired }
                        .thenBy { it.locale?.toLanguageTag().orEmpty() }
                        .thenBy { it.name }
                )
                .orEmpty()
        }.getOrDefault(emptyList())
    }

    fun listVietnameseVoices(tts: TextToSpeech): List<Voice> = listVoices(tts, "vi")
}
