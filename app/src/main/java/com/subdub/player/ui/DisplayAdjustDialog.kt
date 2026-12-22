package com.subdub.player.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import com.subdub.player.data.PrefsManager
import com.subdub.player.databinding.DialogDisplayAdjustBinding
import com.subdub.player.model.DisplaySettings
import java.util.Locale

class DisplayAdjustDialog(
    context: Context,
    private val prefs: PrefsManager,
    private val onApply: (DisplaySettings) -> Unit
) : Dialog(context) {

    private lateinit var binding: DialogDisplayAdjustBinding
    private var current: DisplaySettings = prefs.getDisplaySettings()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogDisplayAdjustBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.END or Gravity.CENTER_VERTICAL)
            setLayout(
                (context.resources.displayMetrics.widthPixels * 0.44f).toInt().coerceIn(340, 560),
                WindowManager.LayoutParams.WRAP_CONTENT
            )
            // Keep video visible behind while tuning live
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }

        refreshLabels()

        binding.btnPresetNormal.setOnClickListener {
            current = DisplaySettings()
            applyAndRefresh()
        }
        binding.btnPresetFixStretch.setOnClickListener {
            current = current.copy(
                scaleMode = DisplaySettings.MODE_STRETCH_16_9,
                scaleX = 1.0f,
                scaleY = 1.0f
            )
            applyAndRefresh()
        }
        binding.btnPresetFixRight.setOnClickListener {
            current = current.copy(
                offsetX = -24,
                padRightPx = 36
            )
            applyAndRefresh()
        }

        binding.btnCycleMode.setOnClickListener {
            val nextMode = (current.scaleMode + 1) % 6
            current = current.copy(scaleMode = nextMode)
            applyAndRefresh()
        }

        binding.btnScaleXMinus.setOnClickListener {
            current = current.copy(scaleX = (current.scaleX - 0.02f).coerceIn(0.60f, 1.50f))
            applyAndRefresh()
        }
        binding.btnScaleXPlus.setOnClickListener {
            current = current.copy(scaleX = (current.scaleX + 0.02f).coerceIn(0.60f, 1.50f))
            applyAndRefresh()
        }

        binding.btnScaleYMinus.setOnClickListener {
            current = current.copy(scaleY = (current.scaleY - 0.02f).coerceIn(0.60f, 1.50f))
            applyAndRefresh()
        }
        binding.btnScaleYPlus.setOnClickListener {
            current = current.copy(scaleY = (current.scaleY + 0.02f).coerceIn(0.60f, 1.50f))
            applyAndRefresh()
        }

        binding.btnOffsetXMinus.setOnClickListener {
            current = current.copy(offsetX = (current.offsetX - 8).coerceIn(-300, 300))
            applyAndRefresh()
        }
        binding.btnOffsetXPlus.setOnClickListener {
            current = current.copy(offsetX = (current.offsetX + 8).coerceIn(-300, 300))
            applyAndRefresh()
        }

        binding.btnPadRightMinus.setOnClickListener {
            current = current.copy(padRightPx = (current.padRightPx - 8).coerceIn(0, 260))
            applyAndRefresh()
        }
        binding.btnPadRightPlus.setOnClickListener {
            current = current.copy(padRightPx = (current.padRightPx + 8).coerceIn(0, 260))
            applyAndRefresh()
        }

        binding.btnOffsetYMinus.setOnClickListener {
            current = current.copy(offsetY = (current.offsetY - 8).coerceIn(-200, 200))
            applyAndRefresh()
        }
        binding.btnOffsetYPlus.setOnClickListener {
            current = current.copy(offsetY = (current.offsetY + 8).coerceIn(-200, 200))
            applyAndRefresh()
        }

        binding.btnSaveDisplay.setOnClickListener {
            prefs.saveDisplaySettings(current)
            onApply(current)
            dismiss()
        }
    }

    private fun applyAndRefresh() {
        prefs.saveDisplaySettings(current)
        onApply(current)
        refreshLabels()
    }

    private fun refreshLabels() {
        binding.btnCycleMode.text = DisplaySettings.modeLabel(current.scaleMode)
        binding.tvScaleX.text = String.format(Locale.US, "Co/giãn ngang (scaleX): %.2f", current.scaleX)
        binding.tvScaleY.text = String.format(Locale.US, "Co/giãn dọc (scaleY): %.2f", current.scaleY)
        binding.tvOffsetX.text = "Dịch ngang (trái/phải): ${current.offsetX} px"
        binding.tvPadRight.text = "Cắt lề phải (overscan): ${current.padRightPx} px"
        binding.tvOffsetY.text = "Dịch dọc (lên/xuống): ${current.offsetY} px"
    }
}
