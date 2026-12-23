package com.subdub.player.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale

/**
 * Reliable Android TextToSpeech initializer:
 * - Prefers Google Speech Services ("com.google.android.tts") directly when installed,
 *   even if the OEM (Samsung/Xiaomi/TV Box) hasn't switched the default system TTS engine yet.
 * - Falls back seamlessly to the device's default TTS engine if Google TTS is unavailable.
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

    fun create(
        context: Context,
        onResult: (tts: TextToSpeech, engineLabel: String, success: Boolean) -> Unit
    ): TextToSpeech {
        val appCtx = context.applicationContext
        if (isGoogleTtsInstalled(appCtx)) {
            lateinit var googleTts: TextToSpeech
            googleTts = TextToSpeech(appCtx, { status ->
                if (status == TextToSpeech.SUCCESS) {
                    onResult(googleTts, "Google Speech", true)
                } else {
                    runCatching { googleTts.shutdown() }
                    initDefault(appCtx, onResult)
                }
            }, GOOGLE_TTS_PACKAGE)
            return googleTts
        }
        return initDefault(appCtx, onResult)
    }

    private fun initDefault(
        appCtx: Context,
        onResult: (tts: TextToSpeech, engineLabel: String, success: Boolean) -> Unit
    ): TextToSpeech {
        lateinit var defaultTts: TextToSpeech
        defaultTts = TextToSpeech(appCtx) { status ->
            onResult(defaultTts, "System TTS", status == TextToSpeech.SUCCESS)
        }
        return defaultTts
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
