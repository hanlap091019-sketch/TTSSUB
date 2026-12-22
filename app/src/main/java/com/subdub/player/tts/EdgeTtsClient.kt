package com.subdub.player.tts

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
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
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Resilient Microsoft Edge Neural TTS client matching rany2/edge-tts protocol 100%:
 * - Sec-MS-GEC v2 DRM token + mandatory MUID cookie
 * - Full Microsoft voice string: "Microsoft Server Speech Text to Speech Voice (vi-VN, HoaiMyNeural)"
 * - Exact SSML X-Timestamp with trailing 'Z' required by Microsoft Edge backend
 * - IPv4-first DNS + HTTP/1.1 WebSocket + Semaphore(1) serialization
 * - Automatic HTTP 403 clock-skew correction + retry
 * - Optional Google Translate TTS HTTPS fallback (no WebSocket, no API key)
 */
class EdgeTtsClient(
    private val cacheDir: File
) {
    private val ttsCacheDir = File(cacheDir, "edge_tts_cache").apply { mkdirs() }
    private val wsSemaphore = Semaphore(1)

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
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()

    fun clearCache() {
        ttsCacheDir.listFiles()?.forEach { it.delete() }
    }

    suspend fun synthesizeToFile(
        text: String,
        voice: String = "vi-VN-HoaiMyNeural",
        ratePercent: Int = 5
    ): File? = withContext(Dispatchers.IO) {
        val clean = text.trim()
        if (clean.isEmpty()) return@withContext null

        val key = sha256("v2|$voice|$ratePercent|$clean")
        val outFile = File(ttsCacheDir, "$key.mp3")
        if (outFile.exists() && outFile.length() > 512L) {
            return@withContext outFile
        }

        wsSemaphore.withPermit {
            if (outFile.exists() && outFile.length() > 512L) {
                return@withPermit outFile
            }

            // Attempt 1: Primary Bing endpoint with exact Edge v2 protocol
            var result = fetchViaWebSocket(clean, voice, ratePercent, useSecondaryHost = false)

            // Clock-skew auto recovery on HTTP 403
            if (result.audioBytes == null && result.httpCode == 403 && !result.serverDateHeader.isNullOrBlank()) {
                if (EdgeTtsDrm.adjustClockSkewFromDateHeader(result.serverDateHeader)) {
                    result = fetchViaWebSocket(clean, voice, ratePercent, useSecondaryHost = false)
                }
            }

            // Attempt 2: Retry primary Bing endpoint once with a fresh ConnectionId + MUID
            // (fixes known Microsoft Edge intermittent empty-audio drops on NamMinhNeural)
            if (result.audioBytes == null) {
                delay(300L)
                val retryPrimary = fetchViaWebSocket(clean, voice, ratePercent, useSecondaryHost = false)
                if (retryPrimary.audioBytes != null) {
                    result = retryPrimary
                } else if (!retryPrimary.errorMessage.isNullOrBlank()) {
                    result = retryPrimary
                }
            }

            // Attempt 3: Last-resort secondary msedgeservices endpoint (keep primary error if secondary fails)
            if (result.audioBytes == null) {
                delay(200L)
                val second = fetchViaWebSocket(clean, voice, ratePercent, useSecondaryHost = true)
                if (second.audioBytes != null) {
                    result = second
                }
            }

            val audioBytes = result.audioBytes
            if (audioBytes == null || audioBytes.size < 256) {
                lastError = result.errorMessage ?: "Không nhận được âm thanh ($voice)"
                return@withPermit null
            }

            lastError = null
            saveAudio(outFile, key, audioBytes)
        }
    }

    /**
     * Plain HTTPS Google Translate TTS (natural Northern Vietnamese / Hanoi female voice).
     * Splits long subtitle lines (>180 chars) into chunks and concatenates MP3 frames seamlessly.
     */
    suspend fun synthesizeViaGoogleFallback(
        text: String,
        lang: String = "vi"
    ): File? = withContext(Dispatchers.IO) {
        val clean = text.trim()
        if (clean.isEmpty()) return@withContext null

        val key = sha256("gtts_v2|$lang|$clean")
        val outFile = File(ttsCacheDir, "$key.mp3")
        if (outFile.exists() && outFile.length() > 512L) {
            return@withContext outFile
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
                return@withContext null
            }
            combined.write(bytes)
        }

        val allBytes = combined.toByteArray()
        if (allBytes.size < 256) return@withContext null
        lastError = null
        saveAudio(outFile, key, allBytes)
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

    private data class WsResult(
        val audioBytes: ByteArray?,
        val httpCode: Int? = null,
        val serverDateHeader: String? = null,
        val errorMessage: String? = null
    )

    private suspend fun fetchViaWebSocket(
        text: String,
        voice: String,
        ratePercent: Int,
        useSecondaryHost: Boolean
    ): WsResult = suspendCancellableCoroutine { cont ->
        val connectionId = UUID.randomUUID().toString().replace("-", "")
        val secMsGec = EdgeTtsDrm.generateSecMsGecV2()
        val muid = EdgeTtsDrm.generateMuid()
        val fullVoiceName = toFullEdgeVoiceName(voice)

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
            .header("Cookie", "muid=$muid;")
            .build()

        val audioStream = ByteArrayOutputStream()
        var completed = false
        var opened = false

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened = true
                val timestamp = formatJsTimestamp()
                val configMsg = "X-Timestamp:$timestamp\r\n" +
                    "Content-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"true","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}""" +
                    "\r\n"
                webSocket.send(configMsg)

                val reqId = UUID.randomUUID().toString().replace("-", "")
                val rateStr = if (ratePercent >= 0) "+${ratePercent}%" else "${ratePercent}%"
                val escapedText = escapeXml(text)
                val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
                    "<voice name='$fullVoiceName'>" +
                    "<prosody pitch='+0Hz' rate='$rateStr' volume='+0%'>$escapedText</prosody>" +
                    "</voice></speak>"

                // Microsoft Edge protocol requires trailing 'Z' on X-Timestamp in SSML frame!
                val ssmlMsg = "X-RequestId:$reqId\r\n" +
                    "Content-Type:application/ssml+xml\r\n" +
                    "X-Timestamp:${timestamp}Z\r\n" +
                    "Path:ssml\r\n\r\n" +
                    ssml
                webSocket.send(ssmlMsg)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    if (!completed) {
                        completed = true
                        webSocket.close(1000, "done")
                        if (cont.isActive) {
                            val data = audioStream.toByteArray()
                            cont.resume(WsResult(audioBytes = data.takeIf { it.isNotEmpty() }))
                        }
                    }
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
                        audioStream.write(arr, dataOffset, arr.size - dataOffset)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!completed) {
                    completed = true
                    val code = response?.code
                    val dateHdr = response?.header("Date")
                    val stage = if (opened) "sau mở WS" else "lúc kết nối"
                    val err = if (code != null) {
                        "HTTP $code ($stage)"
                    } else {
                        "${t.javaClass.simpleName} ($stage): ${t.message ?: ""}".trim()
                    }
                    if (cont.isActive) {
                        cont.resume(WsResult(null, httpCode = code, serverDateHeader = dateHdr, errorMessage = err))
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!completed) {
                    completed = true
                    val data = audioStream.toByteArray()
                    if (cont.isActive) {
                        cont.resume(
                            WsResult(
                                audioBytes = data.takeIf { it.isNotEmpty() },
                                errorMessage = if (data.isEmpty()) "WS closed ($code: $reason)" else null
                            )
                        )
                    }
                }
            }
        }

        val ws = client.newWebSocket(request, listener)
        cont.invokeOnCancellation {
            ws.cancel()
        }
    }

    private fun trimCacheIfNeeded() {
        val files = ttsCacheDir.listFiles() ?: return
        if (files.size <= 80) return
        files.sortedBy { it.lastModified() }
            .take(files.size - 60)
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
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/${EdgeTtsDrm.CHROMIUM_MAJOR_VERSION}.0.0.0 Safari/537.36 " +
                "Edg/${EdgeTtsDrm.CHROMIUM_MAJOR_VERSION}.0.0.0"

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
