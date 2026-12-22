package com.subdub.player.tts

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Port of Microsoft Edge Read Aloud Sec-MS-GEC v2 DRM token generator
 * (CS64 + custom salted SHA-256 format "<16-hex>-<64-hex>") with MUID cookie
 * and automatic HTTP Date header clock-skew correction.
 */
object EdgeTtsDrm {

    const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    const val CHROMIUM_FULL_VERSION = "143.0.3650.75"
    const val CHROMIUM_MAJOR_VERSION = "143"
    const val SEC_MS_GEC_VERSION = "2-$CHROMIUM_FULL_VERSION"

    private const val WIN_EPOCH = 11_644_473_600L
    private const val U32_MASK = 0xFFFFFFFFL

    @Volatile
    var clockSkewSeconds: Double = 0.0
        private set

    private val secureRandom = SecureRandom()

    private val SHA256_INITIAL = longArrayOf(
        0x6A09E667L, 0xBB67AE85L, 0x3C6EF372L, 0xA54FF53AL,
        0x510E527FL, 0x9B05688CL, 0x1F83D9ABL, 0x5BE0CD19L
    )

    private val SHA256_STATE = longArrayOf(
        0xFD9FBEA2L, 0x91243CE7L, 0xBE499094L, 0xCD2E1E0AL,
        0x6C006F49L, 0x04BD35ABL, 0xFEB0A7E4L, 0x03EFFBD2L
    )

    private val SHA256_SCHEDULE = longArrayOf(
        0xEB24BF9EL, 0x1558691FL, 0xA0C09EE2L, 0x0CFA32BAL,
        0xA622EE8CL, 0xD1DD9491L, 0xC0DD25A0L, 0xF9E70AB6L,
        0xF0C31573L, 0x7058CE4EL, 0x7188E606L, 0x00E5AB33L,
        0xD258B060L, 0x72766564L
    )

    private val SHA256_ROUND_CONSTANTS = longArrayOf(
        0x428A2F98L, 0x71374491L, 0xB5C0FBCFL, 0xE9B5DBA5L,
        0x3956C25BL, 0x59F111F1L, 0x923F82A4L, 0xAB1C5ED5L,
        0xD807AA98L, 0x12835B01L, 0x243185BEL, 0x550C7DC3L,
        0x72BE5D74L, 0x80DEB1FEL, 0x9BDC06A7L, 0xC19BF174L,
        0xE49B69C1L, 0xEFBE4786L, 0x0FC19DC6L, 0x240CA1CCL,
        0x2DE92C6FL, 0x4A7484AAL, 0x5CB0A9DCL, 0x76F988DAL,
        0x983E5152L, 0xA831C66DL, 0xB00327C8L, 0xBF597FC7L,
        0xC6E00BF3L, 0xD5A79147L, 0x06CA6351L, 0x14292967L,
        0x27B70A85L, 0x2E1B2138L, 0x4D2C6DFCL, 0x53380D13L,
        0x650A7354L, 0x766A0ABBL, 0x81C2C92EL, 0x92722C85L,
        0xA2BFE8A1L, 0xA81A664BL, 0xC24B8B70L, 0xC76C51A3L,
        0xD192E819L, 0xD6990624L, 0xF40E3585L, 0x106AA070L,
        0x19A4C116L, 0x1E376C08L, 0x2748774CL, 0x34B0BCB5L,
        0x391C0CB3L, 0x4ED8AA4AL, 0x5B9CCA4FL, 0x682E6FF3L,
        0x748F82EEL, 0x78A5636FL, 0x84C87814L, 0x8CC70208L,
        0x90BEFFFAL, 0xA4506CEBL, 0xBEF9A3F7L, 0xC67178F2L
    )

    private const val SHA256_ADJUSTMENT = 0xC9DC06A7L
    private const val SHA256_SIGMA0_ADJUSTMENT = 0x059C0B80L
    private const val SHA256_SIGMA1_ADJUSTMENT = 0x000B92C0L

    private val SHA256_BLOCK_CONSTANTS = LongArray(64) { idx ->
        if (idx == 14) SHA256_ADJUSTMENT else SHA256_ROUND_CONSTANTS[idx]
    }

    private val CS64_COEFF_A = longArrayOf(
        0xE82E91B1L, 0x44DE24C6L, 0x3BEB65BCL, 0xC89C5933L,
        0x8D1EC211L, 0x314EF5D5L, 0xE92491B1L, 0xF0A5B9D5L,
        0x06064CF3L, 0xDA79FA60L, 0xBED20560L, 0x89F9C9F8L,
        0x35FA38C6L, 0xCB49E3C6L
    )

    private val CS64_COEFF_B = longArrayOf(
        0xB32700D0L, 0x88DFF51DL, 0x29514038L, 0xB328CBDFL,
        0xD405B4D5L, 0x26E55F3CL, 0x607801C6L, 0x82B2C1FBL,
        0xFA51A3DAL, 0x207CC464L, 0x3C3C74F3L, 0xD2D14B61L,
        0xBB04A2C1L, 0xC5626167L
    )

    private const val CS64_FACTOR = 0x82893933L
    private const val CS64_ADJUSTMENT0 = 0xF2F90B1AL
    private const val CS64_ADJUSTMENT1 = 0x0B1A0000L

    fun generateMuid(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02X".format(it) }
    }

    fun adjustClockSkewFromDateHeader(dateHeader: String?): Boolean {
        if (dateHeader.isNullOrBlank()) return false
        val serverSec = parseRfc2616DateSeconds(dateHeader) ?: return false
        val clientSec = (System.currentTimeMillis() / 1000.0) + clockSkewSeconds
        clockSkewSeconds += (serverSec - clientSec)
        return true
    }

    private fun parseRfc2616DateSeconds(dateStr: String): Double? {
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
            "EEEE, dd-MMM-yy HH:mm:ss zzz"
        )
        for (pattern in formats) {
            val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
            val parsed = runCatching { sdf.parse(dateStr.trim()) }.getOrNull()
            if (parsed != null) return parsed.time / 1000.0
        }
        return null
    }

    fun generateSecMsGecV2(unixTimestampSeconds: Double? = null): String {
        val unixSec = (unixTimestampSeconds ?: ((System.currentTimeMillis() / 1000.0) + clockSkewSeconds)).toLong()
        var ticksSec = unixSec + WIN_EPOCH
        ticksSec -= (ticksSec % 300L)
        val ticksInt = ticksSec * 10_000_000L
        val strToHash = "$ticksInt$TRUSTED_CLIENT_TOKEN".toByteArray(Charsets.US_ASCII)
        val digest = sha256Digest(strToHash)
        val (csA, csB) = cs64Digest(strToHash, digest)
        val csBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(csA.toInt())
            .putInt(csB.toInt())
            .array()
        val csHex = csBuf.joinToString("") { "%02X".format(it) }
        val shaHex = digest.joinToString("") { "%02X".format(it) }
        return "$csHex-$shaHex"
    }

    private fun rotr32(v: Long, bits: Int): Long {
        val u = v and U32_MASK
        return ((u ushr bits) or (u shl (32 - bits))) and U32_MASK
    }

    private fun rol16(v: Long): Long {
        val u = v and U32_MASK
        return ((u shl 16) or (u ushr 16)) and U32_MASK
    }

    private fun sigma0(v: Long): Long {
        val u = v and U32_MASK
        return (rotr32(u, 7) xor rotr32(u, 18) xor (u ushr 3)) and U32_MASK
    }

    private fun sigma1(v: Long): Long {
        val u = v and U32_MASK
        return (rotr32(u, 17) xor rotr32(u, 19) xor (u ushr 10)) and U32_MASK
    }

    private fun expandSchedule(words: LongArray, firstWord: Int) {
        for (i in firstWord until 64) {
            val s1 = sigma1(words[i - 2])
            val s0 = sigma0(words[i - 15])
            words[i] = (s1 + words[i - 7] + s0 + words[i - 16]) and U32_MASK
        }
    }

    private fun sha256Rounds(state: LongArray, words: LongArray, firstRound: Int): LongArray {
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        val constants = if (firstRound == 14) SHA256_BLOCK_CONSTANTS else SHA256_ROUND_CONSTANTS

        for (i in firstRound until 64) {
            val s1 = rotr32(e, 6) xor rotr32(e, 11) xor rotr32(e, 25)
            val ch = g xor (e and (f xor g))
            val t1 = (h + s1 + ch + constants[i] + words[i]) and U32_MASK
            val s0 = rotr32(a, 2) xor rotr32(a, 13) xor rotr32(a, 22)
            val maj = (a and b) or (c and (a or b))
            val t2 = (s0 + maj) and U32_MASK
            h = g
            g = f
            f = e
            e = (d + t1) and U32_MASK
            d = c
            c = b
            b = a
            a = (t1 + t2) and U32_MASK
        }
        return longArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun sha256Init(first7: ByteArray): LongArray {
        val words = LongArray(64)
        words[14] = (((first7[0].toLong() and 0xFF) shl 16) or
            ((first7[1].toLong() and 0xFF) shl 8) or
            (first7[2].toLong() and 0xFF)) and U32_MASK
        words[15] = (((first7[3].toLong() and 0xFF) shl 24) or
            ((first7[4].toLong() and 0xFF) shl 16) or
            ((first7[5].toLong() and 0xFF) shl 8) or
            (first7[6].toLong() and 0xFF)) and U32_MASK

        for (i in 16 until 30) {
            var value = SHA256_SCHEDULE[i - 16]
            if (i - 2 >= 14) {
                val s1 = sigma1(words[i - 2])
                value += if (i == 16) (s1 xor SHA256_SIGMA1_ADJUSTMENT) else s1
            }
            if (i - 7 >= 14) {
                value += words[i - 7]
            }
            if (i - 15 >= 14) {
                val s0 = sigma0(words[i - 15])
                value += if (i == 29) (s0 xor SHA256_SIGMA0_ADJUSTMENT) else s0
            }
            words[i] = value and U32_MASK
        }

        words[30] = (
            sigma1(words[28]) +
                words[23] +
                sigma0(words[15]) +
                words[14] +
                SHA256_ADJUSTMENT -
                SHA256_ROUND_CONSTANTS[14]
            ) and U32_MASK

        expandSchedule(words, 31)
        val working = sha256Rounds(SHA256_STATE, words, 14)
        return LongArray(8) { idx -> (SHA256_INITIAL[idx] + working[idx]) and U32_MASK }
    }

    private fun sha256Digest(data: ByteArray): ByteArray {
        require(data.size >= 7) { "Token salt must contain at least 7 bytes" }
        val totalLen = 57L + data.size.toLong()
        val padZeros = ((55L - totalLen) % 64L + 64L) % 64L
        val tailLen = data.size - 7
        val padded = ByteArray(tailLen + 1 + padZeros.toInt() + 8)
        System.arraycopy(data, 7, padded, 0, tailLen)
        padded[tailLen] = 0x80.toByte()
        val bitLen = totalLen * 8L
        val lenPos = padded.size - 8
        for (i in 0 until 8) {
            padded[lenPos + i] = ((bitLen ushr ((7 - i) * 8)) and 0xFFL).toByte()
        }

        var state = sha256Init(data.copyOfRange(0, 7))
        val words = LongArray(64)
        var offset = 0
        while (offset < padded.size) {
            for (i in 0 until 16) {
                val b = offset + i * 4
                words[i] = (((padded[b].toLong() and 0xFF) shl 24) or
                    ((padded[b + 1].toLong() and 0xFF) shl 16) or
                    ((padded[b + 2].toLong() and 0xFF) shl 8) or
                    (padded[b + 3].toLong() and 0xFF)) and U32_MASK
            }
            expandSchedule(words, 16)
            val working = sha256Rounds(state, words, 0)
            state = LongArray(8) { idx -> (state[idx] + working[idx]) and U32_MASK }
            offset += 64
        }

        val out = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
        for (word in state) {
            out.putInt(word.toInt())
        }
        return out.array()
    }

    private fun wordsLe4Even(data: ByteArray): LongArray {
        val rem = (-data.size % 4 + 4) % 4
        val padded = ByteArray(data.size + rem)
        System.arraycopy(data, 0, padded, 0, data.size)
        val rawCount = padded.size / 4
        val finalCount = if (rawCount % 2 == 1) rawCount + 1 else rawCount
        val words = LongArray(finalCount)
        for (i in 0 until rawCount) {
            val b = i * 4
            words[i] = ((padded[b].toLong() and 0xFF) or
                ((padded[b + 1].toLong() and 0xFF) shl 8) or
                ((padded[b + 2].toLong() and 0xFF) shl 16) or
                ((padded[b + 3].toLong() and 0xFF) shl 24)) and U32_MASK
        }
        return words
    }

    private fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<Long, Long> {
        val buf = ByteBuffer.wrap(digest, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
        val keyA = (buf.int.toLong() and U32_MASK) or 1L
        val keyB = (buf.int.toLong() and U32_MASK) or 1L
        val factor0 = (keyA * CS64_FACTOR) and U32_MASK
        val factor1 = (keyB * CS64_FACTOR) and U32_MASK

        val prefixed = ByteArray(1 + data.size)
        prefixed[0] = 0
        System.arraycopy(data, 0, prefixed, 1, data.size)
        val dataWords = wordsLe4Even(prefixed)

        val totalTerms = CS64_COEFF_A.size + dataWords.size
        val terms = LongArray(totalTerms)
        val offsets = LongArray(totalTerms)

        for (i in CS64_COEFF_A.indices) {
            val f = if (i % 2 == 0) factor0 else factor1
            terms[i] = (CS64_COEFF_A[i] * f) and U32_MASK
            offsets[i] = CS64_COEFF_B[i]
        }

        for (i in dataWords.indices) {
            val w = dataWords[i]
            var term = (w * if (i % 2 == 0) keyA else keyB) and U32_MASK
            var offset = (rol16(w) * if (i % 2 == 0) 0xEF0569FBL else 0xC31713DBL) and U32_MASK
            if (i == 0) {
                term = (term + ((CS64_ADJUSTMENT0 * factor0) and U32_MASK)) and U32_MASK
                offset = (offset + CS64_ADJUSTMENT1) and U32_MASK
            }
            terms[CS64_COEFF_A.size + i] = term
            offsets[CS64_COEFF_A.size + i] = offset
        }

        var swapAcc = 0L
        var swapLast = 0L
        var state = 0L
        var acc = 0L

        var idx = 0
        while (idx < totalTerms) {
            val x = terms[idx]
            val y = terms[idx + 1]

            var t = rol16((offsets[idx] + x) and U32_MASK)
            var q = (t * 0x76F50F34L) and U32_MASK
            swapAcc = (swapAcc + ((rol16(q) * 0xC3EFEA97L + q) and U32_MASK)) and U32_MASK

            t = rol16((offsets[idx + 1] + y) and U32_MASK)
            q = (t * 0x1881CE3CL) and U32_MASK
            swapLast = ((rol16(q) * 0x35BD1EC9L + q) and U32_MASK)
            swapAcc = (swapAcc + swapLast) and U32_MASK

            state = (state * keyA + x) and U32_MASK
            state = (rol16(state) * 0xCF98B111L) and U32_MASK
            state = (rol16(state) * 0x87085B9FL) and U32_MASK
            state = (rol16(state) * 0x12CEB96DL) and U32_MASK
            state = (rol16(state) * 0x257E1D83L) and U32_MASK
            acc = (acc + state) and U32_MASK

            t = (state * keyB + y) and U32_MASK
            t = (rol16(t) * 0xA27416F5L) and U32_MASK
            t = (rol16(t) * 0xD38396FFL) and U32_MASK
            state = (rol16((rol16(t) * 0x7C932B89L) and U32_MASK) * 0xBFA49F69L) and U32_MASK
            acc = (acc + state) and U32_MASK

            idx += 2
        }

        return Pair((swapLast xor state) and U32_MASK, (swapAcc xor acc) and U32_MASK)
    }
}
