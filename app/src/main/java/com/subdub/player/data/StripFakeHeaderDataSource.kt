package com.subdub.player.data

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import kotlin.math.min

/**
 * Strips disguised fake headers (PNG, JPEG, GIF, BMP, WebP, or arbitrary padding up to 64KB)
 * placed in front of MPEG-TS HLS segments by Vietnamese streaming servers.
 * Probes right inside open() so the returned content length stays accurate.
 */
@OptIn(UnstableApi::class)
class StripFakeHeaderDataSource(
    private val upstream: DataSource
) : DataSource {

    private var bufferedData: ByteArray? = null
    private var bufferedOffset: Int = 0
    private var bufferedLength: Int = 0

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        clearBuffer()
        val upstreamLength = upstream.open(dataSpec)

        // Only inspect from byte 0 of HTTP/HTTPS streams, skipping tiny files like 16-byte AES-128 keys
        val scheme = dataSpec.uri.scheme?.lowercase()
        if (dataSpec.position != 0L || (scheme != "http" && scheme != "https") ||
            (upstreamLength in 1L..512L)
        ) {
            return upstreamLength
        }

        // Read small initial header (up to 16 bytes) to decide if probing is needed
        val head = ByteArray(16)
        var headFilled = 0
        while (headFilled < head.size) {
            val n = upstream.read(head, headFilled, head.size - headFilled)
            if (n == C.RESULT_END_OF_INPUT) break
            headFilled += n
        }
        if (headFilled == 0) {
            return upstreamLength
        }

        // Fast-path: already a standard format (TS, M3U8, MP4, MKV, WebVTT, ID3, HTML/JSON)
        if (isStandardMediaOrText(head, headFilled)) {
            bufferedData = head
            bufferedOffset = 0
            bufferedLength = headFilled
            return upstreamLength
        }

        // Suspicious header (fake PNG/JPEG/GIF/BMP/WebP or unknown junk) -> scan up to 64KB for TS sync
        val probe = ByteArray(MAX_PROBE_BYTES)
        System.arraycopy(head, 0, probe, 0, headFilled)
        var filled = headFilled
        var foundOffset: Int? = null

        while (filled < MAX_PROBE_BYTES) {
            val n = upstream.read(probe, filled, min(8192, MAX_PROBE_BYTES - filled))
            if (n == C.RESULT_END_OF_INPUT) break
            filled += n
            foundOffset = findTsSyncOffset(probe, filled)
            if (foundOffset != null) break
        }

        val startIdx = foundOffset ?: 0
        bufferedData = probe
        bufferedOffset = startIdx
        bufferedLength = filled

        return if (startIdx > 0 && upstreamLength != C.LENGTH_UNSET.toLong()) {
            (upstreamLength - startIdx).coerceAtLeast(0L)
        } else {
            upstreamLength
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val buf = bufferedData
        if (buf != null && bufferedOffset < bufferedLength) {
            val toCopy = min(length, bufferedLength - bufferedOffset)
            System.arraycopy(buf, bufferedOffset, buffer, offset, toCopy)
            bufferedOffset += toCopy
            if (bufferedOffset >= bufferedLength) {
                clearBuffer()
            }
            return toCopy
        }
        return upstream.read(buffer, offset, length)
    }

    private fun isStandardMediaOrText(data: ByteArray, len: Int): Boolean {
        if (len < 4) return true
        val b0 = data[0].toInt() and 0xFF
        val b1 = data[1].toInt() and 0xFF
        val b2 = data[2].toInt() and 0xFF
        val b3 = data[3].toInt() and 0xFF

        // GIF starts with 0x47 ('G'), NOT MPEG-TS!
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return false
        // MPEG-TS sync byte at 0
        if (b0 == 0x47) return true
        // #EXTM3U playlist
        if (b0 == '#'.code && b1 == 'E'.code && b2 == 'X'.code && b3 == 'T'.code) return true
        // ID3 tag (common on HLS audio/TS segments)
        if (b0 == 'I'.code && b1 == 'D'.code && b2 == '3'.code) return true
        // WebVTT
        if (b0 == 'W'.code && b1 == 'E'.code && b2 == 'B'.code && b3 == 'V'.code) return true
        // Matroska / WebM EBML header
        if (b0 == 0x1A && b1 == 0x45 && b2 == 0xDF && b3 == 0xA3) return true
        // FLV
        if (b0 == 'F'.code && b1 == 'L'.code && b2 == 'V'.code) return true
        // MP4 / fMP4 box at offset 4: ftyp / styp / moof / moov / mdat / sidx
        if (len >= 8) {
            val box = String(data, 4, 4, Charsets.US_ASCII)
            if (box == "ftyp" || box == "styp" || box == "moof" || box == "moov" || box == "mdat" || box == "sidx") {
                return true
            }
        }
        // Known fake image headers should always be probed
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return false // PNG
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return false // JPEG
        if (b0 == 0x42 && b1 == 0x4D) return false // BMP
        if (b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46) return false // RIFF/WebP

        // Text / HTML / JSON responses should not wait for 64KB probing
        if (b0 == '<'.code || b0 == '{'.code || b0 == '['.code) return true

        return false
    }

    /**
     * Requires 3 consecutive MPEG-TS sync bytes (0x47 at i, i+188, i+376) to eliminate false positives.
     */
    private fun findTsSyncOffset(data: ByteArray, len: Int): Int? {
        val pkt = 188
        if (len < pkt * 2 + 1) return null
        val limit = len - pkt * 2 - 1
        for (i in 0..limit) {
            if ((data[i].toInt() and 0xFF) == 0x47 &&
                (data[i + pkt].toInt() and 0xFF) == 0x47 &&
                (data[i + pkt * 2].toInt() and 0xFF) == 0x47
            ) {
                return i
            }
        }
        return null
    }

    private fun clearBuffer() {
        bufferedData = null
        bufferedOffset = 0
        bufferedLength = 0
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        clearBuffer()
        upstream.close()
    }

    class Factory(
        private val upstreamFactory: DataSource.Factory
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource {
            return StripFakeHeaderDataSource(upstreamFactory.createDataSource())
        }
    }

    companion object {
        private const val MAX_PROBE_BYTES = 65536
    }
}
