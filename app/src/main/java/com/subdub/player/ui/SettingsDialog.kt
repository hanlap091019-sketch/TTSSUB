package com.subdub.player.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.WindowManager
import android.widget.SeekBar
import com.subdub.player.data.PrefsManager
import com.subdub.player.databinding.DialogSettingsBinding
import java.util.Locale

class SettingsDialog(
    context: Context,
    private val prefs: PrefsManager,
    private val onSaved: (() -> Unit)? = null
) : Dialog(context) {

    private lateinit var binding: DialogSettingsBinding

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

        // Load current voice selection
        when {
            prefs.ttsEngine == "system" -> binding.rbSystemTts.isChecked = true
            prefs.edgeVoice == PrefsManager.VOICE_NAM_MINH -> binding.rbNamMinh.isChecked = true
            else -> binding.rbHoaiMy.isChecked = true
        }

        // Duck volume
        val duckPct = (prefs.duckVolume * 100).toInt().coerceIn(0, 100)
        binding.seekDuck.progress = duckPct
        binding.tvDuckLabel.text = "Âm lượng phim khi AI nói (Ducking): $duckPct%"
        binding.seekDuck.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.tvDuckLabel.text = "Âm lượng phim khi AI nói (Ducking): $progress%"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        // Rate: 0.75x .. 1.60x mapped to 0 .. 85
        val rateProgress = ((prefs.baseSpeechRate - 0.75f) * 100f).toInt().coerceIn(0, 85)
        binding.seekRate.progress = rateProgress
        binding.tvRateLabel.text = String.format(Locale.US, "Tốc độ đọc cơ bản: %.2fx", prefs.baseSpeechRate)
        binding.seekRate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val rate = 0.75f + progress / 100f
                binding.tvRateLabel.text = String.format(Locale.US, "Tốc độ đọc cơ bản: %.2fx", rate)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        binding.cbAutoSearch.isChecked = prefs.autoSearchSub
        binding.cbShowSubText.isChecked = prefs.showSubtitleText

        binding.etSubDlKey.setText(prefs.subDlApiKey)
        binding.etOpenSubKey.setText(prefs.openSubtitlesApiKey)
        binding.etGeminiKey.setText(prefs.geminiApiKey)

        binding.btnCancelSettings.setOnClickListener { dismiss() }
        binding.btnSaveSettings.setOnClickListener {
            when (binding.rgVoice.checkedRadioButtonId) {
                binding.rbSystemTts.id -> {
                    prefs.ttsEngine = "system"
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
}
