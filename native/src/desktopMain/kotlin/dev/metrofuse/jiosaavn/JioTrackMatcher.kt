// Metrolist Project (C) 2026, GPL-3.0. See SOURCE.
package dev.metrofuse.jiosaavn

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

internal object JioTrackMatcher {
    private const val MIN_TOKEN_COVERAGE = 0.8
    private const val MAX_DURATION_DIFFERENCE_MS = 45_000L
    private const val MAX_DURATION_DIFFERENCE_RATIO = 0.25

    private val bracketedText = Regex("""\(([^)]*)\)|\[([^]]*)]""")
    private val combiningMarks = Regex("\\p{M}+")
    private val nonAlphaNumeric = Regex("""[^\p{L}\p{N}]+""")
    private val multiSpace = Regex("""\s+""")
    private val featuredCredit = Regex("""\b(?:feat\.?|ft\.?|featuring)\s+.*$""", RegexOption.IGNORE_CASE)
    private val noiseSuffix =
        Regex(
            """(?:\s*[-–—|]\s*|\s+)(?:official(?:\s+music)?\s+(?:audio|video)|lyric(?:s)?(?:\s+video)?|visuali[sz]er|(?:\d{4}\s+)?remaster(?:ed)?(?:\s+\d{4})?)\s*$""",
            RegexOption.IGNORE_CASE,
        )
    private val versionDescriptor =
        Regex(
            """\b(sped\s*up|speed\s*up|slowed(?:\s*(?:and|&)\s*reverb)?|nightcore|tiktok(?:\s*version)?|official(?:\s+(?:music\s+)?(?:audio|video))?|lyrics?|visuali[sz]er|remaster(?:ed)?|edit|version)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val recordingVersion =
        Regex(
            """\b(live|remix|acoustic|instrumental|karaoke|cover|demo|mashup|radio\s+edit)\b""",
            RegexOption.IGNORE_CASE,
        )
    private val speedVersion = Regex("""\b(sped\s*up|speed\s*up|slowed|nightcore)\b""", RegexOption.IGNORE_CASE)
    private val titleSeparator = Regex("""\s+[-–—|]\s+""")
    private val recordingSuffix =
        Regex(
            """\s+[-–—|]\s+.*\b(?:live|remix|acoustic|instrumental|karaoke|cover|demo|mashup|radio\s+edit|sped\s*up|speed\s*up|slowed|nightcore)\b.*$""",
            RegexOption.IGNORE_CASE,
        )
    private val latinLetters = Regex("""\p{IsLatin}""")
    private val otherLetters = Regex("""[\p{L}&&[^\p{IsLatin}]]""")
    private val artistSplit = Regex("""\s*(?:,|&|\b(?:feat\.?|ft\.?|featuring|and)\b)\s*""", RegexOption.IGNORE_CASE)
    private val artistJoinWords = Regex("""\b(?:feat|ft|featuring|and)\b""")

    data class TrackMeta(
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
    ) {
        val cacheKeySuffix: String
            get() = "${normalize(title)}|${normalizeArtist(artist)}|${durationMs / 1000}"
    }

    fun parse(json: JsonObject?): TrackMeta? {
        json ?: return null
        val title = (json["title"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (title.isEmpty()) return null
        val artist = (json["artist"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val album = (json["album"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        val durationMs = (json["durationMillis"] as? JsonPrimitive)?.longOrNull ?: 0L
        return TrackMeta(title = title, artist = artist, album = album, durationMs = durationMs)
    }

    fun searchQueries(meta: TrackMeta): List<String> {
        val credit = titleArtistCredit(meta.title)
        val rawTitle = credit?.title ?: meta.title
        val cleanTitle = cleanTitleText(rawTitle).ifBlank { rawTitle.trim() }
        val rawArtist = credit?.artist ?: meta.artist
        val primaryArtist =
            artistSplit
                .split(rawArtist)
                .firstOrNull { it.isNotBlank() }
                ?.trim()
                .orEmpty()
        val first = listOf(cleanTitle, primaryArtist).filter(String::isNotBlank).joinToString(" ")
        val second = listOf(meta.title.trim(), meta.artist.trim()).filter(String::isNotBlank).joinToString(" ")
        return listOf(first, second)
            .filter(String::isNotBlank)
            .distinctBy { it.lowercase(Locale.ROOT) }
            .take(2)
    }

    fun bestMatch(
        meta: TrackMeta,
        candidates: List<JsonObject>,
    ): JsonObject? =
        candidates
            .mapNotNull { raw ->
                score(meta, raw)?.let { points -> raw to points }
            }.maxByOrNull { it.second }
            ?.first

    private fun score(
        meta: TrackMeta,
        raw: JsonObject,
    ): Int? {
        val candidate = JioCatalog.song(raw) ?: return null
        val titleCredit = titleArtistCredit(meta.title)
        val wantedTitles = titleVariants(titleCredit?.title ?: meta.title)
        val candidateTitles = titleVariants(candidate.title)
        if (wantedTitles.isEmpty() || candidateTitles.isEmpty()) return null
        val titlePairs = wantedTitles.flatMap { w -> candidateTitles.map { c -> w to c } }
        val exactTitle = titlePairs.any { (w, c) -> w == c }
        val titleContained = titlePairs.any { (w, c) -> w.contains(c) || c.contains(w) }
        val titleCoverageMatches =
            titlePairs.any { (w, c) ->
                val wantedTokens = w.tokens()
                val candidateTokens = c.tokens()
                wantedTokens.isNotEmpty() &&
                    candidateTokens.isNotEmpty() &&
                    candidateTokens.count(wantedTokens::contains).toDouble() / candidateTokens.size >= MIN_TOKEN_COVERAGE &&
                    wantedTokens.count(candidateTokens::contains).toDouble() / wantedTokens.size >= MIN_TOKEN_COVERAGE
            }

        val wantedArtistTokens = normalizeArtist(meta.artist).tokens()
        val creditArtistTokens = titleCredit?.artist?.let(::normalizeArtist)?.tokens().orEmpty()
        val candidateArtistTokens = normalizeArtist(candidate.artist).tokens()

        fun matchesArtist(wanted: Set<String>): Boolean {
            if (wanted.isEmpty() || candidateArtistTokens.isEmpty()) return false
            val coverage = candidateArtistTokens.count(wanted::contains).toDouble() / candidateArtistTokens.size
            val reverseCoverage = wanted.count(candidateArtistTokens::contains).toDouble() / wanted.size
            return coverage >= MIN_TOKEN_COVERAGE || reverseCoverage >= MIN_TOKEN_COVERAGE
        }

        val artistMatches =
            if (creditArtistTokens.isNotEmpty()) {
                matchesArtist(creditArtistTokens)
            } else {
                matchesArtist(wantedArtistTokens)
            }
        if ((wantedArtistTokens.isNotEmpty() || creditArtistTokens.isNotEmpty()) && !artistMatches) return null
        if (!(exactTitle || (titleCoverageMatches && artistMatches))) return null

        val versionedSource = speedVersion.containsMatchIn(meta.title)
        if (versions(meta.title) != versions(candidate.title)) return null
        if (!versionedSource && speedVersion.containsMatchIn(candidate.title)) return null

        if (meta.durationMs > 0 && candidate.duration > 0 && !versionedSource) {
            val difference = abs(meta.durationMs - candidate.duration)
            val ratio = difference.toDouble() / meta.durationMs.coerceAtLeast(1L)
            if (difference > MAX_DURATION_DIFFERENCE_MS || (difference > 12_000 && ratio > MAX_DURATION_DIFFERENCE_RATIO)) {
                return null
            }
        }

        val base =
            when {
                exactTitle && artistMatches -> 400
                exactTitle -> 350
                titleContained && artistMatches -> 300
                titleContained -> 250
                else -> 200
            }
        val durationScore =
            if (meta.durationMs > 0 && candidate.duration > 0) {
                30 - (abs(meta.durationMs - candidate.duration) / 1000).coerceAtMost(30).toInt()
            } else {
                0
            }
        val albumBonus =
            if (meta.album.isNotBlank() && normalize(meta.album) == normalize(candidate.album)) 10 else 0
        val hasEncrypted =
            !(raw.text("encrypted_media_url") ?: raw.obj("more_info").text("encrypted_media_url")).isNullOrBlank()
        val playableBonus = if (hasEncrypted) 50 else 0
        val speedScore = if (versionedSource && !speedVersion.containsMatchIn(candidate.title)) -80 else 0
        return base + durationScore + albumBonus + playableBonus + speedScore
    }

    private data class ArtistCredit(
        val artist: String,
        val title: String,
    )

    private fun titleArtistCredit(rawTitle: String): ArtistCredit? {
        val unbracketed = bracketedText.replace(rawTitle) { " ".repeat(it.value.length) }
        val separator = titleSeparator.find(unbracketed) ?: return null
        if (!speedVersion.containsMatchIn(rawTitle) &&
            !noiseSuffix.containsMatchIn(rawTitle) &&
            bracketedText.findAll(rawTitle).none { versionDescriptor.containsMatchIn(it.value) }
        ) {
            return null
        }
        val title = rawTitle.substring(separator.range.last + 1).trim()
        if (versionDescriptor.replace(title, " ").none(Char::isLetter)) return null
        val artist = rawTitle.substring(0, separator.range.first).trim().takeIf(String::isNotBlank) ?: return null
        return ArtistCredit(artist, title)
    }

    private fun cleanTitleText(value: String): String {
        val withoutDescriptors =
            bracketedText.replace(value) { match ->
                val contents = match.groupValues.drop(1).firstOrNull { it.isNotBlank() }.orEmpty()
                if (versionDescriptor.containsMatchIn(contents) ||
                    recordingVersion.containsMatchIn(contents) ||
                    featuredCredit.containsMatchIn(contents)
                ) {
                    " "
                } else {
                    match.value
                }
            }
        return multiSpace
            .replace(featuredCredit.replace(recordingSuffix.replace(noiseSuffix.replace(withoutDescriptors, " "), " "), " "), " ")
            .trim()
    }

    private fun titleVariants(value: String): Set<String> {
        val variants = linkedSetOf(normalizeTitle(value))
        val parts = titleSeparator.split(value).map(::normalizeTitle).filter(String::isNotBlank)
        if (parts.size == 2 && differentScripts(parts[0], parts[1])) variants.addAll(parts)
        for (translation in bracketedText.findAll(value)) {
            val text = translation.groupValues.drop(1).firstOrNull(String::isNotBlank).orEmpty()
            val base = normalizeTitle(value.replaceRange(translation.range, " "))
            val translated = normalizeTitle(text)
            if (differentScripts(base, translated)) {
                variants += base
                variants += translated
            }
        }
        return variants.filterTo(linkedSetOf(), String::isNotBlank)
    }

    private fun differentScripts(
        first: String,
        second: String,
    ): Boolean {
        fun latin(value: String) = latinLetters.containsMatchIn(value) && !otherLetters.containsMatchIn(value)

        fun other(value: String) = otherLetters.containsMatchIn(value) && !latinLetters.containsMatchIn(value)
        return (latin(first) && other(second)) || (other(first) && latin(second))
    }

    private fun versions(title: String): Set<String> {
        val descriptors =
            bracketedText.findAll(title).map { it.value }.toList() +
                listOfNotNull(recordingSuffix.find(title)?.value)
        return descriptors.flatMap { text -> recordingVersion.findAll(text).map { normalize(it.value) }.toList() }.toSet()
    }

    private fun normalizeArtist(value: String): String =
        normalize(value).replace(artistJoinWords, " ").replace(multiSpace, " ").trim()

    private fun normalizeTitle(value: String): String = normalize(cleanTitleText(value))

    private fun normalize(value: String): String =
        Normalizer
            .normalize(value, Normalizer.Form.NFD)
            .let { combiningMarks.replace(it, "") }
            .lowercase(Locale.ROOT)
            .let { nonAlphaNumeric.replace(it, " ") }
            .trim()
            .let { multiSpace.replace(it, " ") }

    private fun String.tokens(): Set<String> = split(' ').filterTo(linkedSetOf()) { it.isNotBlank() }
}
