package com.subdub.player.ui

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.view.WindowManager
import android.widget.SeekBar
import androidx.appcompat.app.AlertDialog
import com.subdub.player.data.LanConfigServer
import com.subdub.player.data.PrefsManager
import com.subdub.player.databinding.DialogSettingsBinding
import com.subdub.player.tts.EdgeTtsClient
import com.subdub.player.tts.SystemTtsHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
    private var previewEngineLabel = "TTS máy"

    private data class SystemVoiceItem(val name: String, val label: String)
    private val systemVoices = mutableListOf<SystemVoiceItem>()
    private var selectedSystemVoiceName: String = ""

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

        selectedSystemVoiceName = prefs.systemTtsVoice
        loadPrefsIntoUi()
        initSystemTtsVoiceDiscovery()

        binding.btnPickSystemVoice.setOnClickListener {
            openSystemVoicePickerDialog()
        }

        binding.btnOpenTtsSettings.setOnClickListener {
            val opened = runCatching {
                context.startActivity(
                    Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                true
            }.getOrDefault(false)
            if (!opened) {
                runCatching {
                    context.startActivity(
                        Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
            binding.tvTestVoiceStatus.text =
                "Trong Cài đặt TTS máy: chọn Google Speech -> bấm bánh răng -> Cài đặt dữ liệu giọng nói -> Tiếng Việt!"
        }

        binding.btnTestVoice.setOnClickListener {
            val testText = "Xin chào, giọng đọc tiếng Việt đang hoạt động rất mượt mà."
            val checkedId = binding.rgVoice.checkedRadioButtonId

            if (checkedId == binding.rbSystemTts.id) {
                speakSystemTtsSample(selectedSystemVoiceName, testText)
                return@setOnClickListener
            }

            val isGoogle = checkedId == binding.rbGoogleBac.id
            val selectedVoice = if (checkedId == binding.rbNamMinh.id) {
                PrefsManager.VOICE_NAM_MINH
            } else {
                PrefsManager.VOICE_HOAI_MY
            }
            val label = if (isGoogle) "Google Translate TTS" else "Edge AI ($selectedVoice)"

            binding.btnTestVoice.isEnabled = false
            binding.tvTestVoiceStatus.text = "Đang kết nối $label..."
            dialogScope.launch {
                val client = EdgeTtsClient(context.cacheDir)
                val (file, errMsg) = try {
                    val f = if (isGoogle) {
                        client.synthesizeViaGoogleFallback(testText, "vi")
                    } else {
                        client.synthesizeToFile(
                            text = testText,
                            voice = selectedVoice,
                            ratePercent = 5
                        )
                    }
                    f to client.lastError
                } finally {
                    client.close()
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
                    binding.tvTestVoiceStatus.text = "Lỗi: ${errMsg ?: "Không rõ"}"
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

            prefs.systemTtsVoice = selectedSystemVoiceName
            prefs.duckVolume = binding.seekDuck.progress / 100f
            prefs.baseSpeechRate = 0.75f + binding.seekRate.progress / 100f
            prefs.autoSearchSub = binding.cbAutoSearch.isChecked
            prefs.showSubtitleText = binding.cbShowSubText.isChecked
            prefs.subDlApiKey = binding.etSubDlKey.text.toString()
            prefs.subSourceApiKey = binding.etSubSourceKey.text.toString()
            prefs.openSubtitlesApiKey = binding.etOpenSubKey.text.toString()
            prefs.geminiApiKey = binding.etGeminiKey.text.toString()

            onSaved?.invoke()
            dismiss()
        }
    }

    private fun initSystemTtsVoiceDiscovery() {
        previewSystemTts = SystemTtsHelper.create(context) { tts, engineLabel, success ->
            previewSystemTts = tts
            previewEngineLabel = engineLabel
            previewSystemTtsReady = success

            binding.root.post {
                if (!isShowing) return@post
                refreshSystemVoiceList(announceStatus = true)
                // Some Google Speech builds finish populating voices ~500ms after setLanguage
                if (success && systemVoices.size <= 1) {
                    dialogScope.launch {
                        delay(650L)
                        if (isShowing) refreshSystemVoiceList(announceStatus = true)
                    }
                }
            }
        }
    }

    private fun refreshSystemVoiceList(announceStatus: Boolean) {
        val tts = previewSystemTts
        val viVoices = if (tts != null && previewSystemTtsReady) {
            SystemTtsHelper.listVietnameseVoices(tts)
        } else {
            emptyList()
        }

        systemVoices.clear()
        systemVoices.add(SystemVoiceItem("", "$previewEngineLabel: Mặc định Tiếng Việt"))
        viVoices.forEachIndexed { index, v ->
            val shortCode = v.name
                .removePrefix("vi-vn-x-")
                .removePrefix("vi-VN-")
            val mode = if (v.isNetworkConnectionRequired) "Online" else "Offline"
            systemVoices.add(
                SystemVoiceItem(
                    name = v.name,
                    label = "Giọng #${index + 1} ($shortCode • $mode)"
                )
            )
        }

        updateSystemVoiceButtonLabel(viVoices.size)
        if (announceStatus) {
            binding.tvTestVoiceStatus.text = when {
                !previewSystemTtsReady ->
                    "Chưa kết nối được TTS máy -> bấm [⚙ Cài đặt TTS máy] chọn Google Speech."
                viVoices.isEmpty() ->
                    "$previewEngineLabel chưa có danh sách giọng Việt phụ -> bấm [⚙ Cài đặt TTS máy] tải gói Tiếng Việt."
                else ->
                    "$previewEngineLabel: có ${viVoices.size} giọng Tiếng Việt! Bấm nút chọn giọng ở trên để nghe thử từng giọng."
            }
        }
    }

    private fun updateSystemVoiceButtonLabel(voiceCount: Int) {
        val currentLabel = systemVoices.firstOrNull { it.name == selectedSystemVoiceName }?.label
            ?: if (selectedSystemVoiceName.isNotBlank()) selectedSystemVoiceName else "$previewEngineLabel: Mặc định Tiếng Việt"
        val countHint = if (voiceCount > 0) " [$voiceCount giọng]" else ""
        binding.btnPickSystemVoice.text = "🎙 $currentLabel$countHint  ▾"
    }

    private fun openSystemVoicePickerDialog() {
        refreshSystemVoiceList(announceStatus = false)
        if (!previewSystemTtsReady) {
            binding.tvTestVoiceStatus.text = "TTS máy chưa sẵn sàng — hãy bấm [⚙ Cài đặt TTS máy] trước."
            return
        }
        if (systemVoices.size <= 1) {
            binding.tvTestVoiceStatus.text =
                "$previewEngineLabel chỉ có 1 giọng mặc định. Vào [⚙ Cài đặt TTS máy] -> Cài đặt dữ liệu giọng nói -> Tiếng Việt để tải thêm giọng Bắc/Nam!"
            return
        }

        val labels = systemVoices.map { it.label }.toTypedArray()
        var checkedIdx = systemVoices.indexOfFirst { it.name == selectedSystemVoiceName }.coerceAtLeast(0)

        AlertDialog.Builder(context)
            .setTitle("Chọn giọng $previewEngineLabel (bấm để nghe thử)")
            .setSingleChoiceItems(labels, checkedIdx) { _, which ->
                checkedIdx = which
                val item = systemVoices[which]
                selectedSystemVoiceName = item.name
                binding.rbSystemTts.isChecked = true
                updateSystemVoiceButtonLabel(systemVoices.size - 1)
                speakSystemTtsSample(
                    item.name,
                    "Xin chào, đây là giọng tiếng Việt số ${if (which == 0) "mặc định" else which}."
                )
            }
            .setPositiveButton("Chọn giọng này") { dialog, _ ->
                val item = systemVoices.getOrNull(checkedIdx)
                if (item != null) {
                    selectedSystemVoiceName = item.name
                    binding.rbSystemTts.isChecked = true
                    updateSystemVoiceButtonLabel(systemVoices.size - 1)
                }
                dialog.dismiss()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun speakSystemTtsSample(voiceName: String, testText: String) {
        val tts = previewSystemTts
        if (tts == null || !previewSystemTtsReady) {
            binding.tvTestVoiceStatus.text = "TTS máy chưa kết nối được — hãy bấm [⚙ Cài đặt TTS máy]."
            return
        }
        if (voiceName.isNotBlank()) {
            val matched = runCatching { tts.voices?.firstOrNull { it.name == voiceName } }.getOrNull()
            if (matched != null) {
                tts.voice = matched
            } else {
                tts.setLanguage(Locale("vi", "VN"))
            }
        } else {
            tts.setLanguage(Locale("vi", "VN"))
        }
        val rate = 0.75f + binding.seekRate.progress / 100f
        tts.setSpeechRate(rate.coerceIn(0.75f, 1.6f))
        val rc = tts.speak(testText, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
        val label = systemVoices.firstOrNull { it.name == voiceName }?.label ?: previewEngineLabel
        binding.tvTestVoiceStatus.text = if (rc == TextToSpeech.SUCCESS) {
            "Đang đọc thử: $label"
        } else {
            "Lỗi gọi $previewEngineLabel (code $rc) — kiểm tra [⚙ Cài đặt TTS máy]"
        }
    }

    private fun loadPrefsIntoUi() {
        selectedSystemVoiceName = prefs.systemTtsVoice
        when {
            prefs.ttsEngine == "system" -> binding.rbSystemTts.isChecked = true
            prefs.ttsEngine == "google" -> binding.rbGoogleBac.isChecked = true
            prefs.edgeVoice == PrefsManager.VOICE_NAM_MINH -> binding.rbNamMinh.isChecked = true
            else -> binding.rbHoaiMy.isChecked = true
        }
        updateSystemVoiceButtonLabel((systemVoices.size - 1).coerceAtLeast(0))

        val duckPct = (prefs.duckVolume * 100).toInt().coerceIn(0, 100)
        binding.seekDuck.progress = duckPct
        binding.tvDuckLabel.text = "Âm lượng phim khi AI nói (Ducking): $duckPct%"

        val rateProgress = ((prefs.baseSpeechRate - 0.75f) * 100f).toInt().coerceIn(0, 85)
        binding.seekRate.progress = rateProgress
        binding.tvRateLabel.text = String.format(Locale.US, "Tốc độ đọc cơ bản: %.2fx", prefs.baseSpeechRate)

        binding.cbAutoSearch.isChecked = prefs.autoSearchSub
        binding.cbShowSubText.isChecked = prefs.showSubtitleText

        binding.etSubDlKey.setText(prefs.subDlApiKey)
        binding.etSubSourceKey.setText(prefs.subSourceApiKey)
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
