package com.subdub.player.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.view.WindowManager
import android.widget.SeekBar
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

class SettingsDialog(
    context: Context,
    private val prefs: PrefsManager,
    private val onSaved: (() -> Unit)? = null
) : Dialog(context) {

    private lateinit var binding: DialogSettingsBinding
    private var lanServer: LanConfigServer? = null
    private val dialogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var testPlayer: MediaPlayer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                (context.resources.displayMetrics.widthPixels * 0.85f).toInt().coerceIn(340, 680),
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

        loadPrefsIntoUi()

        binding.btnTestVoice.setOnClickListener {
            val testText = "Xin chào, giọng đọc AI đang hoạt động rất mượt mà."
            val checkedId = binding.rgVoice.checkedRadioButtonId
            if (checkedId == binding.rbSystemTts.id) {
                binding.tvTestVoiceStatus.text = "TTS mặc định dùng giọng offline có sẵn trong máy Android."
                return@setOnClickListener
            }

            val isGoogle = checkedId == binding.rbGoogleBac.id
            val selectedVoice = when (checkedId) {
                binding.rbNamMinh.id -> PrefsManager.VOICE_NAM_MINH
                binding.rbEmmaMulti.id -> PrefsManager.VOICE_EMMA_MULTI
                binding.rbAndrewMulti.id -> PrefsManager.VOICE_ANDREW_MULTI
                else -> PrefsManager.VOICE_HOAI_MY
            }
            val label = if (isGoogle) "Google TTS (Giọng Bắc)" else "Edge AI ($selectedVoice)"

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
                binding.rbEmmaMulti.id -> {
                    prefs.ttsEngine = "edge"
                    prefs.edgeVoice = PrefsManager.VOICE_EMMA_MULTI
                }
                binding.rbAndrewMulti.id -> {
                    prefs.ttsEngine = "edge"
                    prefs.edgeVoice = PrefsManager.VOICE_ANDREW_MULTI
                }
                else -> {
                    prefs.ttsEngine = "edge"
                    prefs.edgeVoice = PrefsManager.VOICE_HOAI_MY
                }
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

    private fun loadPrefsIntoUi() {
        when {
            prefs.ttsEngine == "system" -> binding.rbSystemTts.isChecked = true
            prefs.ttsEngine == "google" -> binding.rbGoogleBac.isChecked = true
            prefs.edgeVoice == PrefsManager.VOICE_NAM_MINH -> binding.rbNamMinh.isChecked = true
            prefs.edgeVoice == PrefsManager.VOICE_EMMA_MULTI -> binding.rbEmmaMulti.isChecked = true
            prefs.edgeVoice == PrefsManager.VOICE_ANDREW_MULTI -> binding.rbAndrewMulti.isChecked = true
            else -> binding.rbHoaiMy.isChecked = true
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
        dialogScope.cancel()
        lanServer?.release()
        lanServer = null
    }
}
