package com.subdub.player.subtitle

import com.subdub.player.model.SubtitleCue
import java.util.regex.Pattern

object SrtParser {

    private val TIME_PATTERN = Pattern.compile(
        """(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})"""
    )
    private val TIME_SHORT_PATTERN = Pattern.compile(
        """(\d{2}):(\d{2})[.,](\d{1,3})\s*-->\s*(\d{2}):(\d{2})[.,](\d{1,3})"""
    )
    private val TAG_PATTERN = Pattern.compile("""<[^>]+>|\{[^}]+\}""")
    private val BRACKET_NOISE = Pattern.compile("""\[[^\]]*\]|\((?:music|sigh|laugh|applause|cười|nhạc|thở dài|tiếng)[^)]*\)""", Pattern.CASE_INSENSITIVE)
    private val MUSIC_SYMBOLS = Pattern.compile("""[♪♫♬♩#]+""")
    private val MULTI_SPACE = Pattern.compile("""\s+""")

    fun parse(content: String): List<SubtitleCue> {
        if (content.isBlank()) return emptyList()

        // Strip UTF-8 BOM and normalize line endings
        val normalized = content
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")

        val blocks = normalized.split(Regex("\n\\s*\n"))
        val cues = mutableListOf<SubtitleCue>()
        var idx = 0

        for (block in blocks) {
            val lines = block.trim().lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            if (lines[0].startsWith("WEBVTT") || lines[0].startsWith("NOTE")) continue

            var timeLineIndex = -1
            var startMs = -1L
            var endMs = -1L

            for (i in lines.indices) {
                val m = TIME_PATTERN.matcher(lines[i])
                if (m.find()) {
                    startMs = toMs(m.group(1), m.group(2), m.group(3), m.group(4))
                    endMs = toMs(m.group(5), m.group(6), m.group(7), m.group(8))
                    timeLineIndex = i
                    break
                }
                val ms = TIME_SHORT_PATTERN.matcher(lines[i])
                if (ms.find()) {
                    startMs = toMs("0", ms.group(1), ms.group(2), ms.group(3))
                    endMs = toMs("0", ms.group(4), ms.group(5), ms.group(6))
                    timeLineIndex = i
                    break
                }
            }

            if (timeLineIndex < 0 || startMs < 0 || endMs <= startMs) continue
            val textLines = lines.subList(timeLineIndex + 1, lines.size)
            if (textLines.isEmpty()) continue

            val rawText = textLines.joinToString("\n")
            val cleanText = cleanForSpeech(rawText)
            if (cleanText.isBlank()) continue

            cues.add(
                SubtitleCue(
                    index = idx++,
                    startMs = startMs,
                    endMs = endMs,
                    rawText = TAG_PATTERN.matcher(rawText).replaceAll("").trim(),
                    cleanText = cleanText
                )
            )
        }

        return cues.sortedBy { it.startMs }
    }

    fun cleanForSpeech(raw: String): String {
        var text = TAG_PATTERN.matcher(raw).replaceAll(" ")
        text = BRACKET_NOISE.matcher(text).replaceAll(" ")
        text = MUSIC_SYMBOLS.matcher(text).replaceAll(" ")
        // Remove leading speaker dashes like "- Hello"
        text = text.replace(Regex("""(^|\n)\s*-\s*"""), " ")
        text = text.replace("\n", " ")
        text = text.replace("...", ", ")
        text = text.replace("…", ", ")
        text = MULTI_SPACE.matcher(text).replaceAll(" ").trim()
        // Drop pure punctuation lines
        if (!text.any { it.isLetterOrDigit() }) return ""
        return text
    }

    /**
     * Find active cue index using binary search with user subtitle offset applied.
     */
    fun findActiveCueIndex(cues: List<SubtitleCue>, positionMs: Long, offsetMs: Long): Int {
        if (cues.isEmpty()) return -1
        val adjusted = positionMs - offsetMs
        var lo = 0
        var hi = cues.lastIndex
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = cues[mid]
            when {
                adjusted < c.startMs -> hi = mid - 1
                adjusted > c.endMs -> lo = mid + 1
                else -> return mid
            }
        }
        return -1
    }

    private fun toMs(h: String?, m: String?, s: String?, ms: String?): Long {
        val hours = h?.toLongOrNull() ?: 0L
        val mins = m?.toLongOrNull() ?: 0L
        val secs = s?.toLongOrNull() ?: 0L
        val millisRaw = ms ?: "0"
        val millis = when (millisRaw.length) {
            1 -> (millisRaw.toLongOrNull() ?: 0L) * 100L
            2 -> (millisRaw.toLongOrNull() ?: 0L) * 10L
            else -> millisRaw.take(3).toLongOrNull() ?: 0L
        }
        return hours * 3_600_000L + mins * 60_000L + secs * 1_000L + millis
    }
}
