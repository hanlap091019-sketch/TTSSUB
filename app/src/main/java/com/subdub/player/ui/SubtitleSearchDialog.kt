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
import com.subdub.player.subtitle.SubtitleRepository
import kotlinx.coroutines.launch

class SubtitleSearchDialog(
    context: Context,
    private val scope: LifecycleCoroutineScope,
    private val prefs: PrefsManager,
    private val repository: SubtitleRepository,
    private val initialParsed: ParsedMediaQuery,
    private val onPickSubtitle: (SubtitleResult) -> Unit,
    private val onRequestTranslate: () -> Unit
) : Dialog(context) {

    private lateinit var binding: DialogSubtitleSearchBinding
    private val adapter = ResultsAdapter { result ->
        onPickSubtitle(result)
        dismiss()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogSubtitleSearchBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (context.resources.displayMetrics.widthPixels * 0.82f).toInt().coerceIn(360, 760),
                WindowManager.LayoutParams.WRAP_CONTENT
            )
        }

        binding.rvResults.layoutManager = LinearLayoutManager(context)
        binding.rvResults.adapter = adapter

        if (initialParsed.isReliable) {
            binding.etSearchQuery.setText(initialParsed.title)
        }
        initialParsed.season?.let { binding.etSeason.setText(it.toString()) }
        initialParsed.episode?.let { binding.etEpisode.setText(it.toString()) }

        binding.btnCloseSearch.setOnClickListener { dismiss() }
        binding.btnTranslateCurrent.setOnClickListener {
            onRequestTranslate()
            dismiss()
        }
        binding.btnDoSearch.setOnClickListener {
            performSearch(
                binding.etSearchQuery.text.toString(),
                binding.etSeason.text.toString().toIntOrNull(),
                binding.etEpisode.text.toString().toIntOrNull()
            )
        }

        if (initialParsed.isReliable && initialParsed.title.isNotBlank()) {
            performSearch(initialParsed.title, initialParsed.season, initialParsed.episode)
        } else {
            updateNoKeyHint()
        }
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

        val seInfo = buildString {
            if (season != null) append(" S$season")
            if (episode != null) append(" E$episode")
        }
        binding.tvSearchStatus.text = "Đang tìm phụ đề cho \"$q$seInfo\"..."
        binding.btnDoSearch.isEnabled = false
        scope.launch {
            val results = repository.search(q, "VI,EN", season = season, episode = episode)
            binding.btnDoSearch.isEnabled = true
            adapter.submit(results)
            binding.tvSearchStatus.text = if (results.isEmpty()) {
                "Không tìm thấy sub cho \"$q$seInfo\". Thử tên tiếng Anh ngắn hơn hoặc bỏ trống S/E."
            } else {
                "Tìm thấy ${results.size} phụ đề (ưu tiên tiếng Việt & đúng tập):"
            }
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
