package com.subdub.player.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import com.google.gson.JsonParser
import com.subdub.player.BuildConfig
import com.subdub.player.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Checks GitHub Releases (public repo hanlap091019-sketch/TTSSUB) for a newer APK,
 * downloads the uncompressed APK with live progress, and launches the Android package installer.
 */
object AppUpdater {

    private const val RELEASES_LATEST_API =
        "https://api.github.com/repos/hanlap091019-sketch/TTSSUB/releases/latest"

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val downloadUrl: String,
        val notes: String,
        val sizeBytes: Long
    )

    fun checkForUpdates(
        context: Context,
        scope: CoroutineScope,
        showUpToDate: Boolean = true
    ) {
        val checkingDialog = AlertDialog.Builder(context)
            .setTitle(R.string.update_dialog_title)
            .setMessage(R.string.update_checking)
            .setCancelable(false)
            .show()

        scope.launch {
            val result = withContext(Dispatchers.IO) { fetchLatestRelease() }
            checkingDialog.dismiss()

            result.onFailure { err ->
                if (showUpToDate) {
                    AlertDialog.Builder(context)
                        .setTitle(R.string.update_dialog_title)
                        .setMessage(context.getString(R.string.update_error, err.message ?: "unknown"))
                        .setPositiveButton(R.string.btn_ok, null)
                        .show()
                }
            }.onSuccess { info ->
                if (compareVersions(info.versionName, BuildConfig.VERSION_NAME) <= 0) {
                    if (showUpToDate) {
                        AlertDialog.Builder(context)
                            .setTitle(R.string.update_dialog_title)
                            .setMessage(
                                context.getString(
                                    R.string.update_up_to_date,
                                    BuildConfig.VERSION_NAME,
                                    BuildConfig.VERSION_CODE
                                )
                            )
                            .setPositiveButton(R.string.btn_ok, null)
                            .show()
                    }
                    return@onSuccess
                }

                val sizeMb = if (info.sizeBytes > 0L) {
                    String.format("%.1f MB", info.sizeBytes / (1024f * 1024f))
                } else {
                    "APK"
                }
                val notesPreview = info.notes.trim().take(400)
                val msg = buildString {
                    append(
                        context.getString(
                            R.string.update_available_msg,
                            info.versionName,
                            BuildConfig.VERSION_NAME,
                            sizeMb
                        )
                    )
                    if (notesPreview.isNotBlank()) {
                        append("\n\n")
                        append(notesPreview)
                    }
                }

                AlertDialog.Builder(context)
                    .setTitle(context.getString(R.string.update_available_title, info.tagName))
                    .setMessage(msg)
                    .setPositiveButton(R.string.update_btn_download) { _, _ ->
                        downloadAndInstall(context, scope, info)
                    }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show()
            }
        }
    }

    private fun fetchLatestRelease(): Result<ReleaseInfo> = runCatching {
        val req = Request.Builder()
            .url(RELEASES_LATEST_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "SubDubPlayer/${BuildConfig.VERSION_NAME}")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("HTTP ${resp.code}")
            }
            val body = resp.body?.string().orEmpty()
            val root = JsonParser.parseString(body).asJsonObject
            val tagName = root.get("tag_name")?.asString?.trim().orEmpty()
            val versionName = tagName.removePrefix("v").removePrefix("V").trim()
            val notes = root.get("body")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
            val assets = root.getAsJsonArray("assets")

            var bestUrl = ""
            var bestSize = 0L
            if (assets != null) {
                for (el in assets) {
                    val obj = el.asJsonObject
                    val name = obj.get("name")?.asString.orEmpty()
                    val url = obj.get("browser_download_url")?.asString.orEmpty()
                    val size = obj.get("size")?.asLong ?: 0L
                    if (name.endsWith(".apk", ignoreCase = true) && url.isNotBlank()) {
                        if (name.equals("SubDubPlayer-latest.apk", ignoreCase = true) || bestUrl.isBlank()) {
                            bestUrl = url
                            bestSize = size
                        }
                    }
                }
            }
            if (bestUrl.isBlank()) {
                error("No APK asset found in latest release")
            }
            ReleaseInfo(
                tagName = tagName.ifBlank { "v$versionName" },
                versionName = versionName,
                downloadUrl = bestUrl,
                notes = notes,
                sizeBytes = bestSize
            )
        }
    }

    private fun downloadAndInstall(
        context: Context,
        scope: CoroutineScope,
        info: ReleaseInfo
    ) {
        val pad = (20 * context.resources.displayMetrics.density).toInt()
        val statusTv = TextView(context).apply {
            text = context.getString(R.string.update_downloading, 0)
            setPadding(pad, pad, pad, pad / 2)
        }
        val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            setPadding(pad, 0, pad, pad)
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(statusTv)
            addView(progressBar)
        }

        val dlDialog = AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.update_downloading_title, info.tagName))
            .setView(container)
            .setCancelable(false)
            .show()

        scope.launch {
            val dlResult = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(context.cacheDir, "updates").apply { mkdirs() }
                    dir.listFiles()?.forEach { runCatching { it.delete() } }
                    val outFile = File(dir, "SubDubPlayer-update.apk")

                    val req = Request.Builder()
                        .url(info.downloadUrl)
                        .header("User-Agent", "SubDubPlayer/${BuildConfig.VERSION_NAME}")
                        .build()

                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code}")
                        val body = resp.body ?: error("Empty download body")
                        val total = body.contentLength().takeIf { it > 0L } ?: info.sizeBytes
                        body.byteStream().use { input ->
                            FileOutputStream(outFile).use { output ->
                                val buf = ByteArray(16 * 1024)
                                var downloaded = 0L
                                var lastPct = -1
                                while (true) {
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    output.write(buf, 0, read)
                                    downloaded += read
                                    if (total > 0L) {
                                        val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                        if (pct != lastPct) {
                                            lastPct = pct
                                            withContext(Dispatchers.Main) {
                                                progressBar.progress = pct
                                                statusTv.text = context.getString(R.string.update_downloading, pct)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (!outFile.exists() || outFile.length() < 100_000L) {
                        error("Downloaded APK is invalid")
                    }
                    outFile
                }
            }

            dlDialog.dismiss()

            dlResult.onFailure { err ->
                AlertDialog.Builder(context)
                    .setTitle(R.string.update_dialog_title)
                    .setMessage(context.getString(R.string.update_error, err.message ?: "unknown"))
                    .setPositiveButton(R.string.btn_ok, null)
                    .show()
            }.onSuccess { apkFile ->
                installApk(context, apkFile)
            }
        }
    }

    private fun installApk(context: Context, apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(context)
                .setTitle(R.string.update_perm_title)
                .setMessage(R.string.update_perm_msg)
                .setPositiveButton(R.string.update_perm_btn) { _, _ ->
                    runCatching {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${context.packageName}")
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    }
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
            return
        }

        val apkUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            context.startActivity(installIntent)
        }.onFailure { e ->
            AlertDialog.Builder(context)
                .setTitle(R.string.update_dialog_title)
                .setMessage(context.getString(R.string.update_error, e.message ?: "installer error"))
                .setPositiveButton(R.string.btn_ok, null)
                .show()
        }
    }

    internal fun compareVersions(a: String, b: String): Int {
        val pa = a.substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(pa.size, pb.size)
        for (i in 0 until maxLen) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}
