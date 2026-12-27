package com.metrolist.android.custom

import android.content.Context
import android.util.Log
import com.metrolist.shared.model.ArtistItem
import com.metrolist.shared.model.ArtistTiny
import com.metrolist.shared.model.SearchFilter
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.state.SongLikeState
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import com.metrolist.shared.ui.screens.CustomHomeShelvesBridge
import com.metrolist.shared.ui.screens.CustomSearchBridge
import com.metrolist.shared.ui.screens.HomeShelf
import com.metrolist.shared.ui.screens.HomeShelfHeaderAction
import com.metrolist.shared.ui.screens.HomeShelfStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

data class ExternalCatalogTrack(
    val source: String,
    val externalId: String,
    val artist: String,
    val title: String,
    val durationSec: Long? = null,
    val coverUrl: String? = null,
    val isExplicit: Boolean = false,
    val releaseYear: Int? = null,
    val releaseDateMs: Long? = null,
) {
    fun toSongItem(): SongItem {
        val parsedArtists =
            CustomConfigStore
                .splitArtistNames(artist)
                .map { ArtistTiny(id = null, name = it) }
                .ifEmpty {
                    artist
                        .trim()
                        .takeIf { it.isNotBlank() }
                        ?.let { listOf(ArtistTiny(id = null, name = it)) }
                        ?: listOf(ArtistTiny(id = null, name = "Неизвестный"))
                }
        val safeId =
            externalId.ifBlank {
                "${source}_${TrackMatcher.normalize(artist)}_${TrackMatcher.normalize(title)}".take(64)
            }
        val effectiveCover = coverUrl?.takeIf { it.isNotBlank() } ?: CustomMascotAssets.fallbackCoverUri
        return SongItem(
            id = safeId,
            title = title,
            thumbnail = effectiveCover,
            artists = parsedArtists,
            album = null,
            duration = durationSec,
            isExplicit = isExplicit,
        )
    }
}

data class ExternalCatalogArtist(
    val source: String,
    val externalId: String,
    val name: String,
    val imageUrl: String? = null,
) {
    fun toArtistItem(): ArtistItem {
        val safeId =
            externalId.ifBlank {
                "ext_artist_${source}_${TrackMatcher.normalize(name)}".take(64)
            }
        val prefixedId = if (safeId.startsWith("ext_artist_")) safeId else "ext_artist_$safeId"
        return ArtistItem(
            id = prefixedId,
            title = name,
            thumbnail = imageUrl?.takeIf { it.isNotBlank() } ?: CustomMascotAssets.fallbackCoverUri,
        )
    }
}

data class HomeCatalogSnapshot(
    val yandexChart: List<ExternalCatalogTrack> = emptyList(),
    val yandexNewReleases: List<ExternalCatalogTrack> = emptyList(),
    val yandexDailyTitle: String = "Плейлист дня",
    val yandexDailyTracks: List<ExternalCatalogTrack> = emptyList(),
    val yandexPremiereTitle: String = "Премьера",
    val yandexPremiereTracks: List<ExternalCatalogTrack> = emptyList(),
    val yandexDejaVuTitle: String = "Дежавю",
    val yandexDejaVuTracks: List<ExternalCatalogTrack> = emptyList(),
    val yandexArtists: List<ExternalCatalogArtist> = emptyList(),
    val vkChart: List<ExternalCatalogTrack> = emptyList(),
    val vkPopular: List<ExternalCatalogTrack> = emptyList(),
    val vkNewReleases: List<ExternalCatalogTrack> = emptyList(),
    val vkArtists: List<ExternalCatalogArtist> = emptyList(),
    val vkMyMusic: List<ExternalCatalogTrack> = emptyList(),
    val deezerChart: List<ExternalCatalogTrack> = emptyList(),
    val deezerNewReleases: List<ExternalCatalogTrack> = emptyList(),
    val deezerArtists: List<ExternalCatalogArtist> = emptyList(),
    val releaseRadar: List<ExternalCatalogTrack> = emptyList(),
    val updatedAtMs: Long = 0L,
) {
    val isNotEmpty: Boolean
        get() =
            yandexChart.isNotEmpty() ||
                yandexNewReleases.isNotEmpty() ||
                yandexDailyTracks.isNotEmpty() ||
                yandexPremiereTracks.isNotEmpty() ||
                yandexDejaVuTracks.isNotEmpty() ||
                yandexArtists.isNotEmpty() ||
                vkChart.isNotEmpty() ||
                vkPopular.isNotEmpty() ||
                vkNewReleases.isNotEmpty() ||
                vkArtists.isNotEmpty() ||
                deezerChart.isNotEmpty() ||
                deezerNewReleases.isNotEmpty() ||
                deezerArtists.isNotEmpty() ||
                releaseRadar.isNotEmpty()
}

data class LibraryImportProgress(
    val message: String,
    val fetchedCount: Int = 0,
    val syncedToLibrary: Int = 0,
    val targetToSync: Int = 0,
)

data class LibraryImportSummary(
    val sourceLabel: String,
    val totalFetched: Int,
    val savedForWave: Int,
    val addedToLibrary: Int,
)

class CustomCatalogProvider(
    private val configStore: CustomConfigStore,
) {
    private fun deezerClient(): DeezerReferenceClient =
        HybridStreamResolver.getDeezerClient() ?: fallbackDeezerClient

    suspend fun loadHomeSnapshot(
        onPartialUpdate: (suspend (HomeCatalogSnapshot) -> Unit)? = null,
    ): HomeCatalogSnapshot =
        coroutineScope {
            val prev = _homeSnapshot.value
            val updateLock = Mutex()
            var working = prev

            suspend fun publish(transform: (HomeCatalogSnapshot) -> HomeCatalogSnapshot) {
                val next =
                    updateLock.withLock {
                        working = transform(working)
                        if (working.isNotEmpty) {
                            _homeSnapshot.value = working
                        }
                        working
                    }
                if (next.isNotEmpty) {
                    onPartialUpdate?.invoke(next)
                }
            }

            val yandexChartTask =
                async(Dispatchers.IO) {
                    val res = withTimeoutOrNull(5_500L) { fetchYandexChartWithArtists(24) }
                    if (res != null && (res.first.isNotEmpty() || res.second.isNotEmpty())) {
                        publish { cur ->
                            cur.copy(
                                yandexChart = res.first.distinctBy { it.externalId }.ifEmpty { cur.yandexChart },
                                yandexArtists = res.second.distinctBy { it.name.lowercase() }.ifEmpty { cur.yandexArtists },
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        }
                    }
                    res
                }

            val yandexNewTask =
                async(Dispatchers.IO) {
                    val items = withTimeoutOrNull(5_500L) { fetchYandexNewReleases(24) }.orEmpty().distinctBy { it.externalId }
                    if (items.isNotEmpty()) {
                        publish { cur ->
                            cur.copy(
                                yandexNewReleases = items,
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        }
                    }
                    items
                }

            val yandexPersonalTask =
                async(Dispatchers.IO) {
                    val res = withTimeoutOrNull(6_000L) { fetchYandexPersonalMixes() }
                    if (res != null) {
                        val (dailyPair, premierePair, dejaVuPair) = res
                        if (dailyPair.second.isNotEmpty() || premierePair.second.isNotEmpty() || dejaVuPair.second.isNotEmpty()) {
                            publish { cur ->
                                cur.copy(
                                    yandexDailyTitle = dailyPair.first,
                                    yandexDailyTracks = dailyPair.second.distinctBy { it.externalId }.ifEmpty { cur.yandexDailyTracks },
                                    yandexPremiereTitle = premierePair.first,
                                    yandexPremiereTracks = premierePair.second.distinctBy { it.externalId }.ifEmpty { cur.yandexPremiereTracks },
                                    yandexDejaVuTitle = dejaVuPair.first,
                                    yandexDejaVuTracks = dejaVuPair.second.distinctBy { it.externalId }.ifEmpty { cur.yandexDejaVuTracks },
                                    updatedAtMs = System.currentTimeMillis(),
                                )
                            }
                        }
                    }
                    res
                }

            val vkBundleTask =
                async(Dispatchers.IO) {
                    val bundle = withTimeoutOrNull(6_500L) { fetchVkHomeBundle() }
                    if (bundle != null && (bundle.recs.isNotEmpty() || bundle.popular.isNotEmpty() || bundle.newReleases.isNotEmpty())) {
                        publish { cur ->
                            cur.copy(
                                vkChart = bundle.recs.distinctBy { it.externalId }.ifEmpty { cur.vkChart },
                                vkPopular = bundle.popular.distinctBy { it.externalId }.ifEmpty { cur.vkPopular },
                                vkNewReleases = bundle.newReleases.distinctBy { it.externalId }.ifEmpty { cur.vkNewReleases },
                                vkArtists = bundle.artists.distinctBy { it.name.lowercase() }.ifEmpty { cur.vkArtists },
                                updatedAtMs = System.currentTimeMillis(),
                            )
                        }
                    }
                    bundle
                }

            val deezerTask =
                async(Dispatchers.IO) {
                    coroutineScope {
                        val chartT = async { withTimeoutOrNull(5_000L) { deezerClient().fetchChart(24) }.orEmpty() }
                        val artistsT = async { withTimeoutOrNull(5_000L) { deezerClient().fetchChartArtists(18) }.orEmpty() }
                        val newT = async { withTimeoutOrNull(5_000L) { deezerClient().fetchNewReleaseTracks(20) }.orEmpty() }
                        val dzChart = chartT.await().distinctBy { it.externalId }
                        val dzArtists = artistsT.await().distinctBy { it.name.lowercase() }
                        val dzNew = newT.await().distinctBy { it.externalId }
                        if (dzChart.isNotEmpty() || dzArtists.isNotEmpty() || dzNew.isNotEmpty()) {
                            publish { cur ->
                                cur.copy(
                                    deezerChart = dzChart.ifEmpty { cur.deezerChart },
                                    deezerNewReleases = dzNew.ifEmpty { cur.deezerNewReleases },
                                    deezerArtists = dzArtists.ifEmpty { cur.deezerArtists },
                                    updatedAtMs = System.currentTimeMillis(),
                                )
                            }
                        }
                    }
                }

            val yandexNew = yandexNewTask.await()
            yandexChartTask.await()
            yandexPersonalTask.await()
            vkBundleTask.await()
            deezerTask.await()

            // Радар новинок (Deezer по топ-артистам) обновляем в фоне, чтобы не блокировать отрисовку Главной
            radarJob?.cancel()
            radarJob =
                homeScope.launch(Dispatchers.IO) {
                    try {
                        val radar =
                            withTimeoutOrNull(8_000L) {
                                fetchReleaseRadar(limit = 20, preloadedYandexNew = yandexNew.ifEmpty { null })
                            }.orEmpty()
                                .distinctBy { CustomConfigStore.buildTrackKey(it.artist, it.title).ifBlank { it.externalId } }
                        if (radar.isNotEmpty()) {
                            val updated =
                                homeSnapshotMutex.withLock {
                                    val merged = _homeSnapshot.value.copy(releaseRadar = radar, updatedAtMs = System.currentTimeMillis())
                                    _homeSnapshot.value = merged
                                    merged
                                }
                            saveSnapshotToDisk(updated)
                            withContext(Dispatchers.Main) {
                                CustomHomeShelvesBridge.shelves = buildHomeShelvesFromSnapshot(updated)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }

            updateLock.withLock { working }
        }

    suspend fun loadHomeShelves(
        onPartialShelves: (suspend (List<HomeShelf>) -> Unit)? = null,
    ): List<HomeShelf> {
        val snapshot =
            loadHomeSnapshot { partial ->
                if (onPartialShelves != null) {
                    val shelves = buildHomeShelvesFromSnapshot(partial)
                    withContext(Dispatchers.Main) {
                        onPartialShelves(shelves)
                    }
                }
            }
        val finalSnapshot =
            if (snapshot.isNotEmpty) {
                homeSnapshotMutex.withLock {
                    val currentRadar = _homeSnapshot.value.releaseRadar
                    val merged =
                        if (snapshot.releaseRadar.isEmpty() && currentRadar.isNotEmpty()) {
                            snapshot.copy(releaseRadar = currentRadar)
                        } else {
                            snapshot
                        }
                    _homeSnapshot.value = merged
                    merged
                }.also { saveSnapshotToDisk(it) }
            } else {
                _homeSnapshot.value
            }
        return buildHomeShelvesFromSnapshot(finalSnapshot)
    }

    suspend fun fetchReleaseRadar(
        limit: Int = 20,
        preloadedYandexNew: List<ExternalCatalogTrack>? = null,
        maxAgeDays: Int = 90,
    ): List<ExternalCatalogTrack> =
        coroutineScope {
            val topArtists = configStore.getLocalTopArtists(limit = 16)
            val yandexNewTask = async { preloadedYandexNew ?: fetchYandexNewReleases(28) }

            val deezerRadar = mutableListOf<ExternalCatalogTrack>()
            val deezer = deezerClient()
            for (chunk in topArtists.take(8).chunked(4)) {
                val found =
                    chunk
                        .map { artistName ->
                            async(Dispatchers.IO) {
                                withTimeoutOrNull(2_500L) {
                                    deezer.fetchArtistRecentReleases(
                                        artistName = artistName,
                                        maxAgeDays = maxAgeDays,
                                        limit = 2,
                                    )
                                }.orEmpty()
                            }
                        }.awaitAll()
                        .flatten()
                deezerRadar.addAll(found)
            }

            val yandexNew = yandexNewTask.await()
            val normTopArtists = topArtists.mapTo(HashSet()) { CustomConfigStore.buildArtistKey(it) }
            val matchedYandex =
                yandexNew.filter { track ->
                    CustomConfigStore.splitArtistNames(track.artist).any { single ->
                        val norm = CustomConfigStore.buildArtistKey(single)
                        norm.isNotBlank() && norm in normTopArtists
                    }
                }
            val otherYandex = yandexNew.filterNot { it in matchedYandex }

            val seen = HashSet<String>()
            val combined = ArrayList<ExternalCatalogTrack>(limit)

            fun addUnique(items: List<ExternalCatalogTrack>) {
                for (item in items) {
                    if (combined.size >= limit) break
                    if (!WaveQualityValidator.isRealCatalogTrack(item)) continue
                    val key = CustomConfigStore.buildTrackKey(item.artist, item.title).ifBlank { item.externalId }
                    if (key.isNotBlank() && seen.add(key)) {
                        combined.add(item)
                    }
                }
            }

            addUnique(deezerRadar)
            addUnique(matchedYandex)
            if (combined.size < limit) {
                addUnique(otherYandex)
            }
            combined
        }

    private data class VkHomeBundle(
        val recs: List<ExternalCatalogTrack> = emptyList(),
        val popular: List<ExternalCatalogTrack> = emptyList(),
        val newReleases: List<ExternalCatalogTrack> = emptyList(),
        val artists: List<ExternalCatalogArtist> = emptyList(),
    )

    private suspend fun fetchYandexPersonalMixes(): Triple<
        Pair<String, List<ExternalCatalogTrack>>,
        Pair<String, List<ExternalCatalogTrack>>,
        Pair<String, List<ExternalCatalogTrack>>,
    > =
        withContext(Dispatchers.IO) {
            val emptyResult =
                Triple(
                    "Плейлист дня" to emptyList<ExternalCatalogTrack>(),
                    "Премьера" to emptyList<ExternalCatalogTrack>(),
                    "Дежавю" to emptyList<ExternalCatalogTrack>(),
                )
            val token = sanitizeYandexToken(configStore.current.yandexToken)
            if (token.isBlank()) return@withContext emptyResult

            val headers =
                mapOf(
                    "Authorization" to "OAuth $token",
                    "User-Agent" to YANDEX_UA,
                    "Accept-Language" to "ru",
                )
            try {
                val resp =
                    CustomHttp.get(
                        url = "${yandexApiBase()}/landing3?blocks=personalplaylists",
                        headers = headers,
                        timeoutMs = 10_000,
                    )
                if (!resp.isSuccess) return@withContext emptyResult
                val blocks = JSONObject(resp.body).optJSONObject("result")?.optJSONArray("blocks") ?: return@withContext emptyResult

                data class PlaylistRef(
                    val uid: String,
                    val kind: String,
                    val title: String,
                    val genType: String,
                )

                val refs = mutableListOf<PlaylistRef>()
                for (b in 0 until blocks.length()) {
                    val block = blocks.optJSONObject(b) ?: continue
                    val entities = block.optJSONArray("entities") ?: continue
                    for (e in 0 until entities.length()) {
                        val ent = entities.optJSONObject(e) ?: continue
                        val data = ent.optJSONObject("data")?.optJSONObject("data") ?: ent.optJSONObject("data") ?: continue
                        val uid = data.optString("uid").trim()
                        val kind = data.optString("kind").trim()
                        val title = data.optString("title").trim()
                        val genType = data.optString("generatedPlaylistType").trim().lowercase()
                        if (uid.isNotBlank() && kind.isNotBlank() && title.isNotBlank()) {
                            refs.add(PlaylistRef(uid, kind, title, genType))
                        }
                    }
                }
                if (refs.isEmpty()) return@withContext emptyResult

                val dailyRef =
                    refs.firstOrNull { it.genType.contains("day") || it.title.contains("дня", ignoreCase = true) }
                        ?: refs.first()
                val premiereRef =
                    refs.firstOrNull {
                        it != dailyRef &&
                            (
                                it.genType.contains("recent") ||
                                    it.genType.contains("premiere") ||
                                    it.genType.contains("new") ||
                                    it.title.contains("премьер", ignoreCase = true) ||
                                    it.title.contains("новин", ignoreCase = true)
                            )
                    } ?: refs.firstOrNull { it != dailyRef }
                val dejaVuRef =
                    refs.firstOrNull {
                        it != dailyRef &&
                            it != premiereRef &&
                            (
                                it.genType.contains("never") ||
                                    it.genType.contains("dejavu") ||
                                    it.genType.contains("missed") ||
                                    it.title.contains("дежавю", ignoreCase = true) ||
                                    it.title.contains("тайник", ignoreCase = true)
                            )
                    } ?: refs.firstOrNull { it != dailyRef && it != premiereRef }

                suspend fun loadPlaylistTracks(ref: PlaylistRef?): Pair<String, List<ExternalCatalogTrack>> {
                    if (ref == null) return "" to emptyList()
                    val plResp =
                        CustomHttp.get(
                            url = "${yandexApiBase()}/users/${ref.uid}/playlists/${ref.kind}",
                            headers = headers,
                            timeoutMs = 10_000,
                        )
                    if (!plResp.isSuccess) return ref.title to emptyList()
                    val tracksArr =
                        JSONObject(plResp.body)
                            .optJSONObject("result")
                            ?.optJSONArray("tracks")
                            ?: return ref.title to emptyList()
                    val parsed =
                        buildList {
                            for (i in 0 until minOf(tracksArr.length(), 24)) {
                                val trackObj = tracksArr.optJSONObject(i)?.optJSONObject("track") ?: continue
                                parseYandexTrack(trackObj)?.let(::add)
                            }
                        }
                    return ref.title to parsed
                }

                coroutineScope {
                    val dailyTask = async { loadPlaylistTracks(dailyRef) }
                    val premTask = async { loadPlaylistTracks(premiereRef) }
                    val dejaTask = async { loadPlaylistTracks(dejaVuRef) }
                    val d = dailyTask.await()
                    val p = premTask.await()
                    val dj = dejaTask.await()
                    Triple(
                        d.first.ifBlank { "Плейлист дня" } to d.second,
                        p.first.ifBlank { "Премьера" } to p.second,
                        dj.first.ifBlank { "Дежавю" } to dj.second,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyResult
            }
        }

    /**
     * Загружает нативные витрины для вкладки VK: Рекомендации, Популярное/Чарт, Новинки и Артисты
     * (без «Моей музыки VK»).
     */
    private suspend fun fetchVkHomeBundle(): VkHomeBundle =
        withContext(Dispatchers.IO) {
            val rawStored = configStore.current.vkToken
            var token = VkWebSession.resolveAccessToken(rawStored) ?: return@withContext VkHomeBundle()

            suspend fun callVkRaw(
                calls: List<Triple<String, String, Map<String, String>>>,
                allowRefresh: Boolean = true,
            ): JSONObject? {
                for ((host, method, params) in calls) {
                    val ver = if (method.startsWith("catalog.")) "5.236" else "5.131"
                    val res =
                        try {
                            val resp =
                                VkWebSession.postApiMethod(
                                    host = host,
                                    method = method,
                                    apiVersion = ver,
                                    params = params,
                                    accessToken = token,
                                    timeoutMs = 10_000,
                                )
                            if (!resp.isSuccess) {
                                null
                            } else {
                                val root = JSONObject(resp.body)
                                if (root.has("error")) {
                                    val code = root.optJSONObject("error")?.optInt("error_code", -1) ?: -1
                                    if (code == 5 && allowRefresh) {
                                        VkWebSession.invalidateCachedToken()
                                        val fresh = VkWebSession.resolveAccessToken(rawStored, forceRefresh = true)
                                        if (!fresh.isNullOrBlank()) {
                                            token = fresh
                                            return callVkRaw(calls, allowRefresh = false)
                                        }
                                    }
                                    null
                                } else {
                                    root
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    if (res != null) return res
                }
                return null
            }

            fun extractTracks(
                root: JSONObject?,
                limit: Int = 24,
            ): List<ExternalCatalogTrack> {
                if (root == null) return emptyList()
                val respObj = root.optJSONObject("response")
                val arr =
                    respObj?.optJSONArray("items")
                        ?: respObj?.optJSONArray("audios")
                        ?: root.optJSONArray("response")
                return parseVkAudioArray(arr, rejectUnavailableUrl = true).take(limit)
            }

            val recsRoot =
                callVkRaw(
                    listOf(
                        Triple(WEB_API_RU_HOST, "audio.getRecommendations", mapOf("count" to "24", "shuffle" to "1")),
                        Triple(API_VK_COM_HOST, "audio.getRecommendations", mapOf("count" to "24", "shuffle" to "1")),
                    ),
                )
            val recs = extractTracks(recsRoot, limit = 24)
            delay(320L)

            val popRoot =
                callVkRaw(
                    listOf(
                        Triple(WEB_API_RU_HOST, "audio.getPopular", mapOf("count" to "44")),
                        Triple(API_VK_COM_HOST, "audio.getPopular", mapOf("count" to "44")),
                    ),
                )
            val popularAll = extractTracks(popRoot, limit = 44)
            val popular = popularAll.take(24)
            delay(320L)

            // Из catalog.getAudio берём только карточки артистов с фото (НЕ личные аудиозаписи пользователя);
            // для «Новинок VK» берём второй эшелон каталожного чарта VK без пересечений с рекомендациями и популярным.
            val catalogRoot =
                callVkRaw(
                    listOf(
                        Triple(WEB_API_RU_HOST, "catalog.getAudio", mapOf("need_blocks" to "1")),
                    ),
                )
            val catalogResp = catalogRoot?.optJSONObject("response")
            val seenRecAndPopIds = (recs + popular).mapTo(HashSet()) { it.externalId }
            val seenRecIds = recs.mapTo(HashSet()) { it.externalId }
            val newReleases =
                popularAll
                    .drop(24)
                    .filter { it.externalId !in seenRecAndPopIds && WaveQualityValidator.isRealCatalogTrack(it) }
                    .take(20)
                    .ifEmpty {
                        popular
                            .filter { it.externalId !in seenRecIds && WaveQualityValidator.isRealCatalogTrack(it) }
                            .take(20)
                    }

            val vkArtists = mutableListOf<ExternalCatalogArtist>()
            val seenArtistKeys = HashSet<String>()
            val artistsArr = catalogResp?.optJSONArray("artists")
            if (artistsArr != null) {
                for (i in 0 until artistsArr.length()) {
                    val a = artistsArr.optJSONObject(i) ?: continue
                    val name = a.optString("name").trim()
                    val id = a.optString("id").trim()
                    if (name.length < 2) continue
                    val norm = CustomConfigStore.buildArtistKey(name)
                    if (norm.isBlank() || !seenArtistKeys.add(norm)) continue
                    val photoArr = a.optJSONArray("photo")
                    var bestPhoto: String? = null
                    if (photoArr != null && photoArr.length() > 0) {
                        var maxW = -1
                        for (p in 0 until photoArr.length()) {
                            val po = photoArr.optJSONObject(p) ?: continue
                            val w = po.optInt("width", 0)
                            val u = po.optString("url").trim()
                            if (u.isNotBlank() && w >= maxW) {
                                maxW = w
                                bestPhoto = u
                            }
                        }
                    }
                    vkArtists.add(
                        ExternalCatalogArtist(
                            source = "vk",
                            externalId = if (id.isNotBlank()) "vk_art_$id" else "",
                            name = name,
                            imageUrl = bestPhoto,
                        ),
                    )
                }
            }
            // Если каталог вернул мало артистов — добираем популярных артистов из рекомендаций и чарта VK
            if (vkArtists.size < 10) {
                for (t in (recs + popular + newReleases)) {
                    if (vkArtists.size >= 16) break
                    val primary = CustomConfigStore.splitArtistNames(t.artist).firstOrNull()?.trim().orEmpty()
                    if (primary.length < 2) continue
                    val norm = CustomConfigStore.buildArtistKey(primary)
                    if (norm.isBlank() || !seenArtistKeys.add(norm)) continue
                    vkArtists.add(
                        ExternalCatalogArtist(
                            source = "vk",
                            externalId = "",
                            name = primary,
                            imageUrl = t.coverUrl,
                        ),
                    )
                }
            }

            VkHomeBundle(
                recs = recs.ifEmpty { popular },
                popular = popular,
                newReleases = newReleases,
                artists = vkArtists.take(18),
            )
        }

    suspend fun fetchYandexSuggestQueries(
        query: String,
        limit: Int = 6,
    ): List<String> =
        withContext(Dispatchers.IO) {
            val clean = query.trim()
            if (clean.length < 2) return@withContext emptyList()
            val token = sanitizeYandexToken(configStore.current.yandexToken)
            val headers =
                buildMap {
                    put("User-Agent", YANDEX_UA)
                    put("Accept-Language", "ru")
                    if (token.isNotBlank()) put("Authorization", "OAuth $token")
                }
            try {
                val url = "${yandexApiBase()}/search/suggest?part=${CustomHttp.urlEncode(clean)}"
                val resp = CustomHttp.get(url, headers = headers, timeoutMs = 2_800)
                if (!resp.isSuccess) return@withContext emptyList()
                val resObj = JSONObject(resp.body).optJSONObject("result") ?: return@withContext emptyList()
                val out = LinkedHashSet<String>()
                resObj.optJSONObject("best")?.optString("text")?.trim()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
                val arr = resObj.optJSONArray("suggestions")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i).trim()
                        if (s.isNotBlank()) out.add(s)
                        if (out.size >= limit) break
                    }
                }
                out.take(limit)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }

    suspend fun searchDeezerTracks(
        query: String,
        limit: Int = 6,
    ): List<SongItem> =
        withContext(Dispatchers.IO) {
            val clean = query.trim()
            if (clean.length < 2) return@withContext emptyList()
            try {
                val url = "https://api.deezer.com/search?q=${CustomHttp.urlEncode(clean)}&limit=$limit"
                val resp = CustomHttp.get(url, timeoutMs = 3_200)
                if (!resp.isSuccess) return@withContext emptyList()
                val arr = JSONObject(resp.body).optJSONArray("data") ?: return@withContext emptyList()
                buildList {
                    for (i in 0 until minOf(arr.length(), limit)) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val id = obj.optString("id").trim()
                        val title = obj.optString("title").trim()
                        val artistName = obj.optJSONObject("artist")?.optString("name")?.trim().orEmpty()
                        if (id.isBlank() || title.isBlank() || artistName.isBlank()) continue
                        val durationSec = obj.optLong("duration", 0L).takeIf { it > 0L }
                        val albumObj = obj.optJSONObject("album")
                        val cover =
                            albumObj?.optString("cover_big")?.takeIf { it.isNotBlank() }
                                ?: albumObj?.optString("cover_medium")?.takeIf { it.isNotBlank() }
                                ?: albumObj?.optString("cover")?.takeIf { it.isNotBlank() }
                        val explicit = obj.optBoolean("explicit_lyrics", false)
                        add(
                            ExternalCatalogTrack(
                                source = "dz",
                                externalId = "dz_$id",
                                artist = artistName,
                                title = title,
                                durationSec = durationSec,
                                coverUrl = cover,
                                isExplicit = explicit,
                            ).toSongItem(),
                        )
                    }
                }.distinctBy { it.id }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }

    suspend fun fetchLiveSearchSuggestions(query: String): Pair<List<String>, List<SongItem>> =
        withContext(Dispatchers.IO) {
            val clean = query.trim()
            if (clean.length < 2) return@withContext emptyList<String>() to emptyList()
            val hasCyrillic = clean.any { it in '\u0400'..'\u04FF' }
            val (ymSuggests, ymTracks, dzTracks) =
                coroutineScope {
                    val suggestTask = async { withTimeoutOrNull(2_800L) { fetchYandexSuggestQueries(clean, limit = 6) }.orEmpty() }
                    val ymTask = async { withTimeoutOrNull(3_000L) { searchYandexTracks(clean, limit = 5) }.orEmpty() }
                    val dzTask = async { withTimeoutOrNull(3_200L) { searchDeezerTracks(clean, limit = 5) }.orEmpty() }
                    Triple(suggestTask.await(), ymTask.await(), dzTask.await())
                }

            val orderedTracks =
                if (hasCyrillic) {
                    ymTracks + dzTracks
                } else {
                    buildList {
                        val maxLen = maxOf(ymTracks.size, dzTracks.size)
                        for (i in 0 until maxLen) {
                            if (i < dzTracks.size) add(dzTracks[i])
                            if (i < ymTracks.size) add(ymTracks[i])
                        }
                    }
                }

            val seenTrackKeys = HashSet<String>()
            val mergedTracks =
                orderedTracks
                    .filter { song ->
                        val artist = song.artists.joinToString(", ") { it.name }.trim()
                        val key = CustomConfigStore.buildCanonicalTrackKey(artist, song.title).ifBlank { song.id }
                        seenTrackKeys.add(key)
                    }.take(6)

            val queries = LinkedHashSet<String>()
            val seenQueryLower = HashSet<String>()
            fun pushQuery(text: String) {
                val t = text.trim()
                if (t.length < 2) return
                val low = t.lowercase()
                if (seenQueryLower.add(low)) {
                    queries.add(t)
                }
            }
            ymSuggests.forEach(::pushQuery)
            mergedTracks.forEach { song ->
                if (queries.size >= 7) return@forEach
                val artist = song.artists.firstOrNull()?.name?.trim().orEmpty()
                val title = song.title.trim()
                if (artist.isNotBlank() && title.isNotBlank()) {
                    pushQuery("$artist — $title")
                } else if (title.isNotBlank()) {
                    pushQuery(title)
                }
            }
            if (queries.size < 7) {
                mergedTracks.forEach { song ->
                    if (queries.size >= 7) return@forEach
                    song.artists.firstOrNull()?.name?.trim()?.let(::pushQuery)
                }
            }

            queries.take(7) to mergedTracks
        }

    suspend fun searchYandexTracks(
        query: String,
        limit: Int = 10,
    ): List<SongItem> =
        withContext(Dispatchers.IO) {
            val clean = query.trim()
            if (clean.isBlank()) return@withContext emptyList()
            val token = sanitizeYandexToken(configStore.current.yandexToken)
            val headers =
                buildMap {
                    put("User-Agent", YANDEX_UA)
                    put("Accept-Language", "ru")
                    if (token.isNotBlank()) put("Authorization", "OAuth $token")
                }
            try {
                val url = "${yandexApiBase()}/search?text=${CustomHttp.urlEncode(clean)}&type=track&page=0"
                val resp = CustomHttp.get(url, headers = headers, timeoutMs = 4_500)
                if (!resp.isSuccess) return@withContext emptyList()
                val arr =
                    JSONObject(resp.body)
                        .optJSONObject("result")
                        ?.optJSONObject("tracks")
                        ?.optJSONArray("results")
                        ?: return@withContext emptyList()

                buildList {
                    for (i in 0 until minOf(arr.length(), limit)) {
                        val obj = arr.optJSONObject(i) ?: continue
                        parseYandexTrack(obj)?.toSongItem()?.let(::add)
                    }
                }.distinctBy { it.id }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }

    suspend fun searchVkTracks(
        query: String,
        limit: Int = 10,
    ): List<SongItem> =
        withContext(Dispatchers.IO) {
            val clean = query.trim()
            if (clean.isBlank()) return@withContext emptyList()
            if (System.currentTimeMillis() < vkSearchFloodUntilMs) return@withContext emptyList()
            val rawStored = configStore.current.vkToken
            var token = VkWebSession.resolveAccessToken(rawStored) ?: return@withContext emptyList()

            val attempts =
                listOf(
                    Triple(WEB_API_RU_HOST, "catalog.getAudioSearch", mapOf("query" to clean, "need_blocks" to "1", "lang" to "ru")),
                    Triple(API_VK_COM_HOST, "audio.search", mapOf("q" to clean, "count" to limit.toString(), "sort" to "2", "auto_complete" to "1", "lang" to "ru")),
                )

            var retriedRefresh = false
            for ((host, method, params) in attempts) {
                val ver = if (method.startsWith("catalog.")) "5.236" else "5.131"
                val found =
                    try {
                        val resp =
                            VkWebSession.postApiMethod(
                                host = host,
                                method = method,
                                apiVersion = ver,
                                params = params,
                                accessToken = token,
                                timeoutMs = 4_500,
                            )
                        if (!resp.isSuccess) {
                            null
                        } else {
                            val root = JSONObject(resp.body)
                            if (root.has("error")) {
                                val code = root.optJSONObject("error")?.optInt("error_code", -1) ?: -1
                                if (code == 9) {
                                    vkSearchFloodUntilMs = System.currentTimeMillis() + 3 * 60 * 1_000L
                                    emptyList()
                                } else if (code == 5 && !retriedRefresh) {
                                    retriedRefresh = true
                                    VkWebSession.invalidateCachedToken()
                                    val fresh = VkWebSession.resolveAccessToken(rawStored, forceRefresh = true)
                                    if (!fresh.isNullOrBlank()) {
                                        token = fresh
                                        val retryResp =
                                            VkWebSession.postApiMethod(
                                                host = host,
                                                method = method,
                                                apiVersion = ver,
                                                params = params,
                                                accessToken = token,
                                                timeoutMs = 4_500,
                                            )
                                        val retryRoot = if (retryResp.isSuccess) JSONObject(retryResp.body) else null
                                        val retryObj = retryRoot?.takeUnless { it.has("error") }?.optJSONObject("response")
                                        val retryArr = retryObj?.optJSONArray("audios") ?: retryObj?.optJSONArray("items")
                                        if (retryObj != null) {
                                            parseVkAudioArray(retryArr, rejectUnavailableUrl = true)
                                                .take(limit)
                                                .map { it.toSongItem() }
                                                .distinctBy { it.id }
                                        } else {
                                            null
                                        }
                                    } else {
                                        null
                                    }
                                } else {
                                    null
                                }
                            } else {
                                val respObj = root.optJSONObject("response")
                                if (respObj == null) {
                                    emptyList()
                                } else {
                                    val arr = respObj.optJSONArray("audios") ?: respObj.optJSONArray("items")
                                    parseVkAudioArray(arr, rejectUnavailableUrl = true)
                                        .take(limit)
                                        .map { it.toSongItem() }
                                        .distinctBy { it.id }
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }

                if (found != null) return@withContext found
            }
            emptyList()
        }

    suspend fun importYandexLikes(
        syncToLibraryLimit: Int,
        onProgress: (LibraryImportProgress) -> Unit,
    ): Result<LibraryImportSummary> =
        try {
            val token = sanitizeYandexToken(configStore.current.yandexToken)
            require(token.isNotBlank()) { "Сначала войди в Яндекс.Музыку или укажи токен" }

            onProgress(LibraryImportProgress("Подключаюсь к Яндекс.Музыке…"))
            val tracks = fetchAllYandexLikedTracks(token) { count ->
                onProgress(LibraryImportProgress("Я.Музыка: получено треков: $count…", fetchedCount = count))
            }
            check(tracks.isNotEmpty()) { "В Яндекс.Музыке не найдено лайкнутых треков" }

            Result.success(
                syncFetchedTracks(
                    sourceLabel = "Я.Музыка",
                    tracks = tracks,
                    syncToLibraryLimit = syncToLibraryLimit,
                    onProgress = onProgress,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    suspend fun importVkAudios(
        syncToLibraryLimit: Int,
        onProgress: (LibraryImportProgress) -> Unit,
    ): Result<LibraryImportSummary> =
        try {
            val rawStored = configStore.current.vkToken.trim()
            require(rawStored.isNotBlank()) { "Сначала войди в ВК" }

            onProgress(LibraryImportProgress("Загружаю медиатеку ВК…"))
            val tracks = fetchAllVkAudioTracks(rawStored) { fetched, total ->
                val suffix = if (total > 0) " из $total" else ""
                onProgress(LibraryImportProgress("VK: загружено $fetched$suffix треков…", fetchedCount = fetched))
            }
            check(tracks.isNotEmpty()) { "В ВК не найдено аудиозаписей (или доступ закрыт)" }

            Result.success(
                syncFetchedTracks(
                    sourceLabel = "VK",
                    tracks = tracks,
                    syncToLibraryLimit = syncToLibraryLimit,
                    onProgress = onProgress,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    suspend fun importYouTubeLikes(
        syncToLibraryLimit: Int,
        onProgress: (LibraryImportProgress) -> Unit,
    ): Result<LibraryImportSummary> =
        try {
            val fetcher =
                externalYouTubeLikesFetcher
                    ?: error("Сначала подключи аккаунт YouTube Music в настройках")

            onProgress(LibraryImportProgress("Загружаю лайки из YouTube Music…"))
            val tracks = fetcher()
            check(tracks.isNotEmpty()) { "В YouTube Music не найдено лайкнутых треков (или нет входа в аккаунт)" }

            Result.success(
                syncFetchedTracks(
                    sourceLabel = "YouTube",
                    tracks = tracks,
                    syncToLibraryLimit = syncToLibraryLimit,
                    onProgress = onProgress,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    suspend fun scanExternalTasteProfile(): Int =
        coroutineScope {
            val yandexToken = sanitizeYandexToken(configStore.current.yandexToken)
            val vkStored = configStore.current.vkToken.trim()

            val ymTask =
                async(Dispatchers.IO) {
                    if (yandexToken.isBlank()) {
                        emptyList()
                    } else {
                        try {
                            fetchAllYandexLikedTracks(
                                token = yandexToken,
                                maxTracksCap = BACKGROUND_SCAN_CAP,
                                onBatchFetched = {},
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }
                }

            val vkTask =
                async(Dispatchers.IO) {
                    if (vkStored.isBlank()) {
                        emptyList()
                    } else {
                        try {
                            fetchAllVkAudioTracks(
                                rawStored = vkStored,
                                maxTracksCap = BACKGROUND_SCAN_CAP,
                                onPageFetched = { _, _ -> },
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }
                }

            val ytTask =
                async(Dispatchers.IO) {
                    val fetcher = externalYouTubeLikesFetcher ?: return@async emptyList()
                    try {
                        fetcher().take(BACKGROUND_SCAN_CAP)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                }

            val combined = ymTask.await() + vkTask.await() + ytTask.await()
            if (combined.isEmpty()) return@coroutineScope configStore.current.externalTasteProfile.size

            val entries =
                combined.map { item ->
                    LikedTrackBackup(
                        id = item.externalId,
                        artist = item.artist,
                        title = item.title,
                        thumbnail = null,
                    )
                }
            val mergedCount = configStore.mergeExternalTasteProfile(entries)
            Log.d(TAG, "Background taste scan updated externalTasteProfile: $mergedCount tracks")
            mergedCount
        }

    suspend fun fetchYandexChart(limit: Int = 25): List<ExternalCatalogTrack> =
        fetchYandexChartWithArtists(limit).first

    suspend fun fetchYandexChartWithArtists(
        limit: Int = 25,
    ): Pair<List<ExternalCatalogTrack>, List<ExternalCatalogArtist>> =
        withContext(Dispatchers.IO) {
            val token = sanitizeYandexToken(configStore.current.yandexToken)
            val headers =
                buildMap {
                    put("User-Agent", YANDEX_UA)
                    put("Accept-Language", "ru")
                    if (token.isNotBlank()) put("Authorization", "OAuth $token")
                }
            try {
                val resp = CustomHttp.get("${yandexApiBase()}/landing3/chart", headers = headers, timeoutMs = 10_000)
                if (!resp.isSuccess) return@withContext emptyList<ExternalCatalogTrack>() to emptyList()
                val chartTracks =
                    JSONObject(resp.body)
                        .optJSONObject("result")
                        ?.optJSONObject("chart")
                        ?.optJSONArray("tracks")
                        ?: return@withContext emptyList<ExternalCatalogTrack>() to emptyList()

                val tracks = mutableListOf<ExternalCatalogTrack>()
                val artists = mutableListOf<ExternalCatalogArtist>()
                val seenArtistKeys = HashSet<String>()

                for (i in 0 until minOf(chartTracks.length(), maxOf(limit, 35))) {
                    val trackObj = chartTracks.optJSONObject(i)?.optJSONObject("track") ?: continue
                    val parsed = parseYandexTrack(trackObj)
                    if (parsed != null && tracks.size < limit) {
                        tracks.add(parsed)
                    }
                    if (artists.size < 18) {
                        val artArr = trackObj.optJSONArray("artists")
                        if (artArr != null) {
                            for (a in 0 until artArr.length()) {
                                val aObj = artArr.optJSONObject(a) ?: continue
                                val aName = aObj.optString("name").trim()
                                val aId = aObj.optString("id").trim()
                                if (aName.length < 2) continue
                                val norm = CustomConfigStore.buildArtistKey(aName)
                                if (norm.isBlank() || !seenArtistKeys.add(norm)) continue
                                val aCoverUri =
                                    aObj.optJSONObject("cover")?.optString("uri").orEmpty()
                                        .ifBlank { aObj.optString("ogImage") }
                                val avatar = formatYandexCover(aCoverUri) ?: parsed?.coverUrl
                                artists.add(
                                    ExternalCatalogArtist(
                                        source = "yandex",
                                        externalId = if (aId.isNotBlank()) "ym_art_$aId" else "",
                                        name = aName,
                                        imageUrl = avatar,
                                    ),
                                )
                                if (artists.size >= 18) break
                            }
                        }
                    }
                }
                tracks to artists
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList<ExternalCatalogTrack>() to emptyList()
            }
        }

    suspend fun fetchYandexNewReleases(limit: Int = 24): List<ExternalCatalogTrack> =
        withContext(Dispatchers.IO) {
            val token = sanitizeYandexToken(configStore.current.yandexToken)
            val headers =
                buildMap {
                    put("User-Agent", YANDEX_UA)
                    put("Accept-Language", "ru")
                    if (token.isNotBlank()) put("Authorization", "OAuth $token")
                }
            try {
                val resp = CustomHttp.get("${yandexApiBase()}/landing3/new-releases", headers = headers, timeoutMs = 10_000)
                if (!resp.isSuccess) return@withContext emptyList()
                val albumIdsArr =
                    JSONObject(resp.body)
                        .optJSONObject("result")
                        ?.optJSONArray("newReleases")
                        ?: return@withContext emptyList()

                val albumIds =
                    buildList {
                        for (i in 0 until minOf(albumIdsArr.length(), maxOf(limit, 16))) {
                            val id = albumIdsArr.optString(i).trim()
                            if (id.isNotBlank()) add(id)
                        }
                    }
                if (albumIds.isEmpty()) return@withContext emptyList()

                val expanded = mutableListOf<ExternalCatalogTrack>()
                val seenIds = HashSet<String>()
                for (chunk in albumIds.take(18).chunked(4)) {
                    if (expanded.size >= limit) break
                    val batchTracks =
                        coroutineScope {
                            chunk.map { albId ->
                                async(Dispatchers.IO) {
                                    try {
                                        val albResp =
                                            CustomHttp.get(
                                                url = "${yandexApiBase()}/albums/$albId/with-tracks",
                                                headers = headers,
                                                timeoutMs = 5_000,
                                            )
                                        if (!albResp.isSuccess) return@async emptyList<ExternalCatalogTrack>()
                                        val resultObj = JSONObject(albResp.body).optJSONObject("result") ?: return@async emptyList()
                                        val albTitle = resultObj.optString("title").trim()
                                        val albType = resultObj.optString("type").trim()
                                        if (WaveQualityValidator.isReissueOrCompilationAlbum(albTitle, albType)) {
                                            return@async emptyList()
                                        }
                                        val rawDate = resultObj.optString("releaseDate").trim()
                                        val albYear =
                                            resultObj.optInt("year", 0).takeIf { it in 1900..2100 }
                                                ?: rawDate.takeIf { it.length >= 4 }?.take(4)?.toIntOrNull()?.takeIf { it in 1900..2100 }
                                        val albDateMs = parseIsoDateMs(rawDate)
                                        val albCover = formatYandexCover(resultObj.optString("coverUri"))
                                        val volumes = resultObj.optJSONArray("volumes") ?: return@async emptyList()

                                        val picked = mutableListOf<ExternalCatalogTrack>()
                                        for (v in 0 until volumes.length()) {
                                            if (picked.size >= 2) break
                                            val vol = volumes.optJSONArray(v) ?: continue
                                            for (t in 0 until vol.length()) {
                                                if (picked.size >= 2) break
                                                val trObj = vol.optJSONObject(t) ?: continue
                                                val parsed = parseYandexTrack(trObj) ?: continue
                                                if (parsed.durationSec != null && parsed.durationSec < 60L) continue
                                                val enriched =
                                                    parsed.copy(
                                                        coverUrl = parsed.coverUrl ?: albCover,
                                                        releaseYear = parsed.releaseYear ?: albYear,
                                                        releaseDateMs = parsed.releaseDateMs ?: albDateMs,
                                                    )
                                                if (WaveQualityValidator.isRealCatalogTrack(enriched)) {
                                                    picked.add(enriched)
                                                }
                                            }
                                        }
                                        picked
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        emptyList()
                                    }
                                }
                            }.awaitAll().flatten()
                        }
                    for (tr in batchTracks) {
                        if (expanded.size >= limit) break
                        if (seenIds.add(tr.externalId)) {
                            expanded.add(tr)
                        }
                    }
                }
                expanded
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }

    suspend fun fetchVkPopular(limit: Int = 25): List<ExternalCatalogTrack> {
        val bundle = fetchVkHomeBundle()
        return (bundle.recs.ifEmpty { bundle.popular }.ifEmpty { bundle.newReleases }).take(limit)
    }

    private suspend fun syncFetchedTracks(
        sourceLabel: String,
        tracks: List<ExternalCatalogTrack>,
        syncToLibraryLimit: Int,
        onProgress: (LibraryImportProgress) -> Unit,
    ): LibraryImportSummary {
        val backupEntries =
            tracks.map { item ->
                LikedTrackBackup(
                    id = item.externalId,
                    artist = item.artist,
                    title = item.title,
                    thumbnail = item.coverUrl,
                )
            }
        configStore.mergeExternalTasteProfile(backupEntries)
        val savedTotal = configStore.mergeImportedLikes(backupEntries)

        val targetTracks =
            if (syncToLibraryLimit <= 0) {
                tracks
            } else {
                tracks.take(syncToLibraryLimit)
            }

        if (targetTracks.isEmpty()) {
            return LibraryImportSummary(
                sourceLabel = sourceLabel,
                totalFetched = tracks.size,
                savedForWave = savedTotal,
                addedToLibrary = 0,
            )
        }

        val orderedResolved = mutableListOf<SongItem>()
        val resolvedBackups = mutableListOf<LikedTrackBackup>()
        var addedToLibrary = 0
        var processed = 0

        try {
            // Сопоставляем в прямом порядке источника (0 = самый свежий … N-1 = самый старый),
            // а затем атомарно выстраиваем в SongLikeState.applyImportedLikesInOrder 1-в-1.
            for (batch in targetTracks.chunked(5)) {
                val matchedSongs =
                    coroutineScope {
                        batch.map { ext ->
                            async(Dispatchers.IO) {
                                val song =
                                    if (ext.source == "youtube" && ext.externalId.isNotBlank() && !ext.externalId.startsWith("ym_") && !ext.externalId.startsWith("vk_")) {
                                        ext.toSongItem()
                                    } else {
                                        matchExternalToSongItem(ext) ?: ext.toSongItem()
                                    }

                                TrackBindingCache.put(song.id, ext.artist, ext.title) { prev ->
                                    prev.copy(
                                        yandexId = if (ext.source == "yandex") ext.externalId.removePrefix("ym_") else prev.yandexId,
                                        vkAudioKey = if (ext.source == "vk") ext.externalId.removePrefix("vk_") else prev.vkAudioKey,
                                        hdCoverUrl = ext.coverUrl ?: prev.hdCoverUrl,
                                        durationSec = ext.durationSec ?: prev.durationSec,
                                        isExplicit = ext.isExplicit || prev.isExplicit,
                                    )
                                }
                                song
                            }
                        }.awaitAll()
                    }

                matchedSongs.forEach { song ->
                    if (song.id.isNotBlank()) {
                        orderedResolved.add(song)
                        val art = song.artists.joinToString(", ") { it.name }.trim()
                        resolvedBackups.add(
                            LikedTrackBackup(
                                id = song.id,
                                artist = art,
                                title = song.title,
                                thumbnail = song.thumbnail?.takeUnless { it == CustomMascotAssets.fallbackCoverUri },
                            ),
                        )
                    }
                }

                processed += batch.size
                onProgress(
                    LibraryImportProgress(
                        message = "$sourceLabel: найдено ${tracks.size} • обработано $processed/${targetTracks.size}…",
                        fetchedCount = tracks.size,
                        syncedToLibrary = processed,
                        targetToSync = targetTracks.size,
                    ),
                )
            }
        } finally {
            if (orderedResolved.isNotEmpty()) {
                addedToLibrary =
                    withContext(NonCancellable + Dispatchers.Main) {
                        SongLikeState.applyImportedLikesInOrder(orderedResolved)
                    }
                configStore.mergeImportedLikes(resolvedBackups)
            }
        }

        return LibraryImportSummary(
            sourceLabel = sourceLabel,
            totalFetched = tracks.size,
            savedForWave = savedTotal,
            addedToLibrary = addedToLibrary,
        )
    }

    private suspend fun matchExternalToSongItem(ext: ExternalCatalogTrack): SongItem? {
        val query = listOf(ext.artist, ext.title).filter { it.isNotBlank() }.joinToString(" ").trim()
        if (query.isBlank()) return null
        return try {
            val page =
                GlobalYouTubeRepository.instance.searchFiltered(
                    query = query,
                    filter = SearchFilter.SONG,
                    allowOfflineFallback = false,
                )
            val candidates = page.items.filterIsInstance<SongItem>().filter { !it.isUnavailable && it.id.isNotBlank() }
            if (candidates.isEmpty()) return null

            val best =
                candidates
                    .mapNotNull { song ->
                        val art = song.artists.joinToString(", ") { it.name }.trim()
                        val score =
                            TrackMatcher.matchScore(
                                targetArtist = ext.artist,
                                targetTitle = ext.title,
                                targetDurationSec = ext.durationSec,
                                candidateArtist = art,
                                candidateTitle = song.title,
                                candidateDurationSec = song.duration,
                            )
                        if (score >= 55) song to score else null
                    }.maxByOrNull { it.second }
                    ?.first
                    ?: return null

            if (best.thumbnail.isNullOrBlank()) {
                val cover = ext.coverUrl?.takeIf { it.isNotBlank() } ?: CustomMascotAssets.fallbackCoverUri
                if (!cover.isNullOrBlank()) best.copy(thumbnail = cover) else best
            } else {
                best
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            Log.d(TAG, "Match failed for $query: ${err.message}")
            null
        }
    }

    private suspend fun fetchAllYandexLikedTracks(
        token: String,
        maxTracksCap: Int = 5_000,
        onBatchFetched: (Int) -> Unit,
    ): List<ExternalCatalogTrack> =
        withContext(Dispatchers.IO) {
            val headers =
                mapOf(
                    "Authorization" to "OAuth $token",
                    "User-Agent" to YANDEX_UA,
                    "Accept-Language" to "ru",
                )
            val statusResp = CustomHttp.get("${yandexApiBase()}/account/status", headers = headers, timeoutMs = 10_000)
            check(statusResp.isSuccess) { "Я.Музыка: HTTP ${statusResp.code} — проверь токен" }
            val uid =
                JSONObject(statusResp.body)
                    .optJSONObject("result")
                    ?.optJSONObject("account")
                    ?.optString("uid")
                    .orEmpty()
                    .trim()
            check(uid.isNotBlank()) { "Не удалось получить UID Яндекс.Музыки" }

            val likesResp = CustomHttp.get("${yandexApiBase()}/users/$uid/likes/tracks", headers = headers, timeoutMs = 15_000)
            check(likesResp.isSuccess) { "Я.Музыка: не удалось загрузить лайки (HTTP ${likesResp.code})" }
            val rawTracks =
                JSONObject(likesResp.body)
                    .optJSONObject("result")
                    ?.optJSONObject("library")
                    ?.optJSONArray("tracks")
                    ?: return@withContext emptyList<ExternalCatalogTrack>()

            val indexedRaw =
                buildList {
                    for (i in 0 until rawTracks.length()) {
                        val obj = rawTracks.optJSONObject(i) ?: continue
                        val id = obj.optString("id").trim()
                        val ts = obj.optString("timestamp").trim()
                        if (id.isNotBlank()) add(Triple(id, ts, i))
                    }
                }
            val hasTimestamps = indexedRaw.any { it.second.isNotBlank() }
            val trackIds =
                (
                    if (hasTimestamps) {
                        indexedRaw.sortedWith(
                            compareByDescending<Triple<String, String, Int>> { it.second }
                                .thenBy { it.third },
                        )
                    } else {
                        indexedRaw
                    }
                ).take(maxTracksCap).map { it.first }
            if (trackIds.isEmpty()) return@withContext emptyList<ExternalCatalogTrack>()

            val allTracks = mutableListOf<ExternalCatalogTrack>()
            for (chunk in trackIds.chunked(100)) {
                val body =
                    postForm(
                        url = "${yandexApiBase()}/tracks",
                        formBody = "track-ids=${CustomHttp.urlEncode(chunk.joinToString(","))}",
                        headers = headers,
                    ) ?: continue
                val arr = JSONObject(body).optJSONArray("result") ?: continue
                val byId = HashMap<String, ExternalCatalogTrack>(chunk.size)
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val rawId = item.optString("id").trim()
                    val parsed = parseYandexTrack(item) ?: continue
                    if (rawId.isNotBlank()) byId[rawId] = parsed
                }
                for (reqId in chunk) {
                    val bareId = reqId.substringBefore(':')
                    val matched = byId[reqId] ?: byId[bareId]
                    if (matched != null) allTracks.add(matched)
                }
                onBatchFetched(allTracks.size)
                if (allTracks.size >= maxTracksCap) break
                delay(180L)
            }
            allTracks.take(maxTracksCap)
        }

    private suspend fun fetchAllVkAudioTracks(
        rawStored: String,
        maxTracksCap: Int = 5_000,
        onPageFetched: (fetched: Int, total: Int) -> Unit,
    ): List<ExternalCatalogTrack> =
        withContext(Dispatchers.IO) {
            var token =
                VkWebSession.resolveAccessToken(rawStored)
                    ?: error("Сессия ВК истекла — обнови вход в ВК")
            val allTracks = mutableListOf<ExternalCatalogTrack>()
            val hostsToTry = listOf(WEB_API_RU_HOST, API_VK_COM_HOST)
            var workingHost: String? = null
            var totalCount = -1
            var offset = 0
            val pageSize = minOf(200, maxTracksCap)

            while (offset < maxTracksCap) {
                val hosts = workingHost?.let { listOf(it) } ?: hostsToTry
                var pageItems: List<ExternalCatalogTrack>? = null
                var lastErr: String? = null
                var refreshedOnce = false

                for (host in hosts) {
                    val resp =
                        VkWebSession.postApiMethod(
                            host = host,
                            method = "audio.get",
                            apiVersion = "5.131",
                            params = mapOf("count" to pageSize.toString(), "offset" to offset.toString()),
                            accessToken = token,
                            timeoutMs = 12_000,
                        )
                    if (!resp.isSuccess) {
                        lastErr = "VK HTTP ${resp.code}"
                        continue
                    }
                    val root = JSONObject(resp.body)
                    if (root.has("error")) {
                        val err = root.optJSONObject("error")
                        val code = err?.optInt("error_code", -1) ?: -1
                        val msg = err?.optString("error_msg").orEmpty()
                        if (code == 9) {
                            if (allTracks.isNotEmpty()) break
                            error("VK #9: Флуд-контроль — подожди пару минут и повтори")
                        }
                        if (code == 5) {
                            if (!refreshedOnce) {
                                refreshedOnce = true
                                VkWebSession.invalidateCachedToken()
                                val fresh = VkWebSession.resolveAccessToken(rawStored, forceRefresh = true)
                                if (!fresh.isNullOrBlank()) {
                                    token = fresh
                                    continue
                                }
                            }
                            error("Сессия ВК истекла (#5) — обнови через «Обновить ВК»")
                        }
                        lastErr = "VK #$code: $msg"
                        continue
                    }

                    workingHost = host
                    val respObj = root.optJSONObject("response")
                    if (respObj != null) {
                        if (totalCount < 0) totalCount = respObj.optInt("count", -1)
                        pageItems = parseVkAudioArray(respObj.optJSONArray("items"), rejectUnavailableUrl = false)
                    } else {
                        pageItems = parseVkAudioArray(root.optJSONArray("response"), rejectUnavailableUrl = false)
                    }
                    break
                }

                if (pageItems == null) {
                    if (allTracks.isEmpty()) {
                        error(lastErr ?: "Не удалось загрузить аудиозаписи ВК")
                    }
                    break
                }
                if (pageItems.isEmpty()) break

                allTracks.addAll(pageItems)
                offset += pageItems.size
                onPageFetched(allTracks.size, totalCount)

                if (pageItems.size < pageSize) break
                if (totalCount > 0 && offset >= totalCount) break
                if (allTracks.size >= maxTracksCap) break
                delay(550L)
            }

            allTracks.take(maxTracksCap)
        }

    private fun parseYandexTrack(obj: JSONObject): ExternalCatalogTrack? {
        val id = obj.optString("id").trim()
        val title = obj.optString("title").trim()
        if (id.isBlank() || title.isBlank()) return null
        val artistsArr = obj.optJSONArray("artists")
        if (artistsArr != null) {
            for (i in 0 until artistsArr.length()) {
                val artObj = artistsArr.optJSONObject(i) ?: continue
                if (artObj.optBoolean("isAi", false) || CommunityListsManager.isYandexArtistAiSlop(artObj.optString("id"))) {
                    return null
                }
            }
        }
        val version = obj.optString("version").trim()
        val fullTitle = if (version.isNotBlank() && !title.contains(version, ignoreCase = true)) "$title ($version)" else title
        val artist = parseYandexArtists(artistsArr)
        val durationSec = obj.optLong("durationMs", 0L).takeIf { it > 0L }?.div(1000L)
        val cover = formatYandexCover(obj.optString("coverUri"))
        val explicit = obj.optString("contentWarning").equals("explicit", ignoreCase = true)
        val (relYear, relDateMs) = parseYandexAlbumRelease(obj.optJSONArray("albums"))
        return ExternalCatalogTrack(
            source = "yandex",
            externalId = "ym_$id",
            artist = artist,
            title = fullTitle,
            durationSec = durationSec,
            coverUrl = cover,
            isExplicit = explicit,
            releaseYear = relYear,
            releaseDateMs = relDateMs,
        )
    }

    private fun parseYandexAlbumRelease(albums: JSONArray?): Pair<Int?, Long?> {
        if (albums == null || albums.length() == 0) return null to null
        val originals = mutableListOf<Pair<Int?, Long?>>()
        val allParsed = mutableListOf<Pair<Int?, Long?>>()
        for (i in 0 until albums.length()) {
            val alb = albums.optJSONObject(i) ?: continue
            val rawDate = alb.optString("releaseDate").trim()
            val yearFromField = alb.optInt("year", 0).takeIf { it in 1900..2100 }
            val yearFromDate = rawDate.takeIf { it.length >= 4 }?.take(4)?.toIntOrNull()?.takeIf { it in 1900..2100 }
            val year = yearFromField ?: yearFromDate
            val ms = parseIsoDateMs(rawDate)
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

    private fun parseIsoDateMs(rawDate: String?): Long? {
        val clean = rawDate?.trim().orEmpty()
        if (clean.length < 10) return null
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(clean.take(10))?.time
        }.getOrNull()
    }

    private fun parseYandexArtists(arr: JSONArray?): String {
        if (arr == null) return ""
        return buildList {
            for (i in 0 until arr.length()) {
                val name = arr.optJSONObject(i)?.optString("name")?.trim().orEmpty()
                if (name.isNotBlank()) add(name)
            }
        }.joinToString(", ")
    }

    private fun formatYandexCover(rawUri: String): String? {
        val clean = rawUri.trim()
        if (clean.isBlank()) return null
        val normalized = if (clean.startsWith("http")) clean else "https://$clean"
        return normalized.replace("%%", "600x600")
    }

    private fun parseVkAudioArray(
        items: JSONArray?,
        rejectUnavailableUrl: Boolean = false,
    ): List<ExternalCatalogTrack> {
        if (items == null) return emptyList()
        return buildList {
            for (i in 0 until items.length()) {
                val obj = items.optJSONObject(i) ?: continue
                if (rejectUnavailableUrl) {
                    val streamUrl = obj.optString("url").trim()
                    if (streamUrl.contains("audio_api_unavailable", ignoreCase = true)) continue
                }
                val artist = obj.optString("artist").trim()
                val title = obj.optString("title").trim()
                if (title.isBlank()) continue
                val subtitle = obj.optString("subtitle").trim()
                val fullTitle = if (subtitle.isNotBlank()) "$title ($subtitle)" else title
                val ownerId = obj.optLong("owner_id", 0L)
                val id = obj.optLong("id", 0L)
                val extId = if (id != 0L) "vk_${ownerId}_$id" else ""
                val durationSec = obj.optLong("duration", 0L).takeIf { it > 0L }
                val cover =
                    obj
                        .optJSONObject("album")
                        ?.optJSONObject("thumb")
                        ?.let { thumb ->
                            thumb.optString("photo_1200")
                                .ifBlank { thumb.optString("photo_600") }
                                .ifBlank { thumb.optString("photo_300") }
                        }?.takeIf { it.isNotBlank() }
                add(
                    ExternalCatalogTrack(
                        source = "vk",
                        externalId = extId,
                        artist = artist,
                        title = fullTitle,
                        durationSec = durationSec,
                        coverUrl = cover,
                        isExplicit = obj.optBoolean("is_explicit", false),
                    ),
                )
            }
        }
    }

    private fun postForm(
        url: String,
        formBody: String,
        headers: Map<String, String>,
    ): String? =
        runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection)
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 12_000
                conn.readTimeout = 20_000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(formBody)
                    writer.flush()
                }
                if (conn.responseCode !in 200..299) return@runCatching null
                conn.inputStream.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > 12 * 1024 * 1024) return@runCatching null
                        out.write(buf, 0, n)
                    }
                    out.toString(Charsets.UTF_8.name())
                }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()

    private fun sanitizeYandexToken(raw: String): String =
        raw.trim().removePrefix("OAuth ").removePrefix("Bearer ").trim()

    companion object {
        private const val TAG = "CustomCatalog"
        private const val YANDEX_UA = "Yandex-Music-API"
        private const val WEB_API_RU_HOST = "web.api.vk.ru"
        private const val API_VK_COM_HOST = "api.vk.com"
        private const val HOME_SHELVES_TTL_MS = 3L * 60 * 60 * 1_000L
        private const val FRESH_POOL_TTL_MS = 2L * 60 * 60 * 1_000L
        private const val DAY_MS = 24L * 3600L * 1_000L
        private const val TASTE_MONITOR_INTERVAL_MS = 6L * 3600L * 1_000L
        private const val BACKGROUND_SCAN_CAP = 200
        private const val HOME_CACHE_FILE_NAME = "custom_home_snapshot_v2.json"

        private val homeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val fallbackDeezerClient by lazy { DeezerReferenceClient() }
        private val freshPoolMutex = Mutex()
        private val homeSnapshotMutex = Mutex()

        @Volatile
        private var radarJob: Job? = null

        private val _homeSnapshot = MutableStateFlow(HomeCatalogSnapshot())
        val homeSnapshot: StateFlow<HomeCatalogSnapshot> = _homeSnapshot.asStateFlow()

        @Volatile
        private var cachedFreshArtistReleases: List<ExternalCatalogTrack> = emptyList()

        @Volatile
        private var cachedFreshArtistAtMs: Long = 0L

        @Volatile
        var externalYouTubeLikesFetcher: (suspend () -> List<ExternalCatalogTrack>)? = null

        @Volatile
        private var homeCacheFile: File? = null

        @Volatile
        private var lastLoadedAtMs: Long = 0L

        @Volatile
        private var isHomeLoading: Boolean = false

        @Volatile
        private var isTasteScanning: Boolean = false

        @Volatile
        private var vkSearchFloodUntilMs: Long = 0L

        @Volatile
        private var searchJob: Job? = null

        @Volatile
        private var lastSearchedQuery: String = ""

        @Volatile
        private var suggestJob: Job? = null

        @Volatile
        private var lastSuggestQuery: String = ""

        /**
         * Возвращает кэшированный пул реальных релизов любимых артистов пользователя за последний год (<= 365 дней).
         */
        suspend fun getCachedFreshArtistReleases(
            configStore: CustomConfigStore,
            maxAgeDays: Int = 365,
            limit: Int = 24,
        ): List<ExternalCatalogTrack> {
            val now = System.currentTimeMillis()
            if (cachedFreshArtistReleases.isNotEmpty() && now - cachedFreshArtistAtMs < FRESH_POOL_TTL_MS) {
                return cachedFreshArtistReleases.take(limit)
            }
            return freshPoolMutex.withLock {
                val recheckNow = System.currentTimeMillis()
                if (cachedFreshArtistReleases.isNotEmpty() && recheckNow - cachedFreshArtistAtMs < FRESH_POOL_TTL_MS) {
                    return@withLock cachedFreshArtistReleases.take(limit)
                }
                val topArtists = configStore.getLocalTopArtists(limit = 16)
                if (topArtists.isEmpty()) return@withLock emptyList()
                val deezer = HybridStreamResolver.getDeezerClient() ?: fallbackDeezerClient
                val fetched =
                    coroutineScope {
                        topArtists
                            .take(12)
                            .chunked(4)
                            .flatMap { chunk ->
                                chunk
                                    .map { artistName ->
                                        async(Dispatchers.IO) {
                                            deezer.fetchArtistRecentReleases(
                                                artistName = artistName,
                                                maxAgeDays = maxAgeDays,
                                                limit = 3,
                                            )
                                        }
                                    }.awaitAll()
                                    .flatten()
                            }
                    }.distinctBy { CustomConfigStore.buildTrackKey(it.artist, it.title).ifBlank { it.externalId } }

                if (fetched.isNotEmpty()) {
                    cachedFreshArtistReleases = fetched
                    cachedFreshArtistAtMs = System.currentTimeMillis()
                }
                fetched.take(limit)
            }
        }

        /**
         * Быстрый сбалансированный (50/50 РУ и зарубежка) пул реально вышедших свежих треков (<= maxAgeDays)
         * из всех 4 источников: Яндекс (Новые релизы / Премьера / Чарт), Deezer (Новые релизы / Радар артистов / Чарт),
         * VK (Новинки) и YouTube Music (свежие релизы текущего года).
         */
        suspend fun getLiveFreshCatalogPool(
            configStore: CustomConfigStore,
            maxAgeDays: Int = 366,
            limit: Int = 48,
        ): List<ExternalCatalogTrack> =
            coroutineScope {
                val existingSnapshot = _homeSnapshot.value
                val deezer = HybridStreamResolver.getDeezerClient() ?: fallbackDeezerClient
                val snapshotTask =
                    async(Dispatchers.IO) {
                        if (existingSnapshot.isNotEmpty) {
                            existingSnapshot
                        } else {
                            withTimeoutOrNull(2_600L) {
                                val provider = CustomCatalogProvider(configStore)
                                val ymChart = async { provider.fetchYandexChart(24) }
                                val ymNew = async { provider.fetchYandexNewReleases(20) }
                                val dzChart = async { deezer.fetchChart(24) }
                                val dzNew = async { deezer.fetchNewReleaseTracks(20) }
                                HomeCatalogSnapshot(
                                    yandexChart = ymChart.await(),
                                    yandexNewReleases = ymNew.await(),
                                    deezerChart = dzChart.await(),
                                    deezerNewReleases = dzNew.await(),
                                    updatedAtMs = System.currentTimeMillis(),
                                )
                            } ?: existingSnapshot
                        }
                    }

                val deezerFreshBackupTask =
                    async(Dispatchers.IO) {
                        val hasDatedDeezerNew =
                            existingSnapshot.deezerNewReleases.any { it.releaseDateMs != null || it.releaseYear != null }
                        if (hasDatedDeezerNew) {
                            emptyList()
                        } else {
                            withTimeoutOrNull(2_200L) { deezer.fetchNewReleaseTracks(20) }.orEmpty()
                        }
                    }

                val artistFreshTask =
                    async(Dispatchers.IO) {
                        if (cachedFreshArtistReleases.isNotEmpty()) {
                            cachedFreshArtistReleases
                        } else {
                            withTimeoutOrNull(1_800L) {
                                getCachedFreshArtistReleases(
                                    configStore = configStore,
                                    maxAgeDays = maxAgeDays,
                                    limit = 20,
                                )
                            }.orEmpty()
                        }
                    }

                val currentYear = Calendar.getInstance().get(Calendar.YEAR)
                val ytmFreshForeignTask =
                    async(Dispatchers.IO) {
                        withTimeoutOrNull(2_000L) {
                            val queries = listOf("new music $currentYear", "new hip hop rap $currentYear")
                            val query = queries.random()
                            val page =
                                GlobalYouTubeRepository.instance.searchFiltered(
                                    query = query,
                                    filter = SearchFilter.SONG,
                                    allowOfflineFallback = false,
                                )
                            page.items
                                .filterIsInstance<SongItem>()
                                .filter { !it.isUnavailable && it.id.isNotBlank() }
                                .take(14)
                                .mapNotNull { song ->
                                    val art = song.artists.joinToString(", ") { it.name }.trim()
                                    if (art.isBlank() || song.title.isBlank()) return@mapNotNull null
                                    if (LocalCensorshipAdvisor.isRussianTrack(art, song.title)) return@mapNotNull null
                                    ExternalCatalogTrack(
                                        source = "youtube",
                                        externalId = song.id,
                                        artist = art,
                                        title = song.title,
                                        durationSec = song.duration,
                                        coverUrl = song.thumbnail,
                                        isExplicit = song.isExplicit,
                                        releaseYear = currentYear,
                                        releaseDateMs = null,
                                    )
                                }
                        }.orEmpty()
                    }

                val snap = snapshotTask.await()
                val deezerFreshBackup = deezerFreshBackupTask.await()
                val artistFresh = artistFreshTask.await()
                val ytmFreshForeign = ytmFreshForeignTask.await()

                val seen = HashSet<String>()
                val halfCap = (limit / 2).coerceAtLeast(8)
                val ruOut = ArrayList<ExternalCatalogTrack>(halfCap)
                val foreignOut = ArrayList<ExternalCatalogTrack>(halfCap)

                fun addFiltered(
                    source: List<ExternalCatalogTrack>,
                    trustWithoutDate: Boolean,
                ) {
                    for (t in source) {
                        if (ruOut.size >= halfCap && foreignOut.size >= halfCap) break
                        if (!WaveQualityValidator.isRealCatalogTrack(t)) continue
                        if (!isTrackFreshForCatalog(t, maxAgeDays = maxAgeDays, trustWithoutDate = trustWithoutDate)) continue
                        val isRu = LocalCensorshipAdvisor.isRussianTrack(t.artist, t.title)
                        if (isRu && ruOut.size >= halfCap) continue
                        if (!isRu && foreignOut.size >= halfCap) continue
                        val key = CustomConfigStore.buildTrackKey(t.artist, t.title)
                        if (key.isNotBlank() && seen.add(key)) {
                            if (isRu) ruOut.add(t) else foreignOut.add(t)
                        }
                    }
                }

                // 1. Строго датированные свежие источники (Яндекс Новые релизы, Deezer Новые релизы, Радар артистов, свежие чарты)
                addFiltered(artistFresh, trustWithoutDate = false)
                addFiltered(deezerFreshBackup, trustWithoutDate = false)
                addFiltered(snap.deezerNewReleases, trustWithoutDate = false)
                addFiltered(snap.yandexNewReleases, trustWithoutDate = false)
                addFiltered(snap.releaseRadar, trustWithoutDate = false)
                addFiltered(snap.yandexPremiereTracks, trustWithoutDate = false)
                addFiltered(snap.yandexChart, trustWithoutDate = false)
                addFiltered(snap.deezerChart, trustWithoutDate = false)

                // 2. Свежий пул YouTube Music для зарубежки, если Deezer/радар недобрали половину
                if (foreignOut.size < halfCap) {
                    addFiltered(ytmFreshForeign, trustWithoutDate = false)
                }

                // 3. Мягкий добор без даты только из реальных полок новинок (Deezer/Яндекс/VK), если квота ещё не заполнена
                if (ruOut.size < halfCap || foreignOut.size < halfCap) {
                    addFiltered(snap.deezerNewReleases, trustWithoutDate = true)
                    addFiltered(snap.yandexNewReleases, trustWithoutDate = true)
                    addFiltered(snap.vkNewReleases, trustWithoutDate = true)
                }

                buildList(limit) {
                    val maxLen = maxOf(ruOut.size, foreignOut.size)
                    for (i in 0 until maxLen) {
                        if (size >= limit) break
                        if (i < ruOut.size) add(ruOut[i])
                        if (size >= limit) break
                        if (i < foreignOut.size) add(foreignOut[i])
                    }
                }
            }

        private fun isTrackFreshForCatalog(
            track: ExternalCatalogTrack,
            maxAgeDays: Int,
            trustWithoutDate: Boolean,
        ): Boolean {
            val nowMs = System.currentTimeMillis()
            val relMs = track.releaseDateMs
            if (relMs != null && relMs > 0L) {
                return (nowMs - relMs) <= maxAgeDays.toLong() * DAY_MS
            }
            val relYear = track.releaseYear
            if (relYear != null && relYear in 1900..2100) {
                val cal = Calendar.getInstance()
                val currentYear = cal.get(Calendar.YEAR)
                val currentMonth = cal.get(Calendar.MONTH) + 1
                val cutoffCal = Calendar.getInstance().apply { timeInMillis = nowMs - maxAgeDays.toLong() * DAY_MS }
                val cutoffYear = cutoffCal.get(Calendar.YEAR)
                return when {
                    relYear >= currentYear -> true
                    relYear < cutoffYear -> false
                    maxAgeDays <= 366 && currentMonth >= 10 -> false
                    else -> true
                }
            }
            return trustWithoutDate
        }

        fun initDiskCache(appContext: Context) {
            if (homeCacheFile != null) return
            val file = File(appContext.filesDir, HOME_CACHE_FILE_NAME)
            homeCacheFile = file
            homeScope.launch {
                val restored = loadSnapshotFromDisk(file) ?: return@launch
                if (restored.isNotEmpty) {
                    _homeSnapshot.value = restored
                    lastLoadedAtMs = restored.updatedAtMs
                    val shelves = buildHomeShelvesFromSnapshot(restored)
                    if (shelves.isNotEmpty()) {
                        withContext(Dispatchers.Main) {
                            if (CustomHomeShelvesBridge.shelves.isEmpty()) {
                                CustomHomeShelvesBridge.shelves = shelves
                            }
                        }
                    }
                }
            }
        }

        /**
         * Лёгкий периодический мониторинг лайков Яндекса, VK и YouTube (только метаданные
         * в externalTasteProfile для «Моей волны» — без скачивания аудио и без переноса в «Мне нравится»).
         */
        fun triggerBackgroundTasteScan(
            configStore: CustomConfigStore,
            force: Boolean = false,
        ) {
            val cfg = configStore.current
            val hasAnySource =
                cfg.yandexToken.isNotBlank() ||
                    cfg.vkToken.isNotBlank() ||
                    (externalYouTubeLikesFetcher != null && Settings.shared.innerTubeCookie.isNotBlank())
            if (!hasAnySource) return
            if (!PlaybackNetworkStateStore.current.connected) return
            val now = System.currentTimeMillis()
            val needsRefresh =
                cfg.externalTasteProfile.isEmpty() ||
                    now - cfg.lastTasteScanMs >= TASTE_MONITOR_INTERVAL_MS
            if (!force && !needsRefresh) return
            if (isTasteScanning) return

            isTasteScanning = true
            homeScope.launch {
                try {
                    CustomCatalogProvider(configStore).scanExternalTasteProfile()
                } catch (e: CancellationException) {
                    throw e
                } catch (err: Exception) {
                    Log.w(TAG, "Background taste monitor skipped: ${err.message}")
                } finally {
                    isTasteScanning = false
                }
            }
        }

        fun bindHomeShelvesBridge(configStore: CustomConfigStore) {
            val provider = CustomCatalogProvider(configStore)

            triggerBackgroundTasteScan(configStore, force = false)

            CustomHomeShelvesBridge.onRefreshRequested = { force ->
                val cached = _homeSnapshot.value
                val now = System.currentTimeMillis()
                val stale = !cached.isNotEmpty || now - lastLoadedAtMs > HOME_SHELVES_TTL_MS
                if ((force || stale) && !isHomeLoading) {
                    isHomeLoading = true
                    homeScope.launch {
                        withContext(Dispatchers.Main) {
                            if (CustomHomeShelvesBridge.shelves.isEmpty() && cached.isNotEmpty) {
                                CustomHomeShelvesBridge.shelves = buildHomeShelvesFromSnapshot(cached)
                            }
                            CustomHomeShelvesBridge.isLoading = true
                        }
                        try {
                            val loaded =
                                provider.loadHomeShelves { partialShelves ->
                                    if (partialShelves.isNotEmpty()) {
                                        CustomHomeShelvesBridge.shelves = partialShelves
                                    }
                                }
                            if (loaded.isNotEmpty()) {
                                withContext(Dispatchers.Main) {
                                    CustomHomeShelvesBridge.shelves = loaded
                                }
                                lastLoadedAtMs = System.currentTimeMillis()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (err: Exception) {
                            Log.w(TAG, "Failed to load home shelves: ${err.message}")
                        } finally {
                            isHomeLoading = false
                            withContext(Dispatchers.Main) {
                                CustomHomeShelvesBridge.isLoading = false
                            }
                        }
                    }
                }
            }

            CustomSearchBridge.onSuggestionsRequested = { rawQuery ->
                val clean = rawQuery.trim()
                if (clean.length < 2) {
                    lastSuggestQuery = ""
                    suggestJob?.cancel()
                } else if (
                    !clean.equals(lastSuggestQuery, ignoreCase = true) ||
                    (CustomSearchBridge.suggestedQueries.isEmpty() && CustomSearchBridge.suggestedItems.isEmpty() && !CustomSearchBridge.isSuggestLoading)
                ) {
                    lastSuggestQuery = clean
                    suggestJob?.cancel()
                    suggestJob =
                        homeScope.launch {
                            delay(180L)
                            if (!lastSuggestQuery.equals(clean, ignoreCase = true)) return@launch
                            withContext(Dispatchers.Main) {
                                CustomSearchBridge.isSuggestLoading = true
                            }
                            try {
                                val (queries, tracks) = provider.fetchLiveSearchSuggestions(clean)
                                if (lastSuggestQuery.equals(clean, ignoreCase = true)) {
                                    withContext(Dispatchers.Main) {
                                        CustomSearchBridge.suggestQuery = clean
                                        CustomSearchBridge.suggestedQueries = queries
                                        CustomSearchBridge.suggestedItems = tracks
                                    }
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Exception) {
                                Log.w(TAG, "Live search suggestions failed: ${err.message}")
                            } finally {
                                if (lastSuggestQuery.equals(clean, ignoreCase = true)) {
                                    withContext(NonCancellable + Dispatchers.Main) {
                                        CustomSearchBridge.isSuggestLoading = false
                                    }
                                }
                            }
                        }
                }
            }

            CustomSearchBridge.onSearchRequested = { rawQuery ->
                val clean = rawQuery.trim()
                val alreadyHasResults =
                    clean.equals(lastSearchedQuery, ignoreCase = true) &&
                        (CustomSearchBridge.isLoading || CustomSearchBridge.yandexSongs.isNotEmpty() || CustomSearchBridge.vkSongs.isNotEmpty())
                if (clean.isNotBlank() && !alreadyHasResults) {
                    lastSearchedQuery = clean
                    searchJob?.cancel()
                    searchJob =
                        homeScope.launch {
                            withContext(Dispatchers.Main) {
                                CustomSearchBridge.query = clean
                                CustomSearchBridge.yandexSongs = emptyList()
                                CustomSearchBridge.vkSongs = emptyList()
                                CustomSearchBridge.isLoading = true
                            }
                            try {
                                coroutineScope {
                                    val ymJob =
                                        launch(Dispatchers.IO) {
                                            val ymList =
                                                withTimeoutOrNull(5_000L) {
                                                    provider.searchYandexTracks(clean, limit = 12)
                                                }.orEmpty()
                                            if (lastSearchedQuery.equals(clean, ignoreCase = true)) {
                                                withContext(Dispatchers.Main) {
                                                    CustomSearchBridge.query = clean
                                                    CustomSearchBridge.yandexSongs = ymList
                                                }
                                            }
                                        }
                                    val vkJob =
                                        launch(Dispatchers.IO) {
                                            val vkList =
                                                withTimeoutOrNull(5_000L) {
                                                    provider.searchVkTracks(clean, limit = 12)
                                                }.orEmpty()
                                            if (lastSearchedQuery.equals(clean, ignoreCase = true)) {
                                                withContext(Dispatchers.Main) {
                                                    CustomSearchBridge.query = clean
                                                    CustomSearchBridge.vkSongs = vkList
                                                }
                                            }
                                        }
                                    ymJob.join()
                                    vkJob.join()
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (err: Exception) {
                                Log.w(TAG, "Custom search failed: ${err.message}")
                            } finally {
                                if (lastSearchedQuery.equals(clean, ignoreCase = true)) {
                                    withContext(NonCancellable + Dispatchers.Main) {
                                        CustomSearchBridge.isLoading = false
                                    }
                                }
                            }
                        }
                }
            }
        }

        private fun buildHomeShelvesFromSnapshot(snapshot: HomeCatalogSnapshot): List<HomeShelf> {
            val radarSongs = snapshot.releaseRadar.map { it.toSongItem() }.distinctBy { it.id }
            val chartSongs = snapshot.yandexChart.map { it.toSongItem() }.distinctBy { it.id }
            val vkSongs = snapshot.vkChart.map { it.toSongItem() }.distinctBy { it.id }
            val deezerSongs = snapshot.deezerChart.map { it.toSongItem() }.distinctBy { it.id }

            return buildList {
                if (radarSongs.isNotEmpty()) {
                    add(
                        HomeShelf(
                            key = "custom_release_radar",
                            title = "Радар новинок",
                            items = radarSongs,
                            style = HomeShelfStyle.CAROUSEL,
                            headerAction = HomeShelfHeaderAction.PLAY_ALL,
                        ),
                    )
                }
                if (chartSongs.isNotEmpty()) {
                    add(
                        HomeShelf(
                            key = "custom_ym_chart_rf",
                            title = "Чарт Я.Музыки",
                            items = chartSongs,
                            style = HomeShelfStyle.SONG_GRID,
                            headerAction = HomeShelfHeaderAction.PLAY_ALL,
                            rows = 4,
                            compactRows = true,
                        ),
                    )
                }
                if (vkSongs.isNotEmpty()) {
                    add(
                        HomeShelf(
                            key = "custom_vk_popular",
                            title = "Рекомендации VK",
                            items = vkSongs,
                            style = HomeShelfStyle.SONG_GRID,
                            headerAction = HomeShelfHeaderAction.PLAY_ALL,
                            rows = 4,
                            compactRows = true,
                        ),
                    )
                }
                if (deezerSongs.isNotEmpty()) {
                    add(
                        HomeShelf(
                            key = "custom_deezer_chart",
                            title = "Мировой чарт • Deezer",
                            items = deezerSongs,
                            style = HomeShelfStyle.SONG_GRID,
                            headerAction = HomeShelfHeaderAction.PLAY_ALL,
                            rows = 4,
                            compactRows = true,
                        ),
                    )
                }
            }
        }

        private fun saveSnapshotToDisk(snapshot: HomeCatalogSnapshot) {
            val file = homeCacheFile ?: return
            runCatching {
                val root =
                    JSONObject()
                        .put("updatedAtMs", snapshot.updatedAtMs)
                        .put("yandexChart", serializeTrackList(snapshot.yandexChart))
                        .put("yandexNewReleases", serializeTrackList(snapshot.yandexNewReleases))
                        .put("yandexDailyTitle", snapshot.yandexDailyTitle)
                        .put("yandexDailyTracks", serializeTrackList(snapshot.yandexDailyTracks))
                        .put("yandexPremiereTitle", snapshot.yandexPremiereTitle)
                        .put("yandexPremiereTracks", serializeTrackList(snapshot.yandexPremiereTracks))
                        .put("yandexDejaVuTitle", snapshot.yandexDejaVuTitle)
                        .put("yandexDejaVuTracks", serializeTrackList(snapshot.yandexDejaVuTracks))
                        .put("yandexArtists", serializeArtistList(snapshot.yandexArtists))
                        .put("vkChart", serializeTrackList(snapshot.vkChart))
                        .put("vkPopular", serializeTrackList(snapshot.vkPopular))
                        .put("vkNewReleases", serializeTrackList(snapshot.vkNewReleases))
                        .put("vkArtists", serializeArtistList(snapshot.vkArtists))
                        .put("deezerChart", serializeTrackList(snapshot.deezerChart))
                        .put("deezerNewReleases", serializeTrackList(snapshot.deezerNewReleases))
                        .put("deezerArtists", serializeArtistList(snapshot.deezerArtists))
                        .put("releaseRadar", serializeTrackList(snapshot.releaseRadar))
                val tmp = File(file.parentFile, "$HOME_CACHE_FILE_NAME.tmp")
                tmp.writeText(root.toString(), Charsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed to save home snapshot cache: ${err.message}")
            }
        }

        private fun loadSnapshotFromDisk(file: File): HomeCatalogSnapshot? {
            if (!file.exists()) return null
            return runCatching {
                val root = JSONObject(file.readText(Charsets.UTF_8))
                HomeCatalogSnapshot(
                    yandexChart = parseTrackList(root.optJSONArray("yandexChart")),
                    yandexNewReleases = parseTrackList(root.optJSONArray("yandexNewReleases")),
                    yandexDailyTitle = root.optString("yandexDailyTitle", "Плейлист дня").ifBlank { "Плейлист дня" },
                    yandexDailyTracks = parseTrackList(root.optJSONArray("yandexDailyTracks")),
                    yandexPremiereTitle = root.optString("yandexPremiereTitle", "Премьера").ifBlank { "Премьера" },
                    yandexPremiereTracks = parseTrackList(root.optJSONArray("yandexPremiereTracks")),
                    yandexDejaVuTitle = root.optString("yandexDejaVuTitle", "Дежавю").ifBlank { "Дежавю" },
                    yandexDejaVuTracks = parseTrackList(root.optJSONArray("yandexDejaVuTracks")),
                    yandexArtists = parseArtistList(root.optJSONArray("yandexArtists")),
                    vkChart = parseTrackList(root.optJSONArray("vkChart")),
                    vkPopular = parseTrackList(root.optJSONArray("vkPopular")),
                    vkNewReleases = parseTrackList(root.optJSONArray("vkNewReleases")),
                    vkArtists = parseArtistList(root.optJSONArray("vkArtists")),
                    vkMyMusic = emptyList(),
                    deezerChart = parseTrackList(root.optJSONArray("deezerChart")),
                    deezerNewReleases = parseTrackList(root.optJSONArray("deezerNewReleases")),
                    deezerArtists = parseArtistList(root.optJSONArray("deezerArtists")),
                    releaseRadar = parseTrackList(root.optJSONArray("releaseRadar")),
                    updatedAtMs = root.optLong("updatedAtMs", 0L),
                )
            }.getOrNull()
        }

        private fun serializeArtistList(list: List<ExternalCatalogArtist>): JSONArray =
            JSONArray().apply {
                list.forEach { a ->
                    put(
                        JSONObject()
                            .put("src", a.source)
                            .put("id", a.externalId)
                            .put("n", a.name)
                            .apply {
                                if (!a.imageUrl.isNullOrBlank()) put("img", a.imageUrl)
                            },
                    )
                }
            }

        private fun parseArtistList(arr: JSONArray?): List<ExternalCatalogArtist> {
            if (arr == null) return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val name = o.optString("n").trim()
                    if (name.isBlank()) continue
                    add(
                        ExternalCatalogArtist(
                            source = o.optString("src", "yandex"),
                            externalId = o.optString("id").trim(),
                            name = name,
                            imageUrl = o.optString("img").takeIf { it.isNotBlank() },
                        ),
                    )
                }
            }
        }

        private fun serializeTrackList(list: List<ExternalCatalogTrack>): JSONArray =
            JSONArray().apply {
                list.forEach { t ->
                    put(
                        JSONObject()
                            .put("src", t.source)
                            .put("id", t.externalId)
                            .put("a", t.artist)
                            .put("t", t.title)
                            .apply {
                                if (t.durationSec != null && t.durationSec > 0L) put("d", t.durationSec)
                                if (!t.coverUrl.isNullOrBlank()) put("c", t.coverUrl)
                                if (t.isExplicit) put("e", true)
                                if (t.releaseYear != null && t.releaseYear > 0) put("y", t.releaseYear)
                                if (t.releaseDateMs != null && t.releaseDateMs > 0L) put("rd", t.releaseDateMs)
                            },
                    )
                }
            }

        private fun parseTrackList(arr: JSONArray?): List<ExternalCatalogTrack> {
            if (arr == null) return emptyList()
            return buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val title = o.optString("t").trim()
                    if (title.isBlank()) continue
                    add(
                        ExternalCatalogTrack(
                            source = o.optString("src", "yandex"),
                            externalId = o.optString("id").trim(),
                            artist = o.optString("a").trim(),
                            title = title,
                            durationSec = o.optLong("d", -1L).takeIf { it > 0L },
                            coverUrl = o.optString("c").takeIf { it.isNotBlank() },
                            isExplicit = o.optBoolean("e", false),
                            releaseYear = o.optInt("y", -1).takeIf { it in 1900..2100 },
                            releaseDateMs = o.optLong("rd", -1L).takeIf { it > 0L },
                        ),
                    )
                }
            }
        }

        private fun yandexApiBase(): String =
            "https://" + listOf("api", "music", "yandex", "net").joinToString(".")
    }
}
