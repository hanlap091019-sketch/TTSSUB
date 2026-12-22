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

        if (cues.isEmpty() && normalized.contains("Dialogue:", ignoreCase = true)) {
            return parseAss(normalized)
        }

        return cues.sortedBy { it.startMs }
    }

    private fun parseAss(content: String): List<SubtitleCue> {
        val assTimeRegex = Regex("""(\d+):(\d{2}):(\d{2})[.,](\d{1,3})""")
        val cues = mutableListOf<SubtitleCue>()
        var idx = 0
        for (rawLine in content.lines()) {
            val line = rawLine.trim()
            if (!line.startsWith("Dialogue:", ignoreCase = true)) continue
            // Format: Dialogue: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            val parts = line.substringAfter(":").split(",", limit = 10)
            if (parts.size < 10) continue
            val mStart = assTimeRegex.find(parts[1].trim()) ?: continue
            val mEnd = assTimeRegex.find(parts[2].trim()) ?: continue
            val startMs = toAssMs(mStart)
            val endMs = toAssMs(mEnd)
            if (endMs <= startMs) continue
            val rawText = parts[9]
                .replace("\\N", "\n")
                .replace("\\n", "\n")
                .replace("\\h", " ")
            val stripped = TAG_PATTERN.matcher(rawText).replaceAll("").trim()
            val clean = cleanForSpeech(stripped)
            if (clean.isBlank()) continue
            cues.add(
                SubtitleCue(
                    index = idx++,
                    startMs = startMs,
                    endMs = endMs,
                    rawText = stripped,
                    cleanText = clean
                )
            )
        }
        return cues.sortedBy { it.startMs }
    }

    private fun toAssMs(m: MatchResult): Long {
        val h = m.groupValues[1].toLongOrNull() ?: 0L
        val min = m.groupValues[2].toLongOrNull() ?: 0L
        val s = m.groupValues[3].toLongOrNull() ?: 0L
        val frac = m.groupValues[4]
        val ms = when (frac.length) {
            1 -> (frac.toLongOrNull() ?: 0L) * 100L
            2 -> (frac.toLongOrNull() ?: 0L) * 10L
            else -> frac.take(3).toLongOrNull() ?: 0L
        }
        return h * 3_600_000L + min * 60_000L + s * 1_000L + ms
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
        var candidate = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = cues[mid]
            if (adjusted >= c.startMs) {
                candidate = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (candidate < 0) return -1
        // Check the latest cue that started <= adjusted, and walk back briefly for overlapping cues
        val minIdx = (candidate - 4).coerceAtLeast(0)
        for (i in candidate downTo minIdx) {
            val c = cues[i]
            if (adjusted in c.startMs..c.endMs) return i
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
