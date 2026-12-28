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
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.lifecycleScope
import com.subdub.player.BuildConfig
import com.subdub.player.R
import com.subdub.player.data.AppUpdater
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

        binding.tvVersionInfo.text = getString(
            R.string.main_version_info,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE,
            BuildConfig.APPLICATION_ID
        )

        if (prefs.lastUrl.isNotBlank()) {
            binding.etStreamUrl.setText(prefs.lastUrl)
        }

        binding.btnCheckUpdate.setOnClickListener {
            AppUpdater.checkForUpdates(this, lifecycleScope, showUpToDate = true)
        }

        binding.btnAppLanguage.setOnClickListener {
            showLanguagePickerDialog()
        }

        binding.btnPlayUrl.setOnClickListener {
            val url = binding.etStreamUrl.text.toString().trim()
            if (url.isEmpty()) {
                Toast.makeText(this, getString(R.string.toast_enter_url), Toast.LENGTH_SHORT).show()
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
                .setTitle(R.string.history_clear_title)
                .setMessage(R.string.history_clear_msg)
                .setPositiveButton(R.string.btn_clear_confirm) { _, _ ->
                    prefs.clearWatchHistory()
                    renderWatchHistory()
                }
                .setNegativeButton(R.string.btn_cancel, null)
                .show()
        }

        binding.btnOpenSubGuide.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.tv_guide_title)
                .setMessage(R.string.tv_guide_body)
                .setPositiveButton(R.string.btn_ok, null)
                .show()
        }
    }

    private fun showLanguagePickerDialog() {
        val currentTags = AppCompatDelegate.getApplicationLocales().toLanguageTags()
        val checkedIdx = when {
            currentTags.startsWith("en") -> 1
            currentTags.startsWith("vi") -> 2
            else -> 0
        }
        val labels = arrayOf(
            getString(R.string.lang_auto),
            getString(R.string.lang_english),
            getString(R.string.lang_vietnamese)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.lang_dialog_title)
            .setSingleChoiceItems(labels, checkedIdx) { dialog, which ->
                val locales = when (which) {
                    1 -> LocaleListCompat.forLanguageTags("en")
                    2 -> LocaleListCompat.forLanguageTags("vi")
                    else -> LocaleListCompat.getEmptyLocaleList()
                }
                AppCompatDelegate.setApplicationLocales(locales)
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_close, null)
            .show()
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
            val kindTag = if (item.isLocalFile) {
                getString(R.string.history_kind_local)
            } else {
                getString(R.string.history_kind_stream)
            }
            val progressTag = if (item.positionMs > 3000L) {
                val posStr = formatTime(item.positionMs)
                val durStr = if (item.durationMs > 0L) " / ${formatTime(item.durationMs)}" else ""
                getString(R.string.history_resume_tag, posStr, durStr)
            } else {
                ""
            }
            val timeStr = dateFmt.format(Date(item.timestampMs))
            rowBinding.tvHistoryMeta.text = "$kindTag • $timeStr$progressTag"

            if (item.subtitleLabel.isNotBlank()) {
                rowBinding.tvHistorySub.text = getString(R.string.history_last_sub, item.subtitleLabel)
                rowBinding.tvHistorySub.visibility = View.VISIBLE
            } else if (item.subtitleQuery.isNotBlank()) {
                val se = buildString {
                    if (item.subtitleSeason.isNotBlank()) append(" S${item.subtitleSeason}")
                    if (item.subtitleEpisode.isNotBlank()) append(" E${item.subtitleEpisode}")
                }
                rowBinding.tvHistorySub.text = getString(R.string.history_sub_query, "${item.subtitleQuery}$se")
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
