package com.subdub.player.data

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.subdub.player.model.DisplaySettings

data class WatchHistoryItem(
    val url: String,
    val title: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val isLocalFile: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
    val subtitleLabel: String = "",
    val subtitleCacheFile: String = "",
    val subtitleQuery: String = "",
    val subtitleSeason: String = "",
    val subtitleEpisode: String = "",
    val subtitleOffsetMs: Long = 0L
)

class PrefsManager(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("subdub_player_prefs", Context.MODE_PRIVATE)
    private val gson = Gson()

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

    var preferredSubLanguages: String
        get() = prefs.getString("preferred_sub_languages", "VI,EN")?.ifBlank { "VI,EN" } ?: "VI,EN"
        set(value) = prefs.edit().putString("preferred_sub_languages", value.trim().ifBlank { "VI,EN" }).apply()

    var googleTtsLang: String
        get() = prefs.getString("google_tts_lang", "vi")?.ifBlank { "vi" } ?: "vi"
        set(value) = prefs.edit().putString("google_tts_lang", value.trim().ifBlank { "vi" }).apply()

    var showSubtitleText: Boolean
        get() = prefs.getBoolean("show_subtitle_text", true)
        set(value) = prefs.edit().putBoolean("show_subtitle_text", value).apply()

    var subtitleTextSizeSp: Float
        get() = prefs.getFloat("subtitle_text_size_sp", 21f).coerceIn(12f, 40f)
        set(value) = prefs.edit().putFloat("subtitle_text_size_sp", value.coerceIn(12f, 40f)).apply()

    var subtitleBottomMarginDp: Int
        get() = prefs.getInt("subtitle_bottom_margin_dp", 36).coerceIn(4, 240)
        set(value) = prefs.edit().putInt("subtitle_bottom_margin_dp", value.coerceIn(4, 240)).apply()

    var dualSubtitleEnabled: Boolean
        get() = prefs.getBoolean("dual_subtitle_enabled", true)
        set(value) = prefs.edit().putBoolean("dual_subtitle_enabled", value).apply()

    var swapDualSubtitleOrder: Boolean
        get() = prefs.getBoolean("swap_dual_subtitle_order", false)
        set(value) = prefs.edit().putBoolean("swap_dual_subtitle_order", value).apply()

    // User-supplied free API keys (optional; never hardcoded)
    var subDlApiKey: String
        get() = prefs.getString("subdl_api_key", "") ?: ""
        set(value) = prefs.edit().putString("subdl_api_key", value.trim()).apply()

    var subSourceApiKey: String
        get() = prefs.getString("subsource_api_key", "") ?: ""
        set(value) = prefs.edit().putString("subsource_api_key", value.trim()).apply()

    var openSubtitlesApiKey: String
        get() = prefs.getString("opensubtitles_api_key", "") ?: ""
        set(value) = prefs.edit().putString("opensubtitles_api_key", value.trim()).apply()

    var geminiApiKey: String
        get() = prefs.getString("gemini_api_key", "") ?: ""
        set(value) = prefs.edit().putString("gemini_api_key", value.trim()).apply()

    var lastUrl: String
        get() = prefs.getString("last_url", "") ?: ""
        set(value) = prefs.edit().putString("last_url", value.trim()).apply()

    // Watch History (newest first, max 30 entries)
    fun getWatchHistory(): List<WatchHistoryItem> {
        val raw = prefs.getString("watch_history_json", null) ?: return emptyList()
        return runCatching {
            val type = object : TypeToken<List<WatchHistoryItem>>() {}.type
            gson.fromJson<List<WatchHistoryItem>>(raw, type).orEmpty()
        }.getOrDefault(emptyList())
    }

    fun upsertWatchHistory(item: WatchHistoryItem) {
        if (item.url.isBlank()) return
        val current = getWatchHistory().toMutableList()
        val existing = current.firstOrNull { it.url == item.url }
        current.removeAll { it.url == item.url }
        val merged = item.copy(
            title = item.title.ifBlank { existing?.title ?: item.url },
            positionMs = if (item.positionMs > 0L) item.positionMs else (existing?.positionMs ?: 0L),
            durationMs = if (item.durationMs > 0L) item.durationMs else (existing?.durationMs ?: 0L),
            headers = if (item.headers.isNotEmpty()) item.headers else (existing?.headers ?: emptyMap()),
            subtitleLabel = item.subtitleLabel.ifBlank { existing?.subtitleLabel.orEmpty() },
            subtitleCacheFile = item.subtitleCacheFile.ifBlank { existing?.subtitleCacheFile.orEmpty() },
            subtitleQuery = item.subtitleQuery.ifBlank { existing?.subtitleQuery.orEmpty() },
            subtitleSeason = item.subtitleSeason.ifBlank { existing?.subtitleSeason.orEmpty() },
            subtitleEpisode = item.subtitleEpisode.ifBlank { existing?.subtitleEpisode.orEmpty() },
            subtitleOffsetMs = if (item.subtitleOffsetMs != 0L) item.subtitleOffsetMs else (existing?.subtitleOffsetMs ?: 0L)
        )
        current.add(0, merged)
        val trimmed = current.take(30)
        prefs.edit().putString("watch_history_json", gson.toJson(trimmed)).apply()
    }

    fun updateHistoryProgress(url: String, positionMs: Long, durationMs: Long, subtitleOffsetMs: Long? = null) {
        if (url.isBlank()) return
        val current = getWatchHistory().toMutableList()
        val idx = current.indexOfFirst { it.url == url }
        if (idx < 0) return
        val old = current[idx]
        current[idx] = old.copy(
            positionMs = if (positionMs > 0L) positionMs else old.positionMs,
            durationMs = if (durationMs > 0L) durationMs else old.durationMs,
            subtitleOffsetMs = subtitleOffsetMs ?: old.subtitleOffsetMs,
            timestampMs = System.currentTimeMillis()
        )
        prefs.edit().putString("watch_history_json", gson.toJson(current)).apply()
    }

    fun updateHistorySubtitle(
        url: String,
        subtitleLabel: String,
        subtitleCacheFile: String,
        subtitleQuery: String,
        subtitleSeason: String,
        subtitleEpisode: String,
        subtitleOffsetMs: Long
    ) {
        if (url.isBlank()) return
        val current = getWatchHistory().toMutableList()
        val idx = current.indexOfFirst { it.url == url }
        if (idx < 0) return
        val old = current[idx]
        current[idx] = old.copy(
            subtitleLabel = subtitleLabel,
            subtitleCacheFile = subtitleCacheFile.ifBlank { old.subtitleCacheFile },
            subtitleQuery = subtitleQuery.ifBlank { old.subtitleQuery },
            subtitleSeason = subtitleSeason.ifBlank { old.subtitleSeason },
            subtitleEpisode = subtitleEpisode.ifBlank { old.subtitleEpisode },
            subtitleOffsetMs = subtitleOffsetMs,
            timestampMs = System.currentTimeMillis()
        )
        prefs.edit().putString("watch_history_json", gson.toJson(current)).apply()
    }

    fun removeWatchHistory(url: String) {
        val current = getWatchHistory()
        current.filter { it.url == url }.forEach { item ->
            if (item.subtitleCacheFile.isNotBlank()) {
                runCatching { java.io.File(item.subtitleCacheFile).delete() }
            }
        }
        val updated = current.filterNot { it.url == url }
        prefs.edit().putString("watch_history_json", gson.toJson(updated)).apply()
    }

    fun clearWatchHistory() {
        getWatchHistory().forEach { item ->
            if (item.subtitleCacheFile.isNotBlank()) {
                runCatching { java.io.File(item.subtitleCacheFile).delete() }
            }
        }
        prefs.edit().remove("watch_history_json").apply()
    }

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
