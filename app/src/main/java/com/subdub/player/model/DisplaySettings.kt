package com.subdub.player.model

/**
 * Display geometry settings designed specifically to fix stretched,
 * skewed, or right-shifted TV / Android TV Box panels.
 */
data class DisplaySettings(
    val scaleMode: Int = MODE_FIT,
    val scaleX: Float = 1.0f,         // 0.60 .. 1.50 (fix horizontal stretch)
    val scaleY: Float = 1.0f,         // 0.60 .. 1.50 (fix vertical stretch)
    val offsetX: Int = 0,             // -300 .. +300 px (shift left/right)
    val offsetY: Int = 0,             // -200 .. +200 px (shift up/down)
    val padRightPx: Int = 0,          // 0 .. 250 px (pull away from clipped/skewed right edge)
    val padLeftPx: Int = 0,           // 0 .. 250 px
    val padTopPx: Int = 0,            // 0 .. 160 px
    val padBottomPx: Int = 0          // 0 .. 160 px
) {
    companion object {
        const val MODE_FIT = 0
        const val MODE_FILL = 1
        const val MODE_ZOOM = 2
        const val MODE_STRETCH_16_9 = 3
        const val MODE_STRETCH_4_3 = 4
        const val MODE_CUSTOM = 5

        fun modeLabel(mode: Int): String = when (mode) {
            MODE_FIT -> "Vừa khung (Fit)"
            MODE_FILL -> "Lấp đầy (Fill)"
            MODE_ZOOM -> "Phóng to (Zoom)"
            MODE_STRETCH_16_9 -> "Ép 16:9"
            MODE_STRETCH_4_3 -> "Ép 4:3"
            MODE_CUSTOM -> "Tùy chỉnh TV"
            else -> "Vừa khung (Fit)"
        }
    }
}
