package com.subdub.player.subtitle

import com.google.gson.JsonParser
import com.subdub.player.data.PrefsManager
import com.subdub.player.model.SubtitleResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

class SubtitleRepository(
    private val prefs: PrefsManager
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /**
     * Clean noisy video titles sent by CloudStream / Stremio / filenames
     * into a clean search query (keeps optional SxxExx info).
     */
    fun extractCleanQuery(rawTitle: String): String {
        if (rawTitle.isBlank()) return ""
        var q = rawTitle
            .replace(Regex("""\.(mp4|mkv|avi|m3u8|webm|ts)$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""[._]+"""), " ")
            .replace(Regex("""\b(1080p|720p|480p|2160p|4k|web-?dl|webrip|bluray|hdrip|x264|x265|hevc|aac|dts|vietsub|thuyet minh|sub|hd)\b""", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("""[\[\](){}]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        // If too long, keep first 8 words
        val words = q.split(" ")
        if (words.size > 8) q = words.take(8).joinToString(" ")
        return q
    }

    /**
     * Searches both SubDL API (Vietnamese priority) and OpenSubtitles REST API v1.
     */
    suspend fun search(query: String, languages: String = "VI,EN"): List<SubtitleResult> =
        withContext(Dispatchers.IO) {
            val cleaned = query.trim()
            if (cleaned.isEmpty()) return@withContext emptyList()

            val results = mutableListOf<SubtitleResult>()

            if (prefs.subDlApiKey.isNotBlank()) {
                runCatching { results.addAll(searchSubDl(cleaned, languages)) }
            }

            if (prefs.openSubtitlesApiKey.isNotBlank()) {
                runCatching { results.addAll(searchOpenSubtitles(cleaned, languages)) }
            }

            // Sort Vietnamese first
            results.sortedBy { if (it.language.startsWith("vi", true)) 0 else 1 }
        }

    private fun searchSubDl(query: String, languages: String): List<SubtitleResult> {
        val encQuery = URLEncoder.encode(query, "UTF-8")
        val encLang = URLEncoder.encode(languages.uppercase(), "UTF-8")
        val url = "https://api.subdl.com/api/v1/subtitles" +
            "?api_key=${URLEncoder.encode(prefs.subDlApiKey, "UTF-8")}" +
            "&film_name=$encQuery&languages=$encLang&subs_per_page=15"

        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "SubDubPlayer/1.0")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val body = resp.body?.string().orEmpty()
            val json = JsonParser.parseString(body).asJsonObject
            if (json.has("status") && !json.get("status").asBoolean) return emptyList()
            val arr = json.getAsJsonArray("subtitles") ?: return emptyList()

            val out = mutableListOf<SubtitleResult>()
            for (el in arr) {
                val obj = el.asJsonObject
                val releaseName = obj.get("release_name")?.takeIf { !it.isJsonNull }?.asString ?: "Subtitle"
                val lang = obj.get("lang")?.takeIf { !it.isJsonNull }?.asString ?: "?"
                val relUrl = obj.get("url")?.takeIf { !it.isJsonNull }?.asString ?: continue
                val fullUrl = if (relUrl.startsWith("http")) relUrl else "https://dl.subdl.com$relUrl"
                out.add(
                    SubtitleResult(
                        id = "subdl_${out.size}_${releaseName.hashCode()}",
                        title = releaseName,
                        language = lang.uppercase(),
                        source = "SubDL",
                        downloadUrl = fullUrl,
                        isZip = fullUrl.endsWith(".zip", ignoreCase = true)
                    )
                )
            }
            return out
        }
    }

    private fun searchOpenSubtitles(query: String, languages: String): List<SubtitleResult> {
        val encQuery = URLEncoder.encode(query, "UTF-8")
        val osLangs = languages.lowercase()
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(",")
        val url = "https://api.opensubtitles.com/api/v1/subtitles?query=$encQuery&languages=$osLangs&order_by=download_count"

        val req = Request.Builder()
            .url(url)
            .header("Api-Key", prefs.openSubtitlesApiKey)
            .header("User-Agent", "SubDubPlayer v1.0.0")
            .header("Accept", "application/json")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val body = resp.body?.string().orEmpty()
            val json = JsonParser.parseString(body).asJsonObject
            val arr = json.getAsJsonArray("data") ?: return emptyList()

            val out = mutableListOf<SubtitleResult>()
            for (el in arr) {
                val obj = el.asJsonObject
                val attrs = obj.getAsJsonObject("attributes") ?: continue
                val files = attrs.getAsJsonArray("files") ?: continue
                if (files.size() == 0) continue
                val firstFile = files[0].asJsonObject
                val fileId = firstFile.get("file_id")?.asLong ?: continue
                val fileName = firstFile.get("file_name")?.takeIf { !it.isJsonNull }?.asString
                    ?: attrs.get("release")?.takeIf { !it.isJsonNull }?.asString
                    ?: "OpenSubtitles #$fileId"
                val lang = attrs.get("language")?.takeIf { !it.isJsonNull }?.asString ?: "?"
                out.add(
                    SubtitleResult(
                        id = "os_$fileId",
                        title = fileName,
                        language = lang.uppercase(),
                        source = "OpenSubtitles",
                        downloadUrl = "",
                        fileId = fileId,
                        isZip = false
                    )
                )
            }
            return out
        }
    }

    /**
     * Downloads a subtitle result (auto-extracting .srt/.vtt if inside a .zip archive).
     */
    suspend fun downloadSubtitleText(result: SubtitleResult): String? =
        withContext(Dispatchers.IO) {
            when (result.source) {
                "OpenSubtitles" -> downloadFromOpenSubtitles(result.fileId ?: return@withContext null)
                else -> downloadDirectOrZip(result.downloadUrl)
            }
        }

    suspend fun downloadFromUrl(url: String): String? =
        withContext(Dispatchers.IO) {
            downloadDirectOrZip(url)
        }

    private fun downloadFromOpenSubtitles(fileId: Long): String? {
        val jsonBody = """{"file_id":$fileId}"""
        val req = Request.Builder()
            .url("https://api.opensubtitles.com/api/v1/download")
            .header("Api-Key", prefs.openSubtitlesApiKey)
            .header("User-Agent", "SubDubPlayer v1.0.0")
            .header("Accept", "application/json")
            .post(jsonBody.toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string().orEmpty()
            val link = JsonParser.parseString(body).asJsonObject
                .get("link")?.takeIf { !it.isJsonNull }?.asString ?: return null
            return downloadDirectOrZip(link)
        }
    }

    private fun downloadDirectOrZip(url: String): String? {
        if (url.isBlank()) return null
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "SubDubPlayer/1.0")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val bytes = resp.body?.bytes() ?: return null
            if (bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) {
                return extractFirstSubtitleFromZip(bytes)
            }
            return decodeBestCharset(bytes)
        }
    }

    private fun extractFirstSubtitleFromZip(zipBytes: ByteArray): String? {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name.lowercase()
                if (!entry.isDirectory && (name.endsWith(".srt") || name.endsWith(".vtt") || name.endsWith(".ass"))) {
                    val data = zis.readBytes()
                    return decodeBestCharset(data)
                }
                entry = zis.nextEntry
            }
        }
        return null
    }

    private fun decodeBestCharset(bytes: ByteArray): String {
        val utf8 = String(bytes, Charsets.UTF_8)
        // If replacement chars appear frequently, try Windows-1258 (Vietnamese legacy)
        val badChars = utf8.count { it == '\uFFFD' }
        return if (badChars > 5) {
            runCatching { String(bytes, Charset.forName("windows-1258")) }.getOrDefault(utf8)
        } else {
            utf8
        }
    }
}
