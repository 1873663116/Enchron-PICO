package com.xiongzhipeng.enchron.playbackcore

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

object SubtitleTextNormalizer {
    fun normalizeToUtf8(raw: ByteArray, languageHint: String? = null): ByteArray {
        if (raw.isEmpty()) return raw
        if (raw.size >= 3 &&
            (raw[0].toInt() and 0xFF) == 0xEF &&
            (raw[1].toInt() and 0xFF) == 0xBB &&
            (raw[2].toInt() and 0xFF) == 0xBF
        ) {
            return raw.copyOfRange(3, raw.size)
        }
        if (raw.size >= 2 &&
            (raw[0].toInt() and 0xFF) == 0xFF &&
            (raw[1].toInt() and 0xFF) == 0xFE
        ) {
            return String(raw, 2, raw.size - 2, Charsets.UTF_16LE).toByteArray(Charsets.UTF_8)
        }
        if (raw.size >= 2 &&
            (raw[0].toInt() and 0xFF) == 0xFE &&
            (raw[1].toInt() and 0xFF) == 0xFF
        ) {
            return String(raw, 2, raw.size - 2, Charsets.UTF_16BE).toByteArray(Charsets.UTF_8)
        }
        detectBomlessUtf16(raw)?.let { charset ->
            return String(raw, charset).toByteArray(Charsets.UTF_8)
        }
        if (isValidUtf8(raw)) {
            return raw
        }
        for (name in candidateCharsetNames(languageHint)) {
            val charset = runCatching { Charset.forName(name) }.getOrNull() ?: continue
            val decoded = decodeStrictOrNull(raw, charset)
            if (decoded != null) {
                return decoded.toByteArray(Charsets.UTF_8)
            }
        }
        return String(raw, Charsets.UTF_8).toByteArray(Charsets.UTF_8)
    }

    fun extractMovTextUtf8(packet: ByteArray, languageHint: String? = null): ByteArray {
        if (packet.size < 2) return ByteArray(0)
        val textLength = ((packet[0].toInt() and 0xFF) shl 8) or (packet[1].toInt() and 0xFF)
        if (textLength == 0) return ByteArray(0)
        val payload = if (2 + textLength <= packet.size) {
            packet.copyOfRange(2, 2 + textLength)
        } else {
            packet
        }
        return normalizeToUtf8(payload, languageHint)
    }

    private fun detectBomlessUtf16(raw: ByteArray): Charset? {
        if (raw.size < 4 || raw.size % 2 != 0) return null
        val samplePairs = minOf(raw.size / 2, 64)
        var evenZeros = 0
        var oddZeros = 0
        for (i in 0 until samplePairs) {
            if (raw[i * 2].toInt() == 0) evenZeros++
            if (raw[i * 2 + 1].toInt() == 0) oddZeros++
        }
        val threshold = (samplePairs * 3) / 10
        if (oddZeros >= threshold && oddZeros >= evenZeros * 4) return Charsets.UTF_16LE
        if (evenZeros >= threshold && evenZeros >= oddZeros * 4) return Charsets.UTF_16BE
        return null
    }

    private fun isValidUtf8(raw: ByteArray): Boolean {
        return decodeStrictOrNull(raw, Charsets.UTF_8) != null
    }

    private fun decodeStrictOrNull(raw: ByteArray, charset: Charset): String? {
        return runCatching {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(raw)).toString()
        }.getOrNull()
    }

    private fun candidateCharsetNames(languageHint: String?): List<String> {
        val lang = languageHint?.trim()?.lowercase().orEmpty()
        return when {
            lang.startsWith("ja") || lang == "jpn" ->
                listOf("Shift_JIS", "EUC-JP", "GB18030", "Big5", "EUC-KR", "windows-1252")
            lang.startsWith("ko") || lang == "kor" ->
                listOf("EUC-KR", "GB18030", "Shift_JIS", "Big5", "windows-1252")
            lang.contains("tw") || lang.contains("hk") || lang.contains("hant") || lang.contains("cht") ->
                listOf("Big5", "GB18030", "Shift_JIS", "EUC-KR", "windows-1252")
            else ->
                listOf("GB18030", "Big5", "Shift_JIS", "EUC-KR", "windows-1252")
        }
    }
}
