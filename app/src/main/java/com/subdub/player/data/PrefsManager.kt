package com.subdub.player.data

import android.content.Context
import android.content.SharedPreferences
import com.subdub.player.model.DisplaySettings

class PrefsManager(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("subdub_player_prefs", Context.MODE_PRIVATE)

    // TTS settings
    var aiDubEnabled: Boolean
        get() = prefs.getBoolean("ai_dub_enabled", true)
        set(value) = prefs.edit().putBoolean("ai_dub_enabled", value).apply()

    var ttsEngine: String
        // "edge", "google", or "system"
        get() = prefs.getString("tts_engine", "edge") ?: "edge"
        set(value) = prefs.edit().putString("tts_engine", value).apply()

    var edgeVoice: String
        get() = prefs.getString("edge_voice", VOICE_HOAI_MY) ?: VOICE_HOAI_MY
        set(value) = prefs.edit().putString("edge_voice", value).apply()

    var systemTtsVoice: String
        get() = prefs.getString("system_tts_voice", "") ?: ""
        set(value) = prefs.edit().putString("system_tts_voice", value.trim()).apply()

    var duckVolume: Float
        get() = prefs.getFloat("duck_volume", 0.22f)
        set(value) = prefs.edit().putFloat("duck_volume", value.coerceIn(0.0f, 1.0f)).apply()

    var baseSpeechRate: Float
        get() = prefs.getFloat("base_speech_rate", 1.05f)
        set(value) = prefs.edit().putFloat("base_speech_rate", value.coerceIn(0.75f, 1.6f)).apply()

    var autoSearchSub: Boolean
        get() = prefs.getBoolean("auto_search_sub", true)
        set(value) = prefs.edit().putBoolean("auto_search_sub", value).apply()

    var showSubtitleText: Boolean
        get() = prefs.getBoolean("show_subtitle_text", true)
        set(value) = prefs.edit().putBoolean("show_subtitle_text", value).apply()

    // User-supplied free API keys (optional; never hardcoded)
    var subDlApiKey: String
        get() = prefs.getString("subdl_api_key", "") ?: ""
        set(value) = prefs.edit().putString("subdl_api_key", value.trim()).apply()

    var openSubtitlesApiKey: String
        get() = prefs.getString("opensubtitles_api_key", "") ?: ""
        set(value) = prefs.edit().putString("opensubtitles_api_key", value.trim()).apply()

    var geminiApiKey: String
        get() = prefs.getString("gemini_api_key", "") ?: ""
        set(value) = prefs.edit().putString("gemini_api_key", value.trim()).apply()

    var lastUrl: String
        get() = prefs.getString("last_url", "") ?: ""
        set(value) = prefs.edit().putString("last_url", value.trim()).apply()

    // TV display / stretch / right-offset fix
    fun getDisplaySettings(): DisplaySettings {
        return DisplaySettings(
            scaleMode = prefs.getInt("disp_scale_mode", DisplaySettings.MODE_FIT),
            scaleX = prefs.getFloat("disp_scale_x", 1.0f),
            scaleY = prefs.getFloat("disp_scale_y", 1.0f),
            offsetX = prefs.getInt("disp_offset_x", 0),
            offsetY = prefs.getInt("disp_offset_y", 0),
            padRightPx = prefs.getInt("disp_pad_right", 0),
            padLeftPx = prefs.getInt("disp_pad_left", 0),
            padTopPx = prefs.getInt("disp_pad_top", 0),
            padBottomPx = prefs.getInt("disp_pad_bottom", 0)
        )
    }

    fun saveDisplaySettings(settings: DisplaySettings) {
        prefs.edit()
            .putInt("disp_scale_mode", settings.scaleMode)
            .putFloat("disp_scale_x", settings.scaleX)
            .putFloat("disp_scale_y", settings.scaleY)
            .putInt("disp_offset_x", settings.offsetX)
            .putInt("disp_offset_y", settings.offsetY)
            .putInt("disp_pad_right", settings.padRightPx)
            .putInt("disp_pad_left", settings.padLeftPx)
            .putInt("disp_pad_top", settings.padTopPx)
            .putInt("disp_pad_bottom", settings.padBottomPx)
            .apply()
    }

    companion object {
        const val VOICE_HOAI_MY = "vi-VN-HoaiMyNeural"
        const val VOICE_NAM_MINH = "vi-VN-NamMinhNeural"
        const val VOICE_EMMA_MULTI = "en-US-EmmaMultilingualNeural"
        const val VOICE_ANDREW_MULTI = "en-US-AndrewMultilingualNeural"
        const val VOICE_EN_ARIA = "en-US-AriaNeural"
    }
}
