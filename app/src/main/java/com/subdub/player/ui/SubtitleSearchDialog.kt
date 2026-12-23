package com.subdub.player.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.subdub.player.R
import com.subdub.player.data.PrefsManager
import com.subdub.player.databinding.DialogSubtitleSearchBinding
import com.subdub.player.databinding.ItemSubtitleResultBinding
import com.subdub.player.model.SubtitleResult
import com.subdub.player.subtitle.ParsedMediaQuery
import com.subdub.player.subtitle.SrtParser
import com.subdub.player.subtitle.SubtitleRepository
import kotlinx.coroutines.launch

enum class SubSourceTab {
    ALL, FREE, SUBSOURCE, SUBDL, OPENSUB
}

/**
 * Holds last search inputs, per-source results, statuses, and selected tab across dialog
 * open/close cycles so the user never loses results after a failed download.
 */
data class SubtitleSearchState(
    var query: String = "",
    var seasonText: String = "",
    var episodeText: String = "",
    var results: List<SubtitleResult> = emptyList(),
    var freeResults: List<SubtitleResult> = emptyList(),
    var subSourceResults: List<SubtitleResult> = emptyList(),
    var subDlResults: List<SubtitleResult> = emptyList(),
    var openSubResults: List<SubtitleResult> = emptyList(),
    var sourceSummary: String = "",
    var freeStatus: String = "",
    var subSourceStatus: String = "",
    var subDlStatus: String = "",
    var openSubStatus: String = "",
    var statusText: String = "",
    var selectedTab: SubSourceTab = SubSourceTab.ALL
)

class SubtitleSearchDialog(
    context: Context,
    private val scope: LifecycleCoroutineScope,
    private val prefs: PrefsManager,
    private val repository: SubtitleRepository,
    private val initialParsed: ParsedMediaQuery,
    private val searchState: SubtitleSearchState,
    private val defaultLoadAsSecondary: Boolean = false,
    private val onSubtitleLoaded: (rawText: String, label: String, isSecondary: Boolean) -> Unit,
    private val onRequestTranslate: () -> Unit
) : Dialog(context) {

    private lateinit var binding: DialogSubtitleSearchBinding
    private var isDownloading = false
    private var loadAsSecondary = defaultLoadAsSecondary

    private val adapter = ResultsAdapter { result ->
        if (!isDownloading) {
            downloadAndValidate(result)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogSubtitleSearchBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (context.resources.displayMetrics.widthPixels * 0.88f).toInt().coerceIn(360, 820),
                WindowManager.LayoutParams.WRAP_CONTENT
            )
        }

        binding.rvResults.layoutManager = LinearLayoutManager(context)
        binding.rvResults.adapter = adapter

        binding.btnTargetPrimary.setOnClickListener {
            loadAsSecondary = false
            updateTargetButtonsStyle()
        }
        binding.btnTargetSecondary.setOnClickListener {
            loadAsSecondary = true
            updateTargetButtonsStyle()
        }
        updateTargetButtonsStyle()

        binding.btnTabAll.setOnClickListener { selectTab(SubSourceTab.ALL) }
        binding.btnTabFree.setOnClickListener { selectTab(SubSourceTab.FREE) }
        binding.btnTabSubSource.setOnClickListener { selectTab(SubSourceTab.SUBSOURCE) }
        binding.btnTabSubDl.setOnClickListener { selectTab(SubSourceTab.SUBDL) }
        binding.btnTabOpenSub.setOnClickListener { selectTab(SubSourceTab.OPENSUB) }

        // Restore previous search state if present; otherwise prefill from reliable parsed title
        if (searchState.query.isNotBlank() || searchState.results.isNotEmpty()) {
            binding.etSearchQuery.setText(searchState.query)
            binding.etSeason.setText(searchState.seasonText)
            binding.etEpisode.setText(searchState.episodeText)
            updateTabLabelsAndStyle()
            renderActiveTab(keepCustomStatus = searchState.statusText.isNotBlank())
        } else {
            if (initialParsed.isReliable) {
                binding.etSearchQuery.setText(initialParsed.title)
            }
            initialParsed.season?.let { binding.etSeason.setText(it.toString()) }
            initialParsed.episode?.let { binding.etEpisode.setText(it.toString()) }
            updateTabLabelsAndStyle()

            if (initialParsed.isReliable && initialParsed.title.isNotBlank()) {
                performSearch(initialParsed.title, initialParsed.season, initialParsed.episode)
            } else {
                updateNoKeyHint()
            }
        }

        binding.btnCloseSearch.setOnClickListener {
            saveInputsToState()
            dismiss()
        }
        binding.btnTranslateCurrent.setOnClickListener {
            saveInputsToState()
            onRequestTranslate()
            dismiss()
        }
        binding.btnDoSearch.setOnClickListener {
            saveInputsToState()
            performSearch(
                binding.etSearchQuery.text.toString(),
                binding.etSeason.text.toString().toIntOrNull(),
                binding.etEpisode.text.toString().toIntOrNull()
            )
        }
    }

    private fun updateTargetButtonsStyle() {
        val white = ContextCompat.getColor(context, R.color.text_primary)
        val gray = ContextCompat.getColor(context, R.color.text_secondary)
        val gold = ContextCompat.getColor(context, R.color.accent_warm)

        if (!loadAsSecondary) {
            binding.btnTargetPrimary.setBackgroundResource(R.drawable.btn_tab_active)
            binding.btnTargetPrimary.setTextColor(white)
            binding.btnTargetPrimary.setTypeface(null, Typeface.BOLD)
            binding.btnTargetPrimary.text = "✓ Nạp Sub 1 (Chính • AI đọc)"

            binding.btnTargetSecondary.setBackgroundResource(R.drawable.btn_focus_bg)
            binding.btnTargetSecondary.setTextColor(gold)
            binding.btnTargetSecondary.setTypeface(null, Typeface.NORMAL)
            binding.btnTargetSecondary.text = "Nạp Sub 2 (Song ngữ)"
        } else {
            binding.btnTargetPrimary.setBackgroundResource(R.drawable.btn_focus_bg)
            binding.btnTargetPrimary.setTextColor(gray)
            binding.btnTargetPrimary.setTypeface(null, Typeface.NORMAL)
            binding.btnTargetPrimary.text = "Nạp Sub 1 (Chính • AI đọc)"

            binding.btnTargetSecondary.setBackgroundResource(R.drawable.btn_tab_active)
            binding.btnTargetSecondary.setTextColor(gold)
            binding.btnTargetSecondary.setTypeface(null, Typeface.BOLD)
            binding.btnTargetSecondary.text = "✓ Nạp Sub 2 (Song ngữ)"
        }
    }

    private fun selectTab(tab: SubSourceTab) {
        searchState.selectedTab = tab
        updateTabLabelsAndStyle()
        renderActiveTab(keepCustomStatus = false)
    }

    private fun updateTabLabelsAndStyle() {
        binding.btnTabAll.text = "Tất cả (${searchState.results.size})"
        binding.btnTabFree.text = "Free (${searchState.freeResults.size})"
        binding.btnTabSubSource.text = "SubSource (${searchState.subSourceResults.size})"
        binding.btnTabSubDl.text = "SubDL (${searchState.subDlResults.size})"
        binding.btnTabOpenSub.text = "OpenSub (${searchState.openSubResults.size})"

        val tabButtons: List<Pair<SubSourceTab, Button>> = listOf(
            SubSourceTab.ALL to binding.btnTabAll,
            SubSourceTab.FREE to binding.btnTabFree,
            SubSourceTab.SUBSOURCE to binding.btnTabSubSource,
            SubSourceTab.SUBDL to binding.btnTabSubDl,
            SubSourceTab.OPENSUB to binding.btnTabOpenSub
        )

        val white = ContextCompat.getColor(context, R.color.text_primary)
        val gray = ContextCompat.getColor(context, R.color.text_secondary)

        tabButtons.forEach { (tab, btn) ->
            val active = tab == searchState.selectedTab
            btn.setBackgroundResource(if (active) R.drawable.btn_tab_active else R.drawable.btn_focus_bg)
            btn.setTextColor(if (active) white else gray)
            btn.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun renderActiveTab(keepCustomStatus: Boolean) {
        val list = when (searchState.selectedTab) {
            SubSourceTab.ALL -> searchState.results
            SubSourceTab.FREE -> searchState.freeResults
            SubSourceTab.SUBSOURCE -> searchState.subSourceResults
            SubSourceTab.SUBDL -> searchState.subDlResults
            SubSourceTab.OPENSUB -> searchState.openSubResults
        }
        adapter.submit(list)

        if (keepCustomStatus && searchState.statusText.isNotBlank()) {
            binding.tvSearchStatus.text = searchState.statusText
            return
        }

        val viCount = list.count { it.language.startsWith("VI", ignoreCase = true) }
        val otherCount = list.size - viCount

        val status = when (searchState.selectedTab) {
            SubSourceTab.ALL -> {
                if (list.isEmpty()) {
                    "Chưa có kết quả [${searchState.sourceSummary.ifBlank { "bấm Tìm" }}]."
                } else {
                    "Tất cả: $viCount VI + $otherCount EN [${searchState.sourceSummary}]"
                }
            }
            SubSourceTab.FREE -> {
                val st = searchState.freeStatus.ifBlank { "Free (không cần key)" }
                if (list.isEmpty()) "$st — thử gõ tên tiếng Anh chuẩn hoặc mã IMDb (tt...)."
                else "Nguồn Free (không giới hạn): $viCount VI + $otherCount EN ($st)"
            }
            SubSourceTab.SUBSOURCE -> {
                val st = searchState.subSourceStatus.ifBlank { "SubSource" }
                if (prefs.subSourceApiKey.isBlank()) {
                    "SubSource chưa có API key -> vào [Cài đặt] dán key miễn phí (7200 lượt/ngày tại subsource.net/dashboard/api)."
                } else if (list.isEmpty()) {
                    "$st — không có kết quả trên SubSource."
                } else {
                    "Nguồn SubSource: $viCount VI + $otherCount EN ($st)"
                }
            }
            SubSourceTab.SUBDL -> {
                val st = searchState.subDlStatus.ifBlank { "SubDL" }
                if (prefs.subDlApiKey.isBlank()) {
                    "SubDL chưa có API key -> vào [Cài đặt] dán key miễn phí tại subdl.com/panel/api."
                } else if (list.isEmpty()) {
                    "$st — không có kết quả trên SubDL."
                } else {
                    "Nguồn SubDL: $viCount VI + $otherCount EN ($st)"
                }
            }
            SubSourceTab.OPENSUB -> {
                val st = searchState.openSubStatus.ifBlank { "OpenSubtitles" }
                if (prefs.openSubtitlesApiKey.isBlank()) {
                    "OpenSub chưa có API key -> vào [Cài đặt] dán key (hoặc dùng tab Free không cần key)."
                } else if (list.isEmpty()) {
                    "$st — không có kết quả trên OpenSubtitles."
                } else {
                    "Nguồn OpenSubtitles: $viCount VI + $otherCount EN ($st)"
                }
            }
        }
        searchState.statusText = status
        binding.tvSearchStatus.text = status
    }

    private fun saveInputsToState() {
        searchState.query = binding.etSearchQuery.text.toString().trim()
        searchState.seasonText = binding.etSeason.text.toString().trim()
        searchState.episodeText = binding.etEpisode.text.toString().trim()
    }

    private fun updateNoKeyHint() {
        binding.tvSearchStatus.text =
            "Nhập tên tiếng Anh hoặc mã IMDb (tt...) + S/E nếu phim bộ rồi bấm Tìm (tab Free không cần key!)."
    }

    private fun performSearch(query: String, season: Int?, episode: Int?) {
        val q = query.trim()
        if (q.isEmpty()) return

        saveInputsToState()

        val seInfo = buildString {
            if (season != null) append(" S$season")
            if (episode != null) append(" E$episode")
        }
        binding.tvSearchStatus.text = "Đang tìm song song 4 nguồn cho \"$q$seInfo\"..."
        binding.btnDoSearch.isEnabled = false
        scope.launch {
            val outcome = repository.searchWithDiagnostics(
                query = q,
                languages = "VI,EN",
                season = season,
                episode = episode,
                isManualQuery = true
            )
            binding.btnDoSearch.isEnabled = true

            searchState.results = outcome.results
            searchState.freeResults = outcome.freeResults
            searchState.subSourceResults = outcome.subSourceResults
            searchState.subDlResults = outcome.subDlResults
            searchState.openSubResults = outcome.openSubResults
            searchState.sourceSummary = outcome.sourceSummary
            searchState.freeStatus = outcome.freeStatus
            searchState.subSourceStatus = outcome.subSourceStatus
            searchState.subDlStatus = outcome.subDlStatus
            searchState.openSubStatus = outcome.openSubStatus
            searchState.statusText = ""

            updateTabLabelsAndStyle()
            renderActiveTab(keepCustomStatus = false)
        }
    }

    /**
     * Downloads and validates the selected subtitle while keeping the dialog open.
     * On failure, stays on the list and shows the exact reason so the user can pick another row immediately.
     */
    private fun downloadAndValidate(result: SubtitleResult) {
        isDownloading = true
        binding.btnDoSearch.isEnabled = false
        binding.tvSearchStatus.text = "Đang tải [${result.language} • ${result.source}]: ${result.title.take(45)}..."

        scope.launch {
            val outcome = repository.downloadSubtitleOutcome(result)
            isDownloading = false
            binding.btnDoSearch.isEnabled = true

            val rawText = outcome.text
            if (rawText.isNullOrBlank()) {
                val err = outcome.error ?: "Không tải được file"
                val msg = "Lỗi tải: $err — hãy bấm chọn dòng khác hoặc đổi tab nguồn!"
                searchState.statusText = msg
                binding.tvSearchStatus.text = msg
                return@launch
            }

            val parsedCues = SrtParser.parse(rawText)
            if (parsedCues.isEmpty()) {
                val msg = "File sub này rỗng hoặc sai định dạng — hãy bấm chọn dòng khác!"
                searchState.statusText = msg
                binding.tvSearchStatus.text = msg
                return@launch
            }

            saveInputsToState()
            onSubtitleLoaded(rawText, "${result.language} - ${result.title}", loadAsSecondary)
            dismiss()
        }
    }

    private class ResultsAdapter(
        private val onClick: (SubtitleResult) -> Unit
    ) : RecyclerView.Adapter<ResultsAdapter.VH>() {

        private val items = mutableListOf<SubtitleResult>()

        fun submit(list: List<SubtitleResult>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemSubtitleResultBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.binding.tvSubTitle.text = item.title
            holder.binding.tvSubMeta.text = "${item.language}  •  ${item.source}"
            holder.binding.root.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        class VH(val binding: ItemSubtitleResultBinding) : RecyclerView.ViewHolder(binding.root)
    }
}
