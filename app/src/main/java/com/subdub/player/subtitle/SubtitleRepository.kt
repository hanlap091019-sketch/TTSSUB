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

    data class SearchOutcome(
        val results: List<SubtitleResult>,
        val sourceSummary: String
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
    ): List<SubtitleResult> = searchWithDiagnostics(query, languages, season, episode).results

    /**
     * Searches 3 sources in parallel-safe order, prioritizing VIETNAMESE ("VI") and unlimited free sources first:
     * 1) Free-OSv3 (Stremio OpenSubtitles v3 + IMDb lookup): ZERO API key, NO 5/day limit, direct .srt!
     * 2) SubDL API v1 (free key: 300/day) with unpack=1 + multi-result sd_id fallback
     * 3) OpenSubtitles REST v1 (free key: 5/day anonymous limit — placed after unlimited sources)
     */
    suspend fun searchWithDiagnostics(
        query: String,
        languages: String = "VI,EN",
        season: Int? = null,
        episode: Int? = null
    ): SearchOutcome =
        withContext(Dispatchers.IO) {
            val rawTrim = query.trim()
            val isImdbId = Regex("""^tt\d{5,}$""", RegexOption.IGNORE_CASE).matches(rawTrim)
            val parsed = if (isImdbId) ParsedMediaQuery(rawTrim, season, episode, isReliable = true) else parseMediaQuery(rawTrim)
            val effectiveTitle = if (parsed.title.isNotBlank()) parsed.title else rawTrim
            val effSeason = season ?: parsed.season
            val effEpisode = episode ?: parsed.episode

            if (effectiveTitle.isEmpty()) return@withContext SearchOutcome(emptyList(), "Từ khóa rỗng")

            val wantedLangs = languages.uppercase(Locale.US)
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            val wantVi = wantedLangs.contains("VI")
            val nonViLangs = wantedLangs.filter { it != "VI" }
            val wantEn = nonViLangs.isNotEmpty()

            val statuses = mutableListOf<String>()

            // 1) Free unlimited no-key source (Stremio OpenSubtitles v3 via IMDb suggestion)
            val freeRes = runCatching {
                searchStremioFree(effectiveTitle, effSeason, effEpisode, wantVi, wantEn)
            }.getOrElse { e ->
                SourceFetchResult(status = "Free:lỗi ${e.javaClass.simpleName}")
            }
            statuses.add(freeRes.status)

            // 2) SubDL API v1 (high daily quota, fixed UA + multi-result sd_id fallback + unpack=1)
            val subDlRes = if (prefs.subDlApiKey.isNotBlank()) {
                runCatching {
                    searchSubDlFull(effectiveTitle, wantVi, nonViLangs, effSeason, effEpisode)
                }.getOrElse { e ->
                    SourceFetchResult(status = "SubDL:lỗi ${e.javaClass.simpleName}")
                }
            } else {
                SourceFetchResult(status = "SubDL:chưa có key")
            }
            statuses.add(subDlRes.status)

            // 3) OpenSubtitles REST v1 (placed after unlimited sources to save 5/day free quota)
            val osRes = if (prefs.openSubtitlesApiKey.isNotBlank()) {
                runCatching {
                    searchOpenSubtitlesFull(effectiveTitle, wantVi, nonViLangs, effSeason, effEpisode)
                }.getOrElse { e ->
                    SourceFetchResult(status = "OpenSub:lỗi ${e.javaClass.simpleName}")
                }
            } else {
                SourceFetchResult(status = "OpenSub:chưa có key")
            }
            statuses.add(osRes.status)

            val allVi = buildList {
                addAll(freeRes.vi)
                addAll(subDlRes.vi)
                addAll(osRes.vi)
            }
            val allOther = buildList {
                addAll(freeRes.other)
                addAll(subDlRes.other)
                addAll(osRes.other)
            }

            fun sourcePriority(source: String): Int = when (source) {
                "Free-OSv3" -> 0
                "SubDL" -> 1
                else -> 2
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
                sourceSummary = statuses.joinToString(" | ")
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
     * 1) Resolves title -> IMDb tt-ID via public IMDb suggestion endpoint
     * 2) Fetches direct UTF-8 .srt URLs from Stremio's public OpenSubtitles v3 catalog
     */
    private fun searchStremioFree(
        query: String,
        season: Int?,
        episode: Int?,
        wantVi: Boolean,
        wantEn: Boolean
    ): SourceFetchResult {
        val isSeriesQuery = season != null || episode != null
        val candidates = if (Regex("""^tt\d{5,}$""", RegexOption.IGNORE_CASE).matches(query.trim())) {
            listOf(ImdbCandidate(query.trim().lowercase(Locale.US), query.trim(), null, isSeriesQuery))
        } else {
            resolveImdbCandidates(query, preferSeries = isSeriesQuery)
        }

        if (candidates.isEmpty()) {
            return SourceFetchResult(status = "Free:không khớp IMDb")
        }

        val viOut = mutableListOf<SubtitleResult>()
        val enOut = mutableListOf<SubtitleResult>()
        var lastHttpErr: String? = null

        for (cand in candidates.take(2)) {
            val useSeries = isSeriesQuery || (cand.isSeries && episode != null)
            val endpoint = if (useSeries) {
                val s = season ?: 1
                val e = episode ?: 1
                "https://opensubtitles-v3.strem.io/subtitles/series/${cand.id}:$s:$e.json"
            } else {
                "https://opensubtitles-v3.strem.io/subtitles/movie/${cand.id}.json"
            }

            val req = Request.Builder()
                .url(endpoint)
                .header("User-Agent", CHROME_UA)
                .header("Accept", "application/json")
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    lastHttpErr = "HTTP ${resp.code}"
                    return@use
                }
                val body = resp.body?.string().orEmpty()
                val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return@use
                val arr = json.getAsJsonArray("subtitles") ?: return@use

                val yearTag = cand.year?.let { " ($it)" }.orEmpty()
                val seTag = if (useSeries) " S%02dE%02d".format(season ?: 1, episode ?: 1) else ""
                var viIdx = 0
                var enIdx = 0

                for (el in arr) {
                    val obj = runCatching { el.asJsonObject }.getOrNull() ?: continue
                    val rawLang = obj.get("lang")?.takeIf { !it.isJsonNull }?.asString?.lowercase(Locale.US) ?: continue
                    val dlUrl = obj.get("url")?.takeIf { !it.isJsonNull }?.asString ?: continue
                    val subId = obj.get("id")?.takeIf { !it.isJsonNull }?.asString ?: "${cand.id}_${viIdx}_${enIdx}"

                    if (wantVi && (rawLang == "vie" || rawLang == "vi" || rawLang == "vietnamese")) {
                        if (viIdx < 15) {
                            viIdx++
                            viOut.add(
                                SubtitleResult(
                                    id = "osv3_vi_$subId",
                                    title = "${cand.title}$yearTag$seTag • Vietsub #$viIdx",
                                    language = "VI",
                                    source = "Free-OSv3",
                                    downloadUrl = dlUrl,
                                    isZip = dlUrl.endsWith(".zip", ignoreCase = true)
                                )
                            )
                        }
                    } else if (wantEn && (rawLang == "eng" || rawLang == "en" || rawLang == "english")) {
                        if (enIdx < 10) {
                            enIdx++
                            enOut.add(
                                SubtitleResult(
                                    id = "osv3_en_$subId",
                                    title = "${cand.title}$yearTag$seTag • Engsub #$enIdx",
                                    language = "EN",
                                    source = "Free-OSv3",
                                    downloadUrl = dlUrl,
                                    isZip = dlUrl.endsWith(".zip", ignoreCase = true)
                                )
                            )
                        }
                    }
                }
            }
            // Stop after first IMDb candidate if we already found Vietnamese subtitles
            if (viOut.isNotEmpty()) break
        }

        val status = if (viOut.isEmpty() && enOut.isEmpty() && lastHttpErr != null) {
            "Free:$lastHttpErr"
        } else {
            "Free:${viOut.size}VI/${enOut.size}EN"
        }
        return SourceFetchResult(vi = viOut, other = enOut, status = status)
    }

    private fun resolveImdbCandidates(query: String, preferSeries: Boolean): List<ImdbCandidate> {
        val cleaned = query.trim()
            .replace(Regex("""[^\p{L}\p{N}\s'-]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .lowercase(Locale.US)
        if (cleaned.isEmpty()) return emptyList()

        val encoded = URLEncoder.encode(cleaned, "UTF-8").replace("+", "%20")
        val url = "https://v3.sg.media-imdb.com/suggestion/x/$encoded.json"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", CHROME_UA)
            .header("Accept", "application/json")
            .build()

        return client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val body = resp.body?.string().orEmpty()
            val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return emptyList()
            val arr = json.getAsJsonArray("d") ?: return emptyList()

            val list = mutableListOf<ImdbCandidate>()
            for (el in arr) {
                val obj = runCatching { el.asJsonObject }.getOrNull() ?: continue
                val id = obj.get("id")?.takeIf { !it.isJsonNull }?.asString ?: continue
                if (!id.startsWith("tt")) continue
                val title = obj.get("l")?.takeIf { !it.isJsonNull }?.asString ?: continue
                val qid = obj.get("qid")?.takeIf { !it.isJsonNull }?.asString?.lowercase(Locale.US).orEmpty()
                val year = obj.get("y")?.takeIf { !it.isJsonNull }?.asInt
                val isSeries = qid.contains("tv") || qid.contains("series")
                list.add(ImdbCandidate(id = id, title = title, year = year, isSeries = isSeries))
            }

            list.sortedBy { cand ->
                if (preferSeries) {
                    if (cand.isSeries) 0 else 1
                } else {
                    if (!cand.isSeries) 0 else 1
                }
            }
        }
    }

    private fun searchSubDlFull(
        query: String,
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
            var page = fetchSubDlPage(
                filmName = query,
                sdId = null,
                languages = "VI",
                season = season,
                episode = episode,
                type = typeParam,
                fallbackLang = "VI"
            )
            if (page.error != null) lastErr = page.error
            viOut.addAll(page.items)

            // SubDL only returns subtitles for results[0]! If results[0] had 0 VI subs,
            // query sd_id of results[1..2] so the right movie/show is not missed.
            if (viOut.isEmpty() && page.sdIds.size > 1) {
                val candidates = page.sdIds.drop(1).sortedBy { (_, t) ->
                    if (isTv && t.equals("tv", true)) 0
                    else if (!isTv && t.equals("movie", true)) 0
                    else 1
                }
                for ((altSdId, _) in candidates.take(2)) {
                    val altPage = fetchSubDlPage(
                        filmName = null,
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

            // If type=tv gave 0 results, retry once without type filter
            if (viOut.isEmpty() && typeParam != null && lastErr == null) {
                page = fetchSubDlPage(
                    filmName = query,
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

        if (nonViLangs.isNotEmpty()) {
            val langStr = nonViLangs.joinToString(",")
            val page = fetchSubDlPage(
                filmName = query,
                sdId = null,
                languages = langStr,
                season = season,
                episode = episode,
                type = typeParam,
                fallbackLang = nonViLangs.first()
            )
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
            .append("&unpack=1")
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

                // Prefer direct unpacked .srt/.vtt/.ass files when SubDL unpack=1 provides them
                val unpackedArr = obj.getAsJsonArray("unpack_files")
                var addedUnpacked = false
                if (unpackedArr != null && unpackedArr.size() > 0) {
                    val nId = obj.get("n_id")?.takeIf { !it.isJsonNull }?.asString
                    for (uEl in unpackedArr) {
                        val uObj = runCatching { uEl.asJsonObject }.getOrNull() ?: continue
                        val fileName = uObj.get("name")?.takeIf { !it.isJsonNull }?.asString ?: releaseName
                        val lowerName = fileName.lowercase(Locale.US)
                        if (lowerName.endsWith(".txt") || lowerName.endsWith(".nfo")) continue

                        val directUrl = uObj.get("url")?.takeIf { !it.isJsonNull }?.asString
                            ?: run {
                                val fileNId = uObj.get("n_id")?.takeIf { !it.isJsonNull }?.asString
                                if (!nId.isNullOrBlank() && !fileNId.isNullOrBlank()) {
                                    "/subtitle/$nId/$fileNId"
                                } else null
                            }
                        if (directUrl.isNullOrBlank()) continue
                        val fullUrl = resolveSubDlUrl(directUrl)
                        out.add(
                            SubtitleResult(
                                id = "subdl_u_${out.size}_${fullUrl.hashCode()}",
                                title = fileName,
                                language = normLang,
                                source = "SubDL",
                                downloadUrl = fullUrl,
                                isZip = fullUrl.endsWith(".zip", ignoreCase = true)
                            )
                        )
                        addedUnpacked = true
                        if (unpackedArr.size() > 3) break // avoid flooding list from season packs
                    }
                }

                if (!addedUnpacked) {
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
            .header("User-Agent", "SubDubPlayer v1.0.11")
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
                    406 -> "OpenSubtitles hết lượt free hôm nay (406) -> hãy chọn dòng Free-OSv3 hoặc SubDL"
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
            .header("User-Agent", CHROME_UA)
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

    companion object {
        private const val CHROME_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}
