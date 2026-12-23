package com.subdub.player.subtitle

import com.google.gson.JsonParser
import com.subdub.player.data.PrefsManager
import com.subdub.player.model.SubtitleResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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

    data class SearchOutcome(
        val results: List<SubtitleResult>,
        val sourceSummary: String,
        val freeResults: List<SubtitleResult> = emptyList(),
        val subSourceResults: List<SubtitleResult> = emptyList(),
        val subDlResults: List<SubtitleResult> = emptyList(),
        val openSubResults: List<SubtitleResult> = emptyList(),
        val freeStatus: String = "",
        val subSourceStatus: String = "",
        val subDlStatus: String = "",
        val openSubStatus: String = ""
    )

    private data class SourceFetchResult(
        val vi: List<SubtitleResult> = emptyList(),
        val other: List<SubtitleResult> = emptyList(),
        val status: String
    )

    private data class ImdbCandidate(
        val id: String,
        val title: String,
        val year: Int?,
        val isSeries: Boolean
    )

    private data class SubDlPageResult(
        val items: List<SubtitleResult>,
        val sdIds: List<Pair<Long, String>>,
        val error: String? = null
    )

    suspend fun search(
        query: String,
        languages: String = "VI,EN",
        season: Int? = null,
        episode: Int? = null
    ): List<SubtitleResult> = searchWithDiagnostics(query, languages, season, episode, isManualQuery = false).results

    /**
     * Searches all 4 sources IN PARALLEL and returns both the merged list and per-source buckets for UI tabs:
     * 1) Free-OSv3 (Stremio OpenSubtitles v3 + Cinemeta/IMDb ID lookup + legacy rest.opensubtitles.org vie fallback): ZERO API key!
     * 2) SubSource API v1 (free key: 7,200 req/day, massive Vietnamese Subscene archive!)
     * 3) SubDL API v1 (imdb_id + film_name + sd_id fallback)
     * 4) OpenSubtitles REST v1 (separate VI and EN queries)
     */
    suspend fun searchWithDiagnostics(
        query: String,
        languages: String = "VI,EN",
        season: Int? = null,
        episode: Int? = null,
        isManualQuery: Boolean = true
    ): SearchOutcome =
        withContext(Dispatchers.IO) {
            val rawTrim = query.trim()
            val isImdbId = Regex("""^tt\d{5,}$""", RegexOption.IGNORE_CASE).matches(rawTrim)
            val parsed = if (isImdbId) {
                ParsedMediaQuery(rawTrim, season, episode, isReliable = true)
            } else {
                parseMediaQuery(rawTrim)
            }

            // For manual user typing, keep their exact title words intact (only strip file extensions/extra spaces)
            // so titles like "Dune 2021" or "The Video" aren't accidentally mangled by filename-noise regexes.
            val manualClean = rawTrim
                .replace(Regex("""\.(mp4|mkv|avi|m3u8|m3u|webm|ts|mov|flv)$""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\s+"""), " ")
                .trim()
            val effectiveTitle = when {
                isImdbId -> rawTrim.lowercase(Locale.US)
                isManualQuery && manualClean.isNotBlank() -> manualClean
                parsed.title.isNotBlank() -> parsed.title
                else -> rawTrim
            }
            val effSeason = season ?: parsed.season
            val effEpisode = episode ?: parsed.episode

            if (effectiveTitle.isEmpty()) {
                return@withContext SearchOutcome(emptyList(), "Từ khóa rỗng")
            }

            val wantedLangs = languages.uppercase(Locale.US)
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val wantVi = wantedLangs.contains("VI")
            val nonViLangs = wantedLangs.filter { it != "VI" }
            val wantEn = nonViLangs.isNotEmpty()

            // Resolve IMDb candidates once (shared by Free-OSv3, SubSource, AND SubDL!)
            val isSeriesQuery = effSeason != null || effEpisode != null
            val imdbCandidates = if (isImdbId) {
                listOf(ImdbCandidate(effectiveTitle, effectiveTitle, null, isSeriesQuery))
            } else {
                runCatching { resolveImdbCandidates(effectiveTitle, preferSeries = isSeriesQuery) }
                    .getOrDefault(emptyList())
            }
            val topImdbId = imdbCandidates.firstOrNull()?.id

            // Run all 4 subtitle providers concurrently!
            val freeDeferred = async {
                runCatching {
                    searchStremioFree(effectiveTitle, imdbCandidates, effSeason, effEpisode, wantedLangs)
                }.getOrElse { e ->
                    SourceFetchResult(status = "Free:err ${e.javaClass.simpleName}")
                }
            }
            val subSourceDeferred = async {
                if (prefs.subSourceApiKey.isNotBlank()) {
                    runCatching {
                        searchSubSourceFull(effectiveTitle, topImdbId, wantVi, wantEn, effSeason, effEpisode)
                    }.getOrElse { e ->
                        SourceFetchResult(status = "SubSource:lỗi ${e.javaClass.simpleName}")
                    }
                } else {
                    SourceFetchResult(status = "SubSource:chưa có key")
                }
            }
            val subDlDeferred = async {
                if (prefs.subDlApiKey.isNotBlank()) {
                    runCatching {
                        searchSubDlFull(effectiveTitle, topImdbId, wantVi, nonViLangs, effSeason, effEpisode)
                    }.getOrElse { e ->
                        SourceFetchResult(status = "SubDL:lỗi ${e.javaClass.simpleName}")
                    }
                } else {
                    SourceFetchResult(status = "SubDL:chưa có key")
                }
            }
            val osDeferred = async {
                if (prefs.openSubtitlesApiKey.isNotBlank()) {
                    runCatching {
                        searchOpenSubtitlesFull(effectiveTitle, wantVi, nonViLangs, effSeason, effEpisode)
                    }.getOrElse { e ->
                        SourceFetchResult(status = "OpenSub:lỗi ${e.javaClass.simpleName}")
                    }
                } else {
                    SourceFetchResult(status = "OpenSub:chưa có key")
                }
            }

            val freeRes = freeDeferred.await()
            val subSourceRes = subSourceDeferred.await()
            val subDlRes = subDlDeferred.await()
            val osRes = osDeferred.await()

            fun sortSourceBucket(res: SourceFetchResult): List<SubtitleResult> {
                val viSorted = res.vi.sortedBy { r ->
                    if (effEpisode != null && matchesEpisodeTag(r.title, effSeason, effEpisode)) 0 else 1
                }
                val otherSorted = res.other.sortedBy { r ->
                    if (effEpisode != null && matchesEpisodeTag(r.title, effSeason, effEpisode)) 0 else 1
                }
                return (viSorted + otherSorted).distinctBy { "${it.source}|${it.id}|${it.downloadUrl}" }
            }

            val freeBucket = sortSourceBucket(freeRes)
            val subSourceBucket = sortSourceBucket(subSourceRes)
            val subDlBucket = sortSourceBucket(subDlRes)
            val osBucket = sortSourceBucket(osRes)

            val allVi = buildList {
                addAll(freeRes.vi)
                addAll(subSourceRes.vi)
                addAll(subDlRes.vi)
                addAll(osRes.vi)
            }
            val allOther = buildList {
                addAll(freeRes.other)
                addAll(subSourceRes.other)
                addAll(subDlRes.other)
                addAll(osRes.other)
            }

            fun sourcePriority(source: String): Int = when (source) {
                "Free-OSv3" -> 0
                "SubSource" -> 1
                "SubDL" -> 2
                else -> 3
            }

            val sortedVi = allVi.sortedWith(
                compareBy<SubtitleResult> { res ->
                    if (effEpisode != null && matchesEpisodeTag(res.title, effSeason, effEpisode)) 0 else 1
                }.thenBy { sourcePriority(it.source) }
            )
            val sortedOther = allOther.sortedWith(
                compareBy<SubtitleResult> { res ->
                    if (effEpisode != null && matchesEpisodeTag(res.title, effSeason, effEpisode)) 0 else 1
                }.thenBy { sourcePriority(it.source) }
            )

            val combined = (sortedVi + sortedOther).distinctBy { "${it.source}|${it.id}|${it.downloadUrl}" }
            SearchOutcome(
                results = combined,
                sourceSummary = listOf(freeRes.status, subSourceRes.status, subDlRes.status, osRes.status).joinToString(" | "),
                freeResults = freeBucket,
                subSourceResults = subSourceBucket,
                subDlResults = subDlBucket,
                openSubResults = osBucket,
                freeStatus = freeRes.status,
                subSourceStatus = subSourceRes.status,
                subDlStatus = subDlRes.status,
                openSubStatus = osRes.status
            )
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

    /**
     * Zero-key unlimited subtitle source:
     * 1) Uses resolved IMDb/Cinemeta candidates (tt-IDs)
     * 2) Fetches direct UTF-8 .srt URLs from Stremio's public OpenSubtitles v3 catalog
     * 3) If Stremio's 100-row cap omits Vietnamese on a popular title, queries rest.opensubtitles.org/search/.../sublanguageid-vie directly (also key-free!)
     */
    private fun mapIso2ToStremioCodes(iso2: String): Set<String> = when (iso2.uppercase(Locale.US)) {
        "VI" -> setOf("vie", "vi", "vietnamese")
        "EN" -> setOf("eng", "en", "english")
        "ES" -> setOf("spa", "es", "spanish")
        "FR" -> setOf("fre", "fra", "fr", "french")
        "DE" -> setOf("ger", "deu", "de", "german")
        "PT" -> setOf("por", "pob", "pt", "portuguese")
        "IT" -> setOf("ita", "it", "italian")
        "RU" -> setOf("rus", "ru", "russian")
        "ID" -> setOf("ind", "id", "indonesian")
        "TH" -> setOf("tha", "th", "thai")
        "ZH" -> setOf("chi", "zho", "zht", "zh", "chinese")
        "KO" -> setOf("kor", "ko", "korean")
        "JA" -> setOf("jpn", "ja", "japanese")
        "AR" -> setOf("ara", "ar", "arabic")
        "HI" -> setOf("hin", "hi", "hindi")
        "TR" -> setOf("tur", "tr", "turkish")
        "PL" -> setOf("pol", "pl", "polish")
        "NL" -> setOf("dut", "nld", "nl", "dutch")
        else -> setOf(iso2.lowercase(Locale.US))
    }

    private fun searchStremioFree(
        query: String,
        candidates: List<ImdbCandidate>,
        season: Int?,
        episode: Int?,
        wantedLangs: List<String>
    ): SourceFetchResult {
        if (candidates.isEmpty()) {
            return SourceFetchResult(status = "Free:no IMDb ($query)")
        }

        val normalizedWanted = wantedLangs.map { it.uppercase(Locale.US) }.ifEmpty { listOf("VI", "EN") }
        val primaryLang = normalizedWanted.first()
        val secondaryLangs = normalizedWanted.drop(1)
        val primaryCodes = mapIso2ToStremioCodes(primaryLang)
        val secondaryCodeMap = secondaryLangs.associateWith { mapIso2ToStremioCodes(it) }
        val wantVi = normalizedWanted.contains("VI")

        val isSeriesQuery = season != null || episode != null
        val primaryOut = mutableListOf<SubtitleResult>()
        val secondaryOut = mutableListOf<SubtitleResult>()
        var lastHttpErr: String? = null

        for (cand in candidates.take(2)) {
            val useSeries = isSeriesQuery || cand.isSeries
            val s = season ?: 1
            val e = episode ?: 1
            val endpoint = if (useSeries) {
                "https://opensubtitles-v3.strem.io/subtitles/series/${cand.id}:$s:$e.json"
            } else {
                "https://opensubtitles-v3.strem.io/subtitles/movie/${cand.id}.json"
            }

            val req = Request.Builder()
                .url(endpoint)
                .header("User-Agent", CHROME_UA)
                .header("Accept", "application/json")
                .build()

            runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        lastHttpErr = "HTTP ${resp.code}"
                        return@use
                    }
                    val body = resp.body?.string().orEmpty()
                    val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return@use
                    val arr = json.getAsJsonArray("subtitles") ?: return@use

                    val yearTag = cand.year?.let { " ($it)" }.orEmpty()
                    val seTag = if (useSeries) " S%02dE%02d".format(s, e) else ""
                    var pIdx = 0
                    var sIdx = 0

                    for (el in arr) {
                        val obj = runCatching { el.asJsonObject }.getOrNull() ?: continue
                        val rawLang = obj.get("lang")?.takeIf { !it.isJsonNull }?.asString?.lowercase(Locale.US) ?: continue
                        val dlUrl = obj.get("url")?.takeIf { !it.isJsonNull }?.asString ?: continue
                        val subId = obj.get("id")?.takeIf { !it.isJsonNull }?.asString ?: "${cand.id}_${pIdx}_${sIdx}"

                        if (rawLang in primaryCodes) {
                            if (pIdx < 20) {
                                pIdx++
                                primaryOut.add(
                                    SubtitleResult(
                                        id = "osv3_${primaryLang.lowercase(Locale.US)}_$subId",
                                        title = "${cand.title}$yearTag$seTag • $primaryLang #$pIdx",
                                        language = primaryLang,
                                        source = "Free-OSv3",
                                        downloadUrl = dlUrl,
                                        isZip = dlUrl.endsWith(".zip", ignoreCase = true)
                                    )
                                )
                            }
                        } else {
                            val matchedSec = secondaryCodeMap.entries.firstOrNull { rawLang in it.value }?.key
                            if (matchedSec != null && sIdx < 14) {
                                sIdx++
                                secondaryOut.add(
                                    SubtitleResult(
                                        id = "osv3_${matchedSec.lowercase(Locale.US)}_$subId",
                                        title = "${cand.title}$yearTag$seTag • $matchedSec #$sIdx",
                                        language = matchedSec,
                                        source = "Free-OSv3",
                                        downloadUrl = dlUrl,
                                        isZip = dlUrl.endsWith(".zip", ignoreCase = true)
                                    )
                                )
                            }
                        }
                    }
                }
            }

            // If Stremio's 100-row cap crowded out Vietnamese on a popular title, fetch VI directly from legacy OpenSubtitles REST (key-free!)
            if (wantVi && primaryOut.none { it.language == "VI" } && secondaryOut.none { it.language == "VI" }) {
                runCatching {
                    val viFallback = searchLegacyOpenSubtitlesVi(cand, if (useSeries) s else null, if (useSeries) e else null)
                    if (primaryLang == "VI") primaryOut.addAll(viFallback) else secondaryOut.addAll(viFallback)
                }
            }

            if (primaryOut.isNotEmpty()) break
        }

        val status = if (primaryOut.isEmpty() && secondaryOut.isEmpty() && lastHttpErr != null) {
            "Free:$lastHttpErr"
        } else {
            "Free:${primaryOut.size}$primaryLang/${secondaryOut.size}"
        }
        return SourceFetchResult(vi = primaryOut, other = secondaryOut, status = status)
    }

    /**
     * Free key-free Vietnamese-only fallback on legacy rest.opensubtitles.org
     * (parameters MUST be in alphabetical order: episode, imdbid, season, sublanguageid).
     */
    private fun searchLegacyOpenSubtitlesVi(
        cand: ImdbCandidate,
        season: Int?,
        episode: Int?
    ): List<SubtitleResult> {
        val numericId = cand.id.removePrefix("tt").trimStart('0').ifEmpty { return emptyList() }
        val path = buildString {
            append("https://rest.opensubtitles.org/search")
            if (episode != null) append("/episode-$episode")
            append("/imdbid-$numericId")
            if (season != null) append("/season-$season")
            append("/sublanguageid-vie")
        }
        val req = Request.Builder()
            .url(path)
            .header("X-User-Agent", "TemporaryUserAgent")
            .header("User-Agent", "TemporaryUserAgent")
            .header("Accept", "application/json")
            .build()

        return client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val body = resp.body?.string().orEmpty()
            val arr = runCatching { JsonParser.parseString(body).asJsonArray }.getOrNull() ?: return emptyList()
            val out = mutableListOf<SubtitleResult>()
            for (el in arr) {
                if (out.size >= 15) break
                val obj = runCatching { el.asJsonObject }.getOrNull() ?: continue
                val dlUrl = obj.get("SubDownloadLink")?.takeIf { !it.isJsonNull }?.asString ?: continue
                val fileName = obj.get("SubFileName")?.takeIf { !it.isJsonNull }?.asString
                    ?: obj.get("MovieReleaseName")?.takeIf { !it.isJsonNull }?.asString
                    ?: "${cand.title} • Vietsub"
                val subId = obj.get("IDSubtitleFile")?.takeIf { !it.isJsonNull }?.asString ?: "${out.size}"
                out.add(
                    SubtitleResult(
                        id = "osleg_vi_$subId",
                        title = fileName,
                        language = "VI",
                        source = "Free-OSv3",
                        downloadUrl = dlUrl,
                        isZip = false
                    )
                )
            }
            out
        }
    }

    /**
     * Resolves movie/series title -> IMDb tt-IDs via IMDb Suggestion API AND Stremio Cinemeta fallback.
     */
    private fun resolveImdbCandidates(query: String, preferSeries: Boolean): List<ImdbCandidate> {
        val cleaned = query.trim()
            .replace(Regex("""[^\p{L}\p{N}\s'-]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .lowercase(Locale.US)
        if (cleaned.isEmpty()) return emptyList()

        val found = mutableListOf<ImdbCandidate>()

        // 1) IMDb public suggestion endpoint (spaces as underscores work best on IMDb CDN)
        runCatching {
            val imdbSlug = cleaned.replace("'", "").replace(" ", "_")
            val encoded = URLEncoder.encode(imdbSlug, "UTF-8")
            val url = "https://v3.sg.media-imdb.com/suggestion/x/$encoded.json"
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", CHROME_UA)
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val body = resp.body?.string().orEmpty()
                val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return@use
                val arr = json.getAsJsonArray("d") ?: return@use
                for (el in arr) {
                    val obj = runCatching { el.asJsonObject }.getOrNull() ?: continue
                    val id = obj.get("id")?.takeIf { !it.isJsonNull }?.asString ?: continue
                    if (!id.startsWith("tt")) continue
                    val title = obj.get("l")?.takeIf { !it.isJsonNull }?.asString ?: continue
                    val qid = obj.get("qid")?.takeIf { !it.isJsonNull }?.asString?.lowercase(Locale.US).orEmpty()
                    val year = obj.get("y")?.takeIf { !it.isJsonNull }?.asInt
                    val isSeries = qid.contains("tv") || qid.contains("series")
                    found.add(ImdbCandidate(id = id, title = title, year = year, isSeries = isSeries))
                }
            }
        }

        // 2) Stremio official Cinemeta fallback (works even if IMDb suggestion misses a title!)
        if (found.isEmpty()) {
            val types = if (preferSeries) listOf("series", "movie") else listOf("movie", "series")
            val enc = URLEncoder.encode(cleaned, "UTF-8").replace("+", "%20")
            for (kind in types) {
                runCatching {
                    val url = "https://v3-cinemeta.strem.io/catalog/$kind/top/search=$enc.json"
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", CHROME_UA)
                        .header("Accept", "application/json")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val body = resp.body?.string().orEmpty()
                        val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return@use
                        val metas = json.getAsJsonArray("metas") ?: return@use
                        for (el in metas) {
                            if (found.size >= 5) break
                            val obj = runCatching { el.asJsonObject }.getOrNull() ?: continue
                            val id = obj.get("id")?.takeIf { !it.isJsonNull }?.asString ?: continue
                            if (!id.startsWith("tt")) continue
                            val name = obj.get("name")?.takeIf { !it.isJsonNull }?.asString ?: continue
                            val year = obj.get("releaseInfo")?.takeIf { !it.isJsonNull }?.asString
                                ?.take(4)?.toIntOrNull()
                            found.add(ImdbCandidate(id = id, title = name, year = year, isSeries = kind == "series"))
                        }
                    }
                }
                if (found.isNotEmpty()) break
            }
        }

        return found
            .distinctBy { it.id }
            .sortedBy { cand ->
                if (preferSeries) {
                    if (cand.isSeries) 0 else 1
                } else {
                    if (!cand.isSeries) 0 else 1
                }
            }
    }

    private fun searchSubDlFull(
        query: String,
        imdbId: String?,
        wantVi: Boolean,
        nonViLangs: List<String>,
        season: Int?,
        episode: Int?
    ): SourceFetchResult {
        val viOut = mutableListOf<SubtitleResult>()
        val otherOut = mutableListOf<SubtitleResult>()
        var lastErr: String? = null
        val isTv = season != null || episode != null
        val typeParam = if (isTv) "tv" else null

        if (wantVi) {
            // Strategy 1: Exact IMDb ID query (most accurate on SubDL!)
            if (!imdbId.isNullOrBlank()) {
                val byImdb = fetchSubDlPage(
                    filmName = null,
                    imdbId = imdbId,
                    sdId = null,
                    languages = "VI",
                    season = season,
                    episode = episode,
                    type = typeParam,
                    fallbackLang = "VI"
                )
                if (byImdb.error != null) lastErr = byImdb.error
                viOut.addAll(byImdb.items)
            }

            // Strategy 2: Text query by film_name (plus sd_id fallback on results[1..2])
            if (viOut.isEmpty()) {
                var page = fetchSubDlPage(
                    filmName = query,
                    imdbId = null,
                    sdId = null,
                    languages = "VI",
                    season = season,
                    episode = episode,
                    type = typeParam,
                    fallbackLang = "VI"
                )
                if (page.error != null) lastErr = page.error
                viOut.addAll(page.items)

                if (viOut.isEmpty() && page.sdIds.size > 1) {
                    val candidates = page.sdIds.drop(1).sortedBy { (_, t) ->
                        if (isTv && t.equals("tv", true)) 0
                        else if (!isTv && t.equals("movie", true)) 0
                        else 1
                    }
                    for ((altSdId, _) in candidates.take(2)) {
                        val altPage = fetchSubDlPage(
                            filmName = null,
                            imdbId = null,
                            sdId = altSdId,
                            languages = "VI",
                            season = season,
                            episode = episode,
                            type = null,
                            fallbackLang = "VI"
                        )
                        viOut.addAll(altPage.items)
                        if (viOut.isNotEmpty()) break
                    }
                }

                if (viOut.isEmpty() && typeParam != null && lastErr == null) {
                    page = fetchSubDlPage(
                        filmName = query,
                        imdbId = null,
                        sdId = null,
                        languages = "VI",
                        season = season,
                        episode = episode,
                        type = null,
                        fallbackLang = "VI"
                    )
                    viOut.addAll(page.items)
                }
            }
        }

        if (nonViLangs.isNotEmpty()) {
            val langStr = nonViLangs.joinToString(",")
            val page = if (!imdbId.isNullOrBlank()) {
                val p = fetchSubDlPage(
                    filmName = null,
                    imdbId = imdbId,
                    sdId = null,
                    languages = langStr,
                    season = season,
                    episode = episode,
                    type = typeParam,
                    fallbackLang = nonViLangs.first()
                )
                if (p.items.isNotEmpty()) p else fetchSubDlPage(
                    filmName = query,
                    imdbId = null,
                    sdId = null,
                    languages = langStr,
                    season = season,
                    episode = episode,
                    type = typeParam,
                    fallbackLang = nonViLangs.first()
                )
            } else {
                fetchSubDlPage(
                    filmName = query,
                    imdbId = null,
                    sdId = null,
                    languages = langStr,
                    season = season,
                    episode = episode,
                    type = typeParam,
                    fallbackLang = nonViLangs.first()
                )
            }
            if (page.error != null && lastErr == null) lastErr = page.error
            otherOut.addAll(page.items)
        }

        val status = if (viOut.isEmpty() && otherOut.isEmpty() && !lastErr.isNullOrBlank()) {
            "SubDL:$lastErr"
        } else {
            "SubDL:${viOut.size}VI/${otherOut.size}EN"
        }
        return SourceFetchResult(vi = viOut, other = otherOut, status = status)
    }

    private fun fetchSubDlPage(
        filmName: String?,
        imdbId: String?,
        sdId: Long?,
        languages: String,
        season: Int?,
        episode: Int?,
        type: String?,
        fallbackLang: String
    ): SubDlPageResult {
        val urlBuilder = StringBuilder("https://api.subdl.com/api/v1/subtitles")
            .append("?api_key=").append(URLEncoder.encode(prefs.subDlApiKey, "UTF-8"))
            .append("&languages=").append(URLEncoder.encode(languages.uppercase(Locale.US), "UTF-8"))
            .append("&subs_per_page=30")
        if (!imdbId.isNullOrBlank()) {
            urlBuilder.append("&imdb_id=").append(URLEncoder.encode(imdbId, "UTF-8"))
        }
        if (!filmName.isNullOrBlank()) {
            urlBuilder.append("&film_name=").append(URLEncoder.encode(filmName, "UTF-8"))
        }
        if (sdId != null) {
            urlBuilder.append("&sd_id=").append(sdId)
        }
        if (!type.isNullOrBlank()) {
            urlBuilder.append("&type=").append(type)
        }
        if (season != null) urlBuilder.append("&season_number=").append(season)
        if (episode != null) urlBuilder.append("&episode_number=").append(episode)

        val req = Request.Builder()
            .url(urlBuilder.toString())
            .header("User-Agent", CHROME_UA)
            .header("Accept", "application/json")
            .build()

        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return SubDlPageResult(emptyList(), emptyList(), error = "HTTP ${resp.code}")
            }
            val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                ?: return SubDlPageResult(emptyList(), emptyList(), error = "JSON lỗi")

            if (json.has("status") && !json.get("status").asBoolean) {
                val errMsg = json.get("error")?.takeIf { !it.isJsonNull }?.asString ?: "từ chối"
                return SubDlPageResult(emptyList(), emptyList(), error = errMsg.take(28))
            }

            val sdIds = mutableListOf<Pair<Long, String>>()
            json.getAsJsonArray("results")?.forEach { rEl ->
                val rObj = runCatching { rEl.asJsonObject }.getOrNull() ?: return@forEach
                val id = rObj.get("sd_id")?.takeIf { !it.isJsonNull }?.asLong ?: return@forEach
                val t = rObj.get("type")?.takeIf { !it.isJsonNull }?.asString ?: ""
                sdIds.add(id to t)
            }

            val arr = json.getAsJsonArray("subtitles")
                ?: return SubDlPageResult(emptyList(), sdIds)

            val out = mutableListOf<SubtitleResult>()
            for (el in arr) {
                val obj = runCatching { el.asJsonObject }.getOrNull() ?: continue
                val releaseName = obj.get("release_name")?.takeIf { !it.isJsonNull }?.asString
                    ?: obj.get("name")?.takeIf { !it.isJsonNull }?.asString
                    ?: "Subtitle"
                val rawLang = obj.get("lang")?.takeIf { !it.isJsonNull }?.asString
                    ?: obj.get("language")?.takeIf { !it.isJsonNull }?.asString
                val normLang = normalizeLangCode(rawLang, fallbackLang)

                val relUrl = obj.get("url")?.takeIf { !it.isJsonNull }?.asString ?: continue
                val fullUrl = resolveSubDlUrl(relUrl)
                out.add(
                    SubtitleResult(
                        id = "subdl_${out.size}_${releaseName.hashCode()}",
                        title = releaseName,
                        language = normLang,
                        source = "SubDL",
                        downloadUrl = fullUrl,
                        isZip = fullUrl.endsWith(".zip", ignoreCase = true)
                    )
                )
            }
            return SubDlPageResult(out, sdIds)
        }
    }

    private fun resolveSubDlUrl(relUrl: String): String = when {
        relUrl.startsWith("http://", true) || relUrl.startsWith("https://", true) -> relUrl
        relUrl.startsWith("/") -> "https://dl.subdl.com$relUrl"
        else -> "https://dl.subdl.com/$relUrl"
    }

    private fun normalizeLangCode(raw: String?, fallback: String): String {
        val v = raw?.trim()?.lowercase(Locale.US).orEmpty()
        return when {
            v.isEmpty() -> fallback.uppercase(Locale.US)
            v == "vi" || v == "vie" || v.startsWith("viet") -> "VI"
            v == "en" || v == "eng" || v.startsWith("engl") -> "EN"
            else -> v.uppercase(Locale.US)
        }
    }

    private fun searchOpenSubtitlesFull(
        query: String,
        wantVi: Boolean,
        nonViLangs: List<String>,
        season: Int?,
        episode: Int?
    ): SourceFetchResult {
        val viOut = mutableListOf<SubtitleResult>()
        val otherOut = mutableListOf<SubtitleResult>()
        var lastErr: String? = null

        if (wantVi) {
            val (items, err) = searchOpenSubtitles(query, "vi", season, episode)
            viOut.addAll(items)
            if (err != null) lastErr = err
        }
        if (nonViLangs.isNotEmpty()) {
            val (items, err) = searchOpenSubtitles(
                query,
                nonViLangs.joinToString(",").lowercase(Locale.US),
                season,
                episode
            )
            otherOut.addAll(items)
            if (err != null && lastErr == null) lastErr = err
        }

        val status = if (viOut.isEmpty() && otherOut.isEmpty() && !lastErr.isNullOrBlank()) {
            "OpenSub:$lastErr"
        } else {
            "OpenSub:${viOut.size}VI/${otherOut.size}EN"
        }
        return SourceFetchResult(vi = viOut, other = otherOut, status = status)
    }

    private fun searchOpenSubtitles(
        query: String,
        languages: String,
        season: Int?,
        episode: Int?
    ): Pair<List<SubtitleResult>, String?> {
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
            .header("User-Agent", "SubDubPlayer v1.0.11")
            .header("Accept", "application/json")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList<SubtitleResult>() to "HTTP ${resp.code}"
            val body = resp.body?.string().orEmpty()
            val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                ?: return emptyList<SubtitleResult>() to "JSON lỗi"
            val arr = json.getAsJsonArray("data") ?: return emptyList<SubtitleResult>() to null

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
                val lang = normalizeLangCode(
                    attrs.get("language")?.takeIf { !it.isJsonNull }?.asString,
                    languages.substringBefore(",")
                )
                out.add(
                    SubtitleResult(
                        id = "os_$fileId",
                        title = fileName,
                        language = lang,
                        source = "OpenSubtitles",
                        downloadUrl = "",
                        fileId = fileId,
                        isZip = false
                    )
                )
            }
            return out to null
        }
    }

    /**
     * SubSource API v1 (https://api.subsource.net/api/v1):
     * - Free API key from subsource.net/dashboard/api (7,200 req/day!)
     * - Auth via X-API-Key header
     * - Step 1: GET /movies/search?searchType=imdb&imdb=tt... (fallback: searchType=text&q=...)
     * - Step 2: GET /subtitles?movieId=...&language=vietnamese&limit=30
     * - Step 3: GET /subtitles/{subtitleId}/download (with X-API-Key)
     */
    private fun searchSubSourceFull(
        query: String,
        imdbId: String?,
        wantVi: Boolean,
        wantEn: Boolean,
        season: Int?,
        episode: Int?
    ): SourceFetchResult {
        val apiKey = prefs.subSourceApiKey
        val movieIds = mutableListOf<Pair<String, String>>()
        var lastErr: String? = null

        fun queryMovies(url: String) {
            val req = Request.Builder()
                .url(url)
                .header("X-API-Key", apiKey)
                .header("User-Agent", CHROME_UA)
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    lastErr = "HTTP ${resp.code}"
                    return@use
                }
                val parsedEl = runCatching { JsonParser.parseString(body) }.getOrNull() ?: return@use
                val arr = when {
                    parsedEl.isJsonArray -> parsedEl.asJsonArray
                    parsedEl.isJsonObject -> {
                        val obj = parsedEl.asJsonObject
                        obj.getAsJsonArray("data")
                            ?: obj.getAsJsonArray("results")
                            ?: obj.getAsJsonArray("movies")
                    }
                    else -> null
                } ?: return@use

                val scored = mutableListOf<Triple<Int, String, String>>()
                for (el in arr) {
                    val obj = runCatching { el.asJsonObject }.getOrNull() ?: continue
                    val idStr = obj.get("movieId")?.takeIf { !it.isJsonNull }?.asString
                        ?: obj.get("id")?.takeIf { !it.isJsonNull }?.asString
                        ?: continue
                    val title = obj.get("title")?.takeIf { !it.isJsonNull }?.asString ?: query
                    val itemSeason = obj.get("season")?.takeIf { !it.isJsonNull }?.asInt
                    val score = when {
                        season != null && itemSeason == season -> 0
                        season != null && itemSeason != null -> 2
                        else -> 1
                    }
                    scored.add(Triple(score, idStr, title))
                }
                scored.sortedBy { it.first }.forEach { (_, idStr, title) ->
                    movieIds.add(idStr to title)
                }
            }
        }

        if (!imdbId.isNullOrBlank()) {
            queryMovies("https://api.subsource.net/api/v1/movies/search?searchType=imdb&imdb=${URLEncoder.encode(imdbId, "UTF-8")}")
        }
        if (movieIds.isEmpty()) {
            queryMovies("https://api.subsource.net/api/v1/movies/search?searchType=text&q=${URLEncoder.encode(query, "UTF-8")}")
        }

        if (movieIds.isEmpty()) {
            val st = if (!lastErr.isNullOrBlank()) "SubSource:$lastErr" else "SubSource:0 phim"
            return SourceFetchResult(status = st)
        }

        val viOut = mutableListOf<SubtitleResult>()
        val enOut = mutableListOf<SubtitleResult>()

        fun fetchSubList(movieId: String, movieTitle: String, langSlug: String, langCode: String, dest: MutableList<SubtitleResult>) {
            val url = "https://api.subsource.net/api/v1/subtitles" +
                "?movieId=${URLEncoder.encode(movieId, "UTF-8")}" +
                "&language=$langSlug&limit=30"
            val req = Request.Builder()
                .url(url)
                .header("X-API-Key", apiKey)
                .header("User-Agent", CHROME_UA)
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    if (lastErr == null) lastErr = "HTTP ${resp.code}"
                    return@use
                }
                val body = resp.body?.string().orEmpty()
                val parsedEl = runCatching { JsonParser.parseString(body) }.getOrNull() ?: return@use
                val arr = when {
                    parsedEl.isJsonArray -> parsedEl.asJsonArray
                    parsedEl.isJsonObject -> {
                        val obj = parsedEl.asJsonObject
                        obj.getAsJsonArray("data")
                            ?: obj.getAsJsonArray("subtitles")
                    }
                    else -> null
                } ?: return@use

                for (el in arr) {
                    val obj = runCatching { el.asJsonObject }.getOrNull() ?: continue
                    val subId = obj.get("subtitleId")?.takeIf { !it.isJsonNull }?.asString
                        ?: obj.get("id")?.takeIf { !it.isJsonNull }?.asString
                        ?: continue
                    val relInfoEl = obj.get("releaseInfo") ?: obj.get("release_info") ?: obj.get("releaseName")
                    val releaseTitle = when {
                        relInfoEl == null || relInfoEl.isJsonNull -> movieTitle
                        relInfoEl.isJsonArray -> relInfoEl.asJsonArray
                            .mapNotNull { runCatching { it.asString }.getOrNull()?.trim() }
                            .filter { it.isNotEmpty() }
                            .joinToString(" / ")
                            .ifBlank { movieTitle }
                        else -> runCatching { relInfoEl.asString }.getOrNull()?.ifBlank { movieTitle } ?: movieTitle
                    }
                    val rawLang = obj.get("language")?.takeIf { !it.isJsonNull }?.asString
                    val normLang = normalizeLangCode(rawLang, langCode)
                    val dlUrl = "https://api.subsource.net/api/v1/subtitles/$subId/download"
                    dest.add(
                        SubtitleResult(
                            id = "subsrc_$subId",
                            title = releaseTitle,
                            language = normLang,
                            source = "SubSource",
                            downloadUrl = dlUrl,
                            isZip = true
                        )
                    )
                }
            }
        }

        for ((mid, mtitle) in movieIds.distinctBy { it.first }.take(2)) {
            if (wantVi) fetchSubList(mid, mtitle, "vietnamese", "VI", viOut)
            if (wantEn && enOut.size < 12) fetchSubList(mid, mtitle, "english", "EN", enOut)
            if (viOut.isNotEmpty()) break
        }

        val status = if (viOut.isEmpty() && enOut.isEmpty() && !lastErr.isNullOrBlank()) {
            "SubSource:$lastErr"
        } else {
            "SubSource:${viOut.size}VI/${enOut.size}EN"
        }
        return SourceFetchResult(vi = viOut, other = enOut, status = status)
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
                    "SubSource" -> downloadDirectOrZip(
                        url = result.downloadUrl,
                        referer = "https://subsource.net/",
                        extraHeaders = mapOf("X-API-Key" to prefs.subSourceApiKey)
                    )
                    "SubDL" -> downloadDirectOrZip(result.downloadUrl, referer = "https://subdl.com/")
                    else -> downloadDirectOrZip(result.downloadUrl, referer = null)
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
            .header("User-Agent", "SubDubPlayer v1.0.15")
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
                    406 -> "OpenSubtitles hết lượt free hôm nay (406) -> hãy chọn tab Free, SubSource hoặc SubDL"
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

    private fun downloadDirectOrZip(
        url: String,
        referer: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ): DownloadOutcome {
        if (url.isBlank()) return DownloadOutcome(null, "Link tải phụ đề rỗng")
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", CHROME_UA)
            .header("Accept", "*/*")
        if (!referer.isNullOrBlank()) {
            reqBuilder.header("Referer", referer)
        }
        extraHeaders.forEach { (k, v) ->
            if (v.isNotBlank()) reqBuilder.header(k, v)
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

    companion object {
        private const val CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}
