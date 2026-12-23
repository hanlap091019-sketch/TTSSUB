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
 * so the user sees subtitle visibility, bilingual mode, size, and height update live on the movie.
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
        binding.btnToggleSubVisibility.text = context.getString(
            if (visible) R.string.sub_vis_on else R.string.sub_vis_off
        )
        binding.btnToggleSubVisibility.setTextColor(
            ContextCompat.getColor(context, if (visible) R.color.success else R.color.danger)
        )

        val dualOn = prefs.dualSubtitleEnabled
        binding.btnToggleDualSub.text = context.getString(
            if (dualOn) R.string.dual_sub_on else R.string.dual_sub_off
        )
        binding.btnToggleDualSub.setTextColor(
            ContextCompat.getColor(context, if (dualOn) R.color.accent else R.color.text_secondary)
        )

        binding.btnSwapDualOrder.text = context.getString(
            if (prefs.swapDualSubtitleOrder) R.string.dual_order_swapped else R.string.dual_order_normal
        )

        binding.tvSubSizeLabel.text = context.getString(
            R.string.sub_size_label,
            prefs.subtitleTextSizeSp.roundToInt()
        )
        binding.tvSubPosLabel.text = context.getString(
            R.string.sub_height_label,
            prefs.subtitleBottomMarginDp
        )
    }
}
