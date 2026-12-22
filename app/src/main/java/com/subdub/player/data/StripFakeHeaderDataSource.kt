package com.subdub.player.data

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import kotlin.math.min

/**
 * Fixes ERROR_CODE_PARSING_CONTAINER_MALFORMED (3001) on CloudStream HLS streams
 * where video segments (.ts) are disguised with fake PNG / JPEG / GIF / BMP / WebP
 * headers before the actual MPEG-TS sync byte (0x47 ... 188 bytes ... 0x47).
 */
@OptIn(UnstableApi::class)
class StripFakeHeaderDataSource(
    private val upstream: DataSource
) : DataSource {

    private var strippedPrefix: ByteArray? = null
    private var strippedPos: Int = 0
    private var checkedStart: Boolean = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        strippedPrefix = null
        strippedPos = 0
        checkedStart = false
        return upstream.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0

        // Return leftover bytes from the initial probed buffer if any
        val prefix = strippedPrefix
        if (prefix != null && strippedPos < prefix.size) {
            val toCopy = min(length, prefix.size - strippedPos)
            System.arraycopy(prefix, strippedPos, buffer, offset, toCopy)
            strippedPos += toCopy
            if (strippedPos >= prefix.size) {
                strippedPrefix = null
            }
            return toCopy
        }

        if (checkedStart) {
            return upstream.read(buffer, offset, length)
        }
        checkedStart = true

        // Only inspect when starting from the beginning of a segment
        val probe = ByteArray(PROBE_SIZE)
        var filled = 0
        while (filled < PROBE_SIZE) {
            val n = upstream.read(probe, filled, PROBE_SIZE - filled)
            if (n == -1) break
            filled += n
            // Don't block unnecessarily if the first read is clearly a playlist or normal TS/MP4
            if (filled >= 16 && !looksLikeFakeImageHeader(probe, filled)) {
                break
            }
        }
        if (filled == 0) return -1

        val startIdx = if (looksLikeFakeImageHeader(probe, filled)) {
            findTsSyncOffset(probe, filled) ?: 0
        } else {
            0
        }

        val usableLen = filled - startIdx
        return if (usableLen <= length) {
            System.arraycopy(probe, startIdx, buffer, offset, usableLen)
            usableLen
        } else {
            System.arraycopy(probe, startIdx, buffer, offset, length)
            val leftoverLen = usableLen - length
            strippedPrefix = probe.copyOfRange(startIdx + length, filled)
            strippedPos = 0
            length
        }
    }

    private fun looksLikeFakeImageHeader(data: ByteArray, len: Int): Boolean {
        if (len < 12) return false
        val b0 = data[0].toInt() and 0xFF
        val b1 = data[1].toInt() and 0xFF
        val b2 = data[2].toInt() and 0xFF
        val b3 = data[3].toInt() and 0xFF

        // PNG: 89 50 4E 47
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true
        // JPEG: FF D8 FF
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true
        // GIF: 47 49 46 38 (note: 0x47 is TS sync, check full magic!)
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return true
        // BMP: 42 4D
        if (b0 == 0x42 && b1 == 0x4D) return true
        // WebP: RIFF....WEBP
        if (b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
            data[8].toInt().toChar() == 'W' && data[9].toInt().toChar() == 'E' &&
            data[10].toInt().toChar() == 'B' && data[11].toInt().toChar() == 'P'
        ) return true

        return false
    }

    /**
     * Finds the first MPEG-TS sync byte (0x47) followed by another 0x47 at +188 bytes
     * (and optionally +376 bytes if data allows) to avoid false positives inside PNG/JPG bytes.
     */
    private fun findTsSyncOffset(data: ByteArray, len: Int): Int? {
        val packetSize = 188
        val limit = len - packetSize - 1
        for (i in 0..limit) {
            if ((data[i].toInt() and 0xFF) == 0x47 &&
                (data[i + packetSize].toInt() and 0xFF) == 0x47
            ) {
                val hasThird = (i + packetSize * 2 >= len) ||
                    (data[i + packetSize * 2].toInt() and 0xFF) == 0x47
                if (hasThird) return i
            }
        }
        return null
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        strippedPrefix = null
        strippedPos = 0
        checkedStart = false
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
        private const val PROBE_SIZE = 8192
    }
}
