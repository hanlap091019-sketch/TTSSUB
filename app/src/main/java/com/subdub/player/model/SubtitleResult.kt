package com.subdub.player.model

data class SubtitleResult(
    val id: String,
    val title: String,
    val language: String,
    val source: String, // "SubDL" or "OpenSubtitles"
    val downloadUrl: String,
    val fileId: Long? = null,
    val isZip: Boolean = false
)
