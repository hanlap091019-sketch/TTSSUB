package com.subdub.player.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.SeekBar
import android.widget.TextView
import com.subdub.player.data.LanConfigServer
import com.subdub.player.data.PrefsManager
import com.subdub.player.databinding.DialogSettingsBinding
import com.subdub.player.tts.EdgeTtsClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID

class SettingsDialog(
    context: Context,
    private val prefs: PrefsManager,
    private val onSaved: (() -> Unit)? = null
) : Dialog(context) {

    private lateinit var binding: DialogSettingsBinding
    private var lanServer: LanConfigServer? = null
    private val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var testPlayer: MediaPlayer? = null
    private var previewSystemTts: TextToSpeech? = null
    private var previewSystemTtsReady = false

    private data class SystemVoiceItem(val name: String, val label: String)
    private val systemVoices = mutableListOf<SystemVoiceItem>()
    private var ignoreSpinnerSelection = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (context.resources.displayMetrics.widthPixels * 0.88f).toInt().coerceIn(340, 720),
                WindowManager.LayoutParams.WRAP_CONTENT
            )
        }

        lanServer = LanConfigServer(context, prefs) {
            binding.root.post {
                loadPrefsIntoUi()
                onSaved?.invoke()
            }
        }
        val lanUrl = lanServer?.start()
        binding.tvLanConfigUrl.text = if (!lanUrl.isNullOrBlank()) {
            "Nhập Key từ ĐT (cùng Wi-Fi):\nMở trình duyệt → $lanUrl"
        } else {
            "Không mở được cổng Wi-Fi (hãy kiểm tra kết nối mạng)."
        }

        populateSystemVoicesPlaceholder()
        initSystemTtsVoiceDiscovery()
        loadPrefsIntoUi()

        binding.spinnerSystemVoice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (ignoreSpinnerSelection) return
                if (position in systemVoices.indices && systemVoices[position].name.isNotBlank()) {
                    binding.rbSystemTts.isChecked = true
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.btnTestVoice.setOnClickListener {
            val testText = "Xin chào, giọng đọc tiếng Việt đang hoạt động rất mượt mà."
            val checkedId = binding.rgVoice.checkedRadioButtonId

            if (checkedId == binding.rbSystemTts.id) {
                testSystemTtsVoice(testText)
                return@setOnClickListener
            }

            val isGoogle = checkedId == binding.rbGoogleBac.id
            val selectedVoice = if (checkedId == binding.rbNamMinh.id) {
                PrefsManager.VOICE_NAM_MINH
            } else {
                PrefsManager.VOICE_HOAI_MY
            }
            val label = if (isGoogle) "Google TTS" else "Edge AI ($selectedVoice)"

            binding.btnTestVoice.isEnabled = false
            binding.tvTestVoiceStatus.text = "Đang kết nối $label..."
            dialogScope.launch {
                val client = EdgeTtsClient(context.cacheDir)
                val file = if (isGoogle) {
                    client.synthesizeViaGoogleFallback(testText, "vi")
                } else {
                    client.synthesizeToFile(
                        text = testText,
                        voice = selectedVoice,
                        ratePercent = 5
                    )
                }
                binding.btnTestVoice.isEnabled = true
                if (file != null && file.exists()) {
                    binding.tvTestVoiceStatus.text = "OK! Đang phát thử $label..."
                    runCatching {
                        testPlayer?.release()
                        testPlayer = MediaPlayer().apply {
                            setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build()
                            )
                            setDataSource(file.absolutePath)
                            prepare()
                            setVolume(1.0f, 1.0f)
                            setOnCompletionListener {
                                it.release()
                                if (testPlayer === it) testPlayer = null
                                binding.tvTestVoiceStatus.text = "$label hoạt động tốt!"
                            }
                            start()
                        }
                    }.onFailure { e ->
                        binding.tvTestVoiceStatus.text = "Lỗi phát MP3: ${e.message}"
                    }
                } else {
                    binding.tvTestVoiceStatus.text = "Lỗi: ${client.lastError ?: "Không rõ"}"
                }
            }
        }

        binding.seekDuck.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.tvDuckLabel.text = "Âm lượng phim khi AI nói (Ducking): $progress%"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.seekRate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val rate = 0.75f + progress / 100f
                binding.tvRateLabel.text = String.format(Locale.US, "Tốc độ đọc cơ bản: %.2fx", rate)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.btnCancelSettings.setOnClickListener { dismiss() }
        binding.btnSaveSettings.setOnClickListener {
            when (binding.rgVoice.checkedRadioButtonId) {
                binding.rbSystemTts.id -> {
                    prefs.ttsEngine = "system"
                }
                binding.rbGoogleBac.id -> {
                    prefs.ttsEngine = "google"
                }
                binding.rbNamMinh.id -> {
                    prefs.ttsEngine = "edge"
                    prefs.edgeVoice = PrefsManager.VOICE_NAM_MINH
                }
                else -> {
                    prefs.ttsEngine = "edge"
                    prefs.edgeVoice = PrefsManager.VOICE_HOAI_MY
                }
            }

            val spIdx = binding.spinnerSystemVoice.selectedItemPosition
            if (spIdx in systemVoices.indices) {
                prefs.systemTtsVoice = systemVoices[spIdx].name
            }

            prefs.duckVolume = binding.seekDuck.progress / 100f
            prefs.baseSpeechRate = 0.75f + binding.seekRate.progress / 100f
            prefs.autoSearchSub = binding.cbAutoSearch.isChecked
            prefs.showSubtitleText = binding.cbShowSubText.isChecked
            prefs.subDlApiKey = binding.etSubDlKey.text.toString()
            prefs.openSubtitlesApiKey = binding.etOpenSubKey.text.toString()
            prefs.geminiApiKey = binding.etGeminiKey.text.toString()

            onSaved?.invoke()
            dismiss()
        }
    }

    private fun populateSystemVoicesPlaceholder() {
        systemVoices.clear()
        systemVoices.add(SystemVoiceItem("", "Mặc định tiếng Việt của máy (đang quét giọng...)"))
        bindSystemVoiceSpinner()
    }

    private fun initSystemTtsVoiceDiscovery() {
        previewSystemTts = TextToSpeech(context.applicationContext) { status ->
            if (status != TextToSpeech.SUCCESS) return@TextToSpeech
            previewSystemTtsReady = true
            val tts = previewSystemTts ?: return@TextToSpeech
            val viVoices: List<Voice> = runCatching {
                tts.voices
                    ?.filter { it.locale?.language.equals("vi", ignoreCase = true) }
                    ?.sortedWith(
                        compareBy<Voice> { it.isNetworkConnectionRequired }
                            .thenBy { it.name }
                    )
                    .orEmpty()
            }.getOrDefault(emptyList())

            binding.root.post {
                if (!isShowing) return@post
                systemVoices.clear()
                systemVoices.add(SystemVoiceItem("", "Mặc định tiếng Việt của hệ thống"))
                viVoices.forEachIndexed { index, v ->
                    val shortCode = v.name
                        .removePrefix("vi-vn-x-")
                        .removePrefix("vi-VN-")
                    val mode = if (v.isNetworkConnectionRequired) "Online" else "Offline"
                    systemVoices.add(
                        SystemVoiceItem(
                            name = v.name,
                            label = "Giọng máy #${index + 1} ($shortCode • $mode)"
                        )
                    )
                }
                bindSystemVoiceSpinner()
            }
        }
    }

    private fun bindSystemVoiceSpinner() {
        ignoreSpinnerSelection = true
        val labels = systemVoices.map { it.label }
        val adapter = object : ArrayAdapter<String>(
            context,
            android.R.layout.simple_spinner_item,
            labels
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                tv.setTextColor(Color.WHITE)
                tv.textSize = 13f
                return tv
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getDropDownView(position, convertView, parent) as TextView
                tv.setBackgroundColor(Color.parseColor("#0F172A"))
                tv.setTextColor(Color.WHITE)
                tv.textSize = 13f
                tv.setPadding(24, 20, 24, 20)
                return tv
            }
        }
        binding.spinnerSystemVoice.adapter = adapter
        val savedIdx = systemVoices.indexOfFirst { it.name == prefs.systemTtsVoice }
        if (savedIdx >= 0) {
            binding.spinnerSystemVoice.setSelection(savedIdx, false)
        }
        binding.spinnerSystemVoice.post { ignoreSpinnerSelection = false }
    }

    private fun testSystemTtsVoice(testText: String) {
        val tts = previewSystemTts
        if (tts == null || !previewSystemTtsReady) {
            binding.tvTestVoiceStatus.text = "TTS máy đang khởi tạo, bấm thử lại sau 1 giây..."
            return
        }
        val idx = binding.spinnerSystemVoice.selectedItemPosition
        val chosen = systemVoices.getOrNull(idx)
        if (chosen != null && chosen.name.isNotBlank()) {
            val matched = runCatching { tts.voices?.firstOrNull { it.name == chosen.name } }.getOrNull()
            if (matched != null) {
                tts.voice = matched
            }
        } else {
            tts.setLanguage(Locale("vi", "VN"))
        }
        val rate = 0.75f + binding.seekRate.progress / 100f
        tts.setSpeechRate(rate.coerceIn(0.75f, 1.6f))
        tts.speak(testText, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
        binding.tvTestVoiceStatus.text = "Đang đọc thử: ${chosen?.label ?: "TTS mặc định"}"
    }

    private fun loadPrefsIntoUi() {
        when {
            prefs.ttsEngine == "system" -> binding.rbSystemTts.isChecked = true
            prefs.ttsEngine == "google" -> binding.rbGoogleBac.isChecked = true
            prefs.edgeVoice == PrefsManager.VOICE_NAM_MINH -> binding.rbNamMinh.isChecked = true
            else -> binding.rbHoaiMy.isChecked = true
        }

        val savedIdx = systemVoices.indexOfFirst { it.name == prefs.systemTtsVoice }
        if (savedIdx >= 0) {
            ignoreSpinnerSelection = true
            binding.spinnerSystemVoice.setSelection(savedIdx, false)
            binding.spinnerSystemVoice.post { ignoreSpinnerSelection = false }
        }

        val duckPct = (prefs.duckVolume * 100).toInt().coerceIn(0, 100)
        binding.seekDuck.progress = duckPct
        binding.tvDuckLabel.text = "Âm lượng phim khi AI nói (Ducking): $duckPct%"

        val rateProgress = ((prefs.baseSpeechRate - 0.75f) * 100f).toInt().coerceIn(0, 85)
        binding.seekRate.progress = rateProgress
        binding.tvRateLabel.text = String.format(Locale.US, "Tốc độ đọc cơ bản: %.2fx", prefs.baseSpeechRate)

        binding.cbAutoSearch.isChecked = prefs.autoSearchSub
        binding.cbShowSubText.isChecked = prefs.showSubtitleText

        binding.etSubDlKey.setText(prefs.subDlApiKey)
        binding.etOpenSubKey.setText(prefs.openSubtitlesApiKey)
        binding.etGeminiKey.setText(prefs.geminiApiKey)
    }

    override fun onStop() {
        super.onStop()
        runCatching { testPlayer?.release() }
        testPlayer = null
        runCatching { previewSystemTts?.shutdown() }
        previewSystemTts = null
        dialogScope.cancel()
        lanServer?.release()
        lanServer = null
    }
}
