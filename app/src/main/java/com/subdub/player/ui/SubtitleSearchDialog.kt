package com.subdub.player.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.WindowManager
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.subdub.player.data.PrefsManager
import com.subdub.player.databinding.DialogSubtitleSearchBinding
import com.subdub.player.databinding.ItemSubtitleResultBinding
import com.subdub.player.model.SubtitleResult
import com.subdub.player.subtitle.ParsedMediaQuery
import com.subdub.player.subtitle.SrtParser
import com.subdub.player.subtitle.SubtitleRepository
import kotlinx.coroutines.launch

/**
 * Holds last search inputs and results across dialog open/close cycles
 * so the user never has to retype after a failed subtitle download.
 */
data class SubtitleSearchState(
    var query: String = "",
    var seasonText: String = "",
    var episodeText: String = "",
    var results: List<SubtitleResult> = emptyList(),
    var statusText: String = ""
)

class SubtitleSearchDialog(
    context: Context,
    private val scope: LifecycleCoroutineScope,
    private val prefs: PrefsManager,
    private val repository: SubtitleRepository,
    private val initialParsed: ParsedMediaQuery,
    private val searchState: SubtitleSearchState,
    private val onSubtitleLoaded: (rawText: String, label: String) -> Unit,
    private val onRequestTranslate: () -> Unit
) : Dialog(context) {

    private lateinit var binding: DialogSubtitleSearchBinding
    private var isDownloading = false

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
                (context.resources.displayMetrics.widthPixels * 0.84f).toInt().coerceIn(360, 780),
                WindowManager.LayoutParams.WRAP_CONTENT
            )
        }

        binding.rvResults.layoutManager = LinearLayoutManager(context)
        binding.rvResults.adapter = adapter

        // Restore previous search state if present; otherwise prefill from reliable parsed title
        if (searchState.query.isNotBlank() || searchState.results.isNotEmpty()) {
            binding.etSearchQuery.setText(searchState.query)
            binding.etSeason.setText(searchState.seasonText)
            binding.etEpisode.setText(searchState.episodeText)
            adapter.submit(searchState.results)
            binding.tvSearchStatus.text = searchState.statusText.ifBlank {
                "Kết quả tìm trước đó (${searchState.results.size} phụ đề):"
            }
        } else {
            if (initialParsed.isReliable) {
                binding.etSearchQuery.setText(initialParsed.title)
            }
            initialParsed.season?.let { binding.etSeason.setText(it.toString()) }
            initialParsed.episode?.let { binding.etEpisode.setText(it.toString()) }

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

    private fun saveInputsToState() {
        searchState.query = binding.etSearchQuery.text.toString().trim()
        searchState.seasonText = binding.etSeason.text.toString().trim()
        searchState.episodeText = binding.etEpisode.text.toString().trim()
    }

    private fun updateNoKeyHint() {
        if (prefs.subDlApiKey.isBlank() && prefs.openSubtitlesApiKey.isBlank()) {
            binding.tvSearchStatus.text = "Chưa nhập API key SubDL hoặc OpenSubtitles trong Cài đặt."
        } else {
            binding.tvSearchStatus.text = "Nhập tên tiếng Anh của phim (và ô S / E nếu là phim bộ) rồi bấm Tìm."
        }
    }

    private fun performSearch(query: String, season: Int?, episode: Int?) {
        if (prefs.subDlApiKey.isBlank() && prefs.openSubtitlesApiKey.isBlank()) {
            binding.tvSearchStatus.text = "Vào [Cài đặt] dán API key miễn phí của SubDL hoặc OpenSubtitles trước nhé."
            return
        }
        val q = query.trim()
        if (q.isEmpty()) return

        saveInputsToState()

        val seInfo = buildString {
            if (season != null) append(" S$season")
            if (episode != null) append(" E$episode")
        }
        binding.tvSearchStatus.text = "Đang tìm phụ đề cho \"$q$seInfo\"..."
        binding.btnDoSearch.isEnabled = false
        scope.launch {
            val results = repository.search(q, "VI,EN", season = season, episode = episode)
            binding.btnDoSearch.isEnabled = true
            searchState.results = results
            adapter.submit(results)
            val viCount = results.count { it.language.startsWith("VI", ignoreCase = true) }
            val otherCount = results.size - viCount
            val status = if (results.isEmpty()) {
                "Không tìm thấy sub cho \"$q$seInfo\". Thử tên tiếng Anh ngắn hơn hoặc bỏ trống S/E."
            } else {
                "Tìm thấy $viCount sub Việt + $otherCount sub Anh (ưu tiên tiếng Việt lên đầu):"
            }
            searchState.statusText = status
            binding.tvSearchStatus.text = status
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
                val msg = "Lỗi tải: $err — hãy bấm chọn dòng khác bên dưới!"
                searchState.statusText = msg
                binding.tvSearchStatus.text = msg
                return@launch
            }

            val parsedCues = SrtParser.parse(rawText)
            if (parsedCues.isEmpty()) {
                val msg = "File sub này rỗng hoặc sai định dạng — hãy bấm chọn dòng khác bên dưới!"
                searchState.statusText = msg
                binding.tvSearchStatus.text = msg
                return@launch
            }

            saveInputsToState()
            onSubtitleLoaded(rawText, "${result.language} - ${result.title}")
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
