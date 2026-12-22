package com.subdub.player.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice

/**
 * Reliable Android TextToSpeech initializer:
 * - Prefers Google Speech Services ("com.google.android.tts") directly when installed,
 *   even if the OEM (Samsung/Xiaomi/TV Box) hasn't switched the default system TTS engine yet.
 * - Falls back seamlessly to the device's default TTS engine if Google TTS is unavailable.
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
     * Initializes TTS preferring Google Speech Services when installed, with automatic fallback
     * to the system default engine. Calls [onResult] on the callback thread with (tts, engineName, ok).
     */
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
            onResult(defaultTts, "TTS mặc định", status == TextToSpeech.SUCCESS)
        }
        return defaultTts
    }

    fun listVietnameseVoices(tts: TextToSpeech): List<Voice> {
        runCatching { tts.setLanguage(java.util.Locale("vi", "VN")) }
        return runCatching {
            tts.voices
                ?.filter { v ->
                    val lang = v.locale?.language.orEmpty()
                    lang.equals("vi", ignoreCase = true) ||
                        lang.equals("vie", ignoreCase = true) ||
                        v.name.startsWith("vi", ignoreCase = true)
                }
                ?.sortedWith(
                    compareBy<Voice> { it.isNetworkConnectionRequired }
                        .thenBy { it.name }
                )
                .orEmpty()
        }.getOrDefault(emptyList())
    }
}
