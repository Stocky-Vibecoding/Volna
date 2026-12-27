package com.metrolist.android.custom

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class ResolvedCustomStream(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val mimeType: String? = null,
    val bitrate: Int? = null,
    val durationSec: Long? = null,
    val clientName: String,
    val isHls: Boolean = false,
    val sourceTrackId: String? = null,
    val coverUrl: String? = null,
)

data class YandexResolveOutcome(
    val stream: ResolvedCustomStream?,
    val trackId: String? = null,
    val coverUrl: String? = null,
    val censorshipDetected: Boolean = false,
    val censorshipReason: String? = null,
)

data class YandexRotorTrack(
    val trackId: String,
    val albumId: String?,
    val artist: String,
    val title: String,
    val durationSec: Long?,
    val coverUrl: String?,
    val isExplicit: Boolean,
    val available: Boolean,
    val batchId: String? = null,
) {
    val rotorTrackKey: String
        get() = if (!albumId.isNullOrBlank()) "$trackId:$albumId" else trackId
}

data class YandexRotorBatch(
    val batchId: String?,
    val tracks: List<YandexRotorTrack>,
    val lastTrackId: String?,
    val radioSessionId: String? = null,
    val isPublicGraphFallback: Boolean = false,
)

data class YandexArtistProfile(
    val similarArtists: List<String> = emptyList(),
    val popularTracks: List<AiTrackSuggestion> = emptyList(),
    val genres: List<String> = emptyList(),
)

private data class YandexTrackCandidate(
    val id: String,
    val title: String,
    val artist: String,
    val durationSec: Long?,
    val isExplicit: Boolean,
    val version: String,
    val available: Boolean,
    val coverUrl: String?,
    val hasRestrictionDisclaimer: Boolean,
    val releaseYear: Int? = null,
    val releaseDateMs: Long? = null,
)

class YandexMusicProvider(
    private val configStore: CustomConfigStore,
) {
    private val statusCheckMutex = Mutex()
    private val releaseInfoCache = ConcurrentHashMap<String, Pair<Int?, Long?>>()
    private val artistIdCache = ConcurrentHashMap<String, String>()
    private val artistGraphCache = ConcurrentHashMap<String, YandexArtistProfile>()
    private val artistPopularTracksCache = ConcurrentHashMap<String, List<YandexRotorTrack>>()
    private val similarTracksCache = ConcurrentHashMap<String, List<YandexRotorTrack>>()

    @Volatile
    private var cachedAccountUid: String? = null

    @Volatile
    private var cachedAccountUidToken: String? = null

    /** Профиль артиста из Яндекс.Музыки (/artists/{id}/brief-info): жанры, похожие артисты и топ-треки. */
    suspend fun fetchArtistBriefProfile(artistName: String): YandexArtistProfile = fetchArtistBriefGraph(artistName)

    /** Похожие артисты из графа Яндекс.Музыки (/artists/{id}/brief-info) — идеально для РУ-сцены. */
    suspend fun fetchSimilarArtists(
        artistName: String,
        limit: Int = 6,
    ): List<String> = fetchArtistBriefGraph(artistName).similarArtists.take(limit)

    /** Популярные треки артиста из Яндекс.Музыки — для фолбэк-волны без Last.fm. */
    suspend fun fetchArtistTopTracks(
        artistName: String,
        limit: Int = 6,
    ): List<AiTrackSuggestion> = fetchArtistBriefGraph(artistName).popularTracks.take(limit)

    /**
     * Похожие треки из Яндекс.Музыки (`/tracks/{id}/similar`) — работает для волны от конкретного трека,
     * распространения лайков и публичного графа без подписки Плюс.
     */
    suspend fun fetchSimilarTracks(
        trackId: String,
        limit: Int = 10,
    ): List<YandexRotorTrack> {
        val cleanId =
            trackId
                .trim()
                .removePrefix("ym_")
                .substringBefore(':')
                .takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                ?: return emptyList()
        similarTracksCache[cleanId]?.let { return it.take(limit) }

        val token = sanitizeToken(configStore.current.yandexToken)
        val headers =
            if (token.isNotBlank()) {
                authHeaders(token)
            } else {
                mapOf("User-Agent" to CLIENT_USER_AGENT, "Accept-Language" to "ru")
            }
        val fetched: List<YandexRotorTrack> =
            try {
                val resp = CustomHttp.get("$API_BASE/tracks/$cleanId/similar", headers = headers, timeoutMs = 4_000)
                if (!resp.isSuccess || resp.body.isBlank()) {
                    emptyList()
                } else {
                    val arr =
                        JSONObject(resp.body)
                            .optJSONObject("result")
                            ?.optJSONArray("similarTracks")
                    if (arr == null) {
                        emptyList()
                    } else {
                        buildList<YandexRotorTrack> {
                            for (i in 0 until minOf(arr.length(), 20)) {
                                val track = arr.optJSONObject(i) ?: continue
                                val id = track.optString("id").trim()
                                val title = track.optString("title").trim()
                                if (id.isBlank() || title.isBlank()) continue
                                if (!track.optBoolean("available", true)) continue
                                val artistsArr = track.optJSONArray("artists")
                                var isSlopArtist = false
                                val artist =
                                    buildList<String> {
                                        if (artistsArr != null) {
                                            for (j in 0 until artistsArr.length()) {
                                                val aObj = artistsArr.optJSONObject(j) ?: continue
                                                if (CommunityListsManager.isYandexArtistAiSlop(aObj.optString("id"))) {
                                                    isSlopArtist = true
                                                }
                                                aObj.optString("name").takeIf { it.isNotBlank() }?.let(::add)
                                            }
                                        }
                                    }.joinToString(", ")
                                if (isSlopArtist) continue
                                if (artist.isBlank()) continue
                                val albumId = track.optJSONArray("albums")?.optJSONObject(0)?.optString("id")?.takeIf { it.isNotBlank() }
                                val durationSec =
                                    track
                                        .optLong("durationMs", -1L)
                                        .takeIf { it > 0L }
                                        ?.div(1000L)
                                val coverUrl = formatHdCover(track.optString("coverUri"))
                                val isExplicit =
                                    track.optString("contentWarning").equals("explicit", ignoreCase = true) ||
                                        hasDisclaimerToken(track.optJSONArray("disclaimers"), "explicit")
                                add(
                                    YandexRotorTrack(
                                        trackId = id,
                                        albumId = albumId,
                                        artist = artist,
                                        title = title,
                                        durationSec = durationSec,
                                        coverUrl = coverUrl,
                                        isExplicit = isExplicit,
                                        available = true,
                                    ),
                                )
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        if (fetched.isNotEmpty()) {
            if (similarTracksCache.size > 300) similarTracksCache.clear()
            similarTracksCache[cleanId] = fetched
        }
        return fetched.take(limit)
    }

    /**
     * Загружает пачку треков из «Моей волны» Яндекс.Музыки:
     * 1) Новый сессионный ротор (/rotor/session/new и /rotor/session/{id}/tracks) с короткими пачками и опциональным трек-сидом из локальных лайков;
     * 2) Автоматический фолбэк на классический /rotor/station/user:onyourwave/tracks.
     */
    suspend fun fetchRotorWaveBatch(
        character: WaveCharacter = WaveCharacter.DEFAULT,
        language: WaveLanguage = WaveLanguage.ANY,
        mood: WaveMood = WaveMood.ANY,
        lastTrackId: String? = null,
        radioSessionId: String? = null,
        seedTrackId: String? = null,
        applySettings: Boolean = true,
        limit: Int = 8,
    ): Result<YandexRotorBatch> {
        val token = sanitizeToken(configStore.current.yandexToken)
        if (token.isBlank()) {
            return Result.failure(IllegalStateException("NO_TOKEN"))
        }
        val headers = authHeaders(token)
        if (applySettings) {
            val diversity =
                when (character) {
                    WaveCharacter.FAVORITE -> "favorite"
                    WaveCharacter.DISCOVERY -> "discover"
                    WaveCharacter.POPULAR -> "popular"
                    WaveCharacter.DEFAULT -> "default"
                }
            val lang =
                when (language) {
                    WaveLanguage.RUSSIAN -> "russian"
                    WaveLanguage.FOREIGN -> "not-russian"
                    WaveLanguage.INSTRUMENTAL -> "without-words"
                    WaveLanguage.ANY -> "any"
                }
            val moodEnergy =
                when (mood) {
                    WaveMood.DRIVE, WaveMood.HARD_BASS -> "active"
                    WaveMood.FUN -> "fun"
                    WaveMood.CHILL, WaveMood.NIGHT -> "calm"
                    WaveMood.SAD -> "sad"
                    WaveMood.ANY -> "all"
                }
            runCatching {
                val settingsBody =
                    JSONObject()
                        .put("diversity", diversity)
                        .put("language", lang)
                        .put("moodEnergy", moodEnergy)
                        .toString()
                CustomHttp.postJson(
                    url = "$API_BASE/rotor/station/user:onyourwave/settings2",
                    jsonBody = settingsBody,
                    headers = headers,
                    timeoutMs = 4_500,
                )
            }
        }

        // 1. Новый сессионный ротор (/rotor/session/new -> /rotor/session/{id}/tracks)
        val sessionAttempt =
            try {
                fetchRotorSessionBatch(
                    headers = headers,
                    radioSessionId = radioSessionId,
                    seedTrackId = seedTrackId,
                    lastTrackId = lastTrackId,
                    limit = limit,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        if (sessionAttempt != null && sessionAttempt.tracks.isNotEmpty()) {
            return Result.success(sessionAttempt)
        }

        // 2. Классический фолбэк (/rotor/station/user:onyourwave/tracks)
        return try {
            val collected = ArrayList<YandexRotorTrack>(limit.coerceAtLeast(6))
            val seenTrackIds = HashSet<String>()
            var lastBatchId: String? = null
            var nextLastId: String? = lastTrackId
            val maxPages = if (limit > 8) 2 else 1

            for (pageIndex in 0 until maxPages) {
                val queueParam = nextLastId?.takeIf { it.isNotBlank() }?.let { "&queue=${CustomHttp.urlEncode(it)}" }.orEmpty()
                val url = "$API_BASE/rotor/station/user:onyourwave/tracks?settings2=true$queueParam"
                val resp = CustomHttp.get(url = url, headers = headers, timeoutMs = 9_000)
                if (!resp.isSuccess) {
                    if (collected.isNotEmpty()) break
                    return Result.failure(IllegalStateException("Яндекс Волна: HTTP ${resp.code}"))
                }
                val resultObj = JSONObject(resp.body).optJSONObject("result")
                val batchId = resultObj?.optString("batchId")?.trim()?.takeIf { it.isNotBlank() }
                if (batchId != null) lastBatchId = batchId
                val sequence = resultObj?.optJSONArray("sequence")
                if (sequence == null) {
                    if (collected.isNotEmpty()) break
                    return Result.failure(IllegalStateException("Яндекс Волна вернула пустой ответ"))
                }
                val prevLastId = nextLastId
                val parsed = parseRotorSequence(sequence, batchId = batchId, seenTrackIds = seenTrackIds, limit = limit - collected.size)
                if (parsed.second != null) nextLastId = parsed.second
                collected.addAll(parsed.first)
                if (collected.size >= limit || parsed.first.isEmpty() || nextLastId.isNullOrBlank() || nextLastId == prevLastId) {
                    break
                }
            }
            if (collected.isEmpty()) {
                Result.failure(IllegalStateException("Яндекс Волна не вернула треков"))
            } else {
                Result.success(YandexRotorBatch(batchId = lastBatchId, tracks = collected, lastTrackId = nextLastId, radioSessionId = null))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun fetchRotorSessionBatch(
        headers: Map<String, String>,
        radioSessionId: String?,
        seedTrackId: String?,
        lastTrackId: String?,
        limit: Int,
    ): YandexRotorBatch? {
        val seenTrackIds = HashSet<String>()
        if (!radioSessionId.isNullOrBlank()) {
            val queueArr = JSONArray()
            if (!lastTrackId.isNullOrBlank()) queueArr.put(lastTrackId)
            val body = JSONObject().put("queue", queueArr).toString()
            val resp =
                CustomHttp.postJson(
                    url = "$API_BASE/rotor/session/${CustomHttp.urlEncode(radioSessionId)}/tracks",
                    jsonBody = body,
                    headers = headers,
                    timeoutMs = 7_500,
                )
            if (!resp.isSuccess) return null
            val resultObj = JSONObject(resp.body).optJSONObject("result") ?: return null
            val batchId = resultObj.optString("batchId").trim().takeIf { it.isNotBlank() }
            val sequence = resultObj.optJSONArray("sequence") ?: return null
            val (tracks, lastId) = parseRotorSequence(sequence, batchId = batchId, seenTrackIds = seenTrackIds, limit = limit)
            if (tracks.isEmpty()) return null
            return YandexRotorBatch(
                batchId = batchId,
                tracks = tracks,
                lastTrackId = lastId ?: lastTrackId,
                radioSessionId = radioSessionId,
            )
        }

        val cleanSeedTrack = seedTrackId?.trim()?.removePrefix("ym_")?.takeIf { it.isNotBlank() && !it.startsWith("alb_") }
        val seedAttempts =
            if (!cleanSeedTrack.isNullOrBlank()) {
                listOf(listOf("track:$cleanSeedTrack"), listOf("user:onyourwave"))
            } else {
                listOf(listOf("user:onyourwave"))
            }

        for (seeds in seedAttempts) {
            val seedsJson = JSONArray()
            seeds.forEach { seedsJson.put(it) }
            val body =
                JSONObject()
                    .put("seeds", seedsJson)
                    .put("includeTracksInResponse", true)
                    .toString()
            val resp =
                CustomHttp.postJson(
                    url = "$API_BASE/rotor/session/new",
                    jsonBody = body,
                    headers = headers,
                    timeoutMs = 7_500,
                )
            if (!resp.isSuccess) continue
            val resultObj = JSONObject(resp.body).optJSONObject("result") ?: continue
            val newSessionId = resultObj.optString("radioSessionId").trim().takeIf { it.isNotBlank() } ?: continue
            val batchId = resultObj.optString("batchId").trim().takeIf { it.isNotBlank() }
            val sequence = resultObj.optJSONArray("sequence") ?: continue
            val (tracks, lastId) = parseRotorSequence(sequence, batchId = batchId, seenTrackIds = seenTrackIds, limit = limit)
            if (tracks.isEmpty()) continue
            return YandexRotorBatch(
                batchId = batchId,
                tracks = tracks,
                lastTrackId = lastId,
                radioSessionId = newSessionId,
            )
        }
        return null
    }

    private fun parseRotorSequence(
        sequence: JSONArray,
        batchId: String?,
        seenTrackIds: MutableSet<String>,
        limit: Int,
    ): Pair<List<YandexRotorTrack>, String?> {
        val out = ArrayList<YandexRotorTrack>(limit.coerceAtLeast(4))
        var nextLastId: String? = null
        for (i in 0 until sequence.length()) {
            val entry = sequence.optJSONObject(i) ?: continue
            val track = entry.optJSONObject("track") ?: continue
            val id = track.optString("id").trim()
            if (id.isBlank()) continue
            nextLastId = id
            if (!seenTrackIds.add(id)) continue
            val artistsArr = track.optJSONArray("artists")
            if (track.optBoolean("isAi", false) ||
                hasAiDisclaimer(track.optJSONArray("disclaimers")) ||
                hasArtistAiDisclaimer(artistsArr)
            ) {
                continue
            }
            val title = track.optString("title").trim()
            if (title.isBlank()) continue
            val artist =
                buildList {
                    if (artistsArr != null) {
                        for (j in 0 until artistsArr.length()) {
                            artistsArr.optJSONObject(j)?.optString("name")?.takeIf { it.isNotBlank() }?.let(::add)
                        }
                    }
                }.joinToString(", ")
            if (artist.isBlank()) continue
            val albumId =
                track
                    .optJSONArray("albums")
                    ?.optJSONObject(0)
                    ?.optString("id")
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
            val durationSec =
                track
                    .optLong("durationMs", -1L)
                    .takeIf { it > 0L }
                    ?.div(1000L)
            val coverUrl = formatHdCover(track.optString("coverUri"))
            val isExplicit =
                track.optString("contentWarning").equals("explicit", ignoreCase = true) ||
                    hasDisclaimerToken(track.optJSONArray("disclaimers"), "explicit")
            val available = track.optBoolean("available", true)
            out.add(
                YandexRotorTrack(
                    trackId = id,
                    albumId = albumId,
                    artist = artist,
                    title = title,
                    durationSec = durationSec,
                    coverUrl = coverUrl,
                    isExplicit = isExplicit,
                    available = available,
                    batchId = batchId,
                ),
            )
            if (out.size >= limit) break
        }
        return out to nextLastId
    }

    /**
     * Публичная волна по графу артистов Яндекс.Музыки — работает БЕЗ аккаунта Яндекса и БЕЗ подписки Плюс,
     * опираясь на локальные лайки и топ артистов пользователя в Volna. Звук отдаётся через VK / YouTube Music.
     */
    suspend fun fetchPublicGraphWaveBatch(
        seedArtists: List<String>,
        seedTrackIds: List<String> = emptyList(),
        character: WaveCharacter = WaveCharacter.DEFAULT,
        language: WaveLanguage = WaveLanguage.ANY,
        limit: Int = 14,
    ): Result<YandexRotorBatch> {
        val cleanSeeds = seedArtists.map { it.trim() }.filter { it.length >= 2 }.distinctBy { it.lowercase() }
        val cleanTrackSeeds =
            seedTrackIds
                .map { it.trim().removePrefix("ym_").substringBefore(':') }
                .filter { it.isNotEmpty() && it.all(Char::isDigit) }
                .distinct()
                .take(3)
        if (cleanSeeds.isEmpty() && cleanTrackSeeds.isEmpty()) {
            return Result.failure(IllegalStateException("Добавь хотя бы пару лайков или войди в Яндекс для старта волны"))
        }
        return try {
            val selectedSeeds = cleanSeeds.shuffled().take(4)
            val similarNames = LinkedHashSet<String>()
            val collected = ArrayList<YandexRotorTrack>(limit * 2)
            val seenIds = HashSet<String>()

            // Параллельно дёргаем /tracks/{id}/similar от свежих локальных лайков и brief-info от артистов
            withTimeoutOrNull(5_000L) {
                coroutineScope {
                    val similarTrackTasks =
                        cleanTrackSeeds.map { tid ->
                            async(Dispatchers.IO) { fetchSimilarTracks(tid, limit = 6) }
                        }
                    val artistTasks =
                        selectedSeeds.map { seed ->
                            async(Dispatchers.IO) {
                                val (sim, _) = fetchArtistBriefGraph(seed)
                                val pop = fetchArtistPopularRotorTracks(seed, limit = 6)
                                Triple(seed, sim, pop)
                            }
                        }
                    similarTrackTasks.awaitAll().flatten().forEach { t ->
                        if (seenIds.add(t.trackId)) collected.add(t)
                    }
                    artistTasks.awaitAll().forEach { (_, sim, pop) ->
                        sim.forEach { similarNames.add(it) }
                        if (character != WaveCharacter.DISCOVERY) {
                            pop.forEach { t ->
                                if (seenIds.add(t.trackId)) collected.add(t)
                            }
                        }
                    }
                }
            }

            val seedNorms = cleanSeeds.mapTo(HashSet()) { TrackMatcher.normalize(it) }
            val neighborTargets =
                similarNames
                    .filter { TrackMatcher.normalize(it) !in seedNorms }
                    .shuffled()
                    .take(if (character == WaveCharacter.FAVORITE) 3 else 6)

            if (neighborTargets.isNotEmpty()) {
                withTimeoutOrNull(4_500L) {
                    coroutineScope {
                        neighborTargets
                            .map { neighbor ->
                                async(Dispatchers.IO) {
                                    fetchArtistPopularRotorTracks(neighbor, limit = 5)
                                }
                            }.awaitAll()
                            .flatten()
                            .forEach { t ->
                                if (seenIds.add(t.trackId)) collected.add(t)
                            }
                    }
                }
            }

            val langFiltered =
                collected
                    .filter { t -> WaveQualityValidator.matchesLanguageFilter(t.artist, t.title, language) }
                    .ifEmpty { collected }
                    .shuffled()
                    .take(limit)

            if (langFiltered.isEmpty()) {
                Result.failure(IllegalStateException("Каталог Яндекса не вернул треков по локальным лайкам"))
            } else {
                Result.success(
                    YandexRotorBatch(
                        batchId = null,
                        tracks = langFiltered,
                        lastTrackId = langFiltered.lastOrNull()?.trackId,
                        radioSessionId = null,
                        isPublicGraphFallback = true,
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun fetchArtistPopularRotorTracks(
        artistName: String,
        limit: Int = 6,
    ): List<YandexRotorTrack> {
        val clean = TrackMatcher.cleanSearchTerm(artistName).trim()
        if (clean.length < 2) return emptyList()
        val cacheKey = clean.lowercase()
        artistPopularTracksCache[cacheKey]?.let { return it.take(limit) }

        val token = sanitizeToken(configStore.current.yandexToken)
        val headers =
            if (token.isNotBlank()) {
                authHeaders(token)
            } else {
                mapOf("User-Agent" to CLIENT_USER_AGENT, "Accept-Language" to "ru")
            }
        val artistId = lookupArtistId(clean, headers) ?: return emptyList()
        val tracks: List<YandexRotorTrack> =
            try {
                val resp = CustomHttp.get("$API_BASE/artists/$artistId/brief-info", headers = headers, timeoutMs = 4_000)
                if (!resp.isSuccess) {
                    emptyList<YandexRotorTrack>()
                } else {
                    val result = JSONObject(resp.body).optJSONObject("result")
                    val tracksArr = result?.optJSONArray("popularTracks")
                    buildList<YandexRotorTrack> {
                        if (tracksArr != null) {
                            for (i in 0 until minOf(tracksArr.length(), 12)) {
                                val item = tracksArr.optJSONObject(i) ?: continue
                                val id = item.optString("id").trim()
                                if (id.isBlank()) continue
                                val artistsArr = item.optJSONArray("artists")
                                if (item.optBoolean("isAi", false) ||
                                    hasAiDisclaimer(item.optJSONArray("disclaimers")) ||
                                    hasArtistAiDisclaimer(artistsArr)
                                ) {
                                    continue
                                }
                                val title = item.optString("title").trim()
                                if (title.isBlank()) continue
                                val art =
                                    buildList {
                                        if (artistsArr != null) {
                                            for (j in 0 until artistsArr.length()) {
                                                artistsArr.optJSONObject(j)?.optString("name")?.takeIf { it.isNotBlank() }?.let(::add)
                                            }
                                        }
                                    }.joinToString(", ").ifBlank { clean }
                                val albumId =
                                    item
                                        .optJSONArray("albums")
                                        ?.optJSONObject(0)
                                        ?.optString("id")
                                        ?.trim()
                                        ?.takeIf { it.isNotBlank() }
                                val durationSec =
                                    item
                                        .optLong("durationMs", -1L)
                                        .takeIf { it > 0L }
                                        ?.div(1000L)
                                val coverUrl = formatHdCover(item.optString("coverUri"))
                                val isExplicit =
                                    item.optString("contentWarning").equals("explicit", ignoreCase = true) ||
                                        hasDisclaimerToken(item.optJSONArray("disclaimers"), "explicit")
                                add(
                                    YandexRotorTrack(
                                        trackId = id,
                                        albumId = albumId,
                                        artist = art,
                                        title = title,
                                        durationSec = durationSec,
                                        coverUrl = coverUrl,
                                        isExplicit = isExplicit,
                                        available = item.optBoolean("available", true),
                                    ),
                                )
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList<YandexRotorTrack>()
            }
        if (tracks.isNotEmpty()) {
            if (artistPopularTracksCache.size > 250) artistPopularTracksCache.clear()
            artistPopularTracksCache[cacheKey] = tracks
        }
        return tracks.take(limit)
    }

    /**
     * Отправляет обратную связь в ротор Яндекс.Музыки:
     * в новую сессию (/rotor/session/{id}/feedback) или в классическую станцию (/rotor/station/user:onyourwave/feedback).
     */
    suspend fun sendRotorFeedback(
        type: String,
        trackKey: String? = null,
        totalPlayedSeconds: Double? = null,
        batchId: String? = null,
        radioSessionId: String? = null,
    ) {
        val token = sanitizeToken(configStore.current.yandexToken)
        if (token.isBlank()) return
        val headers = authHeaders(token)
        val timestamp =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }
                .format(Date())

        val eventObj =
            JSONObject()
                .put("type", type)
                .put("timestamp", timestamp)
                .apply {
                    if (type == "radioStarted") put("from", "volna-android")
                    if (!trackKey.isNullOrBlank()) put("trackId", trackKey)
                    if (totalPlayedSeconds != null && totalPlayedSeconds >= 0.0) {
                        put("totalPlayedSeconds", totalPlayedSeconds)
                    }
                }

        if (!radioSessionId.isNullOrBlank()) {
            val sessionBody =
                JSONObject()
                    .put("event", eventObj)
                    .apply {
                        if (!batchId.isNullOrBlank()) put("batchId", batchId)
                    }.toString()
            val sent =
                runCatching {
                    CustomHttp.postJson(
                        url = "$API_BASE/rotor/session/${CustomHttp.urlEncode(radioSessionId)}/feedback",
                        jsonBody = sessionBody,
                        headers = headers,
                        timeoutMs = 5_000,
                    ).isSuccess
                }.getOrDefault(false)
            if (sent) return
        }

        val batchQuery = batchId?.takeIf { it.isNotBlank() }?.let { "?batch-id=${CustomHttp.urlEncode(it)}" }.orEmpty()
        runCatching {
            CustomHttp.postJson(
                url = "$API_BASE/rotor/station/user:onyourwave/feedback$batchQuery",
                jsonBody = eventObj.toString(),
                headers = headers,
                timeoutMs = 5_000,
            )
        }
    }

    /** Добавляет трек в «Мне нравится» на аккаунте Яндекс.Музыки (работает даже без Плюса). */
    suspend fun likeTrackInYandex(
        artist: String,
        title: String,
        knownYandexId: String? = null,
    ): Result<String> {
        val token = sanitizeToken(configStore.current.yandexToken)
        if (token.isBlank()) {
            return Result.failure(IllegalStateException("Токен Яндекса не указан"))
        }
        val uid = resolveAccountUid(token) ?: return Result.failure(IllegalStateException("Не удалось определить UID Яндекса"))
        val cleanKnown =
            knownYandexId
                ?.trim()
                ?.removePrefix("ym_")
                ?.takeIf { it.isNotBlank() && !it.startsWith("alb_") && it.all(Char::isDigit) }
        val trackId =
            cleanKnown
                ?: searchCatalogTrack(
                    artist = artist,
                    title = title,
                    rejectSuspectedCensored = false,
                )?.externalId?.removePrefix("ym_")?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }
                ?: return Result.failure(IllegalStateException("Трек не найден в Я.Музыке"))

        return try {
            val resp =
                CustomHttp.postForm(
                    url = "$API_BASE/users/$uid/likes/tracks/add-multiple",
                    formBody = "track-ids=${CustomHttp.urlEncode(trackId)}",
                    headers = authHeaders(token),
                    timeoutMs = 5_000,
                )
            if (resp.isSuccess) {
                Result.success(trackId)
            } else {
                Result.failure(IllegalStateException("Яндекс лайк: HTTP ${resp.code}"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun resolveAccountUid(token: String): String? {
        if (cachedAccountUidToken == token && !cachedAccountUid.isNullOrBlank()) {
            return cachedAccountUid
        }
        return try {
            val response =
                CustomHttp.get(
                    url = "$API_BASE/account/status",
                    headers = authHeaders(token),
                    timeoutMs = 5_000,
                )
            if (!response.isSuccess) return null
            val uid =
                JSONObject(response.body)
                    .optJSONObject("result")
                    ?.optJSONObject("account")
                    ?.optString("uid")
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
            if (uid != null) {
                cachedAccountUid = uid
                cachedAccountUidToken = token
            }
            uid
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun fetchRotorWaveTracks(
        character: WaveCharacter = WaveCharacter.DEFAULT,
        language: WaveLanguage = WaveLanguage.ANY,
        mood: WaveMood = WaveMood.ANY,
        lastTrackId: String? = null,
        limit: Int = 20,
    ): Result<Pair<List<AiTrackSuggestion>, String?>> =
        fetchRotorWaveBatch(
            character = character,
            language = language,
            mood = mood,
            lastTrackId = lastTrackId,
            limit = limit,
        ).map { batch ->
            batch.tracks.map { AiTrackSuggestion(artist = it.artist, title = it.title) } to batch.lastTrackId
        }

    private suspend fun fetchArtistBriefGraph(artistName: String): YandexArtistProfile {
        val clean = TrackMatcher.cleanSearchTerm(artistName).trim()
        if (clean.length < 2) return YandexArtistProfile()
        val cacheKey = clean.lowercase()
        artistGraphCache[cacheKey]?.let { return it }

        val token = sanitizeToken(configStore.current.yandexToken)
        val headers =
            if (token.isNotBlank()) {
                authHeaders(token)
            } else {
                mapOf("User-Agent" to CLIENT_USER_AGENT, "Accept-Language" to "ru")
            }
        val artistId = lookupArtistId(clean, headers) ?: return YandexArtistProfile()
        val fetched =
            try {
                val resp = CustomHttp.get("$API_BASE/artists/$artistId/brief-info", headers = headers, timeoutMs = 4_000)
                if (!resp.isSuccess) {
                    YandexArtistProfile()
                } else {
                    val result = JSONObject(resp.body).optJSONObject("result")
                    val genreSet = LinkedHashSet<String>()
                    val artistGenresArr = result?.optJSONObject("artist")?.optJSONArray("genres")
                    if (artistGenresArr != null) {
                        for (i in 0 until artistGenresArr.length()) {
                            val g = artistGenresArr.optString(i).trim().lowercase()
                            if (g.length >= 2) genreSet.add(g)
                        }
                    }

                    val simArr = result?.optJSONArray("similarArtists")
                    val similar =
                        buildList {
                            if (simArr != null) {
                                for (i in 0 until minOf(simArr.length(), 14)) {
                                    val simObj = simArr.optJSONObject(i) ?: continue
                                    val name = simObj.optString("name").trim()
                                    if (name.length >= 2 && !name.equals(clean, ignoreCase = true)) {
                                        add(name)
                                    }
                                    if (genreSet.isEmpty() && i < 3) {
                                        val sGenres = simObj.optJSONArray("genres")
                                        if (sGenres != null) {
                                            for (gIdx in 0 until sGenres.length()) {
                                                val g = sGenres.optString(gIdx).trim().lowercase()
                                                if (g.length >= 2) genreSet.add(g)
                                            }
                                        }
                                    }
                                }
                            }
                        }.distinctBy { it.lowercase() }

                    val tracksArr = result?.optJSONArray("popularTracks")
                    val tracks =
                        buildList {
                            if (tracksArr != null) {
                                for (i in 0 until minOf(tracksArr.length(), 12)) {
                                    val item = tracksArr.optJSONObject(i) ?: continue
                                    if (!item.optBoolean("available", true)) continue
                                    val title = item.optString("title").trim()
                                    if (title.isBlank()) continue
                                    val artistsArray = item.optJSONArray("artists")
                                    val art =
                                        buildList {
                                            if (artistsArray != null) {
                                                for (j in 0 until artistsArray.length()) {
                                                    artistsArray.optJSONObject(j)?.optString("name")?.takeIf { it.isNotBlank() }?.let(::add)
                                                }
                                            }
                                        }.joinToString(", ").ifBlank { clean }
                                    add(AiTrackSuggestion(artist = art, title = title))
                                }
                            }
                        }
                    YandexArtistProfile(
                        similarArtists = similar,
                        popularTracks = tracks,
                        genres = genreSet.toList(),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                YandexArtistProfile()
            }
        if (fetched.similarArtists.isNotEmpty() || fetched.popularTracks.isNotEmpty() || fetched.genres.isNotEmpty()) {
            if (artistGraphCache.size > 300) artistGraphCache.clear()
            artistGraphCache[cacheKey] = fetched
        }
        return fetched
    }

    private suspend fun lookupArtistId(
        cleanArtist: String,
        headers: Map<String, String>,
    ): String? {
        val cacheKey = cleanArtist.lowercase()
        artistIdCache[cacheKey]?.let { return it }
        return try {
            val url = "$API_BASE/search?type=artist&text=${CustomHttp.urlEncode(cleanArtist)}&page=0&nocorrect=false"
            val resp = CustomHttp.get(url, headers = headers, timeoutMs = 3_500)
            if (!resp.isSuccess) return null
            val results =
                JSONObject(resp.body)
                    .optJSONObject("result")
                    ?.optJSONObject("artists")
                    ?.optJSONArray("results")
                    ?: return null
            val targetNorm = TrackMatcher.normalize(cleanArtist)
            var bestId: String? = null
            var bestScore = -1
            for (i in 0 until minOf(results.length(), 6)) {
                val obj = results.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val name = obj.optString("name").trim()
                if (id.isBlank() || name.isBlank()) continue
                val norm = TrackMatcher.normalize(name)
                val score =
                    when {
                        norm == targetNorm -> 100
                        norm.contains(targetNorm) || targetNorm.contains(norm) -> 60
                        i == 0 -> 20
                        else -> 0
                    }
                if (score > bestScore) {
                    bestScore = score
                    bestId = id
                }
            }
            if (!bestId.isNullOrBlank()) {
                if (artistIdCache.size > 400) artistIdCache.clear()
                artistIdCache[cacheKey] = bestId
            }
            bestId
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun checkPlusStatus(
        token: String = configStore.current.yandexToken,
    ): YandexPlusStatus {
        val cleanToken = sanitizeToken(token)
        if (cleanToken.isBlank()) {
            configStore.setYandexPlusStatus(YandexPlusStatus.NO_TOKEN)
            return YandexPlusStatus.NO_TOKEN
        }

        val status =
            try {
                val response =
                    CustomHttp.get(
                        url = "$API_BASE/account/status",
                        headers = authHeaders(cleanToken),
                        timeoutMs = 6_000,
                    )
                when (response.code) {
                    401, 403 -> YandexPlusStatus.INVALID_TOKEN
                    in 200..299 -> {
                        val result = JSONObject(response.body).optJSONObject("result")
                        result?.optJSONObject("account")?.optString("uid")?.trim()?.takeIf { it.isNotBlank() }?.let { uid ->
                            cachedAccountUid = uid
                            cachedAccountUidToken = cleanToken
                        }
                        val hasPlus = result?.optJSONObject("plus")?.optBoolean("hasPlus", false) == true
                        if (hasPlus) YandexPlusStatus.ACTIVE else YandexPlusStatus.NO_PLUS
                    }
                    else -> YandexPlusStatus.UNKNOWN
                }
            } catch (e: CancellationException) {
                throw e
            } catch (error: Exception) {
                Log.w(TAG, "Yandex status check failed: ${error.message}")
                YandexPlusStatus.UNKNOWN
            }

        configStore.setYandexPlusStatus(status)
        return status
    }

    suspend fun resolve(reference: TrackReference): ResolvedCustomStream? =
        resolveDetailed(reference = reference, directTrackId = null, allowSuspectedCensored = false).stream

    suspend fun resolveDirectById(
        trackId: String,
        fallbackDurationSec: Long? = null,
        coverUrl: String? = null,
    ): ResolvedCustomStream? {
        val cleanId = trackId.removePrefix("ym_").trim()
        if (cleanId.isBlank() || cleanId.startsWith("alb_")) return null
        val token = sanitizeToken(configStore.current.yandexToken)
        if (token.isBlank()) return null
        if (!ensurePlusActive(token)) return null
        return fetchDirectMp3(
            token = token,
            trackId = cleanId,
            durationSec = fallbackDurationSec,
            coverUrl = coverUrl,
        )
    }

    suspend fun resolveDetailed(
        reference: TrackReference,
        directTrackId: String? = null,
        allowSuspectedCensored: Boolean = false,
    ): YandexResolveOutcome {
        val token = sanitizeToken(configStore.current.yandexToken)
        if (token.isBlank()) return YandexResolveOutcome(stream = null)
        if (!ensurePlusActive(token)) return YandexResolveOutcome(stream = null)

        val cleanDirectId = directTrackId?.removePrefix("ym_")?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("alb_") }
        val skipHeuristicCensorship = allowSuspectedCensored || !configStore.current.preferVkForExplicit

        if (cleanDirectId != null && skipHeuristicCensorship) {
            val direct = fetchDirectMp3(token, cleanDirectId, reference.durationSec, reference.coverXlUrl)
            if (direct != null) {
                return YandexResolveOutcome(stream = direct, trackId = cleanDirectId, coverUrl = direct.coverUrl)
            }
        }

        val query = listOf(reference.artist, reference.title).filter { it.isNotBlank() }.joinToString(" ")
        if (query.isBlank()) {
            if (cleanDirectId != null) {
                val direct = fetchDirectMp3(token, cleanDirectId, reference.durationSec, reference.coverXlUrl)
                return YandexResolveOutcome(stream = direct, trackId = cleanDirectId, coverUrl = direct?.coverUrl)
            }
            return YandexResolveOutcome(stream = null)
        }

        val candidates = searchTracks(token, query)
        val best =
            if (cleanDirectId != null) {
                candidates.firstOrNull { it.id == cleanDirectId } ?: pickBestMatch(candidates, reference)
            } else {
                pickBestMatch(candidates, reference)
            }

        if (best == null) {
            if (cleanDirectId != null) {
                val direct = fetchDirectMp3(token, cleanDirectId, reference.durationSec, reference.coverXlUrl)
                return YandexResolveOutcome(stream = direct, trackId = cleanDirectId, coverUrl = direct?.coverUrl)
            }
            return YandexResolveOutcome(stream = null)
        }

        if (!best.available) {
            Log.d(TAG, "Yandex track unavailable (censored/removed): ${best.artist} - ${best.title}")
            return YandexResolveOutcome(
                stream = null,
                trackId = best.id,
                coverUrl = best.coverUrl,
                censorshipDetected = true,
                censorshipReason = "удалён/недоступен в Я.Музыке",
            )
        }

        val fkCensored = !skipHeuristicCensorship && CommunityListsManager.isTrackCensored(best.id, best.artist, best.title)
        val censorshipReason =
            if (fkCensored) {
                "F_ckCensor → VK/оригинал"
            } else {
                detectCensorshipReason(best, reference)
            }
        if (censorshipReason != null && !skipHeuristicCensorship) {
            Log.d(TAG, "Yandex track flagged censored ($censorshipReason): ${best.artist} - ${best.title}")
            return YandexResolveOutcome(
                stream = null,
                trackId = best.id,
                coverUrl = best.coverUrl,
                censorshipDetected = true,
                censorshipReason = censorshipReason,
            )
        }

        val stream = fetchDirectMp3(token, best.id, best.durationSec ?: reference.durationSec, best.coverUrl)
        if (stream != null) {
            Log.d(TAG, "Resolved via Yandex: ${best.artist} - ${best.title} (${(stream.bitrate ?: 0) / 1000} kbps)")
        }
        return YandexResolveOutcome(
            stream = stream,
            trackId = best.id,
            coverUrl = best.coverUrl,
            censorshipDetected = censorshipReason != null,
            censorshipReason = censorshipReason,
        )
    }

    /** Строгий поиск карточки в Я.Музыке для каскада волны (русские треки без цензуры). */
    suspend fun searchCatalogTrack(
        artist: String,
        title: String,
        targetDurationSec: Long? = null,
        rejectSuspectedCensored: Boolean = true,
    ): ExternalCatalogTrack? {
        val cleanArtist = TrackMatcher.cleanSearchTerm(artist)
        val cleanTitle = TrackMatcher.cleanSearchTerm(title)
        val query = listOf(cleanArtist, cleanTitle).filter { it.isNotBlank() }.joinToString(" ")
        if (query.isBlank()) return null

        val token = sanitizeToken(configStore.current.yandexToken)
        val candidates = searchTracks(token, query)
        val reference =
            TrackReference(
                title = cleanTitle,
                artist = cleanArtist,
                durationSec = targetDurationSec,
                isExplicit = false,
                fromDeezer = false,
            )
        val best = pickBestMatch(candidates, reference) ?: return null
        if (!best.available) return null
        if (rejectSuspectedCensored && configStore.current.preferVkForExplicit && detectCensorshipReason(best, reference) != null) {
            return null
        }

        val cacheKey = "${cleanArtist.lowercase()}::${cleanTitle.lowercase()}"
        if (best.releaseYear != null || best.releaseDateMs != null) {
            if (releaseInfoCache.size > 1_000) releaseInfoCache.clear()
            releaseInfoCache[cacheKey] = best.releaseYear to best.releaseDateMs
        }

        return ExternalCatalogTrack(
            source = "yandex",
            externalId = "ym_${best.id}",
            artist = best.artist.ifBlank { cleanArtist },
            title = best.title.ifBlank { cleanTitle },
            durationSec = best.durationSec,
            coverUrl = best.coverUrl,
            isExplicit = best.isExplicit,
            releaseYear = best.releaseYear,
            releaseDateMs = best.releaseDateMs,
        )
    }

    /**
     * Быстрая кросс-проверка года и даты выхода трека через каталог Я.Музыки
     * (используется для проверки свежести треков из VK/YTM, не требует подписки Плюс и не отбрасывает цензурные треки).
     */
    suspend fun lookupTrackReleaseInfo(
        artist: String,
        title: String,
    ): Pair<Int?, Long?> {
        val cleanArtist = TrackMatcher.cleanSearchTerm(artist)
        val cleanTitle = TrackMatcher.cleanSearchTerm(title)
        if (cleanTitle.isBlank()) return null to null

        val cacheKey = "${cleanArtist.lowercase()}::${cleanTitle.lowercase()}"
        releaseInfoCache[cacheKey]?.let { return it }

        val query = listOf(cleanArtist, cleanTitle).filter { it.isNotBlank() }.joinToString(" ")
        if (query.isBlank()) return null to null

        val token = sanitizeToken(configStore.current.yandexToken)
        val candidates = searchTracks(token, query, timeoutMs = 2_500)
        if (candidates.isEmpty()) return null to null

        val best =
            candidates
                .filter { !TrackMatcher.hasForbiddenStopWord(cleanTitle, it.title) }
                .mapNotNull { cand ->
                    val score =
                        TrackMatcher.matchScore(
                            targetArtist = cleanArtist,
                            targetTitle = cleanTitle,
                            targetDurationSec = null,
                            candidateArtist = cand.artist,
                            candidateTitle = cand.title,
                            candidateDurationSec = cand.durationSec,
                        )
                    if (score >= 58) cand to score else null
                }.maxByOrNull { it.second }
                ?.first

        val result = (best?.releaseYear to best?.releaseDateMs)
        if (releaseInfoCache.size > 1_000) releaseInfoCache.clear()
        releaseInfoCache[cacheKey] = result
        return result
    }

    private suspend fun ensurePlusActive(token: String): Boolean {
        val cached = configStore.yandexPlusStatus.value
        if (cached != YandexPlusStatus.UNKNOWN) {
            return cached == YandexPlusStatus.ACTIVE
        }
        return statusCheckMutex.withLock {
            val rechecked = configStore.yandexPlusStatus.value
            val status = if (rechecked == YandexPlusStatus.UNKNOWN) checkPlusStatus(token) else rechecked
            status == YandexPlusStatus.ACTIVE
        }
    }

    private suspend fun searchTracks(
        token: String,
        query: String,
        timeoutMs: Int = 4_500,
    ): List<YandexTrackCandidate> =
        try {
            val url = "$API_BASE/search?type=track&text=${CustomHttp.urlEncode(query)}&page=0&nocorrect=false"
            val headers =
                if (token.isNotBlank()) {
                    authHeaders(token)
                } else {
                    mapOf("User-Agent" to CLIENT_USER_AGENT, "Accept-Language" to "ru")
                }
            val response = CustomHttp.get(url, headers = headers, timeoutMs = timeoutMs)
            if (token.isNotBlank() && (response.code == 401 || response.code == 403)) {
                configStore.setYandexPlusStatus(YandexPlusStatus.INVALID_TOKEN)
                emptyList()
            } else if (!response.isSuccess) {
                emptyList()
            } else {
                val results =
                    JSONObject(response.body)
                        .optJSONObject("result")
                        ?.optJSONObject("tracks")
                        ?.optJSONArray("results")

                if (results == null) {
                    emptyList()
                } else {
                    buildList {
                        for (i in 0 until results.length()) {
                            val item = results.optJSONObject(i) ?: continue
                            val id = item.optString("id").takeIf { it.isNotBlank() } ?: continue
                            val title = item.optString("title").trim()
                            if (title.isBlank()) continue
                            val version = item.optString("version").trim()
                            val fullTitle =
                                if (version.isNotBlank() && !title.contains(version, ignoreCase = true)) {
                                    "$title ($version)"
                                } else {
                                    title
                                }
                            val artistsArray = item.optJSONArray("artists")
                            val artistNames =
                                buildList {
                                    if (artistsArray != null) {
                                        for (j in 0 until artistsArray.length()) {
                                            artistsArray.optJSONObject(j)?.optString("name")?.takeIf { it.isNotBlank() }?.let(::add)
                                        }
                                    }
                                }.joinToString(", ")
                            val durationMs = item.optLong("durationMs", 0L)
                            val durationSec = if (durationMs > 0L) durationMs / 1000L else null
                            val contentWarning = item.optString("contentWarning")
                            val disclaimers = item.optJSONArray("disclaimers")
                            val isExplicit =
                                contentWarning.equals("explicit", ignoreCase = true) ||
                                    hasDisclaimerToken(disclaimers, "explicit")
                            val hasRestriction = hasRestrictionDisclaimer(disclaimers)
                            val available = item.optBoolean("available", true)
                            val coverUrl = formatHdCover(item.optString("coverUri"))
                            val (relYear, relDateMs) = parseAlbumRelease(item.optJSONArray("albums"))

                            add(
                                YandexTrackCandidate(
                                    id = id,
                                    title = fullTitle,
                                    artist = artistNames,
                                    durationSec = durationSec,
                                    isExplicit = isExplicit,
                                    version = version,
                                    available = available,
                                    coverUrl = coverUrl,
                                    hasRestrictionDisclaimer = hasRestriction,
                                    releaseYear = relYear,
                                    releaseDateMs = relDateMs,
                                ),
                            )
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            Log.w(TAG, "Yandex search failed: ${error.message}")
            emptyList()
        }

    /**
     * Выбирает самую раннюю дату выхода трека среди альбомов,
     * игнорируя сборники и переиздания (remaster, deluxe, expanded, anniversary, best of, greatest hits).
     */
    private fun parseAlbumRelease(albums: JSONArray?): Pair<Int?, Long?> {
        if (albums == null || albums.length() == 0) return null to null
        val originals = mutableListOf<Pair<Int?, Long?>>()
        val allParsed = mutableListOf<Pair<Int?, Long?>>()
        for (i in 0 until albums.length()) {
            val alb = albums.optJSONObject(i) ?: continue
            val rawDate = alb.optString("releaseDate").trim()
            val yearFromField = alb.optInt("year", 0).takeIf { it in 1900..2100 }
            val yearFromDate = rawDate.takeIf { it.length >= 4 }?.take(4)?.toIntOrNull()?.takeIf { it in 1900..2100 }
            val year = yearFromField ?: yearFromDate
            val ms =
                if (rawDate.length >= 10) {
                    runCatching {
                        SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(rawDate.take(10))?.time
                    }.getOrNull()
                } else {
                    null
                }
            if (year == null && ms == null) continue
            val pair = year to ms
            allParsed.add(pair)
            val albTitle = alb.optString("title").trim()
            val albVersion = alb.optString("version").trim()
            val fullAlbName = listOf(albTitle, albVersion).filter { it.isNotBlank() }.joinToString(" ")
            val type = alb.optString("type").trim()
            if (!WaveQualityValidator.isReissueOrCompilationAlbum(fullAlbName, type)) {
                originals.add(pair)
            }
        }
        val pool = originals.ifEmpty { allParsed }
        if (pool.isEmpty()) return null to null
        return pool.minWithOrNull(
            compareBy<Pair<Int?, Long?>>(
                { it.first ?: Int.MAX_VALUE },
                { it.second ?: Long.MAX_VALUE },
            ),
        ) ?: pool.first()
    }

    private fun pickBestMatch(
        candidates: List<YandexTrackCandidate>,
        reference: TrackReference,
    ): YandexTrackCandidate? {
        val ranked =
            candidates
                .filter { candidate ->
                    !TrackMatcher.hasForbiddenStopWord(reference.title, candidate.title) &&
                        candidate.durationSec.let { it == null || it > 35L }
                }.mapNotNull { candidate ->
                    // Допускаем до 15 сек на этапе отбора, чтобы ниже явно поймать обрезанный куплет (>=4 сек)
                    val durForMatch =
                        if (reference.durationSec != null && candidate.durationSec != null &&
                            abs(reference.durationSec - candidate.durationSec) > 15L
                        ) {
                            return@mapNotNull null
                        } else {
                            candidate.durationSec
                        }
                    val score =
                        TrackMatcher.matchScore(
                            targetArtist = reference.artist,
                            targetTitle = reference.title,
                            targetDurationSec = reference.durationSec,
                            candidateArtist = candidate.artist,
                            candidateTitle = candidate.title,
                            candidateDurationSec = durForMatch,
                        )
                    if (score >= 64) {
                        var bonus = 0
                        if (candidate.available) bonus += 8
                        if (!isCleanVersionLabel(candidate.version, reference.title)) bonus += 10 else bonus -= 25
                        if (reference.isExplicit && candidate.isExplicit) bonus += 12
                        if (reference.isExplicit && !candidate.isExplicit) bonus -= 8
                        candidate to (score + bonus)
                    } else {
                        null
                    }
                }.sortedByDescending { it.second }

        return ranked.firstOrNull()?.first
    }

    private fun detectCensorshipReason(
        candidate: YandexTrackCandidate,
        reference: TrackReference,
    ): String? {
        if (!candidate.available) return "удалён/недоступен в Я.Музыке"
        if (isCleanVersionLabel(candidate.version, reference.title) || isCleanVersionLabel(candidate.title, reference.title)) {
            return "clean/censored версия в Я.Музыке"
        }
        if (candidate.hasRestrictionDisclaimer) {
            return "дисклеймер/ограничение в Я.Музыке"
        }

        // Уровень 2: сравнение длительности (вырезанный куплет / укороченная версия на 4+ сек)
        if (reference.fromDeezer && reference.durationSec != null && candidate.durationSec != null) {
            val cutSeconds = reference.durationSec - candidate.durationSec
            if (cutSeconds >= CENSORED_DURATION_CUT_SEC) {
                return "Я.Музыка короче оригинала на ${cutSeconds}с"
            }
        }

        return null
    }

    private fun isCleanVersionLabel(
        text: String,
        targetTitle: String,
    ): Boolean {
        val lower = text.lowercase()
        val targetLower = targetTitle.lowercase()
        if (CLEAN_WORD_REGEX.containsMatchIn(lower) && !CLEAN_WORD_REGEX.containsMatchIn(targetLower)) {
            return true
        }
        return CENSORED_VERSION_SUBSTRINGS.any { tag ->
            lower.contains(tag) && !targetLower.contains(tag)
        }
    }

    private fun hasDisclaimerToken(
        disclaimers: JSONArray?,
        token: String,
    ): Boolean {
        if (disclaimers == null) return false
        for (i in 0 until disclaimers.length()) {
            if (disclaimers.optString(i).equals(token, ignoreCase = true)) return true
        }
        return false
    }

    private fun hasRestrictionDisclaimer(disclaimers: JSONArray?): Boolean {
        if (disclaimers == null || disclaimers.length() == 0) return false
        for (i in 0 until disclaimers.length()) {
            val d = disclaimers.optString(i).trim().lowercase()
            if (d.isBlank() || d == "explicit") continue
            if (d.contains("foreign") || d.contains("modal") || d.contains("censor") || d.contains("restrict") || d.contains("drug")) {
                return true
            }
        }
        return false
    }

    private fun hasAiDisclaimer(disclaimers: JSONArray?): Boolean {
        if (disclaimers == null || disclaimers.length() == 0) return false
        for (i in 0 until disclaimers.length()) {
            val d = disclaimers.optString(i).trim().lowercase()
            if (d == "ai" ||
                d == "neural" ||
                d == "generated" ||
                d == "ии" ||
                d.contains("ai-generated") ||
                d.contains("ai_generated") ||
                d.contains("artificial")
            ) {
                return true
            }
        }
        return false
    }

    private fun hasArtistAiDisclaimer(artistsArr: JSONArray?): Boolean {
        if (artistsArr == null || artistsArr.length() == 0) return false
        for (i in 0 until artistsArr.length()) {
            val artistObj = artistsArr.optJSONObject(i) ?: continue
            if (artistObj.optBoolean("isAi", false) ||
                hasAiDisclaimer(artistObj.optJSONArray("disclaimers")) ||
                CommunityListsManager.isYandexArtistAiSlop(artistObj.optString("id"))
            ) {
                return true
            }
        }
        return false
    }

    private fun formatHdCover(rawUri: String): String? {
        val clean = rawUri.trim()
        if (clean.isBlank()) return null
        val normalized = if (clean.startsWith("http")) clean else "https://$clean"
        return normalized.replace("%%", "1000x1000")
    }

    private suspend fun fetchDirectMp3(
        token: String,
        trackId: String,
        durationSec: Long?,
        coverUrl: String?,
    ): ResolvedCustomStream? =
        try {
            val infoResp =
                CustomHttp.get(
                    url = "$API_BASE/tracks/$trackId/download-info",
                    headers = authHeaders(token),
                    timeoutMs = 5_500,
                )
            if (infoResp.code == 401 || infoResp.code == 403) {
                configStore.setYandexPlusStatus(YandexPlusStatus.INVALID_TOKEN)
                null
            } else if (!infoResp.isSuccess) {
                null
            } else {
                val list = JSONObject(infoResp.body).optJSONArray("result")
                if (list == null) {
                    null
                } else {
                    var bestUrl: String? = null
                    var bestBitrate = -1

                    for (i in 0 until list.length()) {
                        val entry = list.optJSONObject(i) ?: continue
                        if (entry.optBoolean("preview", false)) continue
                        val codec = entry.optString("codec")
                        if (!codec.equals("mp3", ignoreCase = true)) continue
                        val bitrate = entry.optInt("bitrateInKbps", 0)
                        val downloadInfoUrl = entry.optString("downloadInfoUrl")
                        if (downloadInfoUrl.isNotBlank() && bitrate > bestBitrate) {
                            bestBitrate = bitrate
                            bestUrl = downloadInfoUrl
                        }
                    }

                    val targetInfoUrl = bestUrl
                    if (targetInfoUrl == null) {
                        null
                    } else {
                        val separator = if (targetInfoUrl.contains('?')) '&' else '?'
                        val metaResp =
                            CustomHttp.get(
                                url = "$targetInfoUrl${separator}format=json",
                                headers = authHeaders(token),
                                timeoutMs = 5_500,
                            )
                        val meta = if (metaResp.isSuccess) parseDownloadMeta(metaResp.body) else null
                        if (meta == null) {
                            null
                        } else {
                            val normalizedPath = if (meta.path.startsWith("/")) meta.path else "/${meta.path}"
                            val sign = CustomHttp.md5Hex(SIGN_SALT + normalizedPath.removePrefix("/") + meta.s)
                            val directUrl = "https://${meta.host}/get-mp3/$sign/${meta.ts}$normalizedPath"

                            ResolvedCustomStream(
                                url = directUrl,
                                headers = mapOf("User-Agent" to CLIENT_USER_AGENT),
                                mimeType = "audio/mpeg",
                                bitrate = if (bestBitrate > 0) bestBitrate * 1000 else null,
                                durationSec = durationSec,
                                clientName = "yandex",
                                isHls = false,
                                sourceTrackId = trackId,
                                coverUrl = coverUrl,
                            )
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            Log.w(TAG, "Yandex direct link failed for $trackId: ${error.message}")
            null
        }

    /**
     * Загружает синхронизированный текст (LRC, при отсутствии — обычный TEXT) из Яндекс.Музыки
     * через официальный подписанный эндпоинт `/tracks/{id}/lyrics` (HMAC-SHA256).
     */
    suspend fun fetchLyrics(
        trackId: String?,
        artist: String,
        title: String,
    ): String? {
        val token = sanitizeToken(configStore.current.yandexToken)
        if (token.isBlank()) return null

        val resolvedId =
            trackId
                ?.trim()
                ?.removePrefix("ym_")
                ?.substringBefore(':')
                ?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                ?: run {
                    val cleanArtist = TrackMatcher.cleanSearchTerm(artist)
                    val cleanTitle = TrackMatcher.cleanSearchTerm(title)
                    val q = listOf(cleanArtist, cleanTitle).filter { it.isNotBlank() }.joinToString(" ").trim()
                    if (q.length < 2) return null
                    val found = searchTracks(token, q, timeoutMs = 4_000)
                    val ref =
                        TrackReference(
                            title = cleanTitle,
                            artist = cleanArtist,
                            durationSec = null,
                            isExplicit = false,
                            fromDeezer = false,
                        )
                    pickBestMatch(found, ref)?.id
                }
                ?: return null

        for (format in listOf("LRC", "TEXT")) {
            val text = fetchLyricsByTrackId(token, resolvedId, format)
            if (!text.isNullOrBlank()) return text
        }
        return null
    }

    private suspend fun fetchLyricsByTrackId(
        token: String,
        trackId: String,
        format: String,
    ): String? =
        try {
            val timestamp = System.currentTimeMillis() / 1_000L
            val sign = computeLyricsSign(trackId, timestamp)
            val url =
                "$API_BASE/tracks/$trackId/lyrics?format=$format&timeStamp=$timestamp&sign=${CustomHttp.urlEncode(sign)}"
            val resp = CustomHttp.get(url, headers = authHeaders(token), timeoutMs = 5_000)
            if (!resp.isSuccess || resp.body.isBlank()) {
                null
            } else {
                val downloadUrl =
                    JSONObject(resp.body)
                        .optJSONObject("result")
                        ?.optString("downloadUrl")
                        ?.trim()
                        .orEmpty()
                if (downloadUrl.isBlank()) {
                    null
                } else {
                    val lrcResp =
                        CustomHttp.get(
                            url = downloadUrl,
                            headers = mapOf("User-Agent" to CLIENT_USER_AGENT),
                            timeoutMs = 5_000,
                        )
                    lrcResp.body.takeIf { lrcResp.isSuccess && it.trim().length >= 16 }?.trim()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (err: Exception) {
            Log.d(TAG, "Yandex lyrics ($format) failed for $trackId: ${err.message}")
            null
        }

    private fun computeLyricsSign(
        trackId: String,
        timestampSec: Long,
    ): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(LYRICS_SIGN_KEY.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val digest = mac.doFinal("$trackId$timestampSec".toByteArray(Charsets.UTF_8))
        return android.util.Base64.encodeToString(digest, android.util.Base64.NO_WRAP)
    }

    private fun parseDownloadMeta(body: String): DownloadMeta? {
        val trimmed = body.trim()
        if (trimmed.startsWith("{")) {
            val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
            val host = obj.optString("host")
            val path = obj.optString("path")
            val ts = obj.optString("ts")
            val s = obj.optString("s")
            if (host.isNotBlank() && path.isNotBlank() && ts.isNotBlank() && s.isNotBlank()) {
                return DownloadMeta(host, path, ts, s)
            }
        }
        val host = extractXmlTag(trimmed, "host") ?: return null
        val path = extractXmlTag(trimmed, "path") ?: return null
        val ts = extractXmlTag(trimmed, "ts") ?: return null
        val s = extractXmlTag(trimmed, "s") ?: return null
        return DownloadMeta(host, path, ts, s)
    }

    private fun extractXmlTag(
        xml: String,
        tag: String,
    ): String? =
        Regex("<$tag>([^<]+)</$tag>")
            .find(xml)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
            ?.takeIf { it.isNotBlank() }

    private fun sanitizeToken(raw: String): String =
        raw.trim().removePrefix("OAuth ").removePrefix("Bearer ").trim()

    private fun authHeaders(token: String): Map<String, String> =
        mapOf(
            "Authorization" to "OAuth $token",
            "X-Yandex-Music-Client" to "YandexMusicAndroid/24023621",
            "User-Agent" to CLIENT_USER_AGENT,
            "Accept-Language" to "ru",
        )

    private data class DownloadMeta(
        val host: String,
        val path: String,
        val ts: String,
        val s: String,
    )

    companion object {
        private const val TAG = "YandexProvider"
        private const val API_BASE = "https://api.music.yandex.net"
        private const val SIGN_SALT = "XGRlBW9FXlekgbPrRHuSiA"
        private const val LYRICS_SIGN_KEY = "p93jhgh689SBReK6ghtw62"
        private const val CLIENT_USER_AGENT = "Yandex-Music-API"
        private const val CENSORED_DURATION_CUT_SEC = 4L

        private val CLEAN_WORD_REGEX = Regex("(?<![a-zа-яё0-9])clean(?![a-zа-яё0-9])")
        private val CENSORED_VERSION_SUBSTRINGS =
            listOf("censored", "radio edit", "без мата", "цензур")
    }
}
