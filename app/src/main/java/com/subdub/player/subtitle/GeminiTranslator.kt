package com.subdub.player.subtitle

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.subdub.player.data.PrefsManager
import com.subdub.player.model.SubtitleCue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Optional Gemini API batch translator to translate English subtitles to Vietnamese
 * while preserving exact cue indexes and timestamps.
 */
class GeminiTranslator(
    private val prefs: PrefsManager
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()

    suspend fun translateBatch(
        cues: List<SubtitleCue>,
        onBatchReady: (List<SubtitleCue>) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val apiKey = prefs.geminiApiKey
        if (apiKey.isBlank() || cues.isEmpty()) return@withContext false

        val chunkSize = 30
        var anyTranslated = false

        for (start in cues.indices step chunkSize) {
            val end = (start + chunkSize).coerceAtMost(cues.size)
            val chunk = cues.subList(start, end)
            val translated = translateChunk(apiKey, chunk)
            if (translated != null) {
                anyTranslated = true
                onBatchReady(translated)
            }
        }
        anyTranslated
    }

    private fun translateChunk(apiKey: String, chunk: List<SubtitleCue>): List<SubtitleCue>? {
        val lines = chunk.joinToString("\n") { "${it.index}|||${it.cleanText}" }
        val prompt = """
            Dịch các dòng phụ đề phim sau sang tiếng Việt tự nhiên, ngắn gọn để AI thuyết minh dễ nghe.
            GIỮ NGUYÊN định dạng `INDEX|||BẢN DỊCH` trên từng dòng, không thêm giải thích, không bỏ dòng nào.

            $lines
        """.trimIndent()

        val payload = mapOf(
            "contents" to listOf(
                mapOf("parts" to listOf(mapOf("text" to prompt)))
            ),
            "generationConfig" to mapOf(
                "temperature" to 0.2
            )
        )

        val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent?key=$apiKey"
        val req = Request.Builder()
            .url(url)
            .post(gson.toJson(payload).toRequestBody("application/json".toMediaType()))
            .build()

        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                val text = JsonParser.parseString(body).asJsonObject
                    .getAsJsonArray("candidates")?.get(0)?.asJsonObject
                    ?.getAsJsonObject("content")
                    ?.getAsJsonArray("parts")?.get(0)?.asJsonObject
                    ?.get("text")?.asString ?: return null

                val map = mutableMapOf<Int, String>()
                text.lines().forEach { line ->
                    val parts = line.split("|||", limit = 2)
                    if (parts.size == 2) {
                        val id = parts[0].trim().toIntOrNull()
                        val value = parts[1].trim()
                        if (id != null && value.isNotEmpty()) {
                            map[id] = value
                        }
                    }
                }

                chunk.map { cue ->
                    val vi = map[cue.index]
                    if (!vi.isNullOrBlank()) {
                        cue.copy(rawText = vi, cleanText = SrtParser.cleanForSpeech(vi))
                    } else {
                        cue
                    }
                }
            }
        }.getOrNull()
    }
}
