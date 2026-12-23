package com.subdub.player.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import androidx.core.content.ContextCompat
import com.subdub.player.R
import com.subdub.player.data.PrefsManager
import com.subdub.player.databinding.DialogSubtitleStyleBinding
import kotlin.math.roundToInt

/**
 * Live-preview subtitle appearance dialog docked on the right side (no screen dimming)
 * so the user sees subtitle visibility, size, and vertical height update live on the movie.
 */
class SubtitleStyleDialog(
    context: Context,
    private val prefs: PrefsManager,
    private val onStyleChanged: () -> Unit,
    private val onClosed: () -> Unit
) : Dialog(context) {

    private lateinit var binding: DialogSubtitleStyleBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = DialogSubtitleStyleBinding.inflate(layoutInflater)
        setContentView(binding.root)

        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.END or Gravity.CENTER_VERTICAL)
            setLayout(
                (context.resources.displayMetrics.widthPixels * 0.42f).toInt().coerceIn(310, 480),
                WindowManager.LayoutParams.WRAP_CONTENT
            )
            // Keep video and subtitle clearly visible behind while tuning live
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }

        refreshLabels()

        binding.btnToggleSubVisibility.setOnClickListener {
            prefs.showSubtitleText = !prefs.showSubtitleText
            refreshLabels()
            onStyleChanged()
        }

        binding.btnToggleDualSub.setOnClickListener {
            prefs.dualSubtitleEnabled = !prefs.dualSubtitleEnabled
            refreshLabels()
            onStyleChanged()
        }

        binding.btnSwapDualOrder.setOnClickListener {
            prefs.swapDualSubtitleOrder = !prefs.swapDualSubtitleOrder
            refreshLabels()
            onStyleChanged()
        }

        binding.btnSubSizeMinus.setOnClickListener {
            prefs.subtitleTextSizeSp = (prefs.subtitleTextSizeSp - 2f).coerceIn(12f, 40f)
            refreshLabels()
            onStyleChanged()
        }

        binding.btnSubSizePlus.setOnClickListener {
            prefs.subtitleTextSizeSp = (prefs.subtitleTextSizeSp + 2f).coerceIn(12f, 40f)
            refreshLabels()
            onStyleChanged()
        }

        binding.btnSubLower.setOnClickListener {
            prefs.subtitleBottomMarginDp = (prefs.subtitleBottomMarginDp - 10).coerceIn(4, 240)
            refreshLabels()
            onStyleChanged()
        }

        binding.btnSubHigher.setOnClickListener {
            prefs.subtitleBottomMarginDp = (prefs.subtitleBottomMarginDp + 10).coerceIn(4, 240)
            refreshLabels()
            onStyleChanged()
        }

        binding.btnSubStyleReset.setOnClickListener {
            prefs.showSubtitleText = true
            prefs.dualSubtitleEnabled = true
            prefs.swapDualSubtitleOrder = false
            prefs.subtitleTextSizeSp = 21f
            prefs.subtitleBottomMarginDp = 36
            refreshLabels()
            onStyleChanged()
        }

        binding.btnSubStyleClose.setOnClickListener {
            dismiss()
        }

        setOnDismissListener {
            onClosed()
        }
    }

    private fun refreshLabels() {
        val visible = prefs.showSubtitleText
        binding.btnToggleSubVisibility.text = if (visible) {
            "Chữ phụ đề: ĐANG HIỆN"
        } else {
            "Chữ phụ đề: ĐANG ẨN (AI vẫn đọc)"
        }
        binding.btnToggleSubVisibility.setTextColor(
            ContextCompat.getColor(context, if (visible) R.color.success else R.color.danger)
        )

        val dualOn = prefs.dualSubtitleEnabled
        binding.btnToggleDualSub.text = if (dualOn) {
            "Song ngữ (2 phụ đề): ĐANG BẬT"
        } else {
            "Song ngữ (2 phụ đề): ĐANG TẮT"
        }
        binding.btnToggleDualSub.setTextColor(
            ContextCompat.getColor(context, if (dualOn) R.color.accent else R.color.text_secondary)
        )

        binding.btnSwapDualOrder.text = if (prefs.swapDualSubtitleOrder) {
            "Thứ tự: Sub 2 (Vàng) trên / Sub 1 (Trắng) dưới"
        } else {
            "Thứ tự: Sub 1 (Trắng) trên / Sub 2 (Vàng) dưới"
        }

        binding.tvSubSizeLabel.text = "Kích cỡ chữ: ${prefs.subtitleTextSizeSp.roundToInt()} sp"
        binding.tvSubPosLabel.text = "Độ cao (từ đáy): ${prefs.subtitleBottomMarginDp} dp"
    }
}
