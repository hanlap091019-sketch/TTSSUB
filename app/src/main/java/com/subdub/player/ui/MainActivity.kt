package com.subdub.player.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.subdub.player.BuildConfig
import com.subdub.player.data.PrefsManager
import com.subdub.player.data.WatchHistoryItem
import com.subdub.player.databinding.ActivityMainBinding
import com.subdub.player.databinding.ItemWatchHistoryBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsManager

    private val openFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val displayName = resolveDisplayName(uri)
            val title = binding.etVideoTitle.text.toString().trim().ifBlank { displayName }
            launchPlayer(uri = uri, title = title)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = PrefsManager(this)

        binding.tvVersionInfo.text =
            "Phiên bản: v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})  •  ID: ${BuildConfig.APPLICATION_ID}"

        if (prefs.lastUrl.isNotBlank()) {
            binding.etStreamUrl.setText(prefs.lastUrl)
        }

        binding.btnPlayUrl.setOnClickListener {
            val url = binding.etStreamUrl.text.toString().trim()
            if (url.isEmpty()) {
                Toast.makeText(this, "Vui lòng dán link stream trước!", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.lastUrl = url
            val existing = prefs.getWatchHistory().firstOrNull { it.url == url }
            val title = binding.etVideoTitle.text.toString().trim()
                .ifBlank { existing?.title.orEmpty() }
            launchPlayer(
                uri = Uri.parse(url),
                title = title,
                headers = existing?.headers ?: emptyMap(),
                startPositionMs = existing?.positionMs ?: 0L,
                historyItem = existing
            )
        }

        binding.btnOpenFile.setOnClickListener {
            // Use */* so .mkv, .ts, .m3u8, .mp4, .avi are never grayed out on phones or Android TV boxes
            openFileLauncher.launch(arrayOf("*/*"))
        }

        binding.btnSettings.setOnClickListener {
            SettingsDialog(this, prefs).show()
        }

        binding.btnClearHistory.setOnClickListener {
            if (prefs.getWatchHistory().isEmpty()) return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("Xóa toàn bộ lịch sử?")
                .setMessage("Bạn có chắc muốn xóa tất cả link & file đã xem gần đây không?")
                .setPositiveButton("Xóa hết") { _, _ ->
                    prefs.clearWatchHistory()
                    renderWatchHistory()
                }
                .setNegativeButton("Hủy", null)
                .show()
        }

        binding.btnOpenSubGuide.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Mẹo Fix TV bị 3:2, kéo ngang & lệch phải")
                .setMessage(
                    "Khi mở video trong SubDub Player:\n\n" +
                        "1. Bấm phím OK / Chạm màn hình -> chọn [Màn hình TV].\n" +
                        "2. Nếu phim 16:9 bị ép thành 3:2 -> bấm [Khóa chuẩn 16:9].\n" +
                        "3. Nếu hình bị kéo ngang / tràn cạnh phải -> bấm [Fix kéo ngang] hoặc [Fix lệch phải].\n" +
                        "4. Bấm [Lưu & Đóng] -> App sẽ tự động nhớ cài đặt này cho mọi phim sau!"
                )
                .setPositiveButton("Đã hiểu", null)
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        renderWatchHistory()
    }

    private fun renderWatchHistory() {
        val items = prefs.getWatchHistory()
        binding.historyContainer.removeAllViews()
        if (items.isEmpty()) {
            binding.tvHistoryEmpty.visibility = View.VISIBLE
            binding.btnClearHistory.visibility = View.GONE
            return
        }
        binding.tvHistoryEmpty.visibility = View.GONE
        binding.btnClearHistory.visibility = View.VISIBLE

        val dateFmt = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())
        val inflater = LayoutInflater.from(this)

        for (item in items) {
            val rowBinding = ItemWatchHistoryBinding.inflate(inflater, binding.historyContainer, false)
            rowBinding.tvHistoryTitle.text = item.title
            val kindTag = if (item.isLocalFile) "📂 File máy" else "🌐 Stream"
            val progressTag = if (item.positionMs > 3000L) {
                val posStr = formatTime(item.positionMs)
                val durStr = if (item.durationMs > 0L) " / ${formatTime(item.durationMs)}" else ""
                " • ▶ Xem tiếp $posStr$durStr"
            } else {
                ""
            }
            val timeStr = dateFmt.format(Date(item.timestampMs))
            rowBinding.tvHistoryMeta.text = "$kindTag • $timeStr$progressTag"

            if (item.subtitleLabel.isNotBlank()) {
                rowBinding.tvHistorySub.text = "💬 Sub lần trước: ${item.subtitleLabel}"
                rowBinding.tvHistorySub.visibility = View.VISIBLE
            } else if (item.subtitleQuery.isNotBlank()) {
                val se = buildString {
                    if (item.subtitleSeason.isNotBlank()) append(" S${item.subtitleSeason}")
                    if (item.subtitleEpisode.isNotBlank()) append(" E${item.subtitleEpisode}")
                }
                rowBinding.tvHistorySub.text = "🔍 Từ khóa sub: ${item.subtitleQuery}$se"
                rowBinding.tvHistorySub.visibility = View.VISIBLE
            } else {
                rowBinding.tvHistorySub.visibility = View.GONE
            }

            rowBinding.layoutHistoryPlay.setOnClickListener {
                launchPlayer(
                    uri = Uri.parse(item.url),
                    title = item.title,
                    headers = item.headers,
                    startPositionMs = item.positionMs,
                    historyItem = item
                )
            }

            rowBinding.btnDeleteHistory.setOnClickListener {
                prefs.removeWatchHistory(item.url)
                renderWatchHistory()
            }

            binding.historyContainer.addView(rowBinding.root)
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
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
        return uri.lastPathSegment?.substringAfterLast('/') ?: "Video"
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

    private fun launchPlayer(
        uri: Uri,
        title: String,
        headers: Map<String, String> = emptyMap(),
        startPositionMs: Long = 0L,
        historyItem: WatchHistoryItem? = null
    ) {
        val intent = Intent(this, PlayerActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = uri
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (title.isNotBlank()) {
                putExtra("title", title)
            }
            if (startPositionMs > 3000L) {
                putExtra("start_position_ms", startPositionMs)
            }
            if (historyItem != null) {
                if (historyItem.subtitleCacheFile.isNotBlank()) {
                    putExtra("saved_sub_file", historyItem.subtitleCacheFile)
                }
                if (historyItem.subtitleLabel.isNotBlank()) {
                    putExtra("saved_sub_label", historyItem.subtitleLabel)
                }
                if (historyItem.subtitleQuery.isNotBlank()) {
                    putExtra("saved_sub_query", historyItem.subtitleQuery)
                }
                if (historyItem.subtitleSeason.isNotBlank()) {
                    putExtra("saved_sub_season", historyItem.subtitleSeason)
                }
                if (historyItem.subtitleEpisode.isNotBlank()) {
                    putExtra("saved_sub_episode", historyItem.subtitleEpisode)
                }
                if (historyItem.subtitleOffsetMs != 0L) {
                    putExtra("saved_sub_offset_ms", historyItem.subtitleOffsetMs)
                }
            }
            if (headers.isNotEmpty()) {
                val arr = ArrayList<String>(headers.size * 2)
                headers.forEach { (k, v) ->
                    arr.add(k)
                    arr.add(v)
                }
                putExtra("headers", arr.toTypedArray())
            }
        }
        startActivity(intent)
    }
}
