package com.subdub.player.model

data class SubtitleCue(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val rawText: String,
    val cleanText: String
) {
    val durationMs: Long
        get() = (endMs - startMs).coerceAtLeast(300L)
}
