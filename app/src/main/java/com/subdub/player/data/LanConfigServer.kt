package com.subdub.player.data

import android.content.Context
import android.net.wifi.WifiManager
import com.subdub.player.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Tiny built-in HTTP server (port 8787) so Android TV / TV Box users can
 * open http://<TV_IP>:8787 on their phone (same Wi-Fi) and paste API keys,
 * select AI voice, and adjust ducking without typing on a TV remote.
 */
class LanConfigServer(
    private val context: Context,
    private val prefs: PrefsManager,
    private val onConfigUpdated: () -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    var port: Int = 8787
        private set

    fun start(): String? {
        stop()
        return runCatching {
            val socket = try {
                ServerSocket(8787)
            } catch (_: Exception) {
                ServerSocket(0)
            }
            serverSocket = socket
            port = socket.localPort

            acceptJob = scope.launch {
                while (isActive && !socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    launch { handleClient(client) }
                }
            }
            val ip = getLocalIpAddress() ?: "127.0.0.1"
            "http://$ip:$port"
        }.getOrNull()
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    fun release() {
        stop()
        scope.cancel()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            s.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()

            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }

            if (method == "POST" && contentLength in 1..65536) {
                val buf = CharArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = reader.read(buf, read, contentLength - read)
                    if (n <= 0) break
                    read += n
                }
                val body = String(buf, 0, read)
                val form = parseFormUrlEncoded(body)
                applyForm(form)
                onConfigUpdated()
                sendHtml(s, buildHtmlPage(saved = true))
            } else {
                sendHtml(s, buildHtmlPage(saved = false))
            }
        }
    }

    private fun parseFormUrlEncoded(body: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        body.split("&").forEach { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun applyForm(form: Map<String, String>) {
        form["voice"]?.let { v ->
            when (v) {
                "system" -> prefs.ttsEngine = "system"
                "google" -> prefs.ttsEngine = "google"
                PrefsManager.VOICE_NAM_MINH -> {
                    prefs.ttsEngine = "edge"
                    prefs.edgeVoice = PrefsManager.VOICE_NAM_MINH
                }
                PrefsManager.VOICE_EMMA_MULTI -> {
                    prefs.ttsEngine = "edge"
                    prefs.edgeVoice = PrefsManager.VOICE_EMMA_MULTI
                }
                PrefsManager.VOICE_ANDREW_MULTI -> {
                    prefs.ttsEngine = "edge"
                    prefs.edgeVoice = PrefsManager.VOICE_ANDREW_MULTI
                }
                else -> {
                    prefs.ttsEngine = "edge"
                    prefs.edgeVoice = PrefsManager.VOICE_HOAI_MY
                }
            }
        }
        form["duck"]?.toIntOrNull()?.let { d ->
            prefs.duckVolume = (d / 100f).coerceIn(0f, 1f)
        }
        form["rate"]?.toFloatOrNull()?.let { r ->
            prefs.baseSpeechRate = r.coerceIn(0.75f, 1.6f)
        }
        form["subdl_key"]?.let { prefs.subDlApiKey = it }
        form["opensub_key"]?.let { prefs.openSubtitlesApiKey = it }
        form["gemini_key"]?.let { prefs.geminiApiKey = it }
        prefs.autoSearchSub = form.containsKey("auto_search")
        prefs.showSubtitleText = form.containsKey("show_sub")
    }

    private fun sendHtml(socket: Socket, html: String) {
        val bytes = html.toByteArray(StandardCharsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        socket.getOutputStream().apply {
            write(header.toByteArray(StandardCharsets.UTF_8))
            write(bytes)
            flush()
        }
    }

    private fun esc(s: String): String =
        s.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")

    private fun buildHtmlPage(saved: Boolean): String {
        val currentVoice = when {
            prefs.ttsEngine == "system" -> "system"
            prefs.ttsEngine == "google" -> "google"
            prefs.edgeVoice == PrefsManager.VOICE_NAM_MINH -> PrefsManager.VOICE_NAM_MINH
            prefs.edgeVoice == PrefsManager.VOICE_EMMA_MULTI -> PrefsManager.VOICE_EMMA_MULTI
            prefs.edgeVoice == PrefsManager.VOICE_ANDREW_MULTI -> PrefsManager.VOICE_ANDREW_MULTI
            else -> PrefsManager.VOICE_HOAI_MY
        }
        val duckPct = (prefs.duckVolume * 100).toInt()
        val rateStr = "%.2f".format(prefs.baseSpeechRate)
        val banner = if (saved) {
            "<div class='ok'>Đã lưu cài đặt sang TV / Box thành công!</div>"
        } else ""

        return """
<!DOCTYPE html>
<html lang="vi">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>SubDub Player - Cấu hình TV qua Wi-Fi</title>
<style>
  body{font-family:system-ui,-apple-system,sans-serif;background:#0d1117;color:#f8fafc;margin:0;padding:18px}
  .card{max-width:520px;margin:0 auto;background:#161b22;border:1px solid #334155;border-radius:14px;padding:18px}
  h2{margin:0 0 4px;color:#38bdf8}
  .sub{color:#94a3b8;font-size:13px;margin-bottom:14px}
  label{display:block;font-size:13px;margin-top:12px;color:#cbd5e1}
  input[type=text],input[type=number],select{width:100%;box-sizing:border-box;background:#0f172a;color:#f8fafc;border:1px solid #334155;border-radius:8px;padding:10px;margin-top:4px;font-size:14px}
  .row{display:flex;gap:10px;align-items:center;margin-top:12px;font-size:14px}
  button{width:100%;margin-top:18px;padding:12px;border:0;border-radius:10px;background:#0ea5e9;color:#fff;font-size:15px;font-weight:700;cursor:pointer}
  .ok{background:#14532d;border:1px solid #22c55e;color:#dcfce7;padding:10px;border-radius:8px;margin-bottom:12px;font-size:14px}
</style>
</head>
<body>
<div class="card">
  <h2>SubDub Player v${BuildConfig.VERSION_NAME}</h2>
  <div class="sub">Dán API key &amp; chỉnh giọng AI từ điện thoại gửi thẳng sang TV / Box</div>
  $banner
  <form method="POST" action="/save">
    <label>Giọng đọc AI</label>
    <select name="voice">
      <option value="${PrefsManager.VOICE_HOAI_MY}" ${if (currentVoice == PrefsManager.VOICE_HOAI_MY) "selected" else ""}>Edge AI - Hoài My (Nữ miền Nam)</option>
      <option value="${PrefsManager.VOICE_NAM_MINH}" ${if (currentVoice == PrefsManager.VOICE_NAM_MINH) "selected" else ""}>Edge AI - Nam Minh (Nam giọng Bắc)</option>
      <option value="google" ${if (currentVoice == "google") "selected" else ""}>Google TTS (Nữ giọng Bắc - HTTPS siêu ổn định)</option>
      <option value="${PrefsManager.VOICE_EMMA_MULTI}" ${if (currentVoice == PrefsManager.VOICE_EMMA_MULTI) "selected" else ""}>Edge AI - Emma Đa ngôn ngữ (Nữ giọng Bắc)</option>
      <option value="${PrefsManager.VOICE_ANDREW_MULTI}" ${if (currentVoice == PrefsManager.VOICE_ANDREW_MULTI) "selected" else ""}>Edge AI - Andrew Đa ngôn ngữ (Nam giọng Bắc)</option>
      <option value="system" ${if (currentVoice == "system") "selected" else ""}>TTS mặc định của máy (Offline)</option>
    </select>

    <label>Âm lượng phim khi AI nói - Ducking (0 - 100%)</label>
    <input type="number" name="duck" min="0" max="100" value="$duckPct">

    <label>Tốc độ đọc cơ bản (0.75 - 1.60)</label>
    <input type="number" step="0.05" name="rate" min="0.75" max="1.60" value="$rateStr">

    <div class="row"><input type="checkbox" name="auto_search" value="1" ${if (prefs.autoSearchSub) "checked" else ""}> Tự tìm phụ đề khi mở từ CloudStream</div>
    <div class="row"><input type="checkbox" name="show_sub" value="1" ${if (prefs.showSubtitleText) "checked" else ""}> Hiện chữ phụ đề trên màn hình</div>

    <label>SubDL API Key (miễn phí - subdl.com)</label>
    <input type="text" name="subdl_key" value="${esc(prefs.subDlApiKey)}" placeholder="Dán SubDL key...">

    <label>OpenSubtitles REST v1 API Key (miễn phí)</label>
    <input type="text" name="opensub_key" value="${esc(prefs.openSubtitlesApiKey)}" placeholder="Dán OpenSubtitles key...">

    <label>Gemini API Key (tùy chọn dịch EN → VI)</label>
    <input type="text" name="gemini_key" value="${esc(prefs.geminiApiKey)}" placeholder="Dán Gemini key...">

    <button type="submit">Lưu cài đặt lên TV / Box</button>
  </form>
</div>
</body>
</html>
        """.trimIndent()
    }

    @Suppress("DEPRECATION")
    private fun getLocalIpAddress(): String? {
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val ip = addr.hostAddress
                        if (!ip.isNullOrBlank()) return ip
                    }
                }
            }
        }
        return runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ip = wm.connectionInfo.ipAddress
            if (ip != 0) {
                "${ip and 0xff}.${ip shr 8 and 0xff}.${ip shr 16 and 0xff}.${ip shr 24 and 0xff}"
            } else null
        }.getOrNull()
    }
}
