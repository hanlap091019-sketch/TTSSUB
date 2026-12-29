package com.subdub.player.ui

import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Parcelable
import android.os.SystemClock
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.SeekBar
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.AspectRatioFrameLayout
import com.subdub.player.R
import com.subdub.player.data.PrefsManager
import com.subdub.player.data.StripFakeHeaderDataSource
import com.subdub.player.data.WatchHistoryItem
import com.subdub.player.databinding.ActivityPlayerBinding
import com.subdub.player.model.DisplaySettings
import com.subdub.player.model.SubtitleCue
import com.subdub.player.model.SubtitleResult
import com.subdub.player.subtitle.GeminiTranslator
import com.subdub.player.subtitle.ParsedMediaQuery
import com.subdub.player.subtitle.SrtParser
import com.subdub.player.subtitle.SubtitleRepository
import com.subdub.player.tts.TtsPlaybackEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var prefs: PrefsManager
    private lateinit var subRepo: SubtitleRepository
    private lateinit var geminiTranslator: GeminiTranslator
    private lateinit var ttsEngine: TtsPlaybackEngine

    private var player: ExoPlayer? = null
    private var volumeAnimator: ValueAnimator? = null

    private val handler = Handler(Looper.getMainLooper())
    private var isSeeking = false
    private var videoTitle: String = ""
    private var parsedQuery: ParsedMediaQuery = ParsedMediaQuery("")
    private var subtitleSearchState: SubtitleSearchState = SubtitleSearchState()

    private enum class SubtitleSourceMode {
        NONE,
        EMBEDDED_VIDEO,
        ATTACHED_APP,
        EXTERNAL_FILE,
        EXTERNAL_SEARCH,
        EXTERNAL_CACHED
    }

    private var subtitleCues: List<SubtitleCue> = emptyList()
    private var secondarySubtitleCues: List<SubtitleCue> = emptyList()
    private var secondarySubtitleLabel: String = ""
    private var subtitleOffsetMs: Long = 0L
    private var lastDisplayedCueIndex = -1
    private var lastDisplayedSecondaryCueIndex = -1
    private var lastEmbeddedCueText: String = ""
    private var lastVideoAspectRatio: Float = 16f / 9f
    private var subtitleSourceMode: SubtitleSourceMode = SubtitleSourceMode.NONE
    private var subtitleSourceName: String = ""
    private var hasEmbeddedTextTrack: Boolean = false
    private var embeddedTrackLabel: String = ""
    private var returnResultRequested: Boolean = false

    private val pickSrtLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val fileName = resolveDisplayName(uri) ?: "File .srt"
            loadSubtitleFromUri(
                uri = uri,
                sourceMode = SubtitleSourceMode.EXTERNAL_FILE,
                displayLabel = fileName,
                isSecondary = false
            )
        }
    }

    private val pickSecondarySrtLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val fileName = resolveDisplayName(uri) ?: "Sub 2 .srt"
            loadSubtitleFromUri(
                uri = uri,
                sourceMode = SubtitleSourceMode.EXTERNAL_FILE,
                displayLabel = fileName,
                isSecondary = true
            )
        }
    }

    private val syncRunnable = object : Runnable {
        override fun run() {
            updatePlaybackAndSubSync()
            handler.postDelayed(this, 120L)
        }
    }

    private val hideOverlayRunnable = Runnable {
        hideControls()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        hideSystemBars()

        prefs = PrefsManager(this)
        subRepo = SubtitleRepository(prefs)
        geminiTranslator = GeminiTranslator(prefs)
        ttsEngine = TtsPlaybackEngine(
            context = this,
            prefs = prefs,
            onDuckChanged = { duck -> animateVolumeDuck(duck) },
            onStatusMessage = { msg -> showBadge(msg) }
        )

        setupControls()
        binding.playerView.subtitleView?.visibility = View.GONE
        applyDisplaySettings(prefs.getDisplaySettings())
        applySubtitleStyle(previewMode = false)
        handlePlayerIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        ttsEngine.reset()
        subtitleCues = emptyList()
        secondarySubtitleCues = emptyList()
        secondarySubtitleLabel = ""
        subtitleOffsetMs = 0L
        lastDisplayedCueIndex = -1
        lastDisplayedSecondaryCueIndex = -1
        lastEmbeddedCueText = ""
        subtitleSourceMode = SubtitleSourceMode.NONE
        subtitleSourceName = ""
        hasEmbeddedTextTrack = false
        embeddedTrackLabel = ""
        binding.tvSubtitleOverlay.visibility = View.GONE
        binding.tvSecondarySubtitleOverlay.visibility = View.GONE
        updateOffsetLabel()
        updateSubtitleStatusUi()
        handlePlayerIntent(intent)
    }

    private data class MirrorEntry(val name: String, val url: String)

    private var hasRetriedAsHls = false
    private var currentUri: Uri? = null
    private var currentHeaders: Map<String, String> = emptyMap()
    private var mirrorList: List<MirrorEntry> = emptyList()
    private var currentMirrorIndex: Int = 0
    private var autoFailedMirrorsCount: Int = 0
    private var pendingStartPositionMs: Long = 0L
    private var isPreviewingSubStyle: Boolean = false
    private var lastHistorySaveElapsedMs: Long = 0L

    @Suppress("DEPRECATION")
    private fun extractVideoUri(intent: Intent): Uri? {
        intent.data?.let { return it }
        if (intent.action == Intent.ACTION_SEND) {
            val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
            }
            if (streamUri != null) return streamUri
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
            val urlMatch = Regex("""https?://\S+""").find(sharedText)?.value
            if (!urlMatch.isNullOrBlank()) {
                return Uri.parse(urlMatch)
            }
        }
        return null
    }

    private fun extractStartPositionMs(intent: Intent): Long {
        if (intent.hasExtra("start_position_ms")) {
            return intent.getLongExtra("start_position_ms", 0L).coerceAtLeast(0L)
        }
        // Stremio / MX Player / Nuvio commonly pass "position" or "startfrom" as Int or Long (ms)
        for (key in listOf("position", "startfrom", "extra_position")) {
            if (!intent.hasExtra(key)) continue
            val raw = intent.extras?.get(key)
            val ms = when (raw) {
                is Long -> raw
                is Int -> raw.toLong()
                is Number -> raw.toLong()
                is String -> raw.toLongOrNull() ?: 0L
                else -> 0L
            }
            if (ms > 0L) return ms
        }
        return 0L
    }

    private fun resolveResumePositionFromHistory(urlStr: String): Long {
        val hist = prefs.getWatchHistory().firstOrNull { it.url == urlStr } ?: return 0L
        if (hist.positionMs <= 3000L) return 0L
        // If user already finished >98% (within last 10s of video), start fresh from 0
        if (hist.durationMs > 30_000L && hist.positionMs >= hist.durationMs - 10_000L) {
            return 0L
        }
        return hist.positionMs
    }

    private fun handlePlayerIntent(intent: Intent) {
        val uri = extractVideoUri(intent) ?: run {
            showBadge("Không nhận được link video!")
            return
        }

        hasRetriedAsHls = false
        hasRetriedHeaderMode = false
        subtitleSearchState = SubtitleSearchState()
        mirrorList = emptyList()
        currentMirrorIndex = 0
        autoFailedMirrorsCount = 0
        subtitleSourceMode = SubtitleSourceMode.NONE
        subtitleSourceName = ""
        secondarySubtitleCues = emptyList()
        secondarySubtitleLabel = ""
        lastDisplayedSecondaryCueIndex = -1
        lastEmbeddedCueText = ""
        hasEmbeddedTextTrack = false
        embeddedTrackLabel = ""
        lastHistorySaveElapsedMs = 0L
        binding.tvSubtitleOverlay.visibility = View.GONE
        binding.tvSecondarySubtitleOverlay.visibility = View.GONE
        updateSubtitleStatusUi()

        returnResultRequested = intent.getBooleanExtra("return_result", false)
        pendingStartPositionMs = extractStartPositionMs(intent)
        binding.btnSwitchServer.visibility = View.GONE

        val headers = extractHeaders(intent)
        currentHeaders = headers

        // CloudStream "Play in m3u8 player" sends a local content://.../mirrorlist*.m3u8 file
        // containing #EXTINF:0,<Server Name>\nhttps://... stream links (NOT raw .ts segments!).
        val parsedMirrors = parseCloudStreamMirrorList(uri)
        if (parsedMirrors.isNotEmpty()) {
            mirrorList = parsedMirrors
            val intentTitle = extractTitle(intent, uri)
            videoTitle = if (intentTitle.contains("mirrorlist", ignoreCase = true) || intentTitle.isBlank()) {
                parsedMirrors.first().name
            } else {
                intentTitle
            }
            parsedQuery = subRepo.parseMediaQuery(videoTitle)
            if (parsedMirrors.size > 1) {
                binding.btnSwitchServer.visibility = View.VISIBLE
            }
            if (pendingStartPositionMs <= 3000L) {
                pendingStartPositionMs = resolveResumePositionFromHistory(parsedMirrors.first().url)
            }
            playMirrorAt(0)
        } else {
            currentUri = uri
            videoTitle = extractTitle(intent, uri)
            parsedQuery = subRepo.parseMediaQuery(videoTitle)
            binding.tvPlayerTitle.text = videoTitle.ifBlank { uri.lastPathSegment ?: "Đang phát" }
            if (pendingStartPositionMs <= 3000L) {
                pendingStartPositionMs = resolveResumePositionFromHistory(uri.toString())
            }
            val detectedMime = detectMimeType(uri, intent.type)
            initPlayer(uri, headers, forcedMimeType = detectedMime)
        }

        // 1) Check if caller (Stremio / Nuvio / MX) passed subtitle URI(s)
        val passedSub = extractSubtitleInfo(intent)
        val existingHistory = currentUri?.toString()?.let { urlStr ->
            prefs.getWatchHistory().firstOrNull { it.url == urlStr }
        }

        val savedQuery = intent.getStringExtra("saved_sub_query")?.takeIf { it.isNotBlank() }
            ?: existingHistory?.subtitleQuery.orEmpty()
        val savedSeason = intent.getStringExtra("saved_sub_season")?.takeIf { it.isNotBlank() }
            ?: existingHistory?.subtitleSeason.orEmpty()
        val savedEpisode = intent.getStringExtra("saved_sub_episode")?.takeIf { it.isNotBlank() }
            ?: existingHistory?.subtitleEpisode.orEmpty()
        if (savedQuery.isNotBlank()) {
            subtitleSearchState.query = savedQuery
            subtitleSearchState.seasonText = savedSeason
            subtitleSearchState.episodeText = savedEpisode
        }

        val savedSubFile = intent.getStringExtra("saved_sub_file")?.takeIf { it.isNotBlank() }
            ?: existingHistory?.subtitleCacheFile.orEmpty()
        val savedSubLabel = intent.getStringExtra("saved_sub_label")?.takeIf { it.isNotBlank() }
            ?: existingHistory?.subtitleLabel.orEmpty()
        val savedOffset = if (intent.hasExtra("saved_sub_offset_ms")) {
            intent.getLongExtra("saved_sub_offset_ms", 0L)
        } else {
            existingHistory?.subtitleOffsetMs ?: 0L
        }

        var restoredSavedSub = false
        if (passedSub == null && savedSubFile.isNotBlank()) {
            val f = java.io.File(savedSubFile)
            if (f.exists() && f.length() > 16L) {
                val cachedText = runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
                if (!cachedText.isNullOrBlank()) {
                    subtitleOffsetMs = savedOffset
                    updateOffsetLabel()
                    applyParsedSubtitles(
                        rawText = cachedText,
                        label = savedSubLabel.ifBlank { "Sub lần trước" },
                        sourceMode = SubtitleSourceMode.EXTERNAL_CACHED,
                        persistToHistory = false
                    )
                    restoredSavedSub = subtitleCues.isNotEmpty()
                }
            }
        }

        if (passedSub != null) {
            loadSubtitleFromUri(
                uri = passedSub.first,
                sourceMode = SubtitleSourceMode.ATTACHED_APP,
                displayLabel = passedSub.second ?: "Sub đính kèm từ app"
            )
        } else if (!restoredSavedSub && prefs.autoSearchSub) {
            if (parsedQuery.isReliable) {
                autoSearchAndLoadSubtitle(parsedQuery)
            } else if (savedQuery.isNotBlank()) {
                autoSearchAndLoadSubtitle(
                    ParsedMediaQuery(
                        title = savedQuery,
                        season = savedSeason.toIntOrNull(),
                        episode = savedEpisode.toIntOrNull(),
                        isReliable = true
                    )
                )
            } else {
                showBadge("Tên file không rõ tên phim -> bấm [Tìm Sub]")
            }
        }
    }

    private fun parseCloudStreamMirrorList(uri: Uri): List<MirrorEntry> {
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return emptyList()
        if (scheme != "content" && scheme != "file") return emptyList()

        val text = runCatching {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { reader ->
                val buf = CharArray(65536)
                val n = reader.read(buf)
                if (n > 0) String(buf, 0, n) else ""
            }
        }.getOrNull().orEmpty()

        if (!text.trimStart().startsWith("#EXTM3U")) return emptyList()

        val mirrors = mutableListOf<MirrorEntry>()
        var pendingName: String? = null
        var hasZeroDurationInf = false

        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                val afterColon = line.substringAfter(":")
                val durationPart = afterColon.substringBefore(",").trim()
                val durVal = durationPart.toDoubleOrNull()
                if (durVal == null || durVal <= 0.0) {
                    hasZeroDurationInf = true
                }
                pendingName = afterColon.substringAfter(",", "").trim().ifBlank { null }
            } else if (!line.startsWith("#")) {
                if (line.startsWith("http://", ignoreCase = true) || line.startsWith("https://", ignoreCase = true)) {
                    mirrors.add(
                        MirrorEntry(
                            name = pendingName ?: "Server ${mirrors.size + 1}",
                            url = line
                        )
                    )
                }
                pendingName = null
            }
        }

        // Only treat as a mirrorlist if it uses #EXTINF:0/-1 (CloudStream/IPTV playlist) or points to .m3u8/.mp4/.mkv
        val pointsToStreams = mirrors.any { m ->
            val u = m.url.lowercase(Locale.US)
            u.contains(".m3u8") || u.contains(".mp4") || u.contains(".mkv") || u.contains(".mpd")
        }
        return if (mirrors.isNotEmpty() && (hasZeroDurationInf || pointsToStreams)) {
            mirrors.sortedBy { if (isInternalRelayUrl(it.url)) 1 else 0 }
        } else {
            emptyList()
        }
    }

    private fun isInternalRelayHost(uri: Uri): Boolean {
        val host = uri.host?.lowercase(Locale.US) ?: return false
        return host.endsWith(".internal") || host == "localhost.localdomain"
    }

    private fun isInternalRelayUrl(url: String): Boolean =
        runCatching { isInternalRelayHost(Uri.parse(url)) }.getOrDefault(false)

    private fun playMirrorAt(index: Int) {
        if (index !in mirrorList.indices) return
        currentMirrorIndex = index
        hasRetriedAsHls = false
        hasRetriedHeaderMode = false
        val entry = mirrorList[index]
        val mirrorUri = Uri.parse(entry.url)
        currentUri = mirrorUri
        binding.btnSwitchServer.text = "Server ${index + 1}/${mirrorList.size}"
        binding.tvPlayerTitle.text = "${entry.name} (${index + 1}/${mirrorList.size})"
        showBadge("Đang mở: ${entry.name}")
        val detectedMime = detectMimeType(mirrorUri, null)
        initPlayer(mirrorUri, currentHeaders, forcedMimeType = detectedMime)
    }

    private fun showMirrorPickerDialog() {
        if (mirrorList.isEmpty()) return
        val labels = mirrorList.mapIndexed { idx, m ->
            val prefix = if (idx == currentMirrorIndex) "▶ " else ""
            "$prefix${idx + 1}. ${m.name}"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Chọn nguồn phát (${mirrorList.size} server)")
            .setItems(labels) { _, which ->
                autoFailedMirrorsCount = 0
                playMirrorAt(which)
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun detectMimeType(uri: Uri, intentType: String?): String? {
        val type = intentType?.lowercase(Locale.US).orEmpty()
        val raw = uri.toString().lowercase(Locale.US)
        return when {
            type.contains("mpegurl") || type.contains("hls") -> MimeTypes.APPLICATION_M3U8
            type.contains("dash") -> MimeTypes.APPLICATION_MPD
            type.contains("smoothstreaming") -> MimeTypes.APPLICATION_SS
            raw.contains(".m3u8") || raw.contains("/m3u8") || raw.contains("format=m3u8") || raw.contains("type=m3u8") ->
                MimeTypes.APPLICATION_M3U8
            raw.contains(".mpd") -> MimeTypes.APPLICATION_MPD
            raw.contains(".ism/manifest") -> MimeTypes.APPLICATION_SS
            else -> null
        }
    }

    private var hasRetriedHeaderMode = false

    private fun initPlayer(
        uri: Uri,
        headers: Map<String, String>,
        forcedMimeType: String? = null,
        forceProgressive: Boolean = false,
        useHostReferer: Boolean = false
    ) {
        releasePlayer()

        val okClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        val uaEntry = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
        val ua = uaEntry?.value
            ?: "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        val finalHeaders = LinkedHashMap<String, String>()
        finalHeaders.putAll(headers)
        if (finalHeaders.keys.none { it.equals("Accept", ignoreCase = true) }) {
            finalHeaders["Accept"] = "*/*"
        }
        // Only add same-host Referer/Origin on explicit retry so cross-domain CDNs (e.g. AES keys on another domain) don't 403/404!
        if (useHostReferer && (uri.scheme == "http" || uri.scheme == "https")) {
            val hostBase = "${uri.scheme}://${uri.host}"
            if (finalHeaders.keys.none { it.equals("Referer", ignoreCase = true) }) {
                finalHeaders["Referer"] = "$hostBase/"
            }
            if (finalHeaders.keys.none { it.equals("Origin", ignoreCase = true) }) {
                finalHeaders["Origin"] = hostBase
            }
        }

        val httpFactory = OkHttpDataSource.Factory(okClient).apply {
            setUserAgent(ua)
            if (finalHeaders.isNotEmpty()) {
                setDefaultRequestProperties(finalHeaders)
            }
        }

        val baseDataSourceFactory = DefaultDataSource.Factory(this, httpFactory)
        // Strips fake PNG/JPEG/GIF/BMP/WebP headers disguised on Vietnamese CloudStream HLS .ts segments (fixes error 3001)
        val dataSourceFactory = StripFakeHeaderDataSource.Factory(baseDataSourceFactory)

        val mediaItemBuilder = MediaItem.Builder().setUri(uri)
        if (!forcedMimeType.isNullOrBlank()) {
            mediaItemBuilder.setMimeType(forcedMimeType)
        }
        val mediaItem = mediaItemBuilder.build()

        val mediaSource = when {
            forceProgressive -> {
                val extractors = DefaultExtractorsFactory()
                    .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
                ProgressiveMediaSource.Factory(dataSourceFactory, extractors)
                    .createMediaSource(mediaItem)
            }
            forcedMimeType == MimeTypes.APPLICATION_M3U8 -> {
                val hlsExtractorFactory = DefaultHlsExtractorFactory(
                    DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                        DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS,
                    true
                )
                // Chunkless preparation=false is safer for muxed Vietnamese HLS streams without CODECS tags
                HlsMediaSource.Factory(dataSourceFactory)
                    .setExtractorFactory(hlsExtractorFactory)
                    .setAllowChunklessPreparation(false)
                    .createMediaSource(mediaItem)
            }
            else -> {
                DefaultMediaSourceFactory(dataSourceFactory).createMediaSource(mediaItem)
            }
        }

        // Record resolved stream URL or local file into Watch History
        val scheme = uri.scheme?.lowercase(Locale.US).orEmpty()
        prefs.upsertWatchHistory(
            WatchHistoryItem(
                url = uri.toString(),
                title = videoTitle.ifBlank { uri.lastPathSegment ?: "Video" },
                timestampMs = System.currentTimeMillis(),
                isLocalFile = (scheme == "content" || scheme == "file"),
                headers = headers
            )
        )

        player = ExoPlayer.Builder(this)
            .build()
            .also { exo ->
                binding.playerView.player = exo
                val initialStartPos = if (pendingStartPositionMs > 3000L) pendingStartPositionMs else C.TIME_UNSET
                exo.setMediaSource(mediaSource, initialStartPos)
                exo.prepare()
                exo.playWhenReady = true
                exo.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        binding.progressLoading.visibility =
                            if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE

                        if (playbackState == Player.STATE_READY && pendingStartPositionMs > 3000L) {
                            val dur = exo.duration
                            val target = if (dur > 10_000L) {
                                pendingStartPositionMs.coerceAtMost(dur - 4000L).coerceAtLeast(0L)
                            } else {
                                pendingStartPositionMs
                            }
                            pendingStartPositionMs = 0L
                            if (target > 3000L) {
                                if (abs(exo.currentPosition - target) > 2500L) {
                                    exo.seekTo(target)
                                }
                                ttsEngine.prewarmFrom(subtitleCues, target, subtitleOffsetMs)
                                showBadge(getString(R.string.badge_resumed_from, formatTime(target)))
                            }
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        binding.btnCenterPlayPause.text = if (isPlaying) "⏸" else "▶"
                        if (!isPlaying) ttsEngine.stopCurrent()
                    }

                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        if (videoSize.width > 0 && videoSize.height > 0) {
                            lastVideoAspectRatio =
                                (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height
                            applyDisplaySettings(prefs.getDisplaySettings())
                        }
                    }

                    override fun onTracksChanged(tracks: Tracks) {
                        val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT && it.isSupported }
                        if (textGroups.isNotEmpty()) {
                            hasEmbeddedTextTrack = true
                            val selectedGroup = textGroups.firstOrNull { it.isSelected } ?: textGroups.first()
                            var detectedLabel = ""
                            for (i in 0 until selectedGroup.length) {
                                if (selectedGroup.isTrackSelected(i) || detectedLabel.isBlank()) {
                                    val fmt = selectedGroup.getTrackFormat(i)
                                    val lang = fmt.language?.uppercase(Locale.US)?.takeIf { it.isNotBlank() && it != "UND" }
                                    val lbl = fmt.label?.takeIf { it.isNotBlank() }
                                    detectedLabel = listOfNotNull(lang, lbl).distinct().joinToString(" - ")
                                    if (selectedGroup.isTrackSelected(i)) break
                                }
                            }
                            embeddedTrackLabel = detectedLabel
                            if (subtitleCues.isEmpty()) {
                                subtitleSourceMode = SubtitleSourceMode.EMBEDDED_VIDEO
                                subtitleSourceName = detectedLabel
                            }
                            updateSubtitleStatusUi()
                        } else {
                            hasEmbeddedTextTrack = false
                            embeddedTrackLabel = ""
                            lastEmbeddedCueText = ""
                            if (subtitleCues.isEmpty() && subtitleSourceMode == SubtitleSourceMode.EMBEDDED_VIDEO) {
                                subtitleSourceMode = SubtitleSourceMode.NONE
                                subtitleSourceName = ""
                            }
                            updateSubtitleStatusUi()
                        }
                    }

                    override fun onCues(cueGroup: CueGroup) {
                        val text = cueGroup.cues
                            .mapNotNull { it.text?.toString()?.trim() }
                            .filter { it.isNotEmpty() }
                            .joinToString("\n")
                        lastEmbeddedCueText = text

                        // Case 1: External Sub 1 is loaded -> automatically show embedded track as Sub 2 (Song ngữ) if no manual Sub 2 file!
                        if (subtitleCues.isNotEmpty()) {
                            if (secondarySubtitleCues.isEmpty()) {
                                if (text.isNotBlank()) {
                                    if (!hasEmbeddedTextTrack) {
                                        hasEmbeddedTextTrack = true
                                        updateSubtitleStatusUi()
                                    }
                                    if (prefs.showSubtitleText && prefs.dualSubtitleEnabled) {
                                        binding.tvSecondarySubtitleOverlay.text = text
                                        binding.tvSecondarySubtitleOverlay.visibility = View.VISIBLE
                                    } else {
                                        binding.tvSecondarySubtitleOverlay.visibility = View.GONE
                                    }
                                } else if (!isPreviewingSubStyle) {
                                    binding.tvSecondarySubtitleOverlay.visibility = View.GONE
                                }
                            }
                            return
                        }

                        // Case 2: No external Sub 1 -> embedded track is the primary subtitle (display + AI reads it)
                        if (text.isNotBlank()) {
                            if (!hasEmbeddedTextTrack || subtitleSourceMode == SubtitleSourceMode.NONE) {
                                hasEmbeddedTextTrack = true
                                subtitleSourceMode = SubtitleSourceMode.EMBEDDED_VIDEO
                                updateSubtitleStatusUi()
                            }
                            if (prefs.showSubtitleText) {
                                binding.tvSubtitleOverlay.text = text
                                binding.tvSubtitleOverlay.visibility = View.VISIBLE
                            } else {
                                binding.tvSubtitleOverlay.visibility = View.GONE
                            }
                            if (exo.isPlaying) {
                                ttsEngine.speakEmbeddedText(text)
                            }
                        } else if (!isPreviewingSubStyle) {
                            binding.tvSubtitleOverlay.visibility = View.GONE
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        val isParsingError = error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ||
                            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
                            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED

                        // Many CloudStream HLS links omit .m3u8 extension or return text/plain -> retry forcing HLS!
                        if (isParsingError && !hasRetriedAsHls && forcedMimeType != MimeTypes.APPLICATION_M3U8) {
                            hasRetriedAsHls = true
                            showBadge("Đang thử lại ở chế độ HLS (.m3u8)...")
                            currentUri?.let { retryUri ->
                                initPlayer(retryUri, currentHeaders, forcedMimeType = MimeTypes.APPLICATION_M3U8)
                            }
                            return
                        }

                        // If HTTP 403/404 occurred, retry once flipping host Referer mode
                        if (error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS && !hasRetriedHeaderMode) {
                            val httpCode = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                            if (httpCode == 403 || httpCode == 404) {
                                hasRetriedHeaderMode = true
                                val nextUseHostRef = !useHostReferer
                                val nextHeaders = if (nextUseHostRef) currentHeaders else emptyMap()
                                showBadge("Thử lại chế độ header khác (HTTP $httpCode)...")
                                initPlayer(
                                    uri = uri,
                                    headers = nextHeaders,
                                    forcedMimeType = forcedMimeType,
                                    forceProgressive = forceProgressive,
                                    useHostReferer = nextUseHostRef
                                )
                                return
                            }
                        }

                        // Auto-failover to next CloudStream mirror if available
                        if (mirrorList.size > 1 && autoFailedMirrorsCount < mirrorList.size - 1) {
                            autoFailedMirrorsCount++
                            val nextIdx = (currentMirrorIndex + 1) % mirrorList.size
                            showBadge("Server ${currentMirrorIndex + 1} lỗi -> chuyển Server ${nextIdx + 1}...")
                            playMirrorAt(nextIdx)
                            return
                        }

                        showPlaybackErrorDialog(error, uri, finalHeaders, ua)
                    }
                })
            }

        handler.removeCallbacks(syncRunnable)
        handler.post(syncRunnable)
    }

    private fun showPlaybackErrorDialog(
        error: PlaybackException,
        uri: Uri,
        headers: Map<String, String>,
        userAgent: String
    ) {
        val codeName = error.errorCodeName
        val causeName = error.cause?.javaClass?.simpleName.orEmpty()
        val causeMsg = error.cause?.message.orEmpty()
        val failedSubUrl = (error.cause as? HttpDataSource.InvalidResponseCodeException)?.dataSpec?.uri?.toString()
        val targetProbeUrl = failedSubUrl ?: uri.toString()

        val isInternalHost = isInternalRelayHost(uri) ||
            causeMsg.contains(".internal", ignoreCase = true) ||
            causeMsg.contains(".local", ignoreCase = true) ||
            (failedSubUrl?.contains(".internal", ignoreCase = true) == true) ||
            (failedSubUrl?.contains(".local", ignoreCase = true) == true)

        var latestLogText = buildString {
            if (isInternalHost) {
                append("⚠ Đây là link nội bộ riêng của CloudStream (")
                append(uri.host ?: "relay.internal")
                append(").\n")
                append("Mọi trình phát ngoài (SubDub, VLC, MX, Just Player...) đều không thể giải mã domain ảo '.internal' / '.local' này.\n\n")
                append("→ Cách khắc phục: Chọn Server khác (HLS/m3u8/mp4 thật) trong CloudStream, hoặc xem riêng nguồn này bằng trình phát mặc định của CloudStream.\n\n")
            }
            append("Mã lỗi: $codeName (${error.errorCode})\n")
            if (causeName.isNotBlank() || causeMsg.isNotBlank()) {
                append("Chi tiết: $causeName: $causeMsg\n")
            }
            append("URL: ${uri.toString().take(180)}\n")
            if (!failedSubUrl.isNullOrBlank() && failedSubUrl != uri.toString()) {
                append("Link con lỗi: ${failedSubUrl.take(180)}\n")
            }
            if (!isInternalHost && targetProbeUrl.startsWith("http")) {
                append("Đang kiểm tra phản hồi server...")
            }
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(if (isInternalHost) "Nguồn nội bộ CloudStream" else "Không phát được video")
            .setMessage(latestLogText)
            .setNeutralButton("Copy lỗi") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("SubDub Error", latestLogText))
                showBadge("Đã copy log lỗi!")
            }
            .setNegativeButton("Đóng", null)

        if (mirrorList.size > 1) {
            builder.setPositiveButton("Đổi Server") { _, _ ->
                showMirrorPickerDialog()
            }
        } else if (!isInternalHost) {
            builder.setPositiveButton("Thử HLS") { _, _ ->
                initPlayer(uri, currentHeaders, forcedMimeType = MimeTypes.APPLICATION_M3U8)
            }
        }

        val dialog = builder.create()
        dialog.show()

        if (!isInternalHost && targetProbeUrl.startsWith("http")) {
            lifecycleScope.launch {
                val probe = probeStreamUrl(targetProbeUrl, headers, userAgent)
                latestLogText = buildString {
                    append("Mã lỗi: $codeName (${error.errorCode})\n")
                    if (causeName.isNotBlank() || causeMsg.isNotBlank()) {
                        append("Chi tiết: $causeName: $causeMsg\n")
                    }
                    append("URL: ${uri.toString().take(180)}\n")
                    if (!failedSubUrl.isNullOrBlank() && failedSubUrl != uri.toString()) {
                        append("Link con lỗi: ${failedSubUrl.take(180)}\n")
                    }
                    append("\n")
                    append(probe)
                }
                if (dialog.isShowing) {
                    dialog.setMessage(latestLogText)
                }
            }
        }
    }

    private suspend fun probeStreamUrl(
        url: String,
        headers: Map<String, String>,
        userAgent: String
    ): String = withContext(Dispatchers.IO) {
        runCatching {
            val client = OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
            val reqBuilder = Request.Builder().url(url).header("User-Agent", userAgent)
            headers.forEach { (k, v) ->
                if (!k.equals("User-Agent", ignoreCase = true)) {
                    reqBuilder.header(k, v)
                }
            }
            client.newCall(reqBuilder.build()).execute().use { resp ->
                val ct = resp.header("Content-Type") ?: "unknown"
                val preview = resp.body?.source()?.let { src ->
                    src.request(220)
                    src.buffer.clone().readUtf8(src.buffer.size.coerceAtMost(220))
                }.orEmpty().replace("\n", " ").trim()
                "HTTP: ${resp.code} | Content-Type: $ct\nNội dung đầu: ${preview.take(200)}"
            }
        }.getOrElse { e ->
            "Probe lỗi: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    private enum class GestureMode { NONE, BRIGHTNESS, VOLUME, SEEK }

    private var gestureMode = GestureMode.NONE
    private var gestureStartBrightness = 0.5f
    private var gestureStartVolume = 0f
    private var gestureMaxVolume = 15
    private var gestureStartPosMs = 0L
    private var gestureTargetPosMs = 0L
    private var gestureStartX = 0f
    private var gestureStartY = 0f
    private var gestureEdgeIgnored = false

    private val hideGestureHudRunnable = Runnable {
        binding.tvGestureHud.visibility = View.GONE
    }

    private fun showGestureHud(text: String, autoHideMs: Long = 0L) {
        binding.tvGestureHud.text = text
        binding.tvGestureHud.visibility = View.VISIBLE
        handler.removeCallbacks(hideGestureHudRunnable)
        if (autoHideMs > 0L) {
            handler.postDelayed(hideGestureHudRunnable, autoHideMs)
        }
    }

    private fun setupTouchGestures() {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val density = resources.displayMetrics.density
        val edgeMarginPx = 36f * density
        val touchSlopPx = 14f * density

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                toggleControls()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val width = binding.rootFrame.width.coerceAtLeast(1)
                if (e.x < width / 2f) {
                    seekBy(-10_000L)
                    showGestureHud("⏪ -10s", 750L)
                } else {
                    seekBy(10_000L)
                    showGestureHud("⏩ +10s", 750L)
                }
                return true
            }
        })

        binding.rootFrame.setOnTouchListener { view, event ->
            detector.onTouchEvent(event)

            val width = view.width.coerceAtLeast(1).toFloat()
            val height = view.height.coerceAtLeast(1).toFloat()

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    gestureMode = GestureMode.NONE
                    gestureStartX = event.x
                    gestureStartY = event.y
                    // Ignore touches near top/bottom edges so Android system gestures work normally
                    gestureEdgeIgnored = event.y < edgeMarginPx || event.y > (height - edgeMarginPx)

                    val lpBrightness = window.attributes.screenBrightness
                    gestureStartBrightness = if (lpBrightness in 0.01f..1.0f) lpBrightness else 0.5f

                    gestureMaxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    gestureStartVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat()

                    gestureStartPosMs = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
                    gestureTargetPosMs = gestureStartPosMs
                }

                MotionEvent.ACTION_MOVE -> {
                    if (gestureEdgeIgnored) return@setOnTouchListener true
                    val dx = event.x - gestureStartX
                    val dy = event.y - gestureStartY

                    if (gestureMode == GestureMode.NONE) {
                        if (abs(dx) > touchSlopPx || abs(dy) > touchSlopPx) {
                            gestureMode = if (abs(dx) > abs(dy) * 1.2f) {
                                GestureMode.SEEK
                            } else if (gestureStartX < width / 2f) {
                                GestureMode.BRIGHTNESS
                            } else {
                                GestureMode.VOLUME
                            }
                        }
                    }

                    when (gestureMode) {
                        GestureMode.BRIGHTNESS -> {
                            val delta = -dy / (height * 0.65f)
                            val newBright = (gestureStartBrightness + delta).coerceIn(0.02f, 1.0f)
                            val lp = window.attributes
                            lp.screenBrightness = newBright
                            window.attributes = lp
                            val pct = (newBright * 100f).roundToInt()
                            showGestureHud(getString(R.string.hud_brightness, pct))
                        }

                        GestureMode.VOLUME -> {
                            val deltaSteps = (-dy / (height * 0.65f)) * gestureMaxVolume
                            val targetVol = (gestureStartVolume + deltaSteps)
                                .roundToInt()
                                .coerceIn(0, gestureMaxVolume)
                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                            val pct = ((targetVol.toFloat() / gestureMaxVolume) * 100f).roundToInt()
                            showGestureHud(getString(R.string.hud_volume, pct))
                        }

                        GestureMode.SEEK -> {
                            val dur = player?.duration?.coerceAtLeast(0L) ?: 0L
                            if (dur > 0L) {
                                // Full screen width swipe = ~90 seconds seek
                                val deltaMs = ((dx / width) * 90_000f).toLong()
                                gestureTargetPosMs = (gestureStartPosMs + deltaMs).coerceIn(0L, dur)
                                val actualDeltaSec = (gestureTargetPosMs - gestureStartPosMs) / 1000L
                                val arrow = if (actualDeltaSec >= 0) "⏩" else "⏪"
                                val sign = if (actualDeltaSec >= 0) "+" else ""
                                showGestureHud(
                                    "$arrow $sign${actualDeltaSec}s\n${formatTime(gestureTargetPosMs)} / ${formatTime(dur)}"
                                )
                            }
                        }

                        GestureMode.NONE -> Unit
                    }
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (gestureMode == GestureMode.SEEK) {
                        val dur = player?.duration?.coerceAtLeast(0L) ?: 0L
                        if (dur > 0L && abs(gestureTargetPosMs - gestureStartPosMs) >= 1000L) {
                            player?.seekTo(gestureTargetPosMs)
                            ttsEngine.reset()
                            ttsEngine.prewarmFrom(subtitleCues, gestureTargetPosMs, subtitleOffsetMs)
                        }
                    }
                    if (gestureMode != GestureMode.NONE) {
                        handler.removeCallbacks(hideGestureHudRunnable)
                        handler.postDelayed(hideGestureHudRunnable, 650L)
                    }
                    gestureMode = GestureMode.NONE
                }
            }
            true
        }
    }

    private fun setupControls() {
        updateAiButtonLabel()
        updateOffsetLabel()
        updateSubtitleStatusUi()
        setupTouchGestures()

        binding.btnBack.setOnClickListener { finish() }

        val togglePlayPause = {
            player?.let {
                if (it.isPlaying) it.pause() else it.play()
            }
            resetHideTimer()
        }

        binding.btnCenterPlayPause.setOnClickListener { togglePlayPause() }
        binding.btnCenterRewind.setOnClickListener {
            seekBy(-10_000L)
            resetHideTimer()
        }
        binding.btnCenterForward.setOnClickListener {
            seekBy(10_000L)
            resetHideTimer()
        }

        binding.btnSwitchServer.setOnClickListener {
            handler.removeCallbacks(hideOverlayRunnable)
            showMirrorPickerDialog()
        }

        binding.btnToggleAiDub.setOnClickListener {
            prefs.aiDubEnabled = !prefs.aiDubEnabled
            if (!prefs.aiDubEnabled) {
                ttsEngine.stopCurrent()
            } else {
                ttsEngine.reloadVoice()
                ttsEngine.prewarmFrom(subtitleCues, player?.currentPosition ?: 0L, subtitleOffsetMs)
            }
            updateAiButtonLabel()
            showBadge(getString(if (prefs.aiDubEnabled) R.string.badge_ai_on else R.string.badge_ai_off))
            resetHideTimer()
        }

        binding.btnSearchSub.setOnClickListener {
            handler.removeCallbacks(hideOverlayRunnable)
            SubtitleSearchDialog(
                context = this,
                scope = lifecycleScope,
                prefs = prefs,
                repository = subRepo,
                initialParsed = parsedQuery,
                searchState = subtitleSearchState,
                defaultLoadAsSecondary = false,
                onSubtitleLoaded = { rawText, label, isSecondary ->
                    if (isSecondary) {
                        applySecondarySubtitles(rawText = rawText, label = label)
                    } else {
                        applyParsedSubtitles(
                            rawText = rawText,
                            label = label,
                            sourceMode = SubtitleSourceMode.EXTERNAL_SEARCH
                        )
                    }
                },
                onRequestTranslate = { translateCurrentSubtitleWithGemini() }
            ).show()
        }

        binding.btnPickSrt.setOnClickListener {
            handler.removeCallbacks(hideOverlayRunnable)
            if (subtitleCues.isEmpty() && secondarySubtitleCues.isEmpty()) {
                pickSrtLauncher.launch(arrayOf("*/*"))
            } else {
                showSrtActionMenu()
            }
        }

        binding.btnSubMinus.setOnClickListener {
            subtitleOffsetMs -= 500L
            lastDisplayedCueIndex = -1
            lastDisplayedSecondaryCueIndex = -1
            ttsEngine.reset()
            updateOffsetLabel()
            resetHideTimer()
        }

        binding.btnSubPlus.setOnClickListener {
            subtitleOffsetMs += 500L
            lastDisplayedCueIndex = -1
            lastDisplayedSecondaryCueIndex = -1
            ttsEngine.reset()
            updateOffsetLabel()
            resetHideTimer()
        }

        binding.btnSubStyle.setOnClickListener {
            handler.removeCallbacks(hideOverlayRunnable)
            hideControls()
            isPreviewingSubStyle = true
            applySubtitleStyle(previewMode = true)
            SubtitleStyleDialog(
                context = this,
                prefs = prefs,
                onStyleChanged = {
                    applySubtitleStyle(previewMode = true)
                    updateSubtitleStatusUi()
                },
                onClosed = {
                    isPreviewingSubStyle = false
                    if (binding.tvSubtitleOverlay.text == getString(R.string.sub_preview_primary)) {
                        binding.tvSubtitleOverlay.visibility = View.GONE
                    }
                    if (binding.tvSecondarySubtitleOverlay.text == getString(R.string.sub_preview_secondary)) {
                        binding.tvSecondarySubtitleOverlay.visibility = View.GONE
                    }
                    lastDisplayedCueIndex = -1
                    lastDisplayedSecondaryCueIndex = -1
                    applySubtitleStyle(previewMode = false)
                    updateSubtitleStatusUi()
                    updatePlaybackAndSubSync()
                }
            ).show()
        }

        binding.btnDisplayFix.setOnClickListener {
            handler.removeCallbacks(hideOverlayRunnable)
            DisplayAdjustDialog(this, prefs) { newSettings ->
                applyDisplaySettings(newSettings)
            }.show()
        }

        binding.btnPlayerSettings.setOnClickListener {
            handler.removeCallbacks(hideOverlayRunnable)
            SettingsDialog(this, prefs) {
                ttsEngine.reloadVoice()
                ttsEngine.prewarmFrom(subtitleCues, player?.currentPosition ?: 0L, subtitleOffsetMs)
                applySubtitleStyle(previewMode = false)
                updateAiButtonLabel()
                showBadge(getString(R.string.badge_saved_voice))
            }.show()
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = player?.duration ?: 0L
                    if (dur > 0) {
                        val pos = (dur * progress) / 1000L
                        binding.tvCurrentTime.text = formatTime(pos)
                    }
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                isSeeking = true
                handler.removeCallbacks(hideOverlayRunnable)
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                isSeeking = false
                val dur = player?.duration ?: 0L
                val progress = sb?.progress ?: 0
                if (dur > 0) {
                    val targetPos = (dur * progress) / 1000L
                    player?.seekTo(targetPos)
                    ttsEngine.reset()
                    ttsEngine.prewarmFrom(subtitleCues, targetPos, subtitleOffsetMs)
                }
                resetHideTimer()
            }
        })
    }

    /**
     * Core TV horizontal stretch / skew / right-edge offset fix.
     * Uses padding on parent container (overscan) + TextureView hardware transforms.
     */
    private fun applyDisplaySettings(s: DisplaySettings) {
        binding.videoBoundsContainer.setPadding(
            s.padLeftPx,
            s.padTopPx,
            s.padRightPx,
            s.padBottomPx
        )

        val contentFrame = binding.playerView.findViewById<AspectRatioFrameLayout>(
            androidx.media3.ui.R.id.exo_content_frame
        )

        when (s.scaleMode) {
            DisplaySettings.MODE_STRETCH_16_9 -> {
                binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
                contentFrame?.setAspectRatio(16f / 9f)
            }
            DisplaySettings.MODE_STRETCH_21_9 -> {
                binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
                contentFrame?.setAspectRatio(21f / 9f)
            }
            DisplaySettings.MODE_STRETCH_4_3 -> {
                binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
                contentFrame?.setAspectRatio(4f / 3f)
            }
            DisplaySettings.MODE_FILL -> {
                binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FILL
                contentFrame?.setAspectRatio(lastVideoAspectRatio)
            }
            DisplaySettings.MODE_ZOOM -> {
                binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                contentFrame?.setAspectRatio(lastVideoAspectRatio)
            }
            else -> {
                // Default ExoPlayer Fit (preserves native aspect ratio cleanly)
                binding.playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                contentFrame?.setAspectRatio(lastVideoAspectRatio)
            }
        }

        binding.playerView.scaleX = s.scaleX
        binding.playerView.scaleY = s.scaleY
        binding.playerView.translationX = s.offsetX.toFloat()
        binding.playerView.translationY = s.offsetY.toFloat()

        // Keep dual subtitle stack inside the corrected visual area
        binding.subtitleStackContainer.translationX = (s.offsetX - s.padRightPx / 2f)
    }

    private fun applySubtitleStyle(previewMode: Boolean = isPreviewingSubStyle) {
        val density = resources.displayMetrics.density
        val primarySp = prefs.subtitleTextSizeSp
        val secondarySp = (primarySp * 0.82f).coerceAtLeast(11f)
        binding.tvSubtitleOverlay.setTextSize(TypedValue.COMPLEX_UNIT_SP, primarySp)
        binding.tvSecondarySubtitleOverlay.setTextSize(TypedValue.COMPLEX_UNIT_SP, secondarySp)

        val stack = binding.subtitleStackContainer
        val lp = stack.layoutParams as? FrameLayout.LayoutParams
        if (lp != null) {
            lp.bottomMargin = (prefs.subtitleBottomMarginDp * density).roundToInt()
            stack.layoutParams = lp
        }

        // Apply primary/secondary vertical ordering (Sub 1 on top vs Sub 2 on top)
        val desiredTop = if (prefs.swapDualSubtitleOrder) binding.tvSecondarySubtitleOverlay else binding.tvSubtitleOverlay
        if (stack.childCount == 2 && stack.getChildAt(0) !== desiredTop) {
            stack.removeView(desiredTop)
            stack.addView(desiredTop, 0)
        }

        if (!prefs.showSubtitleText) {
            binding.tvSubtitleOverlay.visibility = View.GONE
            binding.tvSecondarySubtitleOverlay.visibility = View.GONE
            return
        }

        if (previewMode) {
            if (binding.tvSubtitleOverlay.visibility != View.VISIBLE || binding.tvSubtitleOverlay.text.isNullOrBlank()) {
                binding.tvSubtitleOverlay.text = getString(R.string.sub_preview_primary)
            }
            binding.tvSubtitleOverlay.visibility = View.VISIBLE

            if (prefs.dualSubtitleEnabled) {
                if (binding.tvSecondarySubtitleOverlay.visibility != View.VISIBLE || binding.tvSecondarySubtitleOverlay.text.isNullOrBlank()) {
                    binding.tvSecondarySubtitleOverlay.text = getString(R.string.sub_preview_secondary)
                }
                binding.tvSecondarySubtitleOverlay.visibility = View.VISIBLE
            } else {
                binding.tvSecondarySubtitleOverlay.visibility = View.GONE
            }
            return
        }

        if (lastDisplayedCueIndex >= 0 && lastDisplayedCueIndex < subtitleCues.size) {
            binding.tvSubtitleOverlay.text = subtitleCues[lastDisplayedCueIndex].rawText
            binding.tvSubtitleOverlay.visibility = View.VISIBLE
        }
        if (!prefs.dualSubtitleEnabled) {
            binding.tvSecondarySubtitleOverlay.visibility = View.GONE
        } else if (lastDisplayedSecondaryCueIndex >= 0 && lastDisplayedSecondaryCueIndex < secondarySubtitleCues.size) {
            binding.tvSecondarySubtitleOverlay.text = secondarySubtitleCues[lastDisplayedSecondaryCueIndex].rawText
            binding.tvSecondarySubtitleOverlay.visibility = View.VISIBLE
        } else if (subtitleCues.isNotEmpty() && secondarySubtitleCues.isEmpty() && lastEmbeddedCueText.isNotBlank()) {
            binding.tvSecondarySubtitleOverlay.text = lastEmbeddedCueText
            binding.tvSecondarySubtitleOverlay.visibility = View.VISIBLE
        }
    }

    private fun updatePlaybackAndSubSync() {
        val exo = player ?: return
        val pos = exo.currentPosition.coerceAtLeast(0L)
        val dur = exo.duration.coerceAtLeast(0L)

        if (!isSeeking && dur > 0L) {
            binding.seekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
            binding.tvCurrentTime.text = formatTime(pos)
            binding.tvTotalTime.text = formatTime(dur)
        }

        // Periodically persist watch progress every 5s so "Xem tiếp" never loses position
        val nowElapsed = SystemClock.elapsedRealtime()
        if (pos > 3000L && nowElapsed - lastHistorySaveElapsedMs >= 5000L) {
            lastHistorySaveElapsedMs = nowElapsed
            saveCurrentHistoryProgress()
        }

        // 1) Sync Primary Subtitle (Sub 1 — displayed in white + spoken by AI TTS)
        if (subtitleCues.isNotEmpty()) {
            val activeIdx = SrtParser.findActiveCueIndex(subtitleCues, pos, subtitleOffsetMs)
            if (activeIdx >= 0) {
                val cue = subtitleCues[activeIdx]
                if (prefs.showSubtitleText) {
                    binding.tvSubtitleOverlay.text = cue.rawText
                    binding.tvSubtitleOverlay.visibility = View.VISIBLE
                } else {
                    binding.tvSubtitleOverlay.visibility = View.GONE
                }
                if (exo.isPlaying) {
                    ttsEngine.onCueActive(subtitleCues, activeIdx)
                }
                lastDisplayedCueIndex = activeIdx
            } else if (lastDisplayedCueIndex != -1) {
                if (!isPreviewingSubStyle) {
                    binding.tvSubtitleOverlay.visibility = View.GONE
                }
                lastDisplayedCueIndex = -1
            }
        }

        // 2) Sync Secondary Bilingual Subtitle (Sub 2 — displayed in cinema gold, no TTS overlap)
        if (secondarySubtitleCues.isNotEmpty()) {
            if (!prefs.showSubtitleText || !prefs.dualSubtitleEnabled) {
                if (!isPreviewingSubStyle) {
                    binding.tvSecondarySubtitleOverlay.visibility = View.GONE
                }
                lastDisplayedSecondaryCueIndex = -1
            } else {
                val secIdx = SrtParser.findActiveCueIndex(secondarySubtitleCues, pos, subtitleOffsetMs)
                if (secIdx >= 0) {
                    binding.tvSecondarySubtitleOverlay.text = secondarySubtitleCues[secIdx].rawText
                    binding.tvSecondarySubtitleOverlay.visibility = View.VISIBLE
                    lastDisplayedSecondaryCueIndex = secIdx
                } else if (lastDisplayedSecondaryCueIndex != -1) {
                    if (!isPreviewingSubStyle) {
                        binding.tvSecondarySubtitleOverlay.visibility = View.GONE
                    }
                    lastDisplayedSecondaryCueIndex = -1
                }
            }
        }
    }

    private fun animateVolumeDuck(duck: Boolean) {
        val exo = player ?: return
        val target = if (duck) prefs.duckVolume else 1.0f
        volumeAnimator?.cancel()
        volumeAnimator = ValueAnimator.ofFloat(exo.volume, target).apply {
            duration = 140L
            addUpdateListener { anim ->
                exo.volume = anim.animatedValue as Float
            }
            start()
        }
    }

    private fun autoSearchAndLoadSubtitle(parsed: ParsedMediaQuery) {
        val se = buildString {
            if (parsed.season != null) append(" S${parsed.season}")
            if (parsed.episode != null) append(" E${parsed.episode}")
        }
        showBadge("Đang tự tìm sub cho \"${parsed.title}$se\"...")
        lifecycleScope.launch {
            val searchOutcome = subRepo.searchWithDiagnostics(
                query = parsed.title,
                languages = prefs.preferredSubLanguages,
                season = parsed.season,
                episode = parsed.episode,
                isManualQuery = false
            )
            val results = searchOutcome.results
            subtitleSearchState.query = parsed.title
            subtitleSearchState.seasonText = parsed.season?.toString().orEmpty()
            subtitleSearchState.episodeText = parsed.episode?.toString().orEmpty()
            subtitleSearchState.results = results
            subtitleSearchState.freeResults = searchOutcome.freeResults
            subtitleSearchState.subSourceResults = searchOutcome.subSourceResults
            subtitleSearchState.subDlResults = searchOutcome.subDlResults
            subtitleSearchState.openSubResults = searchOutcome.openSubResults
            subtitleSearchState.sourceSummary = searchOutcome.sourceSummary
            subtitleSearchState.freeStatus = searchOutcome.freeStatus
            subtitleSearchState.subSourceStatus = searchOutcome.subSourceStatus
            subtitleSearchState.subDlStatus = searchOutcome.subDlStatus
            subtitleSearchState.openSubStatus = searchOutcome.openSubStatus

            if (results.isEmpty()) {
                showBadge("Không thấy sub tự động -> bấm [Tìm Sub]")
                return@launch
            }

            // Try up to top 3 candidates automatically in case #1 is RAR or quota-limited
            var lastErr: String? = null
            for (candidate in results.take(3)) {
                val outcome = subRepo.downloadSubtitleOutcome(candidate)
                val text = outcome.text
                if (!text.isNullOrBlank() && SrtParser.parse(text).isNotEmpty()) {
                    applyParsedSubtitles(
                        rawText = text,
                        label = "${candidate.language} - ${candidate.title}",
                        sourceMode = SubtitleSourceMode.EXTERNAL_SEARCH
                    )
                    return@launch
                }
                lastErr = outcome.error
            }
            showBadge("Tải sub tự động lỗi (${lastErr ?: "không rõ"}) -> bấm [Tìm Sub]")
        }
    }

    private fun loadSubtitleResult(result: SubtitleResult) {
        showBadge("Đang tải sub: ${result.language} (${result.source})...")
        lifecycleScope.launch {
            val outcome = subRepo.downloadSubtitleOutcome(result)
            val text = outcome.text
            if (text.isNullOrBlank()) {
                showBadge("Tải phụ đề thất bại: ${outcome.error ?: "không rõ"}")
                return@launch
            }
            applyParsedSubtitles(
                rawText = text,
                label = "${result.language} - ${result.title}",
                sourceMode = SubtitleSourceMode.EXTERNAL_SEARCH
            )
        }
    }

    private fun loadSubtitleFromUri(
        uri: Uri,
        sourceMode: SubtitleSourceMode = SubtitleSourceMode.EXTERNAL_FILE,
        displayLabel: String? = null,
        isSecondary: Boolean = false
    ) {
        val loadingMsg = when {
            isSecondary -> "Đang nạp phụ đề 2 (Song ngữ)..."
            sourceMode == SubtitleSourceMode.ATTACHED_APP -> "Đang nạp phụ đề đính kèm từ app..."
            else -> "Đang nạp file phụ đề..."
        }
        showBadge(loadingMsg)
        lifecycleScope.launch {
            val text = when (uri.scheme?.lowercase(Locale.US)) {
                "http", "https" -> subRepo.downloadFromUrl(uri.toString())
                else -> runCatching {
                    contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                }.getOrNull()
            }
            if (!text.isNullOrBlank()) {
                val finalLabel = displayLabel?.takeIf { it.isNotBlank() }
                    ?: resolveDisplayName(uri)
                    ?: if (isSecondary) "Sub 2 .srt" else if (sourceMode == SubtitleSourceMode.ATTACHED_APP) "Sub đính kèm" else "File .srt"
                if (isSecondary) {
                    applySecondarySubtitles(rawText = text, label = finalLabel)
                } else {
                    applyParsedSubtitles(
                        rawText = text,
                        label = finalLabel,
                        sourceMode = sourceMode
                    )
                }
            } else {
                showBadge("Không đọc được file phụ đề!")
            }
        }
    }

    private fun applySecondarySubtitles(rawText: String, label: String) {
        val parsed = SrtParser.parse(rawText)
        if (parsed.isEmpty()) {
            showBadge("File phụ đề 2 rỗng hoặc sai định dạng!")
            return
        }
        secondarySubtitleCues = parsed
        secondarySubtitleLabel = label
        lastDisplayedSecondaryCueIndex = -1
        prefs.dualSubtitleEnabled = true
        updateSubtitleStatusUi()
        applySubtitleStyle(previewMode = false)
        showBadge("Đã bật Song ngữ • Sub 2: $label (${parsed.size} câu)")
        updatePlaybackAndSubSync()
    }

    private fun applyParsedSubtitles(
        rawText: String,
        label: String,
        sourceMode: SubtitleSourceMode = SubtitleSourceMode.EXTERNAL_SEARCH,
        persistToHistory: Boolean = true
    ) {
        val parsed = SrtParser.parse(rawText)
        if (parsed.isEmpty()) {
            showBadge("File phụ đề rỗng hoặc sai định dạng!")
            return
        }
        subtitleCues = parsed
        subtitleSourceMode = sourceMode
        subtitleSourceName = label
        lastDisplayedCueIndex = -1
        ttsEngine.reloadVoice()
        updateSubtitleStatusUi()

        if (persistToHistory) {
            val urlStr = currentUri?.toString().orEmpty()
            if (urlStr.isNotBlank()) {
                val cachePath = runCatching {
                    val dir = java.io.File(filesDir, "sub_history").apply { mkdirs() }
                    val fileName = "${urlStr.hashCode().toUInt().toString(16)}.srt"
                    val out = java.io.File(dir, fileName)
                    out.writeText(rawText, Charsets.UTF_8)
                    out.absolutePath
                }.getOrDefault("")
                prefs.updateHistorySubtitle(
                    url = urlStr,
                    subtitleLabel = label,
                    subtitleCacheFile = cachePath,
                    subtitleQuery = subtitleSearchState.query,
                    subtitleSeason = subtitleSearchState.seasonText,
                    subtitleEpisode = subtitleSearchState.episodeText,
                    subtitleOffsetMs = subtitleOffsetMs
                )
            }
        }

        val aiNote = if (prefs.aiDubEnabled) "" else " • AI Đọc đang TẮT"
        showBadge("Đã nạp ${parsed.size} câu sub ($label)$aiNote")
        ttsEngine.prewarmFrom(subtitleCues, player?.currentPosition ?: 0L, subtitleOffsetMs)
        updatePlaybackAndSubSync()
    }

    private fun showSrtActionMenu() {
        val primarySummary = when (subtitleSourceMode) {
            SubtitleSourceMode.ATTACHED_APP -> "Sub 1 (Đính kèm app): ${subtitleSourceName.ifBlank { "Đính kèm" }}"
            SubtitleSourceMode.EXTERNAL_FILE -> "Sub 1 (.srt): ${subtitleSourceName.ifBlank { "File .srt" }}"
            SubtitleSourceMode.EXTERNAL_SEARCH -> "Sub 1 (Tìm Sub): ${subtitleSourceName.ifBlank { "Online" }}"
            SubtitleSourceMode.EXTERNAL_CACHED -> "Sub 1 (Lịch sử): ${subtitleSourceName.ifBlank { "Đã lưu" }}"
            SubtitleSourceMode.EMBEDDED_VIDEO -> "Sub 1 (Trong video)"
            SubtitleSourceMode.NONE -> "Sub 1: Chưa có"
        }
        val secondarySummary = when {
            secondarySubtitleCues.isNotEmpty() -> "\nSub 2 (Song ngữ): $secondarySubtitleLabel"
            subtitleCues.isNotEmpty() && hasEmbeddedTextTrack && prefs.dualSubtitleEnabled ->
                "\nSub 2 (Tự động từ video): ${embeddedTrackLabel.ifBlank { "Đính kèm" }}"
            else -> ""
        }

        val actions = mutableListOf<Pair<String, () -> Unit>>()
        actions.add("Chọn file .srt cho Sub 1 (Chính • AI đọc)..." to {
            pickSrtLauncher.launch(arrayOf("*/*"))
        })
        actions.add("Chọn file .srt cho Sub 2 (Song ngữ)..." to {
            pickSecondarySrtLauncher.launch(arrayOf("*/*"))
        })
        actions.add("Tìm Sub 2 (Song ngữ) online..." to {
            SubtitleSearchDialog(
                context = this,
                scope = lifecycleScope,
                prefs = prefs,
                repository = subRepo,
                initialParsed = parsedQuery,
                searchState = subtitleSearchState,
                defaultLoadAsSecondary = true,
                onSubtitleLoaded = { rawText, label, isSecondary ->
                    if (isSecondary) {
                        applySecondarySubtitles(rawText, label)
                    } else {
                        applyParsedSubtitles(rawText, label, SubtitleSourceMode.EXTERNAL_SEARCH)
                    }
                },
                onRequestTranslate = { translateCurrentSubtitleWithGemini() }
            ).show()
        })
        if (secondarySubtitleCues.isNotEmpty()) {
            actions.add("Gỡ Sub 2 (tắt sub song ngữ ngoài)" to {
                secondarySubtitleCues = emptyList()
                secondarySubtitleLabel = ""
                lastDisplayedSecondaryCueIndex = -1
                binding.tvSecondarySubtitleOverlay.visibility = View.GONE
                updateSubtitleStatusUi()
                showBadge("Đã gỡ Sub 2")
            })
        }
        if (subtitleCues.isNotEmpty()) {
            val clearLabel = if (hasEmbeddedTextTrack) {
                "Gỡ Sub 1 ngoài (về sub đính kèm)"
            } else {
                "Gỡ Sub 1 đang dùng"
            }
            actions.add(clearLabel to {
                subtitleCues = emptyList()
                lastDisplayedCueIndex = -1
                ttsEngine.reset()
                binding.tvSubtitleOverlay.visibility = View.GONE
                if (hasEmbeddedTextTrack) {
                    subtitleSourceMode = SubtitleSourceMode.EMBEDDED_VIDEO
                    subtitleSourceName = embeddedTrackLabel
                    showBadge("Đã chuyển về sub đính kèm trong video")
                } else {
                    subtitleSourceMode = SubtitleSourceMode.NONE
                    subtitleSourceName = ""
                    showBadge("Đã gỡ Sub 1")
                }
                updateSubtitleStatusUi()
            })
        }

        AlertDialog.Builder(this)
            .setTitle("$primarySummary$secondarySummary")
            .setItems(actions.map { it.first }.toTypedArray()) { _, which ->
                actions.getOrNull(which)?.second?.invoke()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun resolveDisplayName(uri: Uri): String? {
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    }

    private fun translateCurrentSubtitleWithGemini() {
        if (subtitleCues.isEmpty()) {
            showBadge("Chưa có phụ đề để dịch!")
            return
        }
        if (prefs.geminiApiKey.isBlank()) {
            showBadge("Vào [Cài đặt] dán Gemini API key để dịch EN → VI")
            return
        }
        // Automatically preserve the original (e.g. EN) subtitle as Sub 2 for instant synced Bilingual (Song ngữ)!
        val originalSnapshot = subtitleCues.toList()
        if (secondarySubtitleCues.isEmpty()) {
            secondarySubtitleCues = originalSnapshot
            secondarySubtitleLabel = "Gốc (${subtitleSourceName.ifBlank { "EN" }})"
            prefs.dualSubtitleEnabled = true
            updateSubtitleStatusUi()
        }
        showBadge("Đang dịch sang VI bằng Gemini (giữ bản gốc làm Song ngữ)...")
        lifecycleScope.launch {
            val mutable = originalSnapshot.toMutableList()
            val ok = geminiTranslator.translateBatch(originalSnapshot) { batch ->
                batch.forEach { updated ->
                    val pos = mutable.indexOfFirst { it.index == updated.index }
                    if (pos >= 0) mutable[pos] = updated
                }
                subtitleCues = mutable.toList()
                ttsEngine.reset()
            }
            showBadge(if (ok) "Đã dịch xong VI + giữ bản gốc Song ngữ!" else "Dịch thất bại (kiểm tra API key)")
        }
    }

    private fun extractTitle(intent: Intent, uri: Uri): String {
        val candidates = listOf(
            intent.getStringExtra("title"),
            intent.getStringExtra("name"),
            intent.getStringExtra(Intent.EXTRA_TITLE),
            intent.getStringExtra("extra_title"),
            intent.getStringExtra("video_title")
        )
        return candidates.firstOrNull { !it.isNullOrBlank() }
            ?: uri.lastPathSegment
            ?: ""
    }

    @Suppress("DEPRECATION")
    private fun extractSubtitleInfo(intent: Intent): Pair<Uri, String?>? {
        // Common external player extras used by Stremio, Nuvio, MX Player, VLC
        val subNames = intent.getStringArrayExtra("subs.name")
        val firstSubName = subNames?.firstOrNull()?.takeIf { it.isNotBlank() }

        for (strKey in listOf("subtitles_location", "subtitle", "sub")) {
            intent.getStringExtra(strKey)?.takeIf { it.isNotBlank() }?.let {
                return Uri.parse(it) to firstSubName
            }
        }

        for (arrKey in listOf("subs.enable", "subs")) {
            val subsArray = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayExtra(arrKey, Uri::class.java)
            } else {
                intent.getParcelableArrayExtra(arrKey)?.mapNotNull { it as? Parcelable }?.toTypedArray()
            }
            subsArray?.firstOrNull()?.let { p ->
                if (p is Uri) return p to firstSubName
            }
            val uriList = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(arrKey, Uri::class.java)
            } else {
                intent.getParcelableArrayListExtra<Uri>(arrKey)
            }
            uriList?.firstOrNull()?.let { u ->
                return u to firstSubName
            }
            intent.getStringArrayExtra(arrKey)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { s ->
                return Uri.parse(s) to firstSubName
            }
        }
        return null
    }

    private fun extractHeaders(intent: Intent): Map<String, String> {
        val map = mutableMapOf<String, String>()
        // MX Player / CloudStream style string array: ["Key1", "Val1", "Key2", "Val2"]
        intent.getStringArrayExtra("headers")?.let { arr ->
            var i = 0
            while (i + 1 < arr.size) {
                map[arr[i]] = arr[i + 1]
                i += 2
            }
        }
        // Bundle style (standard Android & some CloudStream/Nuvio forks)
        intent.getBundleExtra("android.media.intent.extra.HTTP_HEADERS")?.let { b ->
            for (key in b.keySet()) {
                b.getString(key)?.let { map[key] = it }
            }
        }
        intent.getBundleExtra("headers")?.let { b ->
            for (key in b.keySet()) {
                b.getString(key)?.let { map[key] = it }
            }
        }
        // Common single-key extras
        intent.getStringExtra("referer")?.takeIf { it.isNotBlank() }?.let { map.putIfAbsent("Referer", it) }
        intent.getStringExtra("origin")?.takeIf { it.isNotBlank() }?.let { map.putIfAbsent("Origin", it) }
        intent.getStringExtra("user_agent")?.takeIf { it.isNotBlank() }?.let { map.putIfAbsent("User-Agent", it) }
        return map
    }

    private fun seekBy(deltaMs: Long) {
        val exo = player ?: return
        val target = (exo.currentPosition + deltaMs).coerceIn(0L, exo.duration.coerceAtLeast(0L))
        exo.seekTo(target)
        ttsEngine.reset()
        ttsEngine.prewarmFrom(subtitleCues, target, subtitleOffsetMs)
        showBadge(if (deltaMs > 0) "+${deltaMs / 1000}s" else "${deltaMs / 1000}s")
    }

    private fun toggleControls() {
        if (binding.controlsOverlay.visibility == View.VISIBLE) {
            hideControls()
        } else {
            showControls()
        }
    }

    private fun showControls() {
        binding.controlsOverlay.visibility = View.VISIBLE
        binding.btnCenterPlayPause.requestFocus()
        resetHideTimer()
    }

    private fun hideControls() {
        binding.controlsOverlay.visibility = View.GONE
    }

    private fun resetHideTimer() {
        handler.removeCallbacks(hideOverlayRunnable)
        handler.postDelayed(hideOverlayRunnable, 5500L)
    }

    private fun updateAiButtonLabel() {
        binding.btnToggleAiDub.text = getString(
            if (prefs.aiDubEnabled) R.string.btn_ai_on else R.string.btn_ai_off
        )
    }

    private fun updateOffsetLabel() {
        val sec = subtitleOffsetMs / 1000.0
        binding.tvSubOffsetInfo.text = getString(R.string.sub_offset_fmt, sec)
    }

    private fun updateSubtitleStatusUi() {
        val colorNone = ContextCompat.getColor(this, R.color.text_secondary)
        val colorEmbedded = ContextCompat.getColor(this, R.color.success)
        val colorExternal = ContextCompat.getColor(this, R.color.accent)
        val colorDual = ContextCompat.getColor(this, R.color.accent_warm)

        val hasManualSub2 = secondarySubtitleCues.isNotEmpty()
        val hasAutoEmbeddedSub2 = subtitleCues.isNotEmpty() && hasEmbeddedTextTrack && secondarySubtitleCues.isEmpty()
        val isDualActive = prefs.dualSubtitleEnabled && (hasManualSub2 || hasAutoEmbeddedSub2)

        if (isDualActive) {
            binding.btnPickSrt.text = getString(R.string.srt_dual)
            binding.btnPickSrt.setTextColor(colorDual)
            val p1 = subtitleSourceName.ifBlank { "Sub 1" }
            val p2 = if (hasManualSub2) {
                secondarySubtitleLabel.ifBlank { "Sub 2" }
            } else {
                embeddedTrackLabel.ifBlank { getString(R.string.sub_in_video) }
            }
            binding.tvSubStatusInfo.text = getString(R.string.sub_status_dual, p1, p2)
            binding.tvSubStatusInfo.setTextColor(colorDual)
            return
        }

        when (subtitleSourceMode) {
            SubtitleSourceMode.NONE -> {
                binding.btnPickSrt.text = getString(R.string.srt_none)
                binding.btnPickSrt.setTextColor(colorNone)
                binding.tvSubStatusInfo.text = getString(R.string.sub_status_none)
                binding.tvSubStatusInfo.setTextColor(colorNone)
            }
            SubtitleSourceMode.EMBEDDED_VIDEO -> {
                binding.btnPickSrt.text = getString(R.string.srt_embedded)
                binding.btnPickSrt.setTextColor(colorEmbedded)
                val detail = subtitleSourceName.ifBlank { getString(R.string.sub_in_video) }
                binding.tvSubStatusInfo.text = getString(R.string.sub_status_embedded, detail)
                binding.tvSubStatusInfo.setTextColor(colorEmbedded)
            }
            SubtitleSourceMode.ATTACHED_APP -> {
                binding.btnPickSrt.text = getString(R.string.srt_embedded)
                binding.btnPickSrt.setTextColor(colorEmbedded)
                val detail = subtitleSourceName.ifBlank { getString(R.string.sub_from_app) }
                binding.tvSubStatusInfo.text = getString(R.string.sub_status_embedded, detail)
                binding.tvSubStatusInfo.setTextColor(colorEmbedded)
            }
            SubtitleSourceMode.EXTERNAL_FILE,
            SubtitleSourceMode.EXTERNAL_SEARCH,
            SubtitleSourceMode.EXTERNAL_CACHED -> {
                binding.btnPickSrt.text = getString(R.string.srt_external)
                binding.btnPickSrt.setTextColor(colorExternal)
                val detail = subtitleSourceName.ifBlank { ".srt" }
                binding.tvSubStatusInfo.text = getString(R.string.sub_status_external, detail)
                binding.tvSubStatusInfo.setTextColor(colorExternal)
            }
        }
    }

    private fun showBadge(text: String) {
        binding.tvStatusBadge.text = text
        binding.tvStatusBadge.visibility = View.VISIBLE
        handler.removeCallbacks(hideBadgeRunnable)
        handler.postDelayed(hideBadgeRunnable, 3500L)
    }

    private val hideBadgeRunnable = Runnable {
        binding.tvStatusBadge.visibility = View.GONE
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val overlayVisible = binding.controlsOverlay.visibility == View.VISIBLE
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (!overlayVisible) {
                        showControls()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (!overlayVisible) {
                        seekBy(-10_000L)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (!overlayVisible) {
                        seekBy(10_000L)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU -> {
                    if (!overlayVisible) {
                        showControls()
                        return true
                    }
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    player?.let { if (it.isPlaying) it.pause() else it.play() }
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    seekBy(10_000L)
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    seekBy(-10_000L)
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    if (overlayVisible) {
                        hideControls()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }

    private fun saveCurrentHistoryProgress() {
        val url = currentUri?.toString()?.takeIf { it.isNotBlank() } ?: return
        val exo = player ?: return
        val pos = exo.currentPosition
        val dur = exo.duration.coerceAtLeast(0L)
        if (pos > 3000L || subtitleOffsetMs != 0L) {
            prefs.updateHistoryProgress(url, pos, dur, subtitleOffsetMs = subtitleOffsetMs)
        }
    }

    private fun releasePlayer() {
        saveCurrentHistoryProgress()
        handler.removeCallbacks(syncRunnable)
        volumeAnimator?.cancel()
        player?.release()
        player = null
    }

    override fun finish() {
        saveCurrentHistoryProgress()
        if (returnResultRequested) {
            val exo = player
            val pos = exo?.currentPosition?.coerceAtLeast(0L) ?: 0L
            val dur = exo?.duration?.coerceAtLeast(0L) ?: 0L
            val ended = exo?.playbackState == Player.STATE_ENDED
            val resultIntent = Intent("com.mxtech.intent.result.VIEW").apply {
                currentUri?.let { setData(it) }
                putExtra("end_by", if (ended) "playback_completion" else "user")
                putExtra("position", pos.toInt())
                putExtra("duration", dur.toInt())
                putExtra("extra_position", pos)
                putExtra("extra_duration", dur)
            }
            setResult(RESULT_OK, resultIntent)
        }
        super.finish()
    }

    override fun onPause() {
        super.onPause()
        saveCurrentHistoryProgress()
        player?.pause()
        ttsEngine.stopCurrent()
    }

    override fun onStop() {
        super.onStop()
        saveCurrentHistoryProgress()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        ttsEngine.release()
        releasePlayer()
    }

    companion object {
        private const val SUB_STYLE_PREVIEW_TEXT = "Phụ đề chính (Tiếng Việt) — chỉnh cao thấp & cỡ chữ"
        private const val SUB_STYLE_SECONDARY_PREVIEW_TEXT = "Secondary subtitle (English) — Chế độ Song ngữ"
    }
}
