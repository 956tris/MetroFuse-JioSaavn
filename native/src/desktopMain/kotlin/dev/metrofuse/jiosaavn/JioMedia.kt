// Metrolist Project (C) 2026, GPL-3.0. See SOURCE.
package dev.metrofuse.jiosaavn

import dev.metrofuse.api.AudioResult
import dev.metrofuse.api.ProviderError
import dev.metrofuse.api.QualityPreference
import dev.metrofuse.api.QualityPreset
import dev.metrofuse.api.StreamDescriptor
import dev.metrofuse.api.StreamTransport
import kotlinx.serialization.json.JsonObject
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

internal object JioMedia {
    private val cdnUrl = Regex("https://(?:[A-Za-z0-9-]+\\.)*saavncdn\\.com/[A-Za-z0-9_./%?=&+~-]+", RegexOption.IGNORE_CASE)
    private val previewUrl = Regex("https://jiotunepreview\\.jio\\.com/[A-Za-z0-9_./%?=&+-]+")
    private val base64 = Regex("[A-Za-z0-9+/]+={0,2}")
    private val whitespace = Regex("\\s")
    private val httpPrefix = Regex("^http://", RegexOption.IGNORE_CASE)
    private val marker = Regex("_(12|48|96|160|320)\\.(mp3|mp4)(?=$|[?])", RegexOption.IGNORE_CASE)
    private val bitrates = intArrayOf(320000, 160000, 96000, 48000, 12000)
    private val desKey = SecretKeySpec("38346591".toByteArray(Charsets.US_ASCII), "DES")
    private val base64Lookup =
        IntArray(128) { -1 }.apply {
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".forEachIndexed { index, ch ->
                this[ch.code] = index
            }
        }

    fun decrypt(encrypted: String?): String? {
        val text = encrypted?.replace(whitespace, "") ?: return null
        if (text.length !in 1..4096 || text.length % 4 != 0 || !base64.matches(text)) return null
        val plain =
            try {
                val bytes = decodeBase64(text)
                if (bytes.size % 8 != 0) return null
                val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, desKey)
                cipher.doFinal(bytes)
            } catch (_: Exception) {
                return null
            }
        if (plain.any { it.toInt() !in 32..126 }) return null
        val url = String(plain, Charsets.US_ASCII).trim().replaceFirst(httpPrefix, "https://")
        return url.takeIf(cdnUrl::matches)
    }

    // java.util.Base64 is unavailable on the host's minimum Android API 24.
    private fun decodeBase64(text: String): ByteArray {
        val padding =
            when {
                text.endsWith("==") -> 2
                text.endsWith("=") -> 1
                else -> 0
            }
        val bytes = ByteArray(text.length / 4 * 3 - padding)
        var written = 0
        for (offset in text.indices step 4) {
            val c0 = base64Lookup[text[offset].code]
            val c1 = base64Lookup[text[offset + 1].code]
            val c2 = if (text[offset + 2] == '=') 0 else base64Lookup[text[offset + 2].code]
            val c3 = if (text[offset + 3] == '=') 0 else base64Lookup[text[offset + 3].code]
            val word = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            if (written < bytes.size) bytes[written++] = (word ushr 16).toByte()
            if (written < bytes.size) bytes[written++] = (word ushr 8).toByte()
            if (written < bytes.size) bytes[written++] = word.toByte()
        }
        return bytes
    }

    fun hasMedia(song: JsonObject): Boolean =
        !(song.text("encrypted_media_url") ?: song.obj("more_info").text("encrypted_media_url")).isNullOrBlank()

    fun hasFullLocator(song: JsonObject): Boolean =
        decrypt(song.text("encrypted_media_url") ?: song.obj("more_info").text("encrypted_media_url"))
            ?.let(marker::containsMatchIn) == true

    fun unsupportedQuality(quality: QualityPreference): AudioResult? = when {
        quality.lossless -> error("LOSSLESS_UNAVAILABLE")
        (quality.maxBitrate ?: Int.MAX_VALUE) < bitrates.last() -> error("QUALITY_UNAVAILABLE")
        else -> null
    }

    fun full(
        song: JsonObject?,
        quality: QualityPreference,
    ): AudioResult {
        val id = song?.let(JioCatalog::songId) ?: return error("TRACK_UNAVAILABLE")
        val more = song.obj("more_info")
        return full(song, more, JioCatalog.trackId(id), quality)
    }

    private fun full(
        song: JsonObject,
        more: JsonObject,
        trackId: String,
        quality: QualityPreference,
    ): AudioResult {
        unsupportedQuality(quality)?.let { return it }
        val encrypted = song.text("encrypted_media_url") ?: more.text("encrypted_media_url") ?: return error("STREAM_UNAVAILABLE")
        val base = decrypt(encrypted) ?: return error("STREAM_DECODE_FAILED")
        val match = marker.find(base) ?: return error("STREAM_FORMAT_UNAVAILABLE")
        val has320 = (song.text("320kbps") ?: more.text("320kbps")).equals("true", ignoreCase = true)
        val preferred = if (quality.preset == QualityPreset.LOW) 96000 else 320000
        val ceiling = quality.maxBitrate?.coerceAtMost(preferred) ?: preferred
        val bitrate = bitrates.first { it <= ceiling && (it != 320000 || has320) }
        val mp3 = match.groupValues[2].equals("mp3", ignoreCase = true)
        val extension = if (mp3) "mp3" else "mp4"
        return AudioResult(
            stream =
                StreamDescriptor(
                    transport = StreamTransport.DIRECT,
                    locator = marker.replace(base, "_${bitrate / 1000}.$extension"),
                    mimeType = if (mp3) "audio/mpeg" else "audio/mp4",
                    codec = if (mp3) "mp3" else "mp4a.40.2",
                    bitrate = bitrate,
                    durationSeconds = JioCatalog.durationMillis(song, more).takeIf { it > 0 }?.div(1000),
                    attributes = mapOf("provider" to "jiosaavn", "content" to "full song", "trackId" to trackId, "resolvedMediaId" to trackId),
                ),
        )
    }

    fun resolve(
        song: JsonObject?,
        quality: QualityPreference,
        previews: Boolean,
    ): AudioResult {
        val id = song?.let(JioCatalog::songId) ?: return error("TRACK_UNAVAILABLE")
        val trackId = JioCatalog.trackId(id)
        val more = song.obj("more_info")
        val full = full(song, more, trackId, quality)
        if (full.stream != null || quality.lossless || full.error?.code == "QUALITY_UNAVAILABLE" || !previews) return full
        val url = more.text("vlink")?.takeIf(previewUrl::matches) ?: return full
        return AudioResult(
            stream =
                StreamDescriptor(
                    StreamTransport.DIRECT,
                    url,
                    attributes =
                        mapOf(
                            "provider" to "jiosaavn",
                            "content" to "public JioTune preview excerpt",
                            "trackId" to trackId,
                            "resolvedMediaId" to trackId,
                        ),
                ),
        )
    }

    private fun error(code: String) = AudioResult(error = ProviderError(code))
}
