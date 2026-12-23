package com.metrolist.shared.settings

import com.metrolist.shared.model.AlbumItem
import com.metrolist.shared.model.ArtistItem
import com.metrolist.shared.model.EpisodeItem
import com.metrolist.shared.model.PlaylistItem
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.YTItem

/**
 * Полностью локальный блоклист ИИ-треков и нейро-артистов (работает офлайн, без внешних запросов).
 */
object AiSlopBlocklist {
    const val CONTRIBUTION_URL = "https://github.com/Stocky-Vibecoding/Volna"

    private val localAiSlopArtists =
        setOf(
            "the velvet sundown",
            "velvet sundown",
            "breaking rust",
            "aventhis",
            "xania monet",
            "solomon ray",
            "havoc ai",
            "vadim t",
            "suno ai",
            "udio ai",
            "ai music",
            "нейросеть",
            "нейрокавер",
            "нейрошансон",
            "нейрофонк",
            "нейрорэп",
            "нейророк",
            "нейропоп",
            "нейромузыка",
            "нейрозвук",
            "нейрохит",
            "нейротрек",
            "ии музыка",
            "ии кавер",
            "ии трек",
            "кавер нейросети",
            "neural music",
            "neural cover",
        )

    private val localAiSlopSubstrings =
        listOf(
            "нейросеть",
            "нейросети",
            "нейрокавер",
            "нейрошансон",
            "нейрофонк",
            "нейрорэп",
            "нейророк",
            "нейропоп",
            "нейромузыка",
            "нейрохит",
            "нейротрек",
            "нейрозвук",
            "ии кавер",
            "ии-кавер",
            "ии музыка",
            "ии-музыка",
            "ии трек",
            "ии-трек",
            "искусственный интеллект",
            "ai cover",
            "ai-cover",
            "ai generated",
            "ai-generated",
            "ai music",
            "ai song",
            "ai remix",
            "ai version",
            "ai voice",
            "suno ai",
            "suno.com",
            "made with suno",
            "udio ai",
            "udio.com",
            "made with udio",
            "chatgpt",
        )

    private val aiTagRegex =
        Regex("""[\(\[\{]\s*(ai|ии|suno|udio|нейро)\s*[\)\]\}]|(?<![a-zа-яё0-9])(suno|udio)(?![a-zа-яё0-9])""")

    private var extraEntries: Set<String> = emptySet()

    @kotlin.concurrent.Volatile
    private var communityArtistNames: Set<String> = emptySet()

    fun updateCommunityArtists(names: Set<String>) {
        communityArtistNames = names
    }

    fun isTrackAiSlop(
        artist: String?,
        title: String?,
    ): Boolean {
        if (matchesText(title)) return true
        val rawArtist = artist?.trim().orEmpty()
        if (rawArtist.isEmpty()) return false
        if (matchesArtist(null, rawArtist)) return true
        val parts = rawArtist.split(",", "&", "feat.", "ft.", "×", " x ")
        return parts.size > 1 && parts.any { matchesArtist(null, it) }
    }

    suspend fun refresh(@Suppress("UNUSED_PARAMETER") force: Boolean = false) = Unit

    fun matches(item: YTItem): Boolean {
        if (!Settings.shared.blockAiSlopArtists) return false
        return when (item) {
            is SongItem ->
                matchesText(item.title) || item.artists.any { matchesArtist(it.id, it.name) }
            is AlbumItem ->
                matchesText(item.title) || item.artists.any { matchesArtist(it.id, it.name) }
            is ArtistItem ->
                matchesArtist(item.id, item.title)
            is EpisodeItem ->
                matchesText(item.title) || matchesArtist(item.author?.id, item.author?.name)
            is PlaylistItem ->
                matchesText(item.title) || matchesArtist(null, item.author)
            else -> false
        }
    }

    internal fun snapshot(): AiSlopBlockSnapshot =
        AiSlopBlockSnapshot(
            enabled = Settings.shared.blockAiSlopArtists,
            extraEntries = extraEntries,
        )

    internal fun matchesArtist(
        channelId: String?,
        name: String?,
        extras: Set<String> = extraEntries,
    ): Boolean {
        val cid = channelId?.trim()?.lowercase().orEmpty()
        if (cid.isNotEmpty() && cid in extras) return true
        val clean = name?.trim()?.lowercase().orEmpty()
        if (clean.isEmpty()) return false
        if (clean in localAiSlopArtists || clean in communityArtistNames || "@$clean" in extras) return true
        return matchesText(clean)
    }

    internal fun matchesText(raw: String?): Boolean {
        val lower = raw?.trim()?.lowercase().orEmpty()
        if (lower.isEmpty()) return false
        if (localAiSlopSubstrings.any { lower.contains(it) }) return true
        return aiTagRegex.containsMatchIn(lower)
    }

    internal fun replaceForTest(values: Set<String>) {
        extraEntries = values.map(String::lowercase).toSet()
    }
}

internal data class AiSlopBlockSnapshot(
    private val enabled: Boolean,
    private val extraEntries: Set<String>,
) {
    fun matches(song: SongItem): Boolean =
        enabled &&
            (
                AiSlopBlocklist.matchesText(song.title) ||
                    song.artists.any { artist ->
                        AiSlopBlocklist.matchesArtist(artist.id, artist.name, extraEntries)
                    }
            )
}
