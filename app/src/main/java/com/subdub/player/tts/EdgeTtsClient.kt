package com.subdub.player.tts

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Lightweight direct Microsoft Edge Neural TTS client using OkHttp WebSocket.
 * No backend server required. Supports vi-VN-HoaiMyNeural and vi-VN-NamMinhNeural.
 */
class EdgeTtsClient(
    private val cacheDir: File
) {
    private val ttsCacheDir = File(cacheDir, "edge_tts_cache").apply { mkdirs() }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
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

        val audioBytes = fetchViaWebSocket(clean, voice, ratePercent) ?: return@withContext null
        if (audioBytes.size < 256) return@withContext null

        runCatching {
            val tmp = File(ttsCacheDir, "$key.tmp")
            tmp.writeBytes(audioBytes)
            tmp.renameTo(outFile)
            trimCacheIfNeeded()
            outFile
        }.getOrNull()
    }

    private suspend fun fetchViaWebSocket(
        text: String,
        voice: String,
        ratePercent: Int
    ): ByteArray? = suspendCancellableCoroutine { cont ->
        val connectionId = UUID.randomUUID().toString().replace("-", "")
        val secMsGec = generateSecMsGec()
        val url = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
            "?TrustedClientToken=$TRUSTED_CLIENT_TOKEN" +
            "&Sec-MS-GEC=$secMsGec" +
            "&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION" +
            "&ConnectionId=$connectionId"

        val request = Request.Builder()
            .url(url)
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header("User-Agent", USER_AGENT)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .build()

        val audioStream = ByteArrayOutputStream()
        var completed = false

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val timestamp = formatJsTimestamp()
                val configMsg = "X-Timestamp:$timestamp\r\n" +
                    "Content-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""
                webSocket.send(configMsg)

                val reqId = UUID.randomUUID().toString().replace("-", "")
                val rateStr = if (ratePercent >= 0) "+${ratePercent}%" else "${ratePercent}%"
                val escapedText = escapeXml(text)
                val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='vi-VN'>" +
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
                        if (cont.isActive) cont.resume(audioStream.toByteArray())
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
                    if (cont.isActive) cont.resume(null)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!completed) {
                    completed = true
                    val data = audioStream.toByteArray()
                    if (cont.isActive) cont.resume(if (data.isNotEmpty()) data else null)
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

    private fun generateSecMsGec(): String {
        // Windows file time ticks (100ns intervals since 1601-01-01), rounded down to 5 minutes
        val unixSeconds = System.currentTimeMillis() / 1000L
        var ticks = (unixSeconds + 11_644_473_600L)
        ticks -= (ticks % 300L)
        ticks *= 10_000_000L
        val strToHash = "$ticks$TRUSTED_CLIENT_TOKEN"
        return sha256(strToHash).uppercase(Locale.US)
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
        private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        private const val SEC_MS_GEC_VERSION = "1-131.0.2903.51"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"
    }
}
