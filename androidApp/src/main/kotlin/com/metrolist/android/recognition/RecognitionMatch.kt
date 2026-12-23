package com.metrolist.android.recognition

import com.metrolist.shared.model.SongItem
import com.metrolist.shared.recognition.RecognitionResult

internal fun SongItem.matchesRecognition(result: RecognitionResult): Boolean = recognitionMatchScore(result) > 0

internal fun List<SongItem>.bestRecognitionMatch(result: RecognitionResult): SongItem? =
    mapNotNull { item ->
        val score = item.recognitionMatchScore(result)
        if (score > 0) item to score else null
    }.maxByOrNull { it.second }?.first

internal fun SongItem.recognitionMatchScore(result: RecognitionResult): Int {
    val targetTitle = result.title.normalizedAlnum()
    val targetTitleClean = result.title.stripTitleAnnotations().normalizedAlnum()
    val targetMainArtists = result.artist.splitArtists()
    val targetMainArtistNormalized = result.artist.normalizedAlnum()
    if (targetTitle.isEmpty() || targetMainArtists.isEmpty()) return 0

    val candidateTitleRaw = this.title
    val splitVideoTitle = candidateTitleRaw.splitVideoTitle()
    val videoArtistPart = splitVideoTitle?.first?.splitArtists().orEmpty()
    val hasConfirmedVideoArtistPrefix =
        videoArtistPart.isNotEmpty() && targetMainArtists.all { it in videoArtistPart }

    val targetVersion = result.title.extractVersionMarker()
    val candidateVersion =
        (splitVideoTitle?.second?.takeIf { hasConfirmedVideoArtistPrefix } ?: candidateTitleRaw)
            .extractVersionMarker()
    if (targetVersion != null && candidateVersion != null && targetVersion != candidateVersion) {
        return 0
    }

    val candidateTitle = candidateTitleRaw.normalizedAlnum()
    val candidateTitleClean = candidateTitleRaw.stripTitleAnnotations().normalizedAlnum()

    // Support "Artist - Title" format common in YouTube video results
    val videoTitlePart = splitVideoTitle?.second?.normalizedAlnum().orEmpty()
    val videoTitlePartClean =
        splitVideoTitle
            ?.second
            ?.stripTitleAnnotations()
            ?.normalizedAlnum()
            .orEmpty()

    val titleScore =
        when {
            candidateTitle == targetTitle -> 100
            candidateTitleClean.isNotEmpty() && candidateTitleClean == targetTitleClean -> 80
            hasConfirmedVideoArtistPrefix && videoTitlePart.isNotEmpty() && videoTitlePart == targetTitle -> 70
            hasConfirmedVideoArtistPrefix && videoTitlePartClean.isNotEmpty() && videoTitlePartClean == targetTitleClean -> 60
            else -> 0
        }
    if (titleScore == 0) return 0

    val hasIdenticalTitle =
        candidateTitle == targetTitle || (hasConfirmedVideoArtistPrefix && videoTitlePart == targetTitle)
    val targetFeaturedArtists = if (hasIdenticalTitle) emptyList() else result.title.extractFeaturedArtists()
    val targetArtists = (targetMainArtists + targetFeaturedArtists).distinct()
    val candidateTitleFeaturedArtists = candidateTitleRaw.extractFeaturedArtists()
    val candidatePerArtistNormalized =
        artists.map { it.name.removeSuffixIgnoreCase(" - Topic").normalizedAlnum() }.filter { it.isNotEmpty() }
    val candidateMetadataArtists =
        artists.flatMap { it.name.removeSuffixIgnoreCase(" - Topic").splitArtists() }.distinct()
    val candidateArtists = (candidateMetadataArtists + candidateTitleFeaturedArtists).distinct()
    val candidateArtistsJoined = candidateMetadataArtists.joinToString("")
    val targetArtistsJoined = targetArtists.joinToString("")

    val artistScore =
        when {
            candidateArtistsJoined.isNotEmpty() && candidateArtistsJoined == targetArtistsJoined -> 100

            targetMainArtistNormalized in candidatePerArtistNormalized &&
                targetFeaturedArtists.all { it in candidateArtists } -> 100

            targetArtists.all { it in candidateArtists } -> 85

            hasConfirmedVideoArtistPrefix &&
                targetArtists.all { it in videoArtistPart || it in candidateTitleFeaturedArtists } -> 70

            else -> 0
        }
    if (artistScore == 0) return 0

    return titleScore + artistScore
}

private val ARTIST_SEPARATOR_REGEX =
    Regex(
        """\s*(?:,|&|/|\+|;|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b|\bwith\b|\bx\b|\band\b)\s*""",
        RegexOption.IGNORE_CASE,
    )

private val TITLE_ANNOTATION_REGEX =
    Regex(
        """\s*[\(\[]\s*(?:(?![^)\]]*\b(?:live|remix|acoustic|instrumental|karaoke|cover|demo|sped\s+up|slowed)\b)(?:(?:official|lyrics?|lyric\s+video|audio|video|music\s+video|remaster(?:ed)?)\b|prod\b\.?)|(?:featuring\b|(?:feat|ft)\b\.?))(?:[^)\]]*?)[\)\]]""",
        RegexOption.IGNORE_CASE,
    )

private val VERSION_MARKER_REGEX = Regex("""\b(clean|explicit)\b""", RegexOption.IGNORE_CASE)

private fun String.extractVersionMarker(): String? =
    VERSION_MARKER_REGEX
        .find(this)
        ?.groupValues
        ?.get(1)
        ?.lowercase()

private val FEATURED_ARTIST_REGEX =
    Regex(
        """[\(\[]\s*(?:feat\.?|ft\.?|featuring)\s+([^)\]]+)[\)\]]""",
        RegexOption.IGNORE_CASE,
    )

private fun String.extractFeaturedArtists(): List<String> =
    FEATURED_ARTIST_REGEX
        .findAll(this)
        .flatMap { it.groupValues[1].splitArtists() }
        .toList()

private val VIDEO_TITLE_SEPARATOR_REGEX = Regex("""\s+[-–—]\s+""")

private fun String.normalizedAlnum(): String = lowercase().filter { it.isLetterOrDigit() }

private fun String.splitArtists(): List<String> {
    val parts =
        split(ARTIST_SEPARATOR_REGEX)
            .map { it.normalizedAlnum() }
            .filter { it.isNotEmpty() }
    return parts.ifEmpty {
        listOf(normalizedAlnum()).filter { it.isNotEmpty() }
    }
}

private fun String.stripTitleAnnotations(): String = replace(TITLE_ANNOTATION_REGEX, "").trim()

private fun String.splitVideoTitle(): Pair<String, String>? {
    val parts = split(VIDEO_TITLE_SEPARATOR_REGEX, limit = 2)
    return if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
        parts[0] to parts[1]
    } else {
        null
    }
}

private fun String.removeSuffixIgnoreCase(suffix: String): String =
    if (endsWith(suffix, ignoreCase = true)) dropLast(suffix.length).trimEnd() else this
