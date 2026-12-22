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
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Resilient Microsoft Edge Neural TTS client:
 * - Sec-MS-GEC v2 DRM token + mandatory MUID cookie
 * - IPv4-first DNS + HTTP/1.1 WebSocket (avoids SocketException on flaky IPv6 / ISP middleboxes)
 * - Serialized via Semaphore(1) so prefetching doesn't open 5 sockets at once and get reset
 * - Automatic HTTP 403 clock-skew correction + retry
 * - Automatic retry on SocketException + fallback between Bing & msedgeservices endpoints
 */
class EdgeTtsClient(
    private val cacheDir: File
) {
    private val ttsCacheDir = File(cacheDir, "edge_tts_cache").apply { mkdirs() }

    // Keep at most 1 live Edge TTS WebSocket handshake at a time to prevent connection resets
    private val wsSemaphore = Semaphore(1)

    @Volatile
    var lastError: String? = null
        private set

    // Prefer IPv4 addresses first (many VN ISPs / TV Boxes have broken IPv6 routes causing SocketException)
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

        val key = sha256("$voice|$ratePercent|$clean")
        val outFile = File(ttsCacheDir, "$key.mp3")
        if (outFile.exists() && outFile.length() > 512L) {
            return@withContext outFile
        }

        wsSemaphore.withPermit {
            // Re-check cache after acquiring permit in case prefetch just finished it
            if (outFile.exists() && outFile.length() > 512L) {
                return@withPermit outFile
            }

            // Attempt 1: Primary Bing endpoint with Sec-MS-GEC v2
            var result = fetchViaWebSocket(clean, voice, ratePercent, useSecondaryHost = false)

            // If HTTP 403 with Date header (clock skew), adjust skew and retry
            if (result.audioBytes == null && result.httpCode == 403 && !result.serverDateHeader.isNullOrBlank()) {
                if (EdgeTtsDrm.adjustClockSkewFromDateHeader(result.serverDateHeader)) {
                    result = fetchViaWebSocket(clean, voice, ratePercent, useSecondaryHost = false)
                }
            }

            // Attempt 2: Transient SocketException / IO failure -> brief backoff + try secondary endpoint
            if (result.audioBytes == null) {
                delay(250L)
                val second = fetchViaWebSocket(clean, voice, ratePercent, useSecondaryHost = true)
                if (second.audioBytes != null) {
                    result = second
                } else {
                    // Attempt 3: One more clean retry on primary host
                    delay(250L)
                    val third = fetchViaWebSocket(clean, voice, ratePercent, useSecondaryHost = false)
                    if (third.audioBytes != null) {
                        result = third
                    } else if (second.errorMessage != null && result.errorMessage == null) {
                        result = second
                    }
                }
            }

            val audioBytes = result.audioBytes
            if (audioBytes == null || audioBytes.size < 256) {
                lastError = result.errorMessage ?: "Không nhận được âm thanh"
                return@withPermit null
            }

            lastError = null
            runCatching {
                val tmp = File(ttsCacheDir, "$key.tmp")
                tmp.writeBytes(audioBytes)
                tmp.renameTo(outFile)
                trimCacheIfNeeded()
                outFile
            }.getOrNull()
        }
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

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val timestamp = formatJsTimestamp()
                val configMsg = "X-Timestamp:$timestamp\r\n" +
                    "Content-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}""" +
                    "\r\n"
                webSocket.send(configMsg)

                val reqId = UUID.randomUUID().toString().replace("-", "")
                val rateStr = if (ratePercent >= 0) "+${ratePercent}%" else "${ratePercent}%"
                val escapedText = escapeXml(text)
                val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
                    "<voice name='$voice'>" +
                    "<prosody pitch='+0Hz' rate='$rateStr' volume='+0%'>$escapedText</prosody>" +
                    "</voice></speak>"

                val ssmlMsg = "X-RequestId:$reqId\r\n" +
                    "Content-Type:application/ssml+xml\r\n" +
                    "X-Timestamp:$timestamp\r\n" +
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
                    audioStream.write(arr, dataOffset, arr.size - dataOffset)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!completed) {
                    completed = true
                    val code = response?.code
                    val dateHdr = response?.header("Date")
                    val err = if (code != null) {
                        "HTTP $code"
                    } else {
                        "${t.javaClass.simpleName}: ${t.message ?: ""}".trim()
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
                                errorMessage = if (data.isEmpty()) "WS closed ($code)" else null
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
    }
}
