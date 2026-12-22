package com.subdub.player.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatTextView

/**
 * Cinema-style transparent subtitle TextView:
 * crisp pure-white text with a thick rounded black outline (no dark box behind text).
 */
class OutlinedSubtitleTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatTextView(context, attrs, defStyleAttr) {

    private val strokeWidthPx: Float = 3.6f * resources.displayMetrics.density
    private var isDrawing: Boolean = false

    override fun invalidate() {
        if (!isDrawing) super.invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        isDrawing = true
        try {
            val originalColor = textColors
            val p = paint

            // Pass 1: Thick rounded pure-black outline
            p.style = Paint.Style.STROKE
            p.strokeJoin = Paint.Join.ROUND
            p.strokeMiter = 10f
            p.strokeWidth = strokeWidthPx
            setTextColor(Color.BLACK)
            super.onDraw(canvas)

            // Pass 2: Pure-white fill on top
            p.style = Paint.Style.FILL
            setTextColor(originalColor)
            super.onDraw(canvas)
        } finally {
            isDrawing = false
        }
    }
}
