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
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

data class ParsedMediaQuery(
    val title: String,
    val season: Int? = null,
    val episode: Int? = null,
    val year: Int? = null,
    val isReliable: Boolean = false
)

class SubtitleRepository(
    private val prefs: PrefsManager
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val junkSourcesRegex = Regex(
        """\b(kkphim|ophim|nguonc|rophim|motchill|phimmoi|phimsea|phimcc|subnhanh|bilutv|animevietsub|vtv|fpt|vidsrc|vidcloud|streamtape|doodstream|filemoon|mixdrop|upstream|superembed|hd|fhd|uhd|sd|cam|ts|hls|dash|auto|server|sv\d*|link\s*\d*|backup|vietsub|viet\s*sub|engsub|thuyet\s*minh|long\s*tieng|mirrorlist|master|index|playlist|stream|video|movie|source|cdn|vip)\b""",
        RegexOption.IGNORE_CASE
    )

    private val techTagsRegex = Regex(
        """\b(1080p|720p|480p|360p|2160p|4k|8k|web-?dl|webrip|bluray|blu-ray|bdrip|hdrip|dvdrip|x264|x265|h264|h265|hevc|av1|aac|ac3|eac3|dts|ddp5\.?1|10bit|hdr|remux|proper|repack|extended|uncut|unrated)\b""",
        RegexOption.IGNORE_CASE
    )

    private val seasonEpRegex = Regex(
        """(?i)(?:S(\d{1,2})\s*[._ -]*E(\d{1,3})|(\d{1,2})x(\d{1,3})|Season\s*(\d{1,2})\s*(?:Episode|Ep)\s*(\d{1,3}))"""
    )

    private val epOnlyRegex = Regex(
        """(?i)\b(?:Tập|Tap|Episode|Ep\.?)\s*(\d{1,3})\b"""
    )

    private val yearRegex = Regex("""\b(19[5-9]\d|20[0-3]\d)\b""")

    /**
     * Parses noisy video titles / filenames from CloudStream / Stremio / Nuvio
     * into structured title + season + episode + year, and flags whether the title
     * is reliable enough for automatic subtitle search.
     */
    fun parseMediaQuery(rawTitle: String): ParsedMediaQuery {
        if (rawTitle.isBlank()) return ParsedMediaQuery("", isReliable = false)

        var q = rawTitle
            .replace(Regex("""\.(mp4|mkv|avi|m3u8|m3u|webm|ts|mov|flv)$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""[._|/+]+"""), " ")

        var season: Int? = null
        var episode: Int? = null
        var year: Int? = null

        seasonEpRegex.find(q)?.let { m ->
            season = (m.groupValues[1].ifEmpty { m.groupValues[3].ifEmpty { m.groupValues[5] } }).toIntOrNull()
            episode = (m.groupValues[2].ifEmpty { m.groupValues[4].ifEmpty { m.groupValues[6] } }).toIntOrNull()
            q = q.replaceRange(m.range, " ")
        }

        if (episode == null) {
            epOnlyRegex.find(q)?.let { m ->
                episode = m.groupValues[1].toIntOrNull()
                q = q.replaceRange(m.range, " ")
            }
        }

        yearRegex.find(q)?.let { m ->
            year = m.groupValues[1].toIntOrNull()
            q = q.replaceRange(m.range, " ")
        }

        q = q
            .replace(Regex("""[\[\](){}]"""), " ")
            .replace(techTagsRegex, " ")
            .replace(junkSourcesRegex, " ")
            // Drop long numeric timestamps (e.g. 1797933720095) and hex hashes (>= 8 hex chars with digits)
            .replace(Regex("""\b\d{5,}\b"""), " ")
            .replace(Regex("""\b(?=[a-fA-F0-9]{8,}\b)(?=.*\d)[a-fA-F0-9]+\b"""), " ")
            // Drop weird short stream IDs like s2, mCyx (mixed case with internal uppercase)
            .replace(Regex("""\b[a-z]+[A-Z][a-zA-Z0-9]*\b"""), " ")
            .replace(Regex("""\bs\d{1,2}\b""", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("""[-–—:]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

        val words = q.split(" ").filter { it.isNotBlank() }
        if (words.size > 7) {
            q = words.take(7).joinToString(" ")
        }

        val letterCount = q.count { it.isLetter() }
        val looksLikeGarbage = q.length < 3 ||
            letterCount < 3 ||
            q.all { it.isDigit() || it.isWhitespace() } ||
            Regex("""(?i)^(part|ep|tap|clip|file|vid|watch|play|stream)\s*\d*$""").matches(q)

        return ParsedMediaQuery(
            title = q,
            season = season,
            episode = episode,
            year = year,
            isReliable = !looksLikeGarbage
        )
    }

    fun extractCleanQuery(rawTitle: String): String = parseMediaQuery(rawTitle).title

    /**
     * Queries VIETNAMESE ("VI") in dedicated API calls FIRST so popular English releases
     * never crowd Vietnamese subtitles off page 1 (especially on older movies).
     * English results are fetched separately and appended below Vietnamese results.
     */
    suspend fun search(
        query: String,
        languages: String = "VI,EN",
        season: Int? = null,
        episode: Int? = null
    ): List<SubtitleResult> =
        withContext(Dispatchers.IO) {
            val parsed = parseMediaQuery(query)
            val effectiveTitle = if (parsed.title.isNotBlank()) parsed.title else query.trim()
            val effSeason = season ?: parsed.season
            val effEpisode = episode ?: parsed.episode

            if (effectiveTitle.isEmpty()) return@withContext emptyList()

            val wantedLangs = languages.uppercase(Locale.US)
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            val viResults = mutableListOf<SubtitleResult>()
            val otherResults = mutableListOf<SubtitleResult>()

            // 1) Dedicated Vietnamese-only queries first!
            if (wantedLangs.contains("VI")) {
                if (prefs.subDlApiKey.isNotBlank()) {
                    runCatching { viResults.addAll(searchSubDl(effectiveTitle, "VI", effSeason, effEpisode)) }
                }
                if (prefs.openSubtitlesApiKey.isNotBlank()) {
                    runCatching { viResults.addAll(searchOpenSubtitles(effectiveTitle, "vi", effSeason, effEpisode)) }
                }
            }

            // 2) Separate English / fallback queries (never mixes into VI's page limit)
            val nonViLangs = wantedLangs.filter { it != "VI" }
            if (nonViLangs.isNotEmpty()) {
                val nonViStr = nonViLangs.joinToString(",")
                if (prefs.subDlApiKey.isNotBlank()) {
                    runCatching { otherResults.addAll(searchSubDl(effectiveTitle, nonViStr, effSeason, effEpisode)) }
                }
                if (prefs.openSubtitlesApiKey.isNotBlank()) {
                    runCatching { otherResults.addAll(searchOpenSubtitles(effectiveTitle, nonViStr.lowercase(Locale.US), effSeason, effEpisode)) }
                }
            }

            val sortedVi = viResults.sortedBy { res ->
                if (effEpisode != null && matchesEpisodeTag(res.title, effSeason, effEpisode)) 0 else 1
            }
            val sortedOther = otherResults.sortedBy { res ->
                if (effEpisode != null && matchesEpisodeTag(res.title, effSeason, effEpisode)) 0 else 1
            }

            (sortedVi + sortedOther).distinctBy { "${it.source}|${it.id}|${it.downloadUrl}" }
        }

    private fun matchesEpisodeTag(title: String, season: Int?, episode: Int): Boolean {
        val lower = title.lowercase(Locale.US)
        val ep2 = "%02d".format(episode)
        if (season != null) {
            val s2 = "%02d".format(season)
            if (lower.contains("s${s2}e$ep2") || lower.contains("${season}x$ep2")) return true
        }
        return lower.contains("e$ep2") || lower.contains("ep$episode") || lower.contains("ep $episode")
    }

    private fun searchSubDl(
        query: String,
        languages: String,
        season: Int?,
        episode: Int?
    ): List<SubtitleResult> {
        val encQuery = URLEncoder.encode(query, "UTF-8")
        val encLang = URLEncoder.encode(languages.uppercase(Locale.US), "UTF-8")
        val urlBuilder = StringBuilder("https://api.subdl.com/api/v1/subtitles")
            .append("?api_key=").append(URLEncoder.encode(prefs.subDlApiKey, "UTF-8"))
            .append("&film_name=").append(encQuery)
            .append("&languages=").append(encLang)
            .append("&subs_per_page=20")
        if (season != null) urlBuilder.append("&season_number=").append(season)
        if (episode != null) urlBuilder.append("&episode_number=").append(episode)

        val req = Request.Builder()
            .url(urlBuilder.toString())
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
                val fullUrl = when {
                    relUrl.startsWith("http://", true) || relUrl.startsWith("https://", true) -> relUrl
                    relUrl.startsWith("/") -> "https://dl.subdl.com$relUrl"
                    else -> "https://dl.subdl.com/$relUrl"
                }
                out.add(
                    SubtitleResult(
                        id = "subdl_${out.size}_${releaseName.hashCode()}",
                        title = releaseName,
                        language = lang.uppercase(Locale.US),
                        source = "SubDL",
                        downloadUrl = fullUrl,
                        isZip = fullUrl.endsWith(".zip", ignoreCase = true)
                    )
                )
            }
            return out
        }
    }

    private fun searchOpenSubtitles(
        query: String,
        languages: String,
        season: Int?,
        episode: Int?
    ): List<SubtitleResult> {
        val encQuery = URLEncoder.encode(query, "UTF-8")
        val osLangs = languages.lowercase(Locale.US)
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(",")
        val urlBuilder = StringBuilder("https://api.opensubtitles.com/api/v1/subtitles")
            .append("?query=").append(encQuery)
            .append("&languages=").append(osLangs)
            .append("&order_by=download_count")
        if (season != null) urlBuilder.append("&season_number=").append(season)
        if (episode != null) urlBuilder.append("&episode_number=").append(episode)

        val req = Request.Builder()
            .url(urlBuilder.toString())
            .header("Api-Key", prefs.openSubtitlesApiKey)
            .header("User-Agent", "SubDubPlayer v1.0.9")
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
                        language = lang.uppercase(Locale.US),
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

    data class DownloadOutcome(
        val text: String?,
        val error: String? = null
    )

    suspend fun downloadSubtitleOutcome(result: SubtitleResult): DownloadOutcome =
        withContext(Dispatchers.IO) {
            runCatching {
                when (result.source) {
                    "OpenSubtitles" -> {
                        val fid = result.fileId ?: return@withContext DownloadOutcome(null, "Thiếu file_id OpenSubtitles")
                        downloadFromOpenSubtitles(fid)
                    }
                    else -> downloadDirectOrZip(result.downloadUrl, referer = "https://subdl.com/")
                }
            }.getOrElse { e ->
                DownloadOutcome(null, "${e.javaClass.simpleName}: ${e.message ?: "Lỗi mạng"}")
            }
        }

    suspend fun downloadSubtitleText(result: SubtitleResult): String? =
        downloadSubtitleOutcome(result).text

    suspend fun downloadFromUrl(url: String): String? =
        withContext(Dispatchers.IO) {
            runCatching { downloadDirectOrZip(url).text }.getOrNull()
        }

    private fun downloadFromOpenSubtitles(fileId: Long): DownloadOutcome {
        val jsonBody = """{"file_id":$fileId}"""
        val req = Request.Builder()
            .url("https://api.opensubtitles.com/api/v1/download")
            .header("Api-Key", prefs.openSubtitlesApiKey)
            .header("User-Agent", "SubDubPlayer v1.0.9")
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .post(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val msg = runCatching {
                    JsonParser.parseString(body).asJsonObject.get("message")?.asString
                }.getOrNull()
                val hint = when (resp.code) {
                    406 -> "OpenSubtitles hết lượt tải free hôm nay (406) -> thử nguồn SubDL"
                    401, 403 -> "OpenSubtitles API key không hợp lệ (${resp.code})"
                    429 -> "OpenSubtitles bị giới hạn tốc độ (429), chờ vài giây"
                    else -> "OpenSubtitles HTTP ${resp.code}${if (!msg.isNullOrBlank()) ": $msg" else ""}"
                }
                return DownloadOutcome(null, hint)
            }
            val link = runCatching {
                JsonParser.parseString(body).asJsonObject
                    .get("link")?.takeIf { !it.isJsonNull }?.asString
            }.getOrNull()
            if (link.isNullOrBlank()) {
                return DownloadOutcome(null, "OpenSubtitles không trả về link tải")
            }
            return downloadDirectOrZip(link)
        }
    }

    private fun downloadDirectOrZip(url: String, referer: String? = null): DownloadOutcome {
        if (url.isBlank()) return DownloadOutcome(null, "Link tải phụ đề rỗng")
        val reqBuilder = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
            )
            .header("Accept", "*/*")
        if (!referer.isNullOrBlank()) {
            reqBuilder.header("Referer", referer)
        }

        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                return DownloadOutcome(null, "Server trả lỗi HTTP ${resp.code}")
            }
            val bytes = resp.body?.bytes() ?: return DownloadOutcome(null, "File phụ đề rỗng")
            if (bytes.isEmpty()) return DownloadOutcome(null, "File phụ đề rỗng")

            // ZIP archive: PK..
            if (bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) {
                val extracted = extractBestSubtitleFromZip(bytes)
                return if (!extracted.isNullOrBlank()) {
                    DownloadOutcome(extracted)
                } else {
                    DownloadOutcome(null, "File ZIP không chứa .srt/.vtt/.ass hợp lệ")
                }
            }

            // RAR archive: Rar!
            if (bytes.size >= 4 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'a'.code.toByte() && bytes[2] == 'r'.code.toByte()) {
                return DownloadOutcome(null, "File dạng .RAR chưa hỗ trợ — hãy chọn dòng khác")
            }

            // GZIP: 1F 8B
            if (bytes.size >= 2 && (bytes[0].toInt() and 0xFF) == 0x1F && (bytes[1].toInt() and 0xFF) == 0x8B) {
                val ungzipped = runCatching {
                    java.util.zip.GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
                }.getOrNull()
                if (ungzipped != null) {
                    return DownloadOutcome(decodeBestCharset(ungzipped))
                }
            }

            // Reject HTML error pages disguised as 200 OK
            val text = decodeBestCharset(bytes)
            val trimmed = text.trimStart()
            if (trimmed.startsWith("<!DOCTYPE html", ignoreCase = true) ||
                trimmed.startsWith("<html", ignoreCase = true)
            ) {
                return DownloadOutcome(null, "Server trả trang HTML (Cloudflare/lỗi link)")
            }
            return DownloadOutcome(text)
        }
    }

    private fun extractBestSubtitleFromZip(zipBytes: ByteArray): String? {
        val candidates = mutableListOf<Pair<String, ByteArray>>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name.lowercase(Locale.US)
                if (!entry.isDirectory &&
                    !name.contains("__macosx") &&
                    (name.endsWith(".srt") || name.endsWith(".vtt") || name.endsWith(".ass") || name.endsWith(".ssa"))
                ) {
                    val data = zis.readBytes()
                    if (data.isNotEmpty()) {
                        candidates.add(name to data)
                    }
                }
                entry = zis.nextEntry
            }
        }
        if (candidates.isEmpty()) return null
        // Prefer Vietnamese filename & .srt format first
        val best = candidates.sortedWith(
            compareBy<Pair<String, ByteArray>> { (name, _) ->
                if (name.contains("vie") || name.contains(".vi.") || name.contains("viet")) 0 else 1
            }.thenBy { (name, _) ->
                when {
                    name.endsWith(".srt") -> 0
                    name.endsWith(".vtt") -> 1
                    else -> 2
                }
            }
        ).first()
        return decodeBestCharset(best.second)
    }

    private fun decodeBestCharset(bytes: ByteArray): String {
        val utf8 = String(bytes, Charsets.UTF_8)
        val badChars = utf8.count { it == '\uFFFD' }
        return if (badChars > 5) {
            runCatching { String(bytes, Charset.forName("windows-1258")) }.getOrDefault(utf8)
        } else {
            utf8
        }
    }
}
