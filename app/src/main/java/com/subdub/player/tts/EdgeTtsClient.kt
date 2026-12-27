package com.subdub.player.tts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Resilient Microsoft Edge Neural TTS client with a PERSISTENT reusable WebSocket session:
 * - Reuses ONE open WebSocket across sequential Path:ssml turns (0ms handshake after first turn,
 *   eliminates Microsoft Edge per-IP handshake rate-limiting / 403 drops!)
 * - Stable session MUID cookie + Sec-MS-GEC v2 DRM token + clock-skew auto-recovery
 * - Priority lane: active subtitle cue ALWAYS jumps ahead of background prefetch
 * - Sequential 6-cue lookahead prefetch worker that cancels cleanly on seek/reset
 * - Multi-chunk HTTPS Google Translate TTS engine & fallback
 */
class EdgeTtsClient(
    private val cacheDir: File
) {
    private val ttsCacheDir = File(cacheDir, "edge_tts_cache").apply { mkdirs() }
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val wsMutex = Mutex()
    private val urgentWaiters = AtomicInteger(0)
    private val inFlight = ConcurrentHashMap<String, Deferred<File?>>()

    private var prefetchJob: Job? = null
    private val sessionMuid: String = EdgeTtsDrm.generateMuid()

    @Volatile
    private var preferSecondaryHost: Boolean = false

    @Volatile
    private var activeSession: PersistentWsSession? = null

    @Volatile
    var lastError: String? = null
        private set

    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = Dns.SYSTEM.lookup(hostname)
            val v4 = all.filterIsInstance<Inet4Address>()
            val others = all.filter { it !is Inet4Address }
            return if (v4.isNotEmpty()) v4 + others else all
        }
    }

    private val client = OkHttpClient.Builder()
        .dns(ipv4FirstDns)
        .protocols(listOf(Protocol.HTTP_1_1))
        .retryOnConnectionFailure(true)
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()

    fun clearCache() {
        ttsCacheDir.listFiles()?.forEach { it.delete() }
    }

    /**
     * Cancels stale background prefetches (e.g. on seek or track switch) without killing
     * the warm persistent WebSocket connection.
     */
    fun cancelPrefetch() {
        prefetchJob?.cancel()
        prefetchJob = null
    }

    fun close() {
        cancelPrefetch()
        closeActiveSession()
        ioScope.cancel()
        inFlight.clear()
    }

    private fun closeActiveSession() {
        val sess = activeSession
        activeSession = null
        sess?.closeQuietly()
    }

    private fun sanitizeForSsml(raw: String): String {
        return raw
            .replace(Regex("""[\u0000-\u001F\u007F\u200B-\u200F\uFEFF]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    fun getCachedEdgeFile(text: String, voice: String, ratePercent: Int): File? {
        val clean = sanitizeForSsml(text)
        if (clean.isEmpty()) return null
        val key = sha256("v2|$voice|$ratePercent|$clean")
        val f = File(ttsCacheDir, "$key.mp3")
        return if (f.exists() && f.length() > 512L) f else null
    }

    fun getCachedGoogleFile(text: String, lang: String = "vi"): File? {
        val clean = sanitizeForSsml(text)
        if (clean.isEmpty()) return null
        val key = sha256("gtts_v2|$lang|$clean")
        val f = File(ttsCacheDir, "$key.mp3")
        return if (f.exists() && f.length() > 512L) f else null
    }

    /**
     * Replaces the background lookahead prefetch queue with [texts] (in chronological order).
     * Runs strictly one turn at a time over the persistent WebSocket and immediately yields
     * whenever an active cue requests synthesis.
     */
    fun updateEdgePrefetchWindow(
        texts: List<String>,
        voice: String = "vi-VN-HoaiMyNeural",
        ratePercent: Int = 5
    ) {
        prefetchJob?.cancel()
        if (texts.isEmpty()) return

        prefetchJob = ioScope.launch {
            for (raw in texts) {
                // Yield to active cue if one is waiting right now
                while (urgentWaiters.get() > 0) {
                    delay(40L)
                }
                val clean = sanitizeForSsml(raw)
                if (clean.isEmpty()) continue
                val key = sha256("v2|$voice|$ratePercent|$clean")
                val outFile = File(ttsCacheDir, "$key.mp3")
                if (outFile.exists() && outFile.length() > 512L) continue

                getOrStartEdgeSynthesis(
                    key = key,
                    outFile = outFile,
                    clean = clean,
                    voice = voice,
                    ratePercent = ratePercent,
                    highPriority = false
                ).await()
            }
        }
    }

    fun updateGooglePrefetchWindow(texts: List<String>, lang: String = "vi") {
        prefetchJob?.cancel()
        if (texts.isEmpty()) return

        prefetchJob = ioScope.launch {
            for (raw in texts) {
                val clean = sanitizeForSsml(raw)
                if (clean.isEmpty()) continue
                val key = sha256("gtts_v2|$lang|$clean")
                val outFile = File(ttsCacheDir, "$key.mp3")
                if (outFile.exists() && outFile.length() > 512L) continue
                getOrStartGoogleSynthesis(key, outFile, clean, lang).await()
            }
        }
    }

    fun prefetch(
        text: String,
        voice: String = "vi-VN-HoaiMyNeural",
        ratePercent: Int = 5
    ) {
        updateEdgePrefetchWindow(listOf(text), voice, ratePercent)
    }

    fun prefetchGoogle(text: String, lang: String = "vi") {
        updateGooglePrefetchWindow(listOf(text), lang)
    }

    suspend fun synthesizeToFile(
        text: String,
        voice: String = "vi-VN-HoaiMyNeural",
        ratePercent: Int = 5,
        highPriority: Boolean = true
    ): File? = withContext(Dispatchers.IO) {
        val clean = sanitizeForSsml(text)
        if (clean.isEmpty()) return@withContext null

        val key = sha256("v2|$voice|$ratePercent|$clean")
        val outFile = File(ttsCacheDir, "$key.mp3")
        if (outFile.exists() && outFile.length() > 512L) {
            return@withContext outFile
        }

        if (highPriority) urgentWaiters.incrementAndGet()
        try {
            getOrStartEdgeSynthesis(key, outFile, clean, voice, ratePercent, highPriority).await()
        } finally {
            if (highPriority) urgentWaiters.decrementAndGet()
        }
    }

    private fun getOrStartEdgeSynthesis(
        key: String,
        outFile: File,
        clean: String,
        voice: String,
        ratePercent: Int,
        highPriority: Boolean
    ): Deferred<File?> {
        inFlight[key]?.let { existing ->
            if (!existing.isCancelled) return existing
        }

        val deferred = ioScope.async {
            try {
                wsMutex.withLock {
                    if (outFile.exists() && outFile.length() > 512L) {
                        return@withLock outFile
                    }
                    // If this was a low-priority prefetch and an urgent cue arrived before we started, skip cleanly
                    if (!highPriority && urgentWaiters.get() > 0) {
                        return@withLock null
                    }

                    val audioBytes = synthesizeOverPersistentWs(clean, voice, ratePercent)
                    if (audioBytes == null || audioBytes.size < 256) {
                        return@withLock null
                    }
                    lastError = null
                    saveAudio(outFile, key, audioBytes)
                }
            } finally {
                inFlight.remove(key)
            }
        }
        inFlight[key] = deferred
        return deferred
    }

    /**
     * Synthesizes a single cue over the persistent WebSocket (called inside [wsMutex]).
     * Fast path: reuses already-open WebSocket (~150–300ms, zero TCP/TLS handshake).
     * Recovery path: automatically reconnects once or flips primary/secondary Edge host on 403/EOF.
     */
    private suspend fun synthesizeOverPersistentWs(
        clean: String,
        voice: String,
        ratePercent: Int
    ): ByteArray? {
        // 1) Fast path: try existing warm persistent WebSocket
        val existing = activeSession
        if (existing != null && existing.isHealthyForReuse()) {
            val fastRes = existing.sendSsmlTurn(clean, voice, ratePercent, timeoutMs = 3000L)
            if (fastRes.audioBytes != null && fastRes.audioBytes.size >= 256) {
                return fastRes.audioBytes
            }
            // Socket went stale or closed by Edge backend -> recycle cleanly
            closeActiveSession()
        }

        // 2) Open fresh persistent WebSocket on preferred host
        val firstHostSecondary = preferSecondaryHost
        var openRes = openPersistentSession(useSecondaryHost = firstHostSecondary)

        // Clock-skew auto-recovery on HTTP 403 with Date header
        if (openRes.session == null && openRes.httpCode == 403 && !openRes.serverDateHeader.isNullOrBlank()) {
            if (EdgeTtsDrm.adjustClockSkewFromDateHeader(openRes.serverDateHeader)) {
                openRes = openPersistentSession(useSecondaryHost = firstHostSecondary)
            }
        }

        // If preferred host failed, try the alternate Edge host immediately
        if (openRes.session == null) {
            val altSecondary = !firstHostSecondary
            val altRes = openPersistentSession(useSecondaryHost = altSecondary)
            if (altRes.session != null) {
                preferSecondaryHost = altSecondary
                openRes = altRes
            } else if (!altRes.errorMessage.isNullOrBlank()) {
                lastError = altRes.errorMessage
            }
        }

        val session = openRes.session
        if (session == null) {
            lastError = openRes.errorMessage ?: "Không kết nối được Edge TTS"
            return null
        }

        activeSession = session
        val turnRes = session.sendSsmlTurn(clean, voice, ratePercent, timeoutMs = 3200L)
        if (turnRes.audioBytes != null && turnRes.audioBytes.size >= 256) {
            return turnRes.audioBytes
        }

        // One clean reconnect retry if the first turn failed mid-stream
        closeActiveSession()
        delay(120L)
        val retryOpen = openPersistentSession(useSecondaryHost = preferSecondaryHost)
        val retrySession = retryOpen.session
        if (retrySession == null) {
            lastError = turnRes.errorMessage ?: retryOpen.errorMessage ?: "Edge TTS lỗi kết nối"
            return null
        }
        activeSession = retrySession
        val retryTurn = retrySession.sendSsmlTurn(clean, voice, ratePercent, timeoutMs = 3200L)
        if (retryTurn.audioBytes != null && retryTurn.audioBytes.size >= 256) {
            return retryTurn.audioBytes
        }

        closeActiveSession()
        lastError = retryTurn.errorMessage ?: turnRes.errorMessage ?: "Không nhận được âm thanh ($voice)"
        return null
    }

    private data class OpenResult(
        val session: PersistentWsSession?,
        val httpCode: Int? = null,
        val serverDateHeader: String? = null,
        val errorMessage: String? = null
    )

    private data class TurnResult(
        val audioBytes: ByteArray?,
        val errorMessage: String? = null
    )

    private data class ActiveTurn(
        val requestId: String,
        val audio: ByteArrayOutputStream = ByteArrayOutputStream(),
        val result: CompletableDeferred<TurnResult> = CompletableDeferred()
    )

    private inner class PersistentWsSession(
        private val ws: WebSocket
    ) {
        private val currentTurn = AtomicReference<ActiveTurn?>(null)

        @Volatile
        private var closed = false

        @Volatile
        private var lastUsedMs = System.currentTimeMillis()

        @Volatile
        private var turnsCompleted = 0

        fun isHealthyForReuse(): Boolean {
            if (closed) return false
            if (turnsCompleted >= MAX_TURNS_PER_SOCKET) return false
            val idleMs = System.currentTimeMillis() - lastUsedMs
            return idleMs < SOCKET_IDLE_TTL_MS
        }

        fun onAudioChunk(bytes: ByteArray, offset: Int, length: Int) {
            val turn = currentTurn.get() ?: return
            synchronized(turn.audio) {
                turn.audio.write(bytes, offset, length)
            }
        }

        fun onTurnEnd() {
            val turn = currentTurn.getAndSet(null) ?: return
            turnsCompleted++
            lastUsedMs = System.currentTimeMillis()
            val data = synchronized(turn.audio) { turn.audio.toByteArray() }
            turn.result.complete(
                TurnResult(
                    audioBytes = data.takeIf { it.isNotEmpty() },
                    errorMessage = if (data.isEmpty()) "Edge trả về audio rỗng" else null
                )
            )
        }

        fun onSocketClosedOrFailed(reason: String) {
            closed = true
            val turn = currentTurn.getAndSet(null) ?: return
            val data = synchronized(turn.audio) { turn.audio.toByteArray() }
            if (data.size >= 256) {
                turn.result.complete(TurnResult(audioBytes = data))
            } else {
                turn.result.complete(TurnResult(audioBytes = null, errorMessage = reason))
            }
        }

        suspend fun sendSsmlTurn(
            clean: String,
            voice: String,
            ratePercent: Int,
            timeoutMs: Long
        ): TurnResult {
            if (closed) return TurnResult(null, "WS đã đóng")

            val reqId = UUID.randomUUID().toString().replace("-", "")
            val turn = ActiveTurn(reqId)
            currentTurn.set(turn)
            lastUsedMs = System.currentTimeMillis()

            val timestamp = formatJsTimestamp()
            val fullVoiceName = toFullEdgeVoiceName(voice)
            val ssmlLang = toSsmlLang(voice)
            val rateStr = if (ratePercent >= 0) "+${ratePercent}%" else "${ratePercent}%"
            val escapedText = escapeXml(clean)
            val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='$ssmlLang'>" +
                "<voice name='$fullVoiceName'>" +
                "<prosody pitch='+0Hz' rate='$rateStr' volume='+0%'>$escapedText</prosody>" +
                "</voice></speak>"

            // Microsoft Edge protocol requires trailing 'Z' on X-Timestamp in SSML frame!
            val ssmlMsg = "X-RequestId:$reqId\r\n" +
                "Content-Type:application/ssml+xml\r\n" +
                "X-Timestamp:${timestamp}Z\r\n" +
                "Path:ssml\r\n\r\n" +
                ssml

            val sent = runCatching { ws.send(ssmlMsg) }.getOrDefault(false)
            if (!sent) {
                currentTurn.compareAndSet(turn, null)
                closed = true
                return TurnResult(null, "Gửi SSML lên WS thất bại")
            }

            val res = withTimeoutOrNull(timeoutMs) {
                turn.result.await()
            }
            if (res == null) {
                currentTurn.compareAndSet(turn, null)
                closed = true
                runCatching { ws.cancel() }
                return TurnResult(null, "Hết thời gian chờ Edge (${timeoutMs}ms)")
            }
            return res
        }

        fun closeQuietly() {
            closed = true
            val turn = currentTurn.getAndSet(null)
            turn?.result?.complete(TurnResult(null, "Session closed"))
            runCatching { ws.close(1000, "idle") }
        }
    }

    private suspend fun openPersistentSession(useSecondaryHost: Boolean): OpenResult {
        val connectionId = UUID.randomUUID().toString().replace("-", "")
        val secMsGec = EdgeTtsDrm.generateSecMsGecV2()

        val url = if (useSecondaryHost) {
            "wss://api.msedgeservices.com/tts/cognitiveservices/websocket/v1" +
                "?Ocp-Apim-Subscription-Key=${EdgeTtsDrm.TRUSTED_CLIENT_TOKEN}" +
                "&ConnectionId=$connectionId" +
                "&Sec-MS-GEC=$secMsGec" +
                "&Sec-MS-GEC-Version=${EdgeTtsDrm.SEC_MS_GEC_VERSION}"
        } else {
            "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
                "?TrustedClientToken=${EdgeTtsDrm.TRUSTED_CLIENT_TOKEN}" +
                "&ConnectionId=$connectionId" +
                "&Sec-MS-GEC=$secMsGec" +
                "&Sec-MS-GEC-Version=${EdgeTtsDrm.SEC_MS_GEC_VERSION}"
        }

        val request = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "muid=$sessionMuid;")
            .build()

        val openDeferred = CompletableDeferred<OpenResult>()
        val sessionRef = AtomicReference<PersistentWsSession?>(null)

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val timestamp = formatJsTimestamp()
                val configMsg = "X-Timestamp:$timestamp\r\n" +
                    "Content-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}""" +
                    "\r\n"
                webSocket.send(configMsg)

                val session = PersistentWsSession(webSocket)
                sessionRef.set(session)
                openDeferred.complete(OpenResult(session = session))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    sessionRef.get()?.onTurnEnd()
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val arr = bytes.toByteArray()
                if (arr.size < 2) return
                val headerLen = ((arr[0].toInt() and 0xFF) shl 8) or (arr[1].toInt() and 0xFF)
                val dataOffset = 2 + headerLen
                if (dataOffset < arr.size) {
                    val headerStr = String(arr, 2, headerLen, Charsets.UTF_8)
                    if (headerStr.contains("Path:audio", ignoreCase = true)) {
                        sessionRef.get()?.onAudioChunk(arr, dataOffset, arr.size - dataOffset)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                val dateHdr = response?.header("Date")
                val err = if (code != null) {
                    "HTTP $code"
                } else {
                    "${t.javaClass.simpleName}: ${t.message ?: ""}".trim()
                }
                if (!openDeferred.isCompleted) {
                    openDeferred.complete(
                        OpenResult(null, httpCode = code, serverDateHeader = dateHdr, errorMessage = err)
                    )
                }
                sessionRef.get()?.onSocketClosedOrFailed(err)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val err = "WS closed ($code: $reason)"
                if (!openDeferred.isCompleted) {
                    openDeferred.complete(OpenResult(null, errorMessage = err))
                }
                sessionRef.get()?.onSocketClosedOrFailed(err)
            }
        }

        val ws = client.newWebSocket(request, listener)
        val res = withTimeoutOrNull(3500L) {
            openDeferred.await()
        }
        if (res == null) {
            runCatching { ws.cancel() }
            return OpenResult(null, errorMessage = "Hết thời gian mở WS Edge (3.5s)")
        }
        return res
    }

    /**
     * Plain HTTPS Google Translate TTS (reliable HTTPS engine & fallback).
     * Splits long subtitle lines (>180 chars) into chunks and concatenates MP3 frames seamlessly.
     */
    suspend fun synthesizeViaGoogleFallback(
        text: String,
        lang: String = "vi"
    ): File? = withContext(Dispatchers.IO) {
        val clean = sanitizeForSsml(text)
        if (clean.isEmpty()) return@withContext null

        val key = sha256("gtts_v2|$lang|$clean")
        val outFile = File(ttsCacheDir, "$key.mp3")
        if (outFile.exists() && outFile.length() > 512L) {
            return@withContext outFile
        }

        getOrStartGoogleSynthesis(key, outFile, clean, lang).await()
    }

    private fun getOrStartGoogleSynthesis(
        key: String,
        outFile: File,
        clean: String,
        lang: String
    ): Deferred<File?> {
        inFlight[key]?.let { existing ->
            if (!existing.isCancelled) return existing
        }

        val deferred = ioScope.async {
            try {
                if (outFile.exists() && outFile.length() > 512L) {
                    return@async outFile
                }

                val chunks = splitForGoogleTts(clean, maxLen = 180)
                val combined = ByteArrayOutputStream()

                for (chunk in chunks) {
                    val enc = URLEncoder.encode(chunk, "UTF-8")
                    val url = "https://translate.google.com/translate_tts?ie=UTF-8&tl=$lang&client=tw-ob&q=$enc"
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
                        .header("Referer", "https://translate.google.com/")
                        .build()

                    val bytes = runCatching {
                        client.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) {
                                lastError = "Google TTS HTTP ${resp.code}"
                                return@use null
                            }
                            resp.body?.bytes()
                        }
                    }.onFailure { e ->
                        lastError = "Google TTS: ${e.javaClass.simpleName}: ${e.message ?: ""}".trim()
                    }.getOrNull()

                    if (bytes == null || bytes.size < 128) {
                        return@async null
                    }
                    combined.write(bytes)
                }

                val allBytes = combined.toByteArray()
                if (allBytes.size < 256) return@async null
                lastError = null
                saveAudio(outFile, key, allBytes)
            } finally {
                inFlight.remove(key)
            }
        }
        inFlight[key] = deferred
        return deferred
    }

    private fun splitForGoogleTts(text: String, maxLen: Int): List<String> {
        if (text.length <= maxLen) return listOf(text)
        val out = mutableListOf<String>()
        var remaining = text.trim()
        while (remaining.length > maxLen) {
            val slice = remaining.substring(0, maxLen)
            val breakIdx = listOf(
                slice.lastIndexOf(". "),
                slice.lastIndexOf("! "),
                slice.lastIndexOf("? "),
                slice.lastIndexOf(", "),
                slice.lastIndexOf(' ')
            ).firstOrNull { it >= maxLen / 3 } ?: maxLen
            val part = remaining.substring(0, breakIdx).trim()
            if (part.isNotEmpty()) out.add(part)
            remaining = remaining.substring(breakIdx).trim()
        }
        if (remaining.isNotEmpty()) out.add(remaining)
        return out
    }

    private fun saveAudio(outFile: File, key: String, bytes: ByteArray): File? {
        return runCatching {
            val tmp = File(ttsCacheDir, "$key.tmp")
            tmp.writeBytes(bytes)
            tmp.renameTo(outFile)
            trimCacheIfNeeded()
            outFile
        }.getOrNull()
    }

    private fun trimCacheIfNeeded() {
        val files = ttsCacheDir.listFiles() ?: return
        if (files.size <= 160) return
        files.sortedBy { it.lastModified() }
            .take(files.size - 100)
            .forEach { it.delete() }
    }

    private fun formatJsTimestamp(): String {
        val sdf = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }

    private fun escapeXml(input: String): String =
        input.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

    private fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val MAX_TURNS_PER_SOCKET = 25
        private const val SOCKET_IDLE_TTL_MS = 24_000L

        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/${EdgeTtsDrm.CHROMIUM_MAJOR_VERSION}.0.0.0 Safari/537.36 " +
                "Edg/${EdgeTtsDrm.CHROMIUM_MAJOR_VERSION}.0.0.0"

        /**
         * Extracts the BCP-47 locale tag (e.g. "vi-VN", "en-US", "ja-JP") from a voice ID
         * so SSML xml:lang matches the chosen voice instead of forcing en-US.
         */
        internal fun toSsmlLang(voice: String): String {
            val m = Regex("""^([a-z]{2,}(?:-[A-Z][a-z]{3})?-[A-Z]{2,})-""").find(voice.trim())
            if (m != null) return m.groupValues[1]
            val fullMatch = Regex("""\(([a-z]{2,}(?:-[A-Z][a-z]{3})?-[A-Z]{2,})(?:-[A-Za-z]+)?,""").find(voice)
            return fullMatch?.groupValues?.get(1) ?: "vi-VN"
        }

        /**
         * Converts short voice ID like "vi-VN-HoaiMyNeural" to the full format expected by Microsoft Edge:
         * "Microsoft Server Speech Text to Speech Voice (vi-VN, HoaiMyNeural)"
         */
        internal fun toFullEdgeVoiceName(voice: String): String {
            if (voice.startsWith("Microsoft Server Speech Text to Speech Voice")) return voice
            val m = Regex("""^([a-z]{2,}(?:-[A-Z][a-z]{3})?)-([A-Z]{2,})-(.+Neural)$""").matchEntire(voice.trim())
                ?: return voice
            val lang = m.groupValues[1]
            var region = m.groupValues[2]
            var name = m.groupValues[3]
            if (name.contains("-")) {
                region = "$region-${name.substringBefore("-")}"
                name = name.substringAfter("-")
            }
            return "Microsoft Server Speech Text to Speech Voice ($lang-$region, $name)"
        }
    }
}
