package com.metrolist.android.custom

import android.util.Log
import com.metrolist.shared.model.ArtistTiny
import com.metrolist.shared.model.SearchFilter
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.GlobalYouTube
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.state.SongLikeState
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class AiPlaylistResult(
    val query: String,
    val songs: List<SongItem>,
)

data class InstantWaveStarter(
    val songs: List<SongItem>,
    val isFromSavedWave: Boolean,
)

data class WaveWarmupProgress(
    val done: Int,
    val total: Int,
    val currentTitle: String = "",
    val isRunning: Boolean = false,
)

private data class StructuredTasteProfile(
    val coreRecentTracks: List<String>,
    val topArtists: List<String>,
    val extraContextTracks: List<String>,
    val sessionPositiveTracks: List<String>,
    val graphNeighborHints: List<String> = emptyList(),
) {
    val isNotEmpty: Boolean
        get() =
            coreRecentTracks.isNotEmpty() ||
                topArtists.isNotEmpty() ||
                extraContextTracks.isNotEmpty() ||
                sessionPositiveTracks.isNotEmpty()
}

private data class SessionVibeCluster(
    val id: String,
    val familyId: String,
    val genreFamily: String,
    val rawGenres: List<String>,
    val anchorTrackLabels: List<String>,
    val anchorTrackItems: List<LikedTrackBackup>,
    val anchorArtists: List<String>,
    val similarArtists: List<String>,
    val hasRussianCore: Boolean,
) {
    val shortBannerLabel: String
        get() {
            val sample = anchorArtists.take(2).joinToString(", ")
            return if (sample.isNotBlank()) "$genreFamily • $sample" else genreFamily
        }
}

private data class ResolvedWaveCandidate(
    val song: SongItem,
    val isRu: Boolean,
    val isFreshSlot: Boolean,
    val verifiedFresh: Boolean,
    val knownStale: Boolean,
)

private data class LiveFreshPoolResult(
    val suggestions: List<AiTrackSuggestion>,
    val releaseDatesByKey: Map<String, Pair<Int?, Long?>>,
)

class AiWaveEngine(
    private val configStore: CustomConfigStore,
    private val geminiClient: GeminiClient,
    private val yandexProvider: YandexMusicProvider,
    private val vkProvider: VkMusicProvider,
    private val deezerClient: DeezerReferenceClient,
) {
    private val waveMutex = Mutex()
    private val sessionSkippedUntilMs = ConcurrentHashMap<String, Long>()
    private val sessionSkippedLabels = ConcurrentHashMap<String, String>()
    private val recentQuickSkipLabels = ArrayDeque<String>()
    private val recentDislikedSongIds = ConcurrentHashMap<String, Long>()
    private val sessionPositiveLabels = ArrayDeque<String>()
    private val sessionLock = Any()

    @Volatile
    private var lastYandexRotorTrackId: String? = null

    @Volatile
    private var activeYandexRadioSessionId: String? = null

    @Volatile
    private var lastYandexRotorSettingsKey: String? = null

    @Volatile
    private var activeVkSeedAudioKey: String? = null

    @Volatile
    private var activeVkOffset: Int = 0

    @Volatile
    private var lastYouTubeRadioContinuation: String? = null

    private val seedRotationLock = Any()
    private val recentYandexSeedKeys = ArrayDeque<String>()
    private val recentVkSeedKeys = ArrayDeque<String>()
    private val recentYtSeedKeys = ArrayDeque<String>()

    private val vibeLock = Any()

    @Volatile
    private var activeVibeCluster: SessionVibeCluster? = null

    @Volatile
    private var lastClusterSettingsKey: String? = null

    private val triedClusterIds = ArrayDeque<String>()
    private val triedClusterFamilies = ArrayDeque<String>()

    private val _activeVibeLabel = MutableStateFlow<String?>(null)
    val activeVibeLabel: StateFlow<String?> = _activeVibeLabel.asStateFlow()

    private val feedbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val yandexRotorMetaBySongId = ConcurrentHashMap<String, Triple<String, String?, String?>>()
    private val yandexRotorStartedSent = ConcurrentHashMap.newKeySet<String>()
    private val recentlySyncedLikeKeys = ConcurrentHashMap<String, Long>()

    @Volatile
    var onRequestReactiveTailRefresh: ((Boolean) -> Unit)? = null

    @Volatile
    private var consecutiveQuickSkips: Int = 0

    @Volatile
    private var lastAutoPivotMs: Long = 0L

    @Volatile
    private var lastSoftNudgeMs: Long = 0L

    @Volatile
    var isEarlyBatchPending: Boolean = false
        private set

    private val _isWaveRequestInFlight = MutableStateFlow(false)
    val isWaveRequestInFlightFlow: StateFlow<Boolean> = _isWaveRequestInFlight.asStateFlow()
    val isWaveRequestInFlight: Boolean
        get() = _isWaveRequestInFlight.value

    private val _isGeneratingWave = MutableStateFlow(false)
    val isGeneratingWave: StateFlow<Boolean> = _isGeneratingWave.asStateFlow()

    private val _statusText = MutableStateFlow<String?>(null)
    val statusText: StateFlow<String?> = _statusText.asStateFlow()

    fun clearStatusError() {
        if (!_isGeneratingWave.value) {
            _statusText.value = null
        }
    }

    init {
        sharedInstance = this
    }

    /**
     * Мгновенный старт волны с честным флагом источника (`isFromSavedWave`):
     * - `true`: реальная сохранённая очередь волны (`lastWaveTracks`)
     * - `false`: аварийный фолбэк из локального кэша 4 ГБ или лайков (хвост нужно сразу обновить свежей волной)
     */
    private fun orderedLikedSongsByRecency(): List<SongItem> {
        val raw = SongLikeState.likedSongs
        val recency = SongLikeState.likedSongRecency
        if (recency.isEmpty()) return raw
        val positions = recency.withIndex().associate { it.value to it.index }
        return raw.sortedBy { positions[it.id] ?: Int.MAX_VALUE }
    }

    /**
     * Подбирает рабочую офлайн-волну из локального кэша (3 ГБ кэш волны + 1 ГБ защищённые лайки).
     * Сначала учитывает текущий вайб/язык, но при нехватке мягко добирает из всего локального кэша,
     * чтобы в деревне или при обрыве связи волна никогда не молчала.
     */
    fun buildOfflineWaveSongs(
        excludeIds: Set<String> = emptySet(),
        limit: Int = DEFAULT_WAVE_BATCH_SIZE,
        relaxFiltersIfEmpty: Boolean = true,
    ): List<SongItem> {
        val cfg = configStore.current
        val rawPool =
            CustomMediaCacheManager.getOfflineCachedSongs(
                preferredVibe = currentVibeTag(cfg),
                preferredArtists = configStore.getLocalTopArtists(15).toSet(),
                excludeIds = excludeIds,
                limit = (limit * 3).coerceAtLeast(36),
            )
        val unplayedClean =
            filterSongsByFeedback(
                rawPool,
                respectSessionSkips = true,
                respectPlayedCooldown = true,
            ).distinctBy { it.id }
        val feedbackClean =
            filterSongsByFeedback(
                rawPool,
                respectSessionSkips = true,
                respectPlayedCooldown = false,
            ).distinctBy { it.id }

        val langMatchedUnplayed =
            unplayedClean.filter { song ->
                val art = song.artists.joinToString(", ") { it.name }.trim()
                WaveQualityValidator.matchesLanguageFilter(art, song.title, cfg.waveLanguage)
            }
        val langMatchedAll =
            feedbackClean.filter { song ->
                val art = song.artists.joinToString(", ") { it.name }.trim()
                WaveQualityValidator.matchesLanguageFilter(art, song.title, cfg.waveLanguage)
            }

        val combined = LinkedHashMap<String, SongItem>()
        langMatchedUnplayed.forEach { combined[it.id] = withFallbackCover(it) }
        if (relaxFiltersIfEmpty && combined.size < limit) {
            unplayedClean.forEach { song ->
                if (combined.size < limit) {
                    combined.putIfAbsent(song.id, withFallbackCover(song))
                }
            }
        }
        if (relaxFiltersIfEmpty && combined.size < limit) {
            langMatchedAll.forEach { song ->
                if (combined.size < limit) {
                    combined.putIfAbsent(song.id, withFallbackCover(song))
                }
            }
        }
        if (relaxFiltersIfEmpty && combined.size < limit) {
            feedbackClean.forEach { song ->
                if (combined.size < limit) {
                    combined.putIfAbsent(song.id, withFallbackCover(song))
                }
            }
        }
        if (relaxFiltersIfEmpty && combined.isEmpty() && rawPool.isNotEmpty()) {
            rawPool.take(limit).forEach { song ->
                combined.putIfAbsent(song.id, withFallbackCover(song))
            }
        }
        if (relaxFiltersIfEmpty && combined.isEmpty() && excludeIds.isNotEmpty()) {
            val recycled =
                CustomMediaCacheManager.getOfflineCachedSongs(
                    preferredVibe = currentVibeTag(cfg),
                    preferredArtists = configStore.getLocalTopArtists(15).toSet(),
                    excludeIds = emptySet(),
                    limit = limit,
                )
            recycled.forEach { song ->
                combined.putIfAbsent(song.id, withFallbackCover(song))
            }
        }
        return combined.values.take(limit)
    }

    fun buildInstantStarterDetailed(
        excludeIds: Set<String> = emptySet(),
        limit: Int = 12,
    ): InstantWaveStarter {
        val cfg = configStore.current
        val isOnline = PlaybackNetworkStateStore.current.connected

        if (!isOnline) {
            val savedWaveOffline =
                filterSongsByFeedback(
                    cfg.lastWaveTracks.mapNotNull { it.toStarterSongItem() },
                    respectSessionSkips = true,
                    respectPlayedCooldown = false,
                ).filter {
                    it.id.isNotBlank() &&
                        it.id !in excludeIds &&
                        (CustomMediaCacheManager.hasLocalFileFast(it.id) || CustomMediaCacheManager.hasLocalFile(it.id))
                }.distinctBy { it.id }

            val offlinePool =
                buildOfflineWaveSongs(
                    excludeIds = excludeIds + savedWaveOffline.mapTo(HashSet()) { it.id },
                    limit = limit,
                )
            val combinedOffline = (savedWaveOffline + offlinePool).distinctBy { it.id }
            if (combinedOffline.isNotEmpty()) {
                return InstantWaveStarter(
                    songs = combinedOffline.take(limit),
                    isFromSavedWave = false,
                )
            }
        }

        val savedWave =
            filterSongsByFeedback(
                cfg.lastWaveTracks.mapNotNull { it.toStarterSongItem() },
                respectSessionSkips = true,
                respectPlayedCooldown = false,
            ).filter { it.id.isNotBlank() && it.id !in excludeIds }
                .distinctBy { it.id }

        if (savedWave.isNotEmpty() && isOnline) {
            return InstantWaveStarter(
                songs = savedWave.take(limit),
                isFromSavedWave = true,
            )
        }

        val offlinePool = buildOfflineWaveSongs(excludeIds = excludeIds, limit = limit)
        if (offlinePool.isNotEmpty()) {
            return InstantWaveStarter(
                songs = offlinePool.take(limit),
                isFromSavedWave = false,
            )
        }

        val rawLikedSeed =
            (
                orderedLikedSongsByRecency().take(36) +
                    cfg.likedTracksBackup.take(36).mapNotNull { it.toStarterSongItem() }
            ).filter { it.id.isNotBlank() && it.id !in excludeIds }
                .distinctBy { it.id }
        val unplayedLikedPool =
            filterSongsByFeedback(
                rawLikedSeed,
                respectSessionSkips = true,
                respectPlayedCooldown = true,
            ).shuffled()
        val recentLikedPool =
            unplayedLikedPool.ifEmpty {
                filterSongsByFeedback(
                    rawLikedSeed,
                    respectSessionSkips = true,
                    respectPlayedCooldown = false,
                ).shuffled()
            }

        return InstantWaveStarter(
            songs = recentLikedPool.take(limit),
            isFromSavedWave = false,
        )
    }

    fun buildInstantStarterSongs(
        excludeIds: Set<String> = emptySet(),
        limit: Int = 12,
    ): List<SongItem> = buildInstantStarterDetailed(excludeIds = excludeIds, limit = limit).songs

    /**
     * Подбирает 1–2 мгновенных трека-затравки строго под НОВЫЕ фильтры волны
     * (кэш 4 ГБ + свежие каталоги/лайки), чтобы при смене направления волны музыка
     * стартовала сразу, пока Gemini строит основную пачку.
     */
    fun buildFilterMatchedStarter(
        excludeIds: Set<String> = emptySet(),
        limit: Int = 2,
    ): List<SongItem> {
        val cfg = configStore.current
        if (cfg.waveCharacter == WaveCharacter.DISCOVERY) return emptyList()
        val hasStrictOldEra = cfg.waveEra in setOf(WaveEra.RETRO, WaveEra.Y2000S, WaveEra.Y90S)
        if (hasStrictOldEra) return emptyList()

        val targetVibe = currentVibeTag(cfg)
        val pool = mutableListOf<SongItem>()
        val seenIds = HashSet<String>(excludeIds)

        fun tryAdd(
            candidates: List<SongItem>,
            respectCooldown: Boolean,
        ) {
            val clean =
                filterSongsByFeedback(
                    candidates,
                    respectSessionSkips = true,
                    respectPlayedCooldown = respectCooldown,
                )
            for (song in clean) {
                if (pool.size >= limit) return
                if (song.id.isBlank() || song.id in seenIds) continue
                val art = song.artists.joinToString(", ") { it.name }.trim()
                if (!WaveQualityValidator.matchesLanguageFilter(art, song.title, cfg.waveLanguage)) continue
                if (WaveQualityValidator.isSkitOrNonTrack(song.title, song.duration, minDurationSec = cfg.minWaveTrackDurationSec)) continue
                if (seenIds.add(song.id)) {
                    pool.add(withFallbackCover(song))
                }
            }
        }

        // 1. В режиме «Свежее» берём строго датированные новинки (<= 1 года) из Яндекса и Deezer, сбалансированно РУ/зарубежка
        if (cfg.waveEra == WaveEra.FRESH) {
            val snap = CustomCatalogProvider.homeSnapshot.value
            val allFreshVerified =
                (
                    snap.deezerNewReleases +
                        snap.yandexNewReleases +
                        snap.releaseRadar +
                        snap.yandexPremiereTracks +
                        snap.deezerChart +
                        snap.yandexChart
                ).filter { track ->
                    WaveQualityValidator.isRealCatalogTrack(track, minDurationSec = cfg.minWaveTrackDurationSec) &&
                        WaveQualityValidator.evaluateEra(
                            earliestDateMs = track.releaseDateMs,
                            earliestYear = track.releaseYear,
                            era = WaveEra.FRESH,
                            maxAgeDays = FRESH_MAX_AGE_DAYS,
                        ).verifiedMatch
                }
            if (cfg.waveLanguage == WaveLanguage.ANY && limit >= 2) {
                val ruSeed =
                    allFreshVerified
                        .filter { LocalCensorshipAdvisor.isRussianTrack(it.artist, it.title) }
                        .shuffled()
                        .map { it.toSongItem() }
                val foreignSeed =
                    allFreshVerified
                        .filterNot { LocalCensorshipAdvisor.isRussianTrack(it.artist, it.title) }
                        .shuffled()
                        .map { it.toSongItem() }
                val interleaved =
                    buildList {
                        val maxLen = maxOf(ruSeed.size, foreignSeed.size)
                        for (i in 0 until maxLen) {
                            if (i < ruSeed.size) add(ruSeed[i])
                            if (i < foreignSeed.size) add(foreignSeed[i])
                        }
                    }
                tryAdd(interleaved, respectCooldown = true)
            } else {
                tryAdd(allFreshVerified.shuffled().map { it.toSongItem() }, respectCooldown = true)
            }
            return pool
        }

        // 2. Если задано конкретное настроение — берём из кэша 4 ГБ треки с совпадающим vibeTag
        val cached =
            CustomMediaCacheManager.getOfflineCachedSongs(
                preferredVibe = targetVibe,
                preferredArtists = configStore.getLocalTopArtists(15).toSet(),
                excludeIds = excludeIds,
                limit = 20,
            )
        if (cfg.waveMood == WaveMood.ANY) {
            tryAdd(cached.shuffled(), respectCooldown = true)
            if (pool.size < limit) {
                val snap = CustomCatalogProvider.homeSnapshot.value
                val catalogSeed =
                    when (cfg.waveLanguage) {
                        WaveLanguage.RUSSIAN -> snap.yandexChart + snap.yandexDailyTracks
                        WaveLanguage.FOREIGN -> snap.deezerChart
                        else -> snap.yandexDailyTracks + snap.yandexChart + snap.deezerChart
                    }.filter { WaveQualityValidator.isRealCatalogTrack(it, minDurationSec = cfg.minWaveTrackDurationSec) }
                        .shuffled()
                        .map { it.toSongItem() }
                tryAdd(catalogSeed, respectCooldown = true)
            }
            if (pool.size < limit) {
                val likes =
                    (SongLikeState.likedSongs.take(40) + cfg.likedTracksBackup.take(40).mapNotNull { it.toStarterSongItem() })
                        .shuffled()
                tryAdd(likes, respectCooldown = true)
            }
        } else {
            // При выбранном настроении не подсовываем случайные треки из другой атмосферы — только если уже кэшировали под этот же вайб
            val exactVibeCached =
                CustomMediaCacheManager.getOfflineCachedSongs(
                    preferredVibe = targetVibe,
                    preferredArtists = emptySet(),
                    excludeIds = excludeIds,
                    limit = 8,
                )
            if (exactVibeCached.isNotEmpty() && cfg.waveEra == WaveEra.ANY) {
                tryAdd(exactVibeCached, respectCooldown = true)
            }
        }
        return pool
    }

    fun currentVibeTag(cfg: CustomAppConfig = configStore.current): String =
        listOfNotNull(
            cfg.waveMood.takeIf { it != WaveMood.ANY }?.name,
            cfg.waveLanguage.takeIf { it != WaveLanguage.ANY }?.name,
            cfg.waveEra.takeIf { it != WaveEra.ANY }?.name,
        ).joinToString("_").ifBlank { "DEFAULT" }

    fun isRecentlyDisliked(songId: String): Boolean {
        if (songId.isBlank()) return false
        val now = System.currentTimeMillis()
        val ts = recentDislikedSongIds[songId] ?: return false
        if (now - ts > DISLIKE_SKIP_DEDUP_WINDOW_MS) {
            recentDislikedSongIds.remove(songId)
            return false
        }
        return true
    }

    /** Записывает трек в постоянный 12ч антиповтор после >=4с реального прослушивания. */
    fun recordTrackHeard(song: SongItem) {
        val artist = song.artists.joinToString(", ") { it.name }.trim()
        if (song.title.isNotBlank()) {
            configStore.markTrackHeard(artist = artist, title = song.title)
        }
        sendYandexRotorFeedback(song.id, type = "trackStarted", oncePerSong = true)
    }

    fun recordSessionSkip(
        song: SongItem,
        isQuickSkip: Boolean = true,
        playedMs: Long = -1L,
    ) {
        val artist = song.artists.joinToString(", ") { it.name }.trim()
        val key = CustomConfigStore.buildCanonicalTrackKey(artist, song.title)
        val now = System.currentTimeMillis()
        if (song.title.isNotBlank()) {
            configStore.markTrackHeard(artist = artist, title = song.title)
        }
        if (key.isNotBlank()) {
            if (sessionSkippedUntilMs.size > 60) {
                val expired = sessionSkippedUntilMs.filterValues { it <= now }.keys
                expired.forEach {
                    sessionSkippedUntilMs.remove(it)
                    sessionSkippedLabels.remove(it)
                }
            }
            sessionSkippedUntilMs[key] = now + SESSION_SKIP_COOLDOWN_MS
            sessionSkippedLabels[key] = if (artist.isNotBlank()) "$artist — ${song.title}" else song.title
            if (sessionSkippedLabels.size > 20) {
                val firstKey = sessionSkippedLabels.keys.firstOrNull()
                if (firstKey != null) sessionSkippedLabels.remove(firstKey)
            }
        }
        // Не дублируем быстрый скип, если трек только что дизлайкнули (окно 15с)
        if (isQuickSkip && !isRecentlyDisliked(song.id)) {
            val playedSec = (playedMs.coerceAtLeast(1_000L)) / 1000.0
            sendYandexRotorFeedback(song.id, type = "skip", totalPlayedSeconds = playedSec)
            consecutiveQuickSkips += 1
            val skipLabel = if (artist.isNotBlank()) "$artist — ${song.title}" else song.title
            if (skipLabel.isNotBlank()) {
                synchronized(sessionLock) {
                    recentQuickSkipLabels.remove(skipLabel)
                    recentQuickSkipLabels.addFirst(skipLabel)
                    while (recentQuickSkipLabels.size > 6) {
                        recentQuickSkipLabels.removeLast()
                    }
                }
            }
            val reaction =
                if (playedMs in 0L..9_999L) {
                    TrackReactionType.QUICK_SKIP_INSTANT
                } else {
                    TrackReactionType.QUICK_SKIP_EARLY
                }
            configStore.recordArtistReaction(artist = artist, reaction = reaction)
            val cfgNow = configStore.current
            val reachedSoftNudgeThreshold =
                if (cfgNow.waveAutoPivotEnabled) {
                    consecutiveQuickSkips in SOFT_NUDGE_SKIP_THRESHOLD until AUTO_PIVOT_SKIP_THRESHOLD
                } else {
                    consecutiveQuickSkips >= SOFT_NUDGE_SKIP_THRESHOLD
                }
            val canSoftNudgeNow =
                reachedSoftNudgeThreshold &&
                    (now - lastSoftNudgeMs) >= SOFT_NUDGE_COOLDOWN_MS
            if (canSoftNudgeNow) {
                lastSoftNudgeMs = now
                if (!cfgNow.waveAutoPivotEnabled) {
                    consecutiveQuickSkips = 0
                }
                onRequestReactiveTailRefresh?.invoke(true)
            } else if (cfgNow.effectiveWaveSource == WaveSource.YANDEX && consecutiveQuickSkips == 2) {
                onRequestReactiveTailRefresh?.invoke(true)
            }
        }
    }

    /** Вызывается при дослушивании >75% трека или частичном (>28с) — градиентная оценка + сигнал сессии. */
    fun recordTrackCompletion(
        song: SongItem,
        completed: Boolean = true,
    ) {
        val artist = song.artists.joinToString(", ") { it.name }.trim()
        configStore.recordTrackPlayed(artist = artist, title = song.title, completed = completed)
        configStore.recordArtistReaction(
            artist = artist,
            reaction = if (completed) TrackReactionType.COMPLETED else TrackReactionType.PARTIAL_LISTEN,
        )
        if (completed) {
            sendYandexRotorFeedback(
                songId = song.id,
                type = "trackFinished",
                totalPlayedSeconds = (song.duration?.takeIf { it > 0L } ?: 180L).toDouble(),
            )
        } else {
            sendYandexRotorFeedback(songId = song.id, type = "skip", totalPlayedSeconds = 35.0)
        }
        // Даже частичное прослушивание (>28с) прерывает серию быстрых скипов
        consecutiveQuickSkips = 0
        if (completed) {
            val label = if (artist.isNotBlank()) "$artist — ${song.title}" else song.title
            if (label.isNotBlank()) {
                synchronized(sessionLock) {
                    sessionPositiveLabels.remove(label)
                    sessionPositiveLabels.addFirst(label)
                    while (sessionPositiveLabels.size > 8) {
                        sessionPositiveLabels.removeLast()
                    }
                }
            }
        }
    }

    /** Повтор трека или возврат «Назад» — сильный позитивный сигнал (+2.5). */
    fun recordReplayOrBack(song: SongItem) {
        val artist = song.artists.joinToString(", ") { it.name }.trim()
        if (artist.isNotBlank()) {
            configStore.recordArtistReaction(artist = artist, reaction = TrackReactionType.REPLAY_OR_BACK)
        }
        consecutiveQuickSkips = 0
        val label = if (artist.isNotBlank()) "$artist — ${song.title}" else song.title
        if (label.isNotBlank()) {
            synchronized(sessionLock) {
                sessionPositiveLabels.remove(label)
                sessionPositiveLabels.addFirst(label)
                while (sessionPositiveLabels.size > 8) {
                    sessionPositiveLabels.removeLast()
                }
            }
        }
    }

    fun shouldTriggerAutoPivot(): Boolean {
        if (!configStore.current.waveAutoPivotEnabled) return false
        if (consecutiveQuickSkips < AUTO_PIVOT_SKIP_THRESHOLD) return false
        val now = System.currentTimeMillis()
        return (now - lastAutoPivotMs) >= AUTO_PIVOT_COOLDOWN_MS
    }

    fun markAutoPivotTriggered(emitAutoEvent: Boolean = true) {
        consecutiveQuickSkips = 0
        lastAutoPivotMs = System.currentTimeMillis()
        synchronized(sessionLock) {
            recentQuickSkipLabels.clear()
        }
        if (emitAutoEvent) {
            MascotEventPhrases.emit(MascotEventType.AUTO_PIVOT_SKIPS)
        }
    }

    fun recordDislike(song: SongItem) {
        val now = System.currentTimeMillis()
        if (song.id.isNotBlank()) {
            recentDislikedSongIds[song.id] = now
            if (recentDislikedSongIds.size > 32) {
                recentDislikedSongIds.entries.removeIf { now - it.value > DISLIKE_SKIP_DEDUP_WINDOW_MS }
            }
        }
        val artist = song.artists.joinToString(", ") { it.name }.trim()
        configStore.dislikeTrack(artist = artist, title = song.title)
        configStore.recordArtistReaction(artist = artist, reaction = TrackReactionType.DISLIKE)
        sendYandexRotorFeedback(song.id, type = "dislike")
        recordSessionSkip(song, isQuickSkip = false)
        if (configStore.current.effectiveWaveSource == WaveSource.YANDEX) {
            onRequestReactiveTailRefresh?.invoke(false)
        }
    }

    fun recordBanArtist(song: SongItem) {
        val now = System.currentTimeMillis()
        if (song.id.isNotBlank()) {
            recentDislikedSongIds[song.id] = now
            if (recentDislikedSongIds.size > 32) {
                recentDislikedSongIds.entries.removeIf { now - it.value > DISLIKE_SKIP_DEDUP_WINDOW_MS }
            }
        }
        val artist = song.artists.joinToString(", ") { it.name }.trim()
        configStore.dislikeTrack(artist = artist, title = song.title)
        configStore.blockArtist(artist = artist)
        configStore.recordArtistReaction(artist = artist, reaction = TrackReactionType.DISLIKE)
        sendYandexRotorFeedback(song.id, type = "dislike")
        recordSessionSkip(song, isQuickSkip = false)
        if (configStore.current.effectiveWaveSource == WaveSource.YANDEX) {
            onRequestReactiveTailRefresh?.invoke(false)
        }
    }

    fun recordLike(song: SongItem) {
        val artist = song.artists.joinToString(", ") { it.name }.trim()
        val realThumb = song.thumbnail?.takeUnless { it == CustomMascotAssets.fallbackCoverUri }
        configStore.likeTrack(artist = artist, title = song.title, songId = song.id, thumbnail = realThumb)
        configStore.recordArtistReaction(artist = artist, reaction = TrackReactionType.LIKE)
        sendYandexRotorFeedback(song.id, type = "like")
        consecutiveQuickSkips = 0
        val key = CustomConfigStore.buildTrackKey(artist, song.title)
        sessionSkippedUntilMs.remove(key)
        sessionSkippedLabels.remove(key)
        val label = if (artist.isNotBlank()) "$artist — ${song.title}" else song.title
        if (label.isNotBlank()) {
            synchronized(sessionLock) {
                sessionPositiveLabels.remove(label)
                sessionPositiveLabels.addFirst(label)
                while (sessionPositiveLabels.size > 8) {
                    sessionPositiveLabels.removeLast()
                }
            }
        }

        // Опциональная синхронизация лайка во внешний сервис (с дедупликацией 15с)
        val cfg = configStore.current
        if (cfg.likeSyncMode != LikeSyncMode.OFF) {
            val dedupKey = CustomConfigStore.buildCanonicalTrackKey(artist, song.title).ifBlank { song.id }
            val now = System.currentTimeMillis()
            val prevSync = recentlySyncedLikeKeys[dedupKey]
            if (prevSync == null || now - prevSync > DISLIKE_SKIP_DEDUP_WINDOW_MS) {
                if (recentlySyncedLikeKeys.size > 64) {
                    recentlySyncedLikeKeys.entries.removeIf { now - it.value > DISLIKE_SKIP_DEDUP_WINDOW_MS * 2 }
                }
                recentlySyncedLikeKeys[dedupKey] = now
                feedbackScope.launch {
                    syncLikeToExternalService(song = song, artist = artist, cfg = cfg)
                }
            }
        }
    }

    private suspend fun syncLikeToExternalService(
        song: SongItem,
        artist: String,
        cfg: CustomAppConfig,
    ) {
        if (!PlaybackNetworkStateStore.current.connected) return
        val binding = TrackBindingCache.get(song.id, artist, song.title)
        val isCensoredOnYandex =
            cfg.preferVkForExplicit &&
                (
                    configStore.getCachedCensorship(artist, song.title) == true ||
                        configStore.isArtistLearnedCensored(artist) ||
                        LocalCensorshipAdvisor.isLikelyCensoredOnYandex(artist, song.title)
                )
        val ytIdRegex = Regex("^[A-Za-z0-9_-]{11}$")

        val preferredActualClient =
            ResolverDiagnostics.clientNameFor(song.id)
                ?: when {
                    song.id.startsWith("ym_") -> "yandex"
                    song.id.startsWith("vk_") -> "vk"
                    ytIdRegex.matches(song.id) -> "ytm"
                    else -> binding?.source?.takeIf { it == "yandex" || it == "vk" || it == "ytm" }
                }

        val targetOrder: List<String> =
            when (cfg.likeSyncMode) {
                LikeSyncMode.OFF -> emptyList()
                LikeSyncMode.YANDEX -> listOf("yandex")
                LikeSyncMode.VK -> listOf("vk")
                LikeSyncMode.YOUTUBE -> listOf("ytm")
                LikeSyncMode.AUTO_CASCADE -> {
                    buildList {
                        if (preferredActualClient != null) add(preferredActualClient)
                        listOf("yandex", "vk", "ytm").forEach { p ->
                            if (p !in this) add(p)
                        }
                    }
                }
            }

        for (provider in targetOrder) {
            when (provider) {
                "yandex" -> {
                    if (cfg.yandexToken.isBlank()) continue
                    if (cfg.likeSyncMode == LikeSyncMode.AUTO_CASCADE && isCensoredOnYandex) continue
                    val knownYmId =
                        song.id.takeIf { it.startsWith("ym_") && !it.startsWith("ym_alb_") }?.removePrefix("ym_")
                            ?: binding?.yandexId
                    val res = yandexProvider.likeTrackInYandex(artist = artist, title = song.title, knownYandexId = knownYmId)
                    if (res.isSuccess) {
                        val ymId = res.getOrNull()
                        if (!ymId.isNullOrBlank()) {
                            TrackBindingCache.put(song.id, artist, song.title) { prev ->
                                prev.copy(yandexId = ymId)
                            }
                        }
                        ResolverDiagnostics.recordLikeSync(
                            artist = artist,
                            title = song.title,
                            badge = "♥ Я.Музыка",
                            detail = "синк лайка (${cfg.likeSyncMode.label})",
                        )
                        return
                    }
                }

                "vk" -> {
                    if (cfg.vkToken.isBlank()) continue
                    val knownVkKey =
                        song.id.takeIf { it.startsWith("vk_") }?.removePrefix("vk_")
                            ?: binding?.vkAudioKey
                    val res = vkProvider.addAudioToVk(artist = artist, title = song.title, knownVkAudioKey = knownVkKey)
                    if (res.isSuccess) {
                        val vkKey = res.getOrNull()
                        if (!vkKey.isNullOrBlank()) {
                            TrackBindingCache.put(song.id, artist, song.title) { prev ->
                                prev.copy(vkAudioKey = vkKey)
                            }
                        }
                        ResolverDiagnostics.recordLikeSync(
                            artist = artist,
                            title = song.title,
                            badge = "♥ VK",
                            detail = "синк лайка (${cfg.likeSyncMode.label})",
                        )
                        return
                    }
                }

                "ytm" -> {
                    if (Settings.shared.innerTubeCookie.isBlank()) continue
                    val repo = GlobalYouTubeRepository.instance
                    val ytId =
                        song.id.takeIf { ytIdRegex.matches(it) }
                            ?: binding?.youtubeId?.takeIf { ytIdRegex.matches(it) }
                            ?: runCatching {
                                val q = "$artist ${song.title}".trim()
                                if (q.isBlank()) {
                                    null
                                } else {
                                    repo
                                        .searchFiltered(
                                            query = q,
                                            filter = SearchFilter.SONG,
                                            allowOfflineFallback = false,
                                        ).items
                                        .filterIsInstance<SongItem>()
                                        .firstOrNull { ytIdRegex.matches(it.id) }
                                        ?.id
                                }
                            }.getOrNull()
                    if (!ytId.isNullOrBlank()) {
                        val ok = runCatching { repo.likeVideo(ytId) }.getOrDefault(false)
                        if (ok) {
                            TrackBindingCache.put(song.id, artist, song.title) { prev ->
                                prev.copy(youtubeId = ytId)
                            }
                            ResolverDiagnostics.recordLikeSync(
                                artist = artist,
                                title = song.title,
                                badge = "♥ YTM",
                                detail = "синк лайка (${cfg.likeSyncMode.label})",
                            )
                            return
                        }
                    }
                }
            }
        }
    }

    private fun isSessionSkipped(
        artist: String,
        title: String,
    ): Boolean {
        val key = CustomConfigStore.buildCanonicalTrackKey(artist, title)
        val until = sessionSkippedUntilMs[key] ?: return false
        if (System.currentTimeMillis() > until) {
            sessionSkippedUntilMs.remove(key)
            sessionSkippedLabels.remove(key)
            return false
        }
        return true
    }

    /**
     * Быстрая адаптивная генерация волны:
     * - Запускает плеер через `onEarlyBatchReady` сразу после готовности первых 3–4 треков;
     * - Эпоха «Свежее» — до 1 года с кросс-проверкой дат в Яндексе и Deezer + живой пул каталога;
     * - Эпоха «Современное» — до 5 лет с проверкой и отсевом старых хитов;
     * - Эпоха «Любая» — 50/50 (РУ/зарубежка), из которых 25% РУ + 25% зарубежка не старше 2 лет.
     */
    suspend fun generateWaveSongs(
        seedSong: SongItem? = null,
        count: Int = DEFAULT_WAVE_BATCH_SIZE,
        backgroundLabel: Boolean = false,
        pivotVibe: Boolean = false,
        isManualPivot: Boolean = false,
        softNudge: Boolean = false,
        excludeIds: Set<String> = emptySet(),
        excludeTrackKeys: Set<String> = emptySet(),
        recentQueueLabels: List<String> = emptyList(),
        onEarlyBatchReady: ((List<SongItem>) -> Unit)? = null,
    ): Result<List<SongItem>> =
        waveMutex.withLock {
            var keepErrorStatus = false
            val showUiProgress = !backgroundLabel || pivotVibe
            _isWaveRequestInFlight.value = true
            if (showUiProgress) {
                val activeSource = configStore.current.effectiveWaveSource
                _isGeneratingWave.value = true
                _statusText.value =
                    when {
                        pivotVibe -> "Меняю настрой волны…"
                        seedSong != null -> "Собираю волну от «${seedSong.title}»…"
                        activeSource == WaveSource.YANDEX -> "Загружаю «Мою волну» Яндекса…"
                        activeSource == WaveSource.VK -> "Загружаю рекомендации VK…"
                        activeSource == WaveSource.YOUTUBE -> "Загружаю радио YouTube Music…"
                        else -> "Подбираю волну…"
                    }
            }
            try {
                val cfg = configStore.current
                val targetCount = count.coerceIn(MIN_WAVE_BATCH_SIZE, MAX_WAVE_BATCH_SIZE)
                if (!PlaybackNetworkStateStore.current.connected) {
                    val offlineSongs =
                        orderSongsForDjAutoMixIfNeeded(
                            songs = buildOfflineWaveSongs(excludeIds = excludeIds, limit = targetCount),
                            cfg = cfg,
                            anchorSong = seedSong,
                        )
                    if (offlineSongs.isNotEmpty()) {
                        if (!backgroundLabel) {
                            MascotEventPhrases.emit(MascotEventType.OFFLINE_WAVE_FALLBACK)
                        }
                        return@withLock Result.success(offlineSongs)
                    }
                    val err = IllegalStateException("Нет интернета и локальный кэш волны пуст")
                    if (!backgroundLabel) {
                        _statusText.value = err.message
                        keepErrorStatus = true
                    }
                    return@withLock Result.failure(err)
                }

                val knownRuArtists = collectKnownRussianArtists(cfg)
                val vibeCluster =
                    if (seedSong == null) {
                        selectOrReuseSessionVibeCluster(
                            cfg = cfg,
                            pivotVibe = pivotVibe,
                            knownRuArtists = knownRuArtists,
                        )
                    } else {
                        null
                    }
                val avoidClusterFamilies =
                    if (pivotVibe) {
                        synchronized(vibeLock) {
                            triedClusterFamilies
                                .filter { it != vibeCluster?.genreFamily }
                                .distinct()
                                .takeLast(4)
                        }
                    } else {
                        emptyList()
                    }

                // Если выбран внешний источник волны (Яндекс / VK / YouTube) или Gemini недоступен без VPN —
                // берём рекомендации напрямую (с автофолбэком на Яндекс/VK при отвале зарубежной сети).
                val activeWaveSource =
                    if (cfg.effectiveWaveSource == WaveSource.GEMINI &&
                        CustomHttp.isForeignNetworkDegraded() &&
                        (cfg.yandexToken.isNotBlank() || cfg.vkToken.isNotBlank())
                    ) {
                        if (cfg.yandexToken.isNotBlank()) WaveSource.YANDEX else WaveSource.VK
                    } else {
                        cfg.effectiveWaveSource
                    }
                if (seedSong == null && activeWaveSource != WaveSource.GEMINI) {
                    val effectiveCfg =
                        if (activeWaveSource != cfg.waveSource) cfg.copy(waveSource = activeWaveSource) else cfg
                    var externalResult =
                        generateExternalSourceWaveSongs(
                            cfg = effectiveCfg,
                            targetCount = targetCount,
                            pivotVibe = pivotVibe,
                            softNudge = softNudge,
                            vibeCluster = vibeCluster,
                            excludeIds = excludeIds,
                            excludeTrackKeys = excludeTrackKeys,
                            showUiProgress = showUiProgress,
                            onEarlyBatchReady = onEarlyBatchReady,
                        )
                    // Автопереход на Яндекс/VK, если YouTube отвалился (например, пропал VPN)
                    if (externalResult.getOrNull().isNullOrEmpty() && activeWaveSource == WaveSource.YOUTUBE) {
                        val ruFallbackSource = if (cfg.yandexToken.isNotBlank()) WaveSource.YANDEX else if (cfg.vkToken.isNotBlank()) WaveSource.VK else WaveSource.YANDEX
                        val ruResult =
                            generateExternalSourceWaveSongs(
                                cfg = cfg.copy(waveSource = ruFallbackSource),
                                targetCount = targetCount,
                                pivotVibe = pivotVibe,
                                softNudge = softNudge,
                                vibeCluster = vibeCluster,
                                excludeIds = excludeIds,
                                excludeTrackKeys = excludeTrackKeys,
                                showUiProgress = showUiProgress,
                                onEarlyBatchReady = onEarlyBatchReady,
                            )
                        if (!ruResult.getOrNull().isNullOrEmpty()) {
                            externalResult = ruResult
                            if (!backgroundLabel) {
                                _statusText.value = "Нет связи с YouTube — переключил на ${ruFallbackSource.shortLabel}"
                            }
                        }
                    }
                    val externalSongs =
                        orderSongsForDjAutoMixIfNeeded(
                            songs = externalResult.getOrNull().orEmpty(),
                            cfg = cfg,
                            anchorSong = seedSong,
                        )
                    if (externalSongs.isNotEmpty()) {
                        if (pivotVibe) {
                            markAutoPivotTriggered(emitAutoEvent = !isManualPivot)
                        } else if (softNudge) {
                            lastSoftNudgeMs = System.currentTimeMillis()
                            MascotEventPhrases.emit(MascotEventType.SOFT_NUDGE_SKIPS)
                        }
                        val savedWave =
                            externalSongs.map { song ->
                                LikedTrackBackup(
                                    id = song.id,
                                    artist = song.artists.joinToString(", ") { it.name }.trim(),
                                    title = song.title,
                                    thumbnail = song.thumbnail?.takeUnless { it == CustomMascotAssets.fallbackCoverUri },
                                )
                            }
                        configStore.saveLastWaveTracks(savedWave)
                        if (PlaybackNetworkStateStore.current.connected) {
                            CustomMediaCacheManager.preloadUpcomingTracks(
                                songs = externalSongs,
                                vibeTag = currentVibeTag(cfg),
                            )
                        }
                        return@withLock Result.success(externalSongs)
                    } else {
                        val err =
                            externalResult.exceptionOrNull()
                                ?: IllegalStateException("Источник «${activeWaveSource.label}» не вернул треки")
                        val isAuthOrConfigError =
                            err is IllegalStateException &&
                                (
                                    err.message?.contains("Войди") == true ||
                                        err.message?.contains("Сессия") == true ||
                                        err.message?.contains("лайк") == true
                                )
                        val isGuestNoAccounts =
                            cfg.yandexToken.isBlank() &&
                                cfg.vkToken.isBlank() &&
                                cfg.geminiApiKey.isBlank()
                        if (PlaybackNetworkStateStore.current.connected && (isGuestNoAccounts || !isAuthOrConfigError)) {
                            val guestSongs =
                                withTimeoutOrNull(8_000L) {
                                    generateGuestWaveFallbackSongs(
                                        cfg = cfg,
                                        excludeIds = excludeIds,
                                        excludeTrackKeys = excludeTrackKeys,
                                        limit = targetCount,
                                    )
                                }.orEmpty()
                            if (guestSongs.isNotEmpty()) {
                                val orderedGuest =
                                    orderSongsForDjAutoMixIfNeeded(
                                        songs = guestSongs,
                                        cfg = cfg,
                                        anchorSong = seedSong,
                                    )
                                if (!backgroundLabel && isGuestNoAccounts) {
                                    _statusText.value = "Гостевая волна без входа"
                                }
                                return@withLock Result.success(orderedGuest)
                            }
                        }
                        if (!isAuthOrConfigError) {
                            val offlineSongs =
                                orderSongsForDjAutoMixIfNeeded(
                                    songs = buildOfflineWaveSongs(excludeIds = excludeIds, limit = targetCount),
                                    cfg = cfg,
                                    anchorSong = seedSong,
                                )
                            if (offlineSongs.isNotEmpty()) {
                                if (!backgroundLabel) {
                                    MascotEventPhrases.emit(MascotEventType.OFFLINE_WAVE_FALLBACK)
                                }
                                return@withLock Result.success(offlineSongs)
                            }
                        }
                        if (!backgroundLabel) {
                            _statusText.value = err.message
                            keepErrorStatus = true
                        }
                        return@withLock Result.failure(err)
                    }
                }

                val profile = collectStructuredTasteProfile(cfg, knownRuArtists = knownRuArtists)
                val effectiveEra = if (seedSong == null) cfg.waveEra else WaveEra.ANY
                val wantsStrictFresh = effectiveEra == WaveEra.FRESH
                val wantsStrictModern = effectiveEra == WaveEra.MODERN
                val wantsFreshQuota = effectiveEra == WaveEra.ANY
                val includeFreshTag = wantsStrictFresh || wantsFreshQuota
                val balanceLanguages = seedSong == null && cfg.waveLanguage == WaveLanguage.ANY

                val maxAgeDaysForFresh =
                    when (effectiveEra) {
                        WaveEra.FRESH -> FRESH_MAX_AGE_DAYS
                        WaveEra.MODERN -> MODERN_MAX_AGE_DAYS
                        else -> ANY_FRESH_QUOTA_MAX_AGE_DAYS
                    }

                // Берём запас на строгий отсев старья, дизлайков и кулдауна (чётный при 50/50)
                val rawRequestCount =
                    when (effectiveEra) {
                        WaveEra.FRESH -> (targetCount + 10).coerceAtMost(30)
                        WaveEra.MODERN -> (targetCount + 8).coerceAtMost(28)
                        WaveEra.ANY -> (targetCount + 8).coerceAtMost(28)
                        else -> (targetCount + 6).coerceAtMost(26)
                    }
                val requestCount =
                    if (balanceLanguages && rawRequestCount % 2 != 0) rawRequestCount + 1 else rawRequestCount

                // В режиме «Свежее» сначала за <=2.4с берём сбалансированный живой пул свежих релизов (Яндекс, Deezer, VK, YTM),
                // чтобы подсказать их Gemini (обходя срез знаний модели) и иметь проверенный 50/50 запас.
                val preloadedFreshPool: LiveFreshPoolResult? =
                    if (wantsStrictFresh) {
                        collectRealFreshPool(
                            cfg = cfg,
                            seedSong = seedSong,
                            maxAgeDays = FRESH_MAX_AGE_DAYS,
                            maxCount = 24,
                            timeoutMs = 2_400L,
                        )
                    } else {
                        null
                    }

                val prompt =
                    buildWavePrompt(
                        cfg = cfg,
                        seedSong = seedSong,
                        profile = profile,
                        vibeCluster = vibeCluster,
                        avoidClusterFamilies = avoidClusterFamilies,
                        pivotVibe = pivotVibe,
                        isManualPivot = isManualPivot,
                        softNudge = softNudge,
                        requestCount = requestCount,
                        liveFreshHints = preloadedFreshPool?.suggestions.orEmpty().take(18),
                        recentQueueLabels = recentQueueLabels,
                    )

                val (geminiResult, liveFreshResult) =
                    coroutineScope {
                        val geminiTimeoutMs =
                            if (CustomMediaCacheManager.isNetworkUnstable()) 5_500L else 14_000L
                        val geminiTask =
                            async {
                                if (cfg.geminiApiKey.isNotBlank()) {
                                    withTimeoutOrNull(geminiTimeoutMs) {
                                        geminiClient.generateTrackList(
                                            prompt = prompt,
                                            count = requestCount,
                                            includeFreshTag = includeFreshTag,
                                        )
                                    } ?: run {
                                        CustomMediaCacheManager.recordNetworkFailure()
                                        Result.failure(IllegalStateException("Слабый интернет — переключаюсь на кэш"))
                                    }
                                } else {
                                    Result.failure(IllegalStateException("Gemini API ключ не указан"))
                                }
                            }
                        val freshPoolTask =
                            async(Dispatchers.IO) {
                                preloadedFreshPool
                                    ?: collectRealFreshPool(
                                        cfg = cfg,
                                        seedSong = seedSong,
                                        maxAgeDays = maxAgeDaysForFresh,
                                        maxCount = if (wantsFreshQuota) 8 else 6,
                                        timeoutMs = 2_000L,
                                    )
                            }
                        geminiTask.await() to freshPoolTask.await()
                    }

                val knownReleaseDates = liveFreshResult.releaseDatesByKey
                // Когда сессия зафиксирована на жанровом кластере, не подмешиваем вслепую случайные новинки других жанров:
                // в режиме FRESH или для артистов этого же кластера/соседей — можно, иначе Gemini сам отбирает подходящее из liveFreshHints.
                val clusterArtistKeys =
                    vibeCluster?.let { c ->
                        (c.anchorArtists + c.similarArtists)
                            .mapTo(HashSet()) { CustomConfigStore.buildArtistKey(it) }
                            .filterTo(HashSet()) { it.isNotBlank() }
                    }.orEmpty()
                val directMixFreshPool =
                    if (cfg.waveMood == WaveMood.ANY && cfg.waveCharacter != WaveCharacter.DISCOVERY) {
                        val rawPool = liveFreshResult.suggestions
                        val aligned =
                            if (clusterArtistKeys.isNotEmpty() && !wantsStrictFresh) {
                                rawPool.filter { sug ->
                                    CustomConfigStore.splitArtistNames(sug.artist).any { single ->
                                        CustomConfigStore.buildArtistKey(single) in clusterArtistKeys
                                    }
                                }
                            } else {
                                rawPool
                            }
                        aligned.take(if (wantsStrictFresh) 10 else 4)
                    } else {
                        emptyList()
                    }

                var earlyEmittedSongs: List<SongItem> = emptyList()

                val resolvedOnline: List<SongItem> =
                    geminiResult.fold(
                        onSuccess = { rawSuggestions ->
                            val mergedSuggestions =
                                mergeSuggestionsWithFreshPool(
                                    geminiList = rawSuggestions,
                                    realFreshPool = directMixFreshPool,
                                    forceAllFresh = wantsStrictFresh,
                                )
                            val feedbackClean =
                                filterSuggestionsByFeedback(mergedSuggestions, respectPlayedCooldown = true)
                                    .filter { sug ->
                                        val k = CustomConfigStore.buildCanonicalTrackKey(sug.artist, sug.title)
                                        k.isBlank() || k !in excludeTrackKeys
                                    }
                            val filtered =
                                if (balanceLanguages) {
                                    interleaveSuggestionsByLanguage(feedbackClean)
                                } else {
                                    feedbackClean
                                }

                            if (onEarlyBatchReady != null && filtered.size >= EARLY_BATCH_TRIGGER_MIN) {
                                val (starterBatch, rawTailBatch) = splitStarterAndTailSuggestions(filtered, cfg)
                                val tailBatch =
                                    if (balanceLanguages) {
                                        interleaveSuggestionsByLanguage(rawTailBatch)
                                    } else {
                                        rawTailBatch
                                    }
                                val starterResolved =
                                    resolveWaveCandidates(
                                        suggestions = starterBatch,
                                        maxResults = EARLY_STARTER_COUNT + 2,
                                        strictEra = effectiveEra,
                                        maxAgeDays = maxAgeDaysForFresh,
                                        knownReleaseDates = knownReleaseDates,
                                        balanceLanguages = balanceLanguages,
                                    ).filter { cand ->
                                        val art = cand.song.artists.joinToString(", ") { it.name }.trim()
                                        val k = CustomConfigStore.buildCanonicalTrackKey(art, cand.song.title)
                                        cand.song.id !in excludeIds && (k.isBlank() || k !in excludeTrackKeys)
                                    }.filter { isCandidateFeedbackClean(it.song, respectPlayedCooldown = true) }

                                val rawEarlyPicked =
                                    selectEarlyStarterSongs(
                                        candidates = starterResolved,
                                        cfg = cfg,
                                        strictEra = effectiveEra,
                                        limit = EARLY_STARTER_COUNT,
                                        enforceStrictLanguageBalance = balanceLanguages,
                                    ).map(::withFallbackCover)
                                val earlyPicked =
                                    if (cfg.autoMixEnabled && rawEarlyPicked.size >= 3) {
                                        orderSongsForDjAutoMixIfNeeded(rawEarlyPicked, cfg)
                                    } else {
                                        rawEarlyPicked
                                    }

                                if (earlyPicked.size >= 2) {
                                    earlyEmittedSongs = earlyPicked
                                    isEarlyBatchPending = true
                                    if (showUiProgress) {
                                        _statusText.value = null
                                        _isGeneratingWave.value = false
                                    }
                                    onEarlyBatchReady(earlyPicked)
                                }

                                val earlyIds = earlyEmittedSongs.mapTo(HashSet()) { it.id }
                                val earlyKeys =
                                    earlyEmittedSongs.mapTo(HashSet(excludeTrackKeys)) { s ->
                                        val art = s.artists.joinToString(", ") { it.name }.trim()
                                        CustomConfigStore.buildCanonicalTrackKey(art, s.title)
                                    }
                                val earlyRuCount =
                                    earlyEmittedSongs.count { s ->
                                        val art = s.artists.joinToString(", ") { it.name }.trim()
                                        LocalCensorshipAdvisor.isRussianTrack(art, s.title)
                                    }
                                val earlyForeignCount = earlyEmittedSongs.size - earlyRuCount

                                val tailResolved =
                                    if (tailBatch.isNotEmpty()) {
                                        resolveWaveCandidates(
                                            suggestions = tailBatch,
                                            maxResults = (targetCount - earlyEmittedSongs.size + 4).coerceAtLeast(6),
                                            strictEra = effectiveEra,
                                            maxAgeDays = maxAgeDaysForFresh,
                                            knownReleaseDates = knownReleaseDates,
                                            balanceLanguages = balanceLanguages,
                                        ).filter { it.song.id !in excludeIds && it.song.id !in earlyIds }
                                            .filter { cand ->
                                                val art = cand.song.artists.joinToString(", ") { it.name }.trim()
                                                val k = CustomConfigStore.buildCanonicalTrackKey(art, cand.song.title)
                                                (k.isBlank() || k !in earlyKeys) &&
                                                    isCandidateFeedbackClean(cand.song, respectPlayedCooldown = true)
                                            }
                                    } else {
                                        emptyList()
                                    }

                                val remainingStarter =
                                    starterResolved.filter { it.song.id !in earlyIds }
                                val allTailCandidates = (remainingStarter + tailResolved).distinctBy { it.song.id }
                                val diversifiedTail =
                                    diversifyWaveCandidates(
                                        candidates = allTailCandidates,
                                        cfg = cfg,
                                        strictEra = effectiveEra,
                                        previousArtistKey = earlyEmittedSongs.lastOrNull()?.primaryArtistKey(),
                                        enforceStrictLanguageBalance = balanceLanguages,
                                        initialRuCount = earlyRuCount,
                                        initialForeignCount = earlyForeignCount,
                                        targetTotalCount = targetCount,
                                    ).map(::withFallbackCover)

                                (earlyEmittedSongs + diversifiedTail)
                                    .distinctBy { it.id }
                                    .take(targetCount)
                            } else {
                                val resolved =
                                    resolveWaveCandidates(
                                        suggestions = filtered,
                                        maxResults = targetCount + 2,
                                        strictEra = effectiveEra,
                                        maxAgeDays = maxAgeDaysForFresh,
                                        knownReleaseDates = knownReleaseDates,
                                        balanceLanguages = balanceLanguages,
                                    ).filter { cand ->
                                        val art = cand.song.artists.joinToString(", ") { it.name }.trim()
                                        val k = CustomConfigStore.buildCanonicalTrackKey(art, cand.song.title)
                                        cand.song.id !in excludeIds && (k.isBlank() || k !in excludeTrackKeys)
                                    }.filter { isCandidateFeedbackClean(it.song, respectPlayedCooldown = true) }

                                diversifyWaveCandidates(
                                    candidates = resolved,
                                    cfg = cfg,
                                    strictEra = effectiveEra,
                                    enforceStrictLanguageBalance = balanceLanguages,
                                    targetTotalCount = targetCount,
                                ).map(::withFallbackCover)
                                    .take(targetCount)
                            }
                        },
                        onFailure = { err ->
                            Log.w(TAG, "Gemini wave generation failed (${err.message}), trying fallback")
                            // Если Gemini упал (429/сеть), но в «Свежем» уже есть живой пул каталога — пробуем его
                            if (wantsStrictFresh && liveFreshResult.suggestions.isNotEmpty()) {
                                val freshFallback =
                                    resolveWaveCandidates(
                                        suggestions = filterSuggestionsByFeedback(liveFreshResult.suggestions, respectPlayedCooldown = true),
                                        maxResults = targetCount,
                                        strictEra = WaveEra.FRESH,
                                        maxAgeDays = FRESH_MAX_AGE_DAYS,
                                        knownReleaseDates = knownReleaseDates,
                                        balanceLanguages = balanceLanguages,
                                    ).filter { cand ->
                                        val art = cand.song.artists.joinToString(", ") { it.name }.trim()
                                        val k = CustomConfigStore.buildCanonicalTrackKey(art, cand.song.title)
                                        cand.song.id !in excludeIds && (k.isBlank() || k !in excludeTrackKeys)
                                    }.filter { isCandidateFeedbackClean(it.song, respectPlayedCooldown = true) }
                                diversifyWaveCandidates(
                                    candidates = freshFallback,
                                    cfg = cfg,
                                    strictEra = WaveEra.FRESH,
                                    enforceStrictLanguageBalance = balanceLanguages,
                                ).map(::withFallbackCover)
                                    .take(targetCount)
                            } else {
                                emptyList()
                            }
                        },
                    )

                var usedOfflineFallback = false
                val finalSongs =
                    when {
                        resolvedOnline.isNotEmpty() -> resolvedOnline
                        else -> {
                            // Если Gemini отвалился (например, пропал VPN) — сразу подхватываем Яндекс/VK волну, чтобы музыка не замолчала
                            val ruWaveFallback =
                                if (seedSong == null && PlaybackNetworkStateStore.current.connected) {
                                    val fallbackSrc =
                                        if (cfg.yandexToken.isNotBlank()) WaveSource.YANDEX
                                        else if (cfg.vkToken.isNotBlank()) WaveSource.VK
                                        else WaveSource.YANDEX
                                    withTimeoutOrNull(7_000L) {
                                        generateExternalSourceWaveSongs(
                                            cfg = cfg.copy(waveSource = fallbackSrc),
                                            targetCount = targetCount,
                                            pivotVibe = pivotVibe,
                                            softNudge = softNudge,
                                            vibeCluster = vibeCluster,
                                            excludeIds = excludeIds,
                                            excludeTrackKeys = excludeTrackKeys,
                                            showUiProgress = false,
                                            onEarlyBatchReady = null,
                                        ).getOrNull()
                                    }.orEmpty()
                                } else {
                                    emptyList()
                                }
                            if (ruWaveFallback.isNotEmpty()) {
                                if (!backgroundLabel) {
                                    _statusText.value = "Gemini недоступен — подхватил волну Яндекса/VK"
                                }
                                ruWaveFallback
                            } else {
                            val canTryGraphFallback =
                                PlaybackNetworkStateStore.current.connected &&
                                    !CustomMediaCacheManager.isNetworkUnstable()
                            val graphFallbackSongs =
                                if (canTryGraphFallback) {
                                    withTimeoutOrNull(6_000L) {
                                        generateGraphFallbackSongs(
                                            cfg = cfg,
                                            seedSong = seedSong,
                                            profile = profile,
                                            excludeIds = excludeIds,
                                            excludeTrackKeys = excludeTrackKeys,
                                            limit = targetCount,
                                        )
                                    }.orEmpty()
                                } else {
                                    emptyList()
                                }
                            if (graphFallbackSongs.isNotEmpty()) {
                                graphFallbackSongs
                            } else {
                                val guestFallbackSongs =
                                    if (canTryGraphFallback) {
                                        withTimeoutOrNull(8_000L) {
                                            generateGuestWaveFallbackSongs(
                                                cfg = cfg,
                                                excludeIds = excludeIds,
                                                excludeTrackKeys = excludeTrackKeys,
                                                limit = targetCount,
                                            )
                                        }.orEmpty()
                                    } else {
                                        emptyList()
                                    }
                                if (guestFallbackSongs.isNotEmpty()) {
                                    guestFallbackSongs
                                } else {
                                    val offlineSongs = buildOfflineWaveSongs(excludeIds = excludeIds, limit = targetCount)
                                    if (offlineSongs.isNotEmpty()) {
                                        usedOfflineFallback = true
                                        MascotEventPhrases.emit(MascotEventType.OFFLINE_WAVE_FALLBACK)
                                    }
                                    offlineSongs
                                }
                            }
                            }
                        }
                    }

                if (finalSongs.isEmpty()) {
                    val err = geminiResult.exceptionOrNull() ?: IllegalStateException("Не удалось подобрать треки")
                    if (!backgroundLabel) {
                        _statusText.value = err.message ?: "Ошибка генерации волны"
                        keepErrorStatus = true
                    }
                    return@withLock Result.failure(err)
                }

                val orderedFinalSongs =
                    orderSongsForDjAutoMixIfNeeded(
                        songs = finalSongs,
                        cfg = cfg,
                        anchorSong = seedSong,
                    )

                if (pivotVibe) {
                    markAutoPivotTriggered(emitAutoEvent = !isManualPivot)
                } else if (softNudge) {
                    lastSoftNudgeMs = System.currentTimeMillis()
                    MascotEventPhrases.emit(MascotEventType.SOFT_NUDGE_SKIPS)
                }

                if (seedSong == null && !usedOfflineFallback) {
                    val savedWave =
                        orderedFinalSongs.map { song ->
                            LikedTrackBackup(
                                id = song.id,
                                artist = song.artists.joinToString(", ") { it.name }.trim(),
                                title = song.title,
                                thumbnail = song.thumbnail?.takeUnless { it == CustomMascotAssets.fallbackCoverUri },
                            )
                        }
                    configStore.saveLastWaveTracks(savedWave)
                }

                if (!usedOfflineFallback && PlaybackNetworkStateStore.current.connected) {
                    CustomMediaCacheManager.preloadUpcomingTracks(
                        songs = orderedFinalSongs,
                        vibeTag = currentVibeTag(cfg),
                    )
                }

                Result.success(orderedFinalSongs)
            } finally {
                if (showUiProgress && !keepErrorStatus) {
                    _statusText.value = null
                }
                isEarlyBatchPending = false
                _isWaveRequestInFlight.value = false
                if (showUiProgress) {
                    _isGeneratingWave.value = false
                }
            }
        }

    /**
     * «Прогреть волну в дорогу»: генерирует 25–30 треков под текущие фильтры
     * и последовательно скачивает их в 4 ГБ FIFO-кэш с прогрессом и поддержкой отмены.
     */
    suspend fun warmWaveForRoad(
        targetCount: Int = 28,
        onProgress: (WaveWarmupProgress) -> Unit,
    ): Result<Int> {
        val safeTarget = targetCount.coerceIn(15, 30)
        val cfg = configStore.current
        val vibeTag = currentVibeTag(cfg)
        val collected = mutableListOf<SongItem>()
        val seenIds = HashSet<String>()

        onProgress(WaveWarmupProgress(done = 0, total = safeTarget, currentTitle = "Подбираю треки…", isRunning = true))

        val batches = 2
        for (b in 0 until batches) {
            currentCoroutineContext().ensureActive()
            val need = (safeTarget - collected.size).coerceAtLeast(0)
            if (need <= 0) break
            val res =
                generateWaveSongs(
                    seedSong = null,
                    count = minOf(MAX_WAVE_BATCH_SIZE, need),
                    backgroundLabel = true,
                    pivotVibe = false,
                    excludeIds = seenIds,
                )
            res.getOrNull().orEmpty().forEach { song ->
                if (song.id.isNotBlank() && seenIds.add(song.id)) {
                    collected.add(song)
                }
            }
        }

        if (collected.isEmpty()) {
            onProgress(WaveWarmupProgress(done = 0, total = safeTarget, isRunning = false))
            return Result.failure(IllegalStateException("Не удалось подобрать треки для прогрева"))
        }

        val queue = collected.take(safeTarget)
        val total = queue.size
        var cachedCount = 0

        for (song in queue) {
            currentCoroutineContext().ensureActive()
            val label =
                song.artists
                    .joinToString(", ") { it.name }
                    .trim()
                    .let { art -> if (art.isNotBlank()) "$art — ${song.title}" else song.title }
            onProgress(
                WaveWarmupProgress(
                    done = cachedCount,
                    total = total,
                    currentTitle = label,
                    isRunning = true,
                ),
            )
            val ok =
                withContext(Dispatchers.IO) {
                    CustomMediaCacheManager.cacheWaveTrackSuspend(song = song, resource = null, vibeTag = vibeTag)
                }
            if (ok) cachedCount += 1
        }

        onProgress(WaveWarmupProgress(done = cachedCount, total = total, currentTitle = "", isRunning = false))
        if (cachedCount > 0) {
            MascotEventPhrases.emit(MascotEventType.WAVE_WARMED_OFFLINE)
        }
        return Result.success(cachedCount)
    }

    suspend fun generateCustomPlaylist(
        requestText: String,
        count: Int = configStore.current.aiPlaylistSize,
        onPartialReady: ((List<SongItem>) -> Unit)? = null,
    ): Result<AiPlaylistResult> {
        val cleanRequest = requestText.trim()
        if (cleanRequest.isBlank()) {
            return Result.failure(IllegalArgumentException("Пустой запрос"))
        }
        val cfg = configStore.current
        val profile = collectStructuredTasteProfile(cfg)
        val targetCount = count.coerceIn(10, 100)

        val seenSuggestionKeys = HashSet<String>()
        val resolvedSongs = mutableListOf<SongItem>()
        val resolvedIds = HashSet<String>()
        val resolvedKeys = HashSet<String>()

        val batchSizes =
            if (targetCount > 50) {
                listOf(50, targetCount - 50)
            } else {
                listOf(targetCount)
            }

        var lastError: Throwable? = null
        val allSuggestedLabels = mutableListOf<String>()

        for ((index, batchCount) in batchSizes.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (resolvedSongs.size >= targetCount) break

            val prompt =
                buildString {
                    appendLine("Пользователь хочет подобрать музыку по запросу: \"$cleanRequest\".")
                    if (cfg.waveLanguage != WaveLanguage.ANY) {
                        appendLine("Языковое предпочтение: ${cfg.waveLanguage.promptHint}.")
                    }
                    if (profile.topArtists.isNotEmpty()) {
                        appendLine("Любимые артисты пользователя (ориентир по уровню и вкусу): ${profile.topArtists.joinToString(", ")}.")
                    }
                    if (profile.coreRecentTracks.isNotEmpty()) {
                        appendLine("Недавние треки пользователя: ${profile.coreRecentTracks.take(10).joinToString("; ")}.")
                    }
                    if (index > 0 && allSuggestedLabels.isNotEmpty()) {
                        val exclude = allSuggestedLabels.takeLast(30).joinToString("; ")
                        appendLine("НЕ повторяй уже предложенные треки: $exclude.")
                    }
                    appendFeedbackHints(cfg, includeSessionSkips = false)
                    appendLine("Подбирай только реальные оригинальные студийные треки (без slowed, sped up, nightcore, каверов и караоке), которые точно попадают в этот запрос.")
                }

            val batchResult = geminiClient.generateTrackList(prompt = prompt, count = batchCount)
            val batchSuggestions =
                batchResult.fold(
                    onSuccess = { list ->
                        buildList {
                            list.forEach { item ->
                                val k = CustomConfigStore.buildTrackKey(item.artist, item.title)
                                if (k.isNotBlank() && seenSuggestionKeys.add(k)) {
                                    add(item)
                                    allSuggestedLabels.add("${item.artist} - ${item.title}")
                                }
                            }
                        }
                    },
                    onFailure = { err ->
                        lastError = err
                        emptyList()
                    },
                )

            if (batchSuggestions.isEmpty()) continue

            val filteredBatch = filterSuggestionsByFeedback(batchSuggestions, respectSessionSkips = false, respectPlayedCooldown = false)
            val needNow = (targetCount - resolvedSongs.size).coerceAtLeast(0)
            if (needNow <= 0) break

            resolveWaveCandidates(
                suggestions = filteredBatch,
                maxResults = needNow,
                strictEra = WaveEra.ANY,
                maxAgeDays = ANY_FRESH_QUOTA_MAX_AGE_DAYS,
                knownReleaseDates = emptyMap(),
                balanceLanguages = false,
                fastMode = true,
                onChunkResolved = { chunkCandidates ->
                    var added = 0
                    for (cand in chunkCandidates) {
                        if (resolvedSongs.size >= targetCount) break
                        if (!isCandidateFeedbackClean(cand.song, respectSessionSkips = false, respectPlayedCooldown = false)) continue
                        val art = cand.song.artists.joinToString(", ") { it.name }.trim()
                        val k = CustomConfigStore.buildTrackKey(art, cand.song.title).ifBlank { cand.song.id }
                        if (resolvedIds.add(cand.song.id) && resolvedKeys.add(k)) {
                            resolvedSongs.add(withFallbackCover(cand.song))
                            added += 1
                        }
                    }
                    if (added > 0 && onPartialReady != null) {
                        onPartialReady(resolvedSongs.toList())
                    }
                },
            )
        }

        if (resolvedSongs.isEmpty()) {
            return Result.failure(lastError ?: IllegalStateException("Не удалось подобрать треки по запросу"))
        }
        return Result.success(AiPlaylistResult(query = cleanRequest, songs = resolvedSongs.take(targetCount)))
    }

    suspend fun generateMascotPhrase(song: SongItem): String? {
        val cfg = configStore.current
        val artist = song.artists.joinToString(", ") { it.name }.trim().ifBlank { "Неизвестный" }
        val moodHint =
            listOfNotNull(
                cfg.waveMood.takeIf { it != WaveMood.ANY }?.label,
                cfg.waveEra.takeIf { it != WaveEra.ANY }?.label,
                cfg.waveCharacter.takeIf { it != WaveCharacter.DEFAULT }?.label,
            ).joinToString(", ").takeIf { it.isNotBlank() }
        return geminiClient.generateMascotLine(
            artist = artist,
            title = song.title,
            moodHint = moodHint,
        )
    }

    /** Собирает реальные свежие релизы из каталогов (Премьера, Новинки, Радар артистов, свежие чарты). */
    private suspend fun collectRealFreshPool(
        cfg: CustomAppConfig,
        seedSong: SongItem?,
        maxAgeDays: Int,
        maxCount: Int,
        timeoutMs: Long,
    ): LiveFreshPoolResult {
        if (seedSong != null || maxCount <= 0) {
            return LiveFreshPoolResult(emptyList(), emptyMap())
        }
        if (cfg.waveEra !in setOf(WaveEra.ANY, WaveEra.FRESH, WaveEra.MODERN)) {
            return LiveFreshPoolResult(emptyList(), emptyMap())
        }
        if (cfg.waveLanguage == WaveLanguage.INSTRUMENTAL) {
            return LiveFreshPoolResult(emptyList(), emptyMap())
        }

        val raw =
            try {
                withTimeoutOrNull(timeoutMs) {
                    if (cfg.waveEra == WaveEra.FRESH) {
                        CustomCatalogProvider.getLiveFreshCatalogPool(
                            configStore = configStore,
                            maxAgeDays = maxAgeDays,
                            limit = 42,
                        )
                    } else {
                        CustomCatalogProvider.getCachedFreshArtistReleases(
                            configStore = configStore,
                            maxAgeDays = maxAgeDays,
                            limit = 20,
                        )
                    }
                }.orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }

        if (raw.isEmpty()) return LiveFreshPoolResult(emptyList(), emptyMap())

        val langFiltered =
            raw.filter { track ->
                val isRu = LocalCensorshipAdvisor.isRussianTrack(track.artist, track.title)
                when (cfg.waveLanguage) {
                    WaveLanguage.RUSSIAN -> isRu
                    WaveLanguage.FOREIGN -> !isRu
                    else -> true
                }
            }

        val dateMap = HashMap<String, Pair<Int?, Long?>>(langFiltered.size)
        langFiltered.forEach { t ->
            if (t.releaseYear != null || t.releaseDateMs != null) {
                val key = CustomConfigStore.buildTrackKey(t.artist, t.title)
                if (key.isNotBlank()) {
                    dateMap[key] = t.releaseYear to t.releaseDateMs
                }
            }
        }

        val suggestions =
            if (cfg.waveLanguage == WaveLanguage.ANY) {
                val ruPool =
                    langFiltered
                        .filter { LocalCensorshipAdvisor.isRussianTrack(it.artist, it.title) }
                        .shuffled()
                        .map { AiTrackSuggestion(artist = it.artist, title = it.title, isFreshSlot = true) }
                        .let { filterSuggestionsByFeedback(it, respectSessionSkips = true, respectPlayedCooldown = true) }
                val foreignPool =
                    langFiltered
                        .filterNot { LocalCensorshipAdvisor.isRussianTrack(it.artist, it.title) }
                        .shuffled()
                        .map { AiTrackSuggestion(artist = it.artist, title = it.title, isFreshSlot = true) }
                        .let { filterSuggestionsByFeedback(it, respectSessionSkips = true, respectPlayedCooldown = true) }
                buildList {
                    val maxLen = maxOf(ruPool.size, foreignPool.size)
                    for (i in 0 until maxLen) {
                        if (size >= maxCount) break
                        if (i < ruPool.size) add(ruPool[i])
                        if (size >= maxCount) break
                        if (i < foreignPool.size) add(foreignPool[i])
                    }
                }
            } else {
                langFiltered
                    .shuffled()
                    .map { AiTrackSuggestion(artist = it.artist, title = it.title, isFreshSlot = true) }
                    .let { filterSuggestionsByFeedback(it, respectSessionSkips = true, respectPlayedCooldown = true) }
                    .take(maxCount)
            }

        return LiveFreshPoolResult(
            suggestions = suggestions,
            releaseDatesByKey = dateMap,
        )
    }

    private fun interleaveSuggestionsByLanguage(suggestions: List<AiTrackSuggestion>): List<AiTrackSuggestion> {
        if (suggestions.size <= 2) return suggestions
        val ru = suggestions.filter { LocalCensorshipAdvisor.isRussianTrack(it.artist, it.title) }
        val foreign = suggestions.filterNot { LocalCensorshipAdvisor.isRussianTrack(it.artist, it.title) }
        if (ru.isEmpty() || foreign.isEmpty()) return suggestions
        return buildList(suggestions.size) {
            val maxLen = maxOf(ru.size, foreign.size)
            for (i in 0 until maxLen) {
                if (i < ru.size) add(ru[i])
                if (i < foreign.size) add(foreign[i])
            }
        }
    }

    private fun mergeSuggestionsWithFreshPool(
        geminiList: List<AiTrackSuggestion>,
        realFreshPool: List<AiTrackSuggestion>,
        forceAllFresh: Boolean,
    ): List<AiTrackSuggestion> {
        val seen = HashSet<String>()
        val result = mutableListOf<AiTrackSuggestion>()

        fun addItem(item: AiTrackSuggestion) {
            val k = CustomConfigStore.buildTrackKey(item.artist, item.title)
            if (k.isNotBlank() && seen.add(k)) {
                result.add(if (forceAllFresh) item.copy(isFreshSlot = true) else item)
            }
        }

        // Чередуем гарантированно свежие релизы ближе к началу списка
        var freshIdx = 0
        geminiList.forEachIndexed { idx, item ->
            if (freshIdx < realFreshPool.size && idx % 3 == 1) {
                addItem(realFreshPool[freshIdx++])
            }
            addItem(item)
        }
        while (freshIdx < realFreshPool.size) {
            addItem(realFreshPool[freshIdx++])
        }
        return result
    }

    /** Отбирает сбалансированную стартовую шестёрку, чтобы первые треки сразу отражали нужные квоты 50/50. */
    private fun splitStarterAndTailSuggestions(
        suggestions: List<AiTrackSuggestion>,
        cfg: CustomAppConfig,
    ): Pair<List<AiTrackSuggestion>, List<AiTrackSuggestion>> {
        if (suggestions.size <= EARLY_BATCH_CANDIDATES) {
            return suggestions to emptyList()
        }
        val starter = ArrayList<AiTrackSuggestion>(EARLY_BATCH_CANDIDATES)
        val usedIndices = HashSet<Int>()

        fun takeMatching(
            limit: Int,
            predicate: (AiTrackSuggestion) -> Boolean,
        ) {
            var taken = 0
            for (i in suggestions.indices) {
                if (taken >= limit || starter.size >= EARLY_BATCH_CANDIDATES) break
                if (i in usedIndices) continue
                val item = suggestions[i]
                if (predicate(item)) {
                    usedIndices.add(i)
                    starter.add(item)
                    taken++
                }
            }
        }

        if (cfg.waveLanguage == WaveLanguage.ANY) {
            takeMatching(1) { it.isFreshSlot && LocalCensorshipAdvisor.isRussianTrack(it.artist, it.title) }
            takeMatching(1) { it.isFreshSlot && !LocalCensorshipAdvisor.isRussianTrack(it.artist, it.title) }
            takeMatching(1) { !it.isFreshSlot && LocalCensorshipAdvisor.isRussianTrack(it.artist, it.title) }
            takeMatching(1) { !it.isFreshSlot && !LocalCensorshipAdvisor.isRussianTrack(it.artist, it.title) }
            takeMatching(1) { LocalCensorshipAdvisor.isRussianTrack(it.artist, it.title) }
            takeMatching(1) { !LocalCensorshipAdvisor.isRussianTrack(it.artist, it.title) }
        } else {
            takeMatching(3) { it.isFreshSlot }
            takeMatching(3) { !it.isFreshSlot }
        }

        for (i in suggestions.indices) {
            if (starter.size >= EARLY_BATCH_CANDIDATES) break
            if (usedIndices.add(i)) starter.add(suggestions[i])
        }

        val tail = suggestions.filterIndexed { idx, _ -> idx !in usedIndices }
        return starter to tail
    }

    private fun selectEarlyStarterSongs(
        candidates: List<ResolvedWaveCandidate>,
        cfg: CustomAppConfig,
        strictEra: WaveEra,
        limit: Int,
        enforceStrictLanguageBalance: Boolean = cfg.waveLanguage == WaveLanguage.ANY,
    ): List<SongItem> {
        val eligible = filterByEraFreshness(candidates, strictEra)
        if (eligible.isEmpty()) return emptyList()
        return diversifyWaveCandidates(
            candidates = eligible,
            cfg = cfg,
            strictEra = strictEra,
            enforceStrictLanguageBalance = enforceStrictLanguageBalance,
        ).take(limit)
    }

    private fun sendYandexRotorFeedback(
        songId: String,
        type: String,
        totalPlayedSeconds: Double? = null,
        oncePerSong: Boolean = false,
    ) {
        val meta = yandexRotorMetaBySongId[songId] ?: return
        if (oncePerSong && !yandexRotorStartedSent.add(songId)) return
        feedbackScope.launch {
            yandexProvider.sendRotorFeedback(
                type = type,
                trackKey = meta.first,
                totalPlayedSeconds = totalPlayedSeconds,
                batchId = meta.second,
                radioSessionId = meta.third,
            )
        }
    }

    /** Собирает последние 20 локальных лайков (+ свежие скробблы) для единого сидирования всех волн. */
    private fun collectRecentLocalSeedCandidates(
        cfg: CustomAppConfig,
        limit: Int = 20,
    ): List<LikedTrackBackup> {
        val seenKeys = HashSet<String>()
        val result = ArrayList<LikedTrackBackup>(limit)

        fun tryAdd(
            id: String,
            artist: String,
            title: String,
        ) {
            if (result.size >= limit) return
            val cleanArtist = artist.trim()
            val cleanTitle = title.trim()
            if (cleanTitle.isBlank()) return
            if (configStore.isTrackDisliked(cleanArtist, cleanTitle)) return
            if (cleanArtist.isNotBlank() && configStore.isArtistSuppressed(cleanArtist)) return
            if (LocalCensorshipAdvisor.isAiSlopTrack(cleanArtist, cleanTitle)) return
            val key = CustomConfigStore.buildCanonicalTrackKey(cleanArtist, cleanTitle).ifBlank { id }
            if (key.isNotBlank() && !seenKeys.add(key)) return
            result.add(LikedTrackBackup(id = id.trim(), artist = cleanArtist, title = cleanTitle))
        }

        orderedLikedSongsByRecency().take(limit).forEach { song ->
            val art = song.artists.joinToString(", ") { it.name }.trim()
            tryAdd(song.id, art, song.title)
        }
        cfg.likedTracksBackup.take(limit).forEach { liked ->
            tryAdd(liked.id, liked.artist, liked.title)
        }
        if (result.size < limit) {
            LocalScrobbleHistory.recent(limit = 12).forEach { scrobble ->
                tryAdd("", scrobble.artist, scrobble.title)
            }
        }
        return result
    }

    private fun pickNextRotatingSeed(
        candidates: List<LikedTrackBackup>,
        usedHistory: ArrayDeque<String>,
    ): LikedTrackBackup? {
        if (candidates.isEmpty()) return null
        fun seedKey(item: LikedTrackBackup): String =
            CustomConfigStore.buildCanonicalTrackKey(item.artist, item.title).ifBlank { item.id }

        synchronized(seedRotationLock) {
            val freshPool = candidates.filter { seedKey(it) !in usedHistory }
            val chosen =
                if (freshPool.isNotEmpty()) {
                    // Предпочитаем самые свежие 8 лайков, чтобы волна чутко ловила текущий вкус
                    freshPool.take(8).random()
                } else {
                    usedHistory.clear()
                    candidates.take(8).random()
                }
            val k = seedKey(chosen)
            if (k.isNotBlank()) {
                usedHistory.remove(k)
                usedHistory.addLast(k)
                while (usedHistory.size > 12) {
                    usedHistory.removeFirst()
                }
            }
            return chosen
        }
    }

    private fun collectLocalSeedArtists(
        cfg: CustomAppConfig,
        limit: Int = 14,
    ): List<String> {
        val artists = LinkedHashSet<String>()
        collectRecentLocalSeedCandidates(cfg, limit = 20).forEach { item ->
            CustomConfigStore.splitArtistNames(item.artist).forEach { single ->
                if (single.length >= 2 && !configStore.isArtistSuppressed(single)) {
                    artists.add(single)
                }
            }
        }
        configStore.getLocalTopArtists(limit = 14).forEach { art ->
            if (art.length >= 2 && !configStore.isArtistSuppressed(art)) {
                artists.add(art)
            }
        }
        return artists.take(limit)
    }

    private suspend fun resolveYandexSeedTrackId(seed: LikedTrackBackup): String? {
        val directId = seed.id.takeIf { it.startsWith("ym_") && !it.startsWith("ym_alb_") }?.removePrefix("ym_")
        if (!directId.isNullOrBlank() && directId.all(Char::isDigit)) return directId
        TrackBindingCache.get(seed.id, seed.artist, seed.title)?.yandexId?.takeIf { it.all(Char::isDigit) }?.let {
            return it
        }
        if (seed.artist.isBlank() || seed.title.isBlank()) return null
        val found =
            withTimeoutOrNull(2_800L) {
                yandexProvider.searchCatalogTrack(
                    artist = seed.artist,
                    title = seed.title,
                    rejectSuspectedCensored = false,
                )
            }?.externalId?.removePrefix("ym_")?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }
        if (found != null) {
            TrackBindingCache.put(seed.id, seed.artist, seed.title) { prev ->
                prev.copy(yandexId = found)
            }
        }
        return found
    }

    private suspend fun resolveVkSeedAudioKey(seed: LikedTrackBackup): String? {
        val direct = seed.id.takeIf { it.startsWith("vk_") }?.removePrefix("vk_")?.takeIf { it.contains('_') }
        if (!direct.isNullOrBlank()) return direct
        TrackBindingCache.get(seed.id, seed.artist, seed.title)?.vkAudioKey?.takeIf { it.contains('_') }?.let {
            return it
        }
        if (seed.artist.isBlank() || seed.title.isBlank()) return null
        val found =
            withTimeoutOrNull(3_200L) {
                vkProvider.searchCatalogTrack(artist = seed.artist, title = seed.title)
            }?.externalId?.removePrefix("vk_")?.takeIf { it.contains('_') }
        if (found != null) {
            TrackBindingCache.put(seed.id, seed.artist, seed.title) { prev ->
                prev.copy(vkAudioKey = found)
            }
        }
        return found
    }

    private suspend fun generateExternalSourceWaveSongs(
        cfg: CustomAppConfig,
        targetCount: Int,
        pivotVibe: Boolean,
        softNudge: Boolean = false,
        vibeCluster: SessionVibeCluster? = null,
        excludeIds: Set<String>,
        excludeTrackKeys: Set<String>,
        @Suppress("UNUSED_PARAMETER") showUiProgress: Boolean,
        @Suppress("UNUSED_PARAMETER") onEarlyBatchReady: ((List<SongItem>) -> Unit)?,
    ): Result<List<SongItem>> =
        when (cfg.effectiveWaveSource) {
            WaveSource.YANDEX -> {
                val effectiveMood = cfg.waveMood.toYandexMood()
                val settingsKey = "${cfg.waveCharacter.name}|${cfg.waveLanguage.name}|${effectiveMood.name}|${cfg.likeSyncMode.name}"
                val isNewSession =
                    pivotVibe ||
                        (activeYandexRadioSessionId == null && lastYandexRotorTrackId == null) ||
                        lastYandexRotorSettingsKey != settingsKey

                val clusterSeeds = vibeCluster?.anchorTrackItems.orEmpty()
                val localSeeds =
                    if (clusterSeeds.isNotEmpty()) {
                        clusterSeeds + collectRecentLocalSeedCandidates(cfg, limit = 20)
                    } else {
                        collectRecentLocalSeedCandidates(cfg, limit = 20)
                    }.distinctBy { CustomConfigStore.buildCanonicalTrackKey(it.artist, it.title).ifBlank { it.id } }
                val hasYandexToken = cfg.yandexToken.isNotBlank()
                var usedTrackSeed = false

                val rotorResult: Result<YandexRotorBatch> =
                    if (!hasYandexToken) {
                        // Без аккаунта Яндекса: волна по публичному графу Яндекса + /tracks/{id}/similar от свежих локальных лайков (звук через VK/YTM/SC)
                        val publicSeedTrackIds =
                            localSeeds.mapNotNull { seed ->
                                seed.id.takeIf { it.startsWith("ym_") && !it.startsWith("ym_alb_") }?.removePrefix("ym_")
                                    ?: TrackBindingCache.get(seed.id, seed.artist, seed.title)?.yandexId
                            }.distinct().take(3)
                        yandexProvider.fetchPublicGraphWaveBatch(
                            seedArtists = vibeCluster?.anchorArtists?.ifEmpty { null } ?: collectLocalSeedArtists(cfg),
                            seedTrackIds = publicSeedTrackIds,
                            character = cfg.waveCharacter,
                            language = cfg.waveLanguage,
                            limit = (targetCount + 6).coerceAtMost(24),
                        )
                    } else {
                        if (isNewSession) {
                            activeYandexRadioSessionId = null
                            lastYandexRotorTrackId = null
                            lastYandexRotorSettingsKey = settingsKey
                            yandexRotorStartedSent.clear()
                        }
                        // Если пользователь живёт на локальных лайках (синк в Яндекс выключен) и фильтры стандартные/поворот —
                        // сидируем /rotor/session/new свежим локальным лайком, чтобы волна Яндекса шла по нашему вкусу!
                        val preferLocalSeed =
                            isNewSession &&
                                localSeeds.isNotEmpty() &&
                                (cfg.likeSyncMode != LikeSyncMode.YANDEX || pivotVibe) &&
                                cfg.waveCharacter != WaveCharacter.FAVORITE
                        val seedTrackId =
                            if (preferLocalSeed) {
                                var resolved: String? = null
                                for (attempt in 0 until minOf(3, localSeeds.size)) {
                                    val candidate = pickNextRotatingSeed(localSeeds, recentYandexSeedKeys) ?: break
                                    resolved = resolveYandexSeedTrackId(candidate)
                                    if (!resolved.isNullOrBlank()) break
                                }
                                if (!resolved.isNullOrBlank()) usedTrackSeed = true
                                resolved
                            } else {
                                null
                            }

                        val sessionLimit = minOf(targetCount, YANDEX_SESSION_BATCH_SIZE)
                        val primaryRotor =
                            yandexProvider.fetchRotorWaveBatch(
                                character = cfg.waveCharacter,
                                language = cfg.waveLanguage,
                                mood = effectiveMood,
                                lastTrackId = lastYandexRotorTrackId,
                                radioSessionId = activeYandexRadioSessionId,
                                seedTrackId = seedTrackId,
                                applySettings = isNewSession,
                                limit = sessionLimit + 4,
                            )

                        if (primaryRotor.isSuccess) {
                            val batch = primaryRotor.getOrThrow()
                            if (isNewSession) {
                                feedbackScope.launch {
                                    yandexProvider.sendRotorFeedback(
                                        type = "radioStarted",
                                        batchId = batch.batchId,
                                        radioSessionId = batch.radioSessionId,
                                    )
                                }
                            }
                            primaryRotor
                        } else {
                            // Если Яндекс зарезал ротор (например, без Плюса / 401 / 402 / 403) — мягкий фолбэк в публичный граф Яндекса
                            val graphFallback =
                                yandexProvider.fetchPublicGraphWaveBatch(
                                    seedArtists = collectLocalSeedArtists(cfg),
                                    character = cfg.waveCharacter,
                                    language = cfg.waveLanguage,
                                    limit = (targetCount + 6).coerceAtMost(24),
                                )
                            if (graphFallback.isSuccess) graphFallback else primaryRotor
                        }
                    }

                rotorResult.map { batch ->
                    if (!batch.isPublicGraphFallback) {
                        activeYandexRadioSessionId = batch.radioSessionId
                        lastYandexRotorTrackId = batch.lastTrackId
                    }
                    if (yandexRotorMetaBySongId.size > 400) {
                        yandexRotorMetaBySongId.clear()
                    }
                    val minDurSec = cfg.minWaveTrackDurationSec
                    val seenKeys = HashSet(excludeTrackKeys)
                    val maxReturn = if (batch.isPublicGraphFallback) targetCount else minOf(targetCount, YANDEX_SESSION_BATCH_SIZE)
                    val songs =
                        batch.tracks
                            .mapNotNull { t ->
                                if (LocalCensorshipAdvisor.isAiSlopTrack(t.artist, t.title)) return@mapNotNull null
                                if (WaveQualityValidator.isSkitOrNonTrack(t.title, t.durationSec, minDurationSec = minDurSec)) return@mapNotNull null
                                if (configStore.isTrackDisliked(t.artist, t.title)) return@mapNotNull null
                                if (configStore.isArtistSuppressed(t.artist)) return@mapNotNull null
                                if (usedTrackSeed && cfg.waveLanguage != WaveLanguage.ANY &&
                                    !WaveQualityValidator.matchesLanguageFilter(t.artist, t.title, cfg.waveLanguage)
                                ) {
                                    return@mapNotNull null
                                }
                                val songId = "ym_${t.trackId}"
                                if (songId in excludeIds) return@mapNotNull null
                                val key = CustomConfigStore.buildCanonicalTrackKey(t.artist, t.title)
                                if (key.isNotBlank() && !seenKeys.add(key)) return@mapNotNull null
                                val song =
                                    ExternalCatalogTrack(
                                        source = "yandex",
                                        externalId = songId,
                                        artist = t.artist,
                                        title = t.title,
                                        durationSec = t.durationSec,
                                        coverUrl = t.coverUrl,
                                        isExplicit = t.isExplicit,
                                    ).toSongItem()
                                TrackBindingCache.put(song.id, t.artist, t.title) { prev ->
                                    prev.copy(
                                        yandexId = t.trackId,
                                        hdCoverUrl = t.coverUrl ?: prev.hdCoverUrl,
                                        durationSec = t.durationSec ?: prev.durationSec,
                                        isExplicit = t.isExplicit || prev.isExplicit,
                                    )
                                }
                                if (!batch.isPublicGraphFallback) {
                                    yandexRotorMetaBySongId[song.id] =
                                        Triple(t.rotorTrackKey, t.batchId ?: batch.batchId, batch.radioSessionId)
                                }
                                withFallbackCover(song)
                            }.distinctBy { it.id }
                            .take(maxReturn)
                    songs
                }
            }

            WaveSource.VK -> {
                val clusterSeeds = vibeCluster?.anchorTrackItems.orEmpty()
                val localSeeds =
                    if (clusterSeeds.isNotEmpty()) {
                        clusterSeeds + collectRecentLocalSeedCandidates(cfg, limit = 20)
                    } else {
                        collectRecentLocalSeedCandidates(cfg, limit = 20)
                    }.distinctBy { CustomConfigStore.buildCanonicalTrackKey(it.artist, it.title).ifBlank { it.id } }
                val needNewSeed = pivotVibe || activeVkSeedAudioKey == null || activeVkOffset >= 60
                if (needNewSeed && localSeeds.isNotEmpty()) {
                    var resolvedKey: String? = null
                    for (attempt in 0 until minOf(3, localSeeds.size)) {
                        val candidate = pickNextRotatingSeed(localSeeds, recentVkSeedKeys) ?: break
                        resolvedKey = resolveVkSeedAudioKey(candidate)
                        if (!resolvedKey.isNullOrBlank()) break
                    }
                    activeVkSeedAudioKey = resolvedKey
                    activeVkOffset = 0
                } else if (pivotVibe) {
                    activeVkOffset = 0
                } else if (softNudge) {
                    activeVkOffset += 8
                }

                val batchSize = (targetCount + 10).coerceAtMost(35)
                var vkRecs =
                    vkProvider.fetchRecommendationCatalogTracks(
                        limit = batchSize,
                        offset = activeVkOffset,
                        targetAudio = activeVkSeedAudioKey,
                    )
                // Если target_audio исчерпался или вернул пусто — меняем сид / откатываемся на общие рекомендации VK
                if (vkRecs.getOrNull().isNullOrEmpty() && activeVkSeedAudioKey != null) {
                    activeVkSeedAudioKey = null
                    activeVkOffset = 0
                    vkRecs = vkProvider.fetchRecommendationCatalogTracks(limit = batchSize, offset = 0, targetAudio = null)
                }

                vkRecs.map { rawTracks ->
                    activeVkOffset += rawTracks.size
                    val minDurSec = cfg.minWaveTrackDurationSec
                    val seenKeys = HashSet(excludeTrackKeys)
                    rawTracks
                        .mapNotNull { track ->
                            if (LocalCensorshipAdvisor.isAiSlopTrack(track.artist, track.title)) return@mapNotNull null
                            if (WaveQualityValidator.isSkitOrNonTrack(track.title, track.durationSec, minDurationSec = minDurSec)) return@mapNotNull null
                            if (configStore.isTrackDisliked(track.artist, track.title)) return@mapNotNull null
                            if (configStore.isArtistSuppressed(track.artist)) return@mapNotNull null
                            val song = track.toSongItem()
                            if (song.id in excludeIds) return@mapNotNull null
                            val key = CustomConfigStore.buildCanonicalTrackKey(track.artist, track.title)
                            if (key.isNotBlank() && !seenKeys.add(key)) return@mapNotNull null
                            TrackBindingCache.put(song.id, track.artist, track.title) { prev ->
                                prev.copy(
                                    vkAudioKey = song.id.takeIf { it.startsWith("vk_") }?.removePrefix("vk_") ?: prev.vkAudioKey,
                                    hdCoverUrl = track.coverUrl ?: prev.hdCoverUrl,
                                    durationSec = track.durationSec ?: prev.durationSec,
                                    isExplicit = track.isExplicit || prev.isExplicit,
                                )
                            }
                            withFallbackCover(song)
                        }.distinctBy { it.id }
                        .take(targetCount)
                }
            }

            WaveSource.YOUTUBE -> {
                runCatching {
                    val repo = GlobalYouTubeRepository.instance
                    val continuationToken = lastYouTubeRadioContinuation
                    val page =
                        if (!pivotVibe && !continuationToken.isNullOrBlank()) {
                            runCatching { repo.continueRadioQueue(continuationToken) }.getOrNull()
                        } else {
                            null
                        } ?: run {
                            val ytIdRegex = Regex("^[A-Za-z0-9_-]{11}$")
                            val localSeeds = collectRecentLocalSeedCandidates(cfg, limit = 20)
                            var resolvedSeedId: String? = null
                            for (attempt in 0 until minOf(4, localSeeds.size)) {
                                val seed = pickNextRotatingSeed(localSeeds, recentYtSeedKeys) ?: break
                                val direct = seed.id.takeIf { ytIdRegex.matches(it) && it !in excludeIds }
                                val bound =
                                    TrackBindingCache
                                        .get(seed.id, seed.artist, seed.title)
                                        ?.youtubeId
                                        ?.takeIf { ytIdRegex.matches(it) && it !in excludeIds }
                                resolvedSeedId = direct ?: bound
                                if (resolvedSeedId == null && seed.title.isNotBlank()) {
                                    val q = "${seed.artist} ${seed.title}".trim()
                                    val foundId =
                                        runCatching {
                                            withTimeoutOrNull(4_000L) {
                                                repo
                                                    .searchFiltered(
                                                        query = q,
                                                        filter = SearchFilter.SONG,
                                                        allowOfflineFallback = false,
                                                    ).items
                                                    .filterIsInstance<SongItem>()
                                                    .firstOrNull { ytIdRegex.matches(it.id) && it.id !in excludeIds }
                                                    ?.id
                                            }
                                        }.getOrNull()
                                    if (!foundId.isNullOrBlank()) {
                                        TrackBindingCache.put(seed.id, seed.artist, seed.title) { prev ->
                                            prev.copy(youtubeId = foundId)
                                        }
                                        resolvedSeedId = foundId
                                    }
                                }
                                if (!resolvedSeedId.isNullOrBlank()) break
                            }
                            val seedId =
                                resolvedSeedId
                                    ?: cfg.lastWaveTracks
                                        .shuffled()
                                        .firstOrNull { ytIdRegex.matches(it.id) && it.id !in excludeIds }
                                        ?.id
                                    ?: error("Добавь хотя бы один лайк для старта радио YouTube Music")
                            repo.startRadioQueue(seedId)
                        }
                    lastYouTubeRadioContinuation = page.continuation
                    val minDurSec = cfg.minWaveTrackDurationSec
                    val seenKeys = HashSet(excludeTrackKeys)
                    val filtered =
                        page.songs
                            .filter { song ->
                                val art = song.artists.joinToString(", ") { it.name }.trim()
                                val key = CustomConfigStore.buildCanonicalTrackKey(art, song.title)
                                !song.isUnavailable &&
                                    song.id !in excludeIds &&
                                    (key.isBlank() || seenKeys.add(key)) &&
                                    !WaveQualityValidator.isSkitOrNonTrack(song.title, song.duration, minDurationSec = minDurSec) &&
                                    !LocalCensorshipAdvisor.isAiSlopTrack(art, song.title) &&
                                    !configStore.isTrackDisliked(art, song.title) &&
                                    !configStore.isArtistSuppressed(art)
                            }.distinctBy { it.id }
                            .map(::withFallbackCover)
                            .take(targetCount)
                    if (filtered.isEmpty()) {
                        error("YouTube Music радио не вернуло новых треков")
                    }
                    filtered
                }
            }

            WaveSource.GEMINI -> Result.success(emptyList())
        }

    private suspend fun resolveExternalSuggestions(
        rawSuggestions: List<AiTrackSuggestion>,
        cfg: CustomAppConfig,
        targetCount: Int,
        excludeIds: Set<String>,
        excludeTrackKeys: Set<String>,
        showUiProgress: Boolean,
        onEarlyBatchReady: ((List<SongItem>) -> Unit)?,
    ): List<SongItem> {
        val clean =
            filterSuggestionsByFeedback(rawSuggestions, respectPlayedCooldown = true)
                .filter { sug ->
                    val k = CustomConfigStore.buildCanonicalTrackKey(sug.artist, sug.title)
                    k.isBlank() || k !in excludeTrackKeys
                }
        if (clean.isEmpty()) return emptyList()

        if (onEarlyBatchReady != null && clean.size >= EARLY_BATCH_TRIGGER_MIN) {
            val starterBatch = clean.take(EARLY_STARTER_COUNT + 2)
            val tailBatch = clean.drop(starterBatch.size)
            val starterResolved =
                resolveWaveCandidates(
                    suggestions = starterBatch,
                    maxResults = EARLY_STARTER_COUNT + 2,
                    strictEra = WaveEra.ANY,
                    maxAgeDays = ANY_FRESH_QUOTA_MAX_AGE_DAYS,
                    knownReleaseDates = emptyMap(),
                    balanceLanguages = false,
                ).filter { cand ->
                    val art = cand.song.artists.joinToString(", ") { it.name }.trim()
                    val k = CustomConfigStore.buildCanonicalTrackKey(art, cand.song.title)
                    cand.song.id !in excludeIds &&
                        (k.isBlank() || k !in excludeTrackKeys) &&
                        isCandidateFeedbackClean(cand.song, respectPlayedCooldown = true)
                }
            val rawEarlyPicked = starterResolved.map { withFallbackCover(it.song) }.take(EARLY_STARTER_COUNT)
            val earlyPicked =
                if (cfg.autoMixEnabled && rawEarlyPicked.size >= 3) {
                    orderSongsForDjAutoMixIfNeeded(rawEarlyPicked, cfg)
                } else {
                    rawEarlyPicked
                }
            if (earlyPicked.size >= 2) {
                isEarlyBatchPending = true
                if (showUiProgress) {
                    _statusText.value = null
                    _isGeneratingWave.value = false
                }
                onEarlyBatchReady(earlyPicked)
            }
            val earlyIds = earlyPicked.mapTo(HashSet()) { it.id }
            val tailResolved =
                if (tailBatch.isNotEmpty()) {
                    resolveWaveCandidates(
                        suggestions = tailBatch,
                        maxResults = (targetCount - earlyPicked.size + 4).coerceAtLeast(6),
                        strictEra = WaveEra.ANY,
                        maxAgeDays = ANY_FRESH_QUOTA_MAX_AGE_DAYS,
                        knownReleaseDates = emptyMap(),
                        balanceLanguages = false,
                    ).filter { cand ->
                        val art = cand.song.artists.joinToString(", ") { it.name }.trim()
                        val k = CustomConfigStore.buildCanonicalTrackKey(art, cand.song.title)
                        cand.song.id !in excludeIds &&
                            cand.song.id !in earlyIds &&
                            (k.isBlank() || k !in excludeTrackKeys) &&
                            isCandidateFeedbackClean(cand.song, respectPlayedCooldown = true)
                    }
                } else {
                    emptyList()
                }
            val remainingStarter = starterResolved.filter { it.song.id !in earlyIds }
            val tailSongs = (remainingStarter + tailResolved).distinctBy { it.song.id }.map { withFallbackCover(it.song) }
            return (earlyPicked + tailSongs).distinctBy { it.id }.take(targetCount)
        }

        return resolveWaveCandidates(
            suggestions = clean,
            maxResults = targetCount + 2,
            strictEra = WaveEra.ANY,
            maxAgeDays = ANY_FRESH_QUOTA_MAX_AGE_DAYS,
            knownReleaseDates = emptyMap(),
            balanceLanguages = false,
        ).filter { cand ->
            val art = cand.song.artists.joinToString(", ") { it.name }.trim()
            val k = CustomConfigStore.buildCanonicalTrackKey(art, cand.song.title)
            cand.song.id !in excludeIds &&
                (k.isBlank() || k !in excludeTrackKeys) &&
                isCandidateFeedbackClean(cand.song, respectPlayedCooldown = true)
        }.map { withFallbackCover(it.song) }
            .distinctBy { it.id }
            .take(targetCount)
    }

    private suspend fun generateGraphFallbackSongs(
        cfg: CustomAppConfig,
        seedSong: SongItem?,
        profile: StructuredTasteProfile,
        excludeIds: Set<String>,
        excludeTrackKeys: Set<String>,
        limit: Int,
    ): List<SongItem> =
        withContext(Dispatchers.IO) {
            data class RecallEntry(
                val suggestion: AiTrackSuggestion,
                val isAnchorArtist: Boolean,
                val isTrackSimilarToLike: Boolean,
                val isFromArtistRadio: Boolean,
                val consensusSources: Int,
                val channelTag: String,
            )

            val entriesByKey = LinkedHashMap<String, RecallEntry>()
            fun addRecall(
                artist: String,
                title: String,
                isAnchorArtist: Boolean = false,
                isTrackSimilarToLike: Boolean = false,
                isFromArtistRadio: Boolean = false,
                consensusSources: Int = 1,
                channelTag: String = "граф",
            ) {
                val a = artist.trim()
                val t = title.trim()
                if (a.isBlank() || t.isBlank()) return
                val k = CustomConfigStore.buildCanonicalTrackKey(a, t)
                if (k.isBlank() || k in excludeTrackKeys) return
                val existing = entriesByKey[k]
                if (existing == null) {
                    entriesByKey[k] =
                        RecallEntry(
                            suggestion = AiTrackSuggestion(artist = a, title = t),
                            isAnchorArtist = isAnchorArtist,
                            isTrackSimilarToLike = isTrackSimilarToLike,
                            isFromArtistRadio = isFromArtistRadio,
                            consensusSources = consensusSources.coerceAtLeast(1),
                            channelTag = channelTag,
                        )
                } else {
                    entriesByKey[k] =
                        existing.copy(
                            isAnchorArtist = existing.isAnchorArtist || isAnchorArtist,
                            isTrackSimilarToLike = existing.isTrackSimilarToLike || isTrackSimilarToLike,
                            isFromArtistRadio = existing.isFromArtistRadio || isFromArtistRadio,
                            consensusSources = maxOf(existing.consensusSources, consensusSources) + 1,
                            channelTag = if (isTrackSimilarToLike) "похож на лайк" else existing.channelTag,
                        )
                }
            }

            val knownRu = collectKnownRussianArtists(cfg)
            val ruAnchors =
                profile.topArtists.filter {
                    val nk = CustomConfigStore.buildArtistKey(it)
                    (nk.isNotBlank() && nk in knownRu) || LocalCensorshipAdvisor.isRussianTrack(it, "")
                }.shuffled().take(2)
            val foreignAnchors =
                profile.topArtists.filterNot {
                    val nk = CustomConfigStore.buildArtistKey(it)
                    (nk.isNotBlank() && nk in knownRu) || LocalCensorshipAdvisor.isRussianTrack(it, "")
                }.shuffled().take(2)
            val anchorArtists =
                buildList {
                    seedSong?.artists?.firstOrNull()?.name?.takeIf { it.isNotBlank() }?.let(::add)
                    if (cfg.waveLanguage == WaveLanguage.ANY) {
                        addAll(ruAnchors)
                        addAll(foreignAnchors)
                    }
                    addAll(profile.topArtists.shuffled().take(4))
                }.distinctBy { CustomConfigStore.buildArtistKey(it) }.take(4)

            if (anchorArtists.isEmpty() && seedSong == null) return@withContext emptyList()
            val anchorKeys = anchorArtists.mapTo(HashSet()) { CustomConfigStore.buildArtistKey(it) }

            // Канал 1: Яндекс /tracks/{id}/similar от сид-трека и свежих лайков (распространение лайков)
            val likeSeedTrackIds =
                buildList {
                    seedSong?.let { s ->
                        s.id.takeIf { it.startsWith("ym_") && !it.startsWith("ym_alb_") }?.removePrefix("ym_")
                            ?: TrackBindingCache.get(s.id, s.artists.joinToString(", ") { it.name }, s.title)?.yandexId
                    }?.let(::add)
                    collectRecentLocalSeedCandidates(cfg, limit = 10).forEach { seed ->
                        val ymId =
                            seed.id.takeIf { it.startsWith("ym_") && !it.startsWith("ym_alb_") }?.removePrefix("ym_")
                                ?: TrackBindingCache.get(seed.id, seed.artist, seed.title)?.yandexId
                        if (!ymId.isNullOrBlank()) add(ymId)
                    }
                }.distinct().take(3)

            // Канал 2: Консенсус-граф артистов (Яндекс brief-info + Deezer /related параллельно)
            val consensusNeighbors = LinkedHashMap<String, Pair<String, Int>>()
            val (similarTrackResults, graphResults) =
                coroutineScope {
                    val simTask =
                        async(Dispatchers.IO) {
                            coroutineScope {
                                likeSeedTrackIds
                                    .map { tid -> async(Dispatchers.IO) { yandexProvider.fetchSimilarTracks(tid, limit = 6) } }
                                    .awaitAll()
                                    .flatten()
                            }
                        }
                    val graphTask =
                        async(Dispatchers.IO) {
                            coroutineScope {
                                anchorArtists
                                    .map { artist ->
                                        async(Dispatchers.IO) {
                                            fetchConsensusSimilarArtists(artist, limit = 6, knownRuArtists = knownRu)
                                        }
                                    }.awaitAll()
                                    .flatten()
                            }
                        }
                    simTask.await() to graphTask.await()
                }

            similarTrackResults.forEach { t ->
                addRecall(
                    artist = t.artist,
                    title = t.title,
                    isTrackSimilarToLike = true,
                    consensusSources = 1,
                    channelTag = "похож на лайк",
                )
            }

            graphResults.forEach { (neighborName, srcCount) ->
                val nk = CustomConfigStore.buildArtistKey(neighborName)
                if (nk.length < 2 || configStore.isArtistAutoMuted(neighborName)) return@forEach
                val prev = consensusNeighbors[nk]
                consensusNeighbors[nk] =
                    if (prev == null) {
                        neighborName to srcCount
                    } else {
                        prev.first to (prev.second + srcCount).coerceAtMost(4)
                    }
            }

            val topNeighbors =
                consensusNeighbors.values
                    .sortedByDescending { it.second }
                    .take(8)
            val neighborSourceCountByKey =
                topNeighbors.associate { (name, cnt) -> CustomConfigStore.buildArtistKey(name) to cnt }

            // Каналы 3, 4, 5: топ-треки соседей, радио Deezer и более глубокие треки якорных артистов
            val foreignOk = !CustomHttp.isForeignNetworkDegraded()
            val (neighborTrackPairs, radioTracks, anchorTracks) =
                coroutineScope {
                    val nTask =
                        async(Dispatchers.IO) {
                            coroutineScope {
                                topNeighbors
                                    .map { (art, srcCnt) ->
                                        async(Dispatchers.IO) {
                                            fetchGraphArtistTopTracks(art, limit = 4, knownRuArtists = knownRu)
                                                .map { it to srcCnt }
                                        }
                                    }.awaitAll()
                                    .flatten()
                            }
                        }
                    val rTask =
                        async(Dispatchers.IO) {
                            if (!foreignOk) {
                                emptyList()
                            } else {
                                coroutineScope {
                                    anchorArtists
                                        .take(2)
                                        .map { art -> async(Dispatchers.IO) { deezerClient.fetchArtistRadio(art, limit = 10) } }
                                        .awaitAll()
                                        .flatten()
                                }
                            }
                        }
                    val aTask =
                        async(Dispatchers.IO) {
                            if (cfg.waveCharacter == WaveCharacter.DISCOVERY) {
                                emptyList()
                            } else {
                                coroutineScope {
                                    anchorArtists
                                        .take(3)
                                        .map { art -> async(Dispatchers.IO) { fetchGraphArtistTopTracks(art, limit = 4, knownRuArtists = knownRu) } }
                                        .awaitAll()
                                        .flatten()
                                }
                            }
                        }
                    Triple(nTask.await(), rTask.await(), aTask.await())
                }

            neighborTrackPairs.forEach { (sug, srcCnt) ->
                addRecall(
                    artist = sug.artist,
                    title = sug.title,
                    consensusSources = srcCnt,
                    channelTag = if (srcCnt >= 2) "консенсус-граф" else "похожий артист",
                )
            }
            radioTracks.forEach { rt ->
                addRecall(
                    artist = rt.artist,
                    title = rt.title,
                    isFromArtistRadio = true,
                    consensusSources = 1,
                    channelTag = "радио Deezer",
                )
            }
            anchorTracks.forEach { at ->
                addRecall(
                    artist = at.artist,
                    title = at.title,
                    isAnchorArtist = true,
                    consensusSources = 1,
                    channelTag = "ядро вкуса",
                )
            }

            if (entriesByKey.isEmpty()) return@withContext emptyList()

            val recallByKey = entriesByKey.toMap()
            val scoredSuggestions =
                entriesByKey.values
                    .map { entry ->
                        val aKey = CustomConfigStore.buildArtistKey(entry.suggestion.artist)
                        val stat = cfg.localArtistStats[aKey]
                        val rep = cfg.artistReputation[aKey]
                        val tasteScore = if (stat != null) WaveTasteModel.computeArtistScore(stat, rep) else 0.0
                        val signal =
                            WaveCandidateSignal(
                                artistKey = aKey,
                                titleKey = CustomConfigStore.buildCanonicalTrackKey(entry.suggestion.artist, entry.suggestion.title),
                                isAnchorArtist = entry.isAnchorArtist || aKey in anchorKeys,
                                multiSourceCount = maxOf(entry.consensusSources, neighborSourceCountByKey[aKey] ?: 1),
                                isTrackSimilarToLike = entry.isTrackSimilarToLike,
                                isFromArtistRadio = entry.isFromArtistRadio,
                                artistTasteScore = tasteScore,
                                isLowWeightArtist = rep?.isLowWeight == true,
                                isPlayedRecently = configStore.isTrackInRecentCooldown(entry.suggestion.artist, entry.suggestion.title),
                                channelTag = entry.channelTag,
                            )
                        val scored =
                            WaveTasteModel.scoreWaveCandidate(
                                signal = signal,
                                character = cfg.waveCharacter,
                                jitterFactor = 0.94 + kotlin.random.Random.nextDouble() * 0.14,
                            )
                        Triple(entry.suggestion, scored.score, scored.reason)
                    }.sortedByDescending { it.second }

            val reasonByKey =
                scoredSuggestions.associate { (sug, _, reason) ->
                    CustomConfigStore.buildCanonicalTrackKey(sug.artist, sug.title) to reason
                }
            val filtered =
                filterSuggestionsByFeedback(
                    scoredSuggestions.map { it.first },
                    respectPlayedCooldown = true,
                )
            val resolved = resolveSuggestionsToSongs(filtered, maxResults = limit)
            val cleanSongs =
                filterSongsByFeedback(resolved, respectSessionSkips = true, respectPlayedCooldown = true)
                    .filter { song ->
                        val art = song.artists.joinToString(", ") { it.name }.trim()
                        val k = CustomConfigStore.buildCanonicalTrackKey(art, song.title)
                        song.id !in excludeIds && (k.isBlank() || k !in excludeTrackKeys)
                    }.map(::withFallbackCover)

            val diversified = diversifyWaveSongs(songs = cleanSongs, cfg = cfg)
            val bpmById =
                if (cfg.autoMixEnabled && diversified.size > 2) {
                    resolveBatchBpmsForDjQueue(diversified)
                } else {
                    emptyMap()
                }
            val smoothed =
                WaveTasteModel.smoothSequenceByEnergyAndArtist(
                    items = diversified,
                    artistKeyOf = { it.primaryArtistKey() },
                    bpmOf = {
                        com.metrolist.android.custom.automix.AutoMixAnalyzerService
                            .getSignature(it.id)
                            ?.primaryBpm
                            ?.toDouble()
                            ?: bpmById[it.id]
                    },
                    keyOf = { com.metrolist.android.custom.automix.AutoMixAnalyzerService.getSignature(it.id)?.primaryKey },
                    djAutoMixMode = cfg.autoMixEnabled,
                )
            if (smoothed.isNotEmpty()) {
                val topReasons =
                    smoothed
                        .mapNotNull { song ->
                            val art = song.artists.joinToString(", ") { it.name }.trim()
                            val k = CustomConfigStore.buildCanonicalTrackKey(art, song.title)
                            reasonByKey[k] ?: recallByKey[k]?.channelTag
                        }.distinct()
                        .take(3)
                        .joinToString(", ")
                ResolverDiagnostics.recordWavePick(
                    artist = "Wave 2.0",
                    title = "${smoothed.size} треков",
                    reason = topReasons.ifBlank { "консенсус-граф + 3-оконный вкус" },
                )
            }
            smoothed
        }

    /**
     * Гостевой фолбэк волны без входа в Яндекс / VK / Gemini:
     * собирает воспроизводимый поток из SoundCloud (работает без входа и без VPN),
     * публичного графа Яндекса и каталожных чартов (Яндекс / Deezer).
     */
    private suspend fun generateGuestWaveFallbackSongs(
        cfg: CustomAppConfig,
        excludeIds: Set<String>,
        excludeTrackKeys: Set<String>,
        limit: Int,
    ): List<SongItem> =
        withContext(Dispatchers.IO) {
            val minDurSec = cfg.minWaveTrackDurationSec
            val seenIds = HashSet<String>(excludeIds)
            val seenKeys = HashSet<String>(excludeTrackKeys)
            val out = ArrayList<SongItem>(limit)

            fun tryAppend(tracks: List<ExternalCatalogTrack>) {
                for (t in tracks) {
                    if (out.size >= limit) break
                    if (LocalCensorshipAdvisor.isAiSlopTrack(t.artist, t.title)) continue
                    if (WaveQualityValidator.isSkitOrNonTrack(t.title, t.durationSec, minDurationSec = minDurSec)) continue
                    if (cfg.waveLanguage != WaveLanguage.ANY &&
                        !WaveQualityValidator.matchesLanguageFilter(t.artist, t.title, cfg.waveLanguage)
                    ) {
                        continue
                    }
                    if (configStore.isTrackDisliked(t.artist, t.title)) continue
                    if (configStore.isArtistSuppressed(t.artist)) continue
                    val song = withFallbackCover(t.toSongItem())
                    if (song.id.isBlank() || song.id in seenIds) continue
                    val key = CustomConfigStore.buildCanonicalTrackKey(t.artist, t.title)
                    if (key.isNotBlank() && key in seenKeys) continue
                    if (!isCandidateFeedbackClean(song, respectPlayedCooldown = true)) continue
                    seenIds.add(song.id)
                    if (key.isNotBlank()) seenKeys.add(key)
                    out.add(song)
                }
            }

            val seedArtists = collectLocalSeedArtists(cfg)
            val (scFeed, yandexPublic) =
                coroutineScope {
                    val scTask =
                        async(Dispatchers.IO) {
                            runCatching {
                                HybridStreamResolver.getSoundCloudProvider()?.fetchHomeFeed(limit = 16)?.getOrNull()
                            }.getOrNull()
                        }
                    val ymTask =
                        async(Dispatchers.IO) {
                            runCatching {
                                yandexProvider.fetchPublicGraphWaveBatch(
                                    seedArtists = seedArtists,
                                    character = cfg.waveCharacter,
                                    language = cfg.waveLanguage,
                                    limit = (limit + 6).coerceAtMost(24),
                                ).getOrNull()
                            }.getOrNull()
                        }
                    scTask.await() to ymTask.await()
                }

            val yandexTracks =
                yandexPublic?.tracks.orEmpty().map { t ->
                    ExternalCatalogTrack(
                        source = "yandex",
                        externalId = "ym_${t.trackId}",
                        artist = t.artist,
                        title = t.title,
                        durationSec = t.durationSec,
                        coverUrl = t.coverUrl,
                        isExplicit = t.isExplicit,
                    )
                }
            val scTracks =
                scFeed?.let { f ->
                    (f.trending + f.topChart + f.hipHop + f.electronicPhonk + f.chillNight).shuffled()
                }.orEmpty()
            val snap = CustomCatalogProvider.homeSnapshot.value
            val chartTracks = (snap.yandexChart + snap.deezerChart + snap.releaseRadar).shuffled()

            // Если нет токенов Яндекса и VK — даём приоритет SoundCloud (играет без логина и без VPN), перемешивая с каталогом
            val noAccounts = cfg.yandexToken.isBlank() && cfg.vkToken.isBlank()
            if (noAccounts) {
                val mixed =
                    buildList {
                        val maxLen = maxOf(scTracks.size, yandexTracks.size)
                        for (i in 0 until maxLen) {
                            if (i < scTracks.size) add(scTracks[i])
                            if (i < yandexTracks.size) add(yandexTracks[i])
                        }
                    }
                tryAppend(mixed)
                if (out.size < limit) tryAppend(chartTracks)
            } else {
                tryAppend(yandexTracks.shuffled())
                if (out.size < limit) tryAppend(scTracks)
                if (out.size < limit) tryAppend(chartTracks)
            }

            diversifyWaveSongs(songs = out, cfg = cfg).take(limit)
        }

    /**
     * Консенсус-граф похожих артистов (Wave 2.0 / Post-Radio):
     * опрашивает Яндекс `brief-info` и Deezer `/related` параллельно (пропускает Deezer при деградации зарубежной сети).
     * Возвращает пары `(имя, число подтвердивших источников)`, где совпадения обоих графов стоят первыми.
     */
    private suspend fun fetchConsensusSimilarArtists(
        artist: String,
        limit: Int,
        knownRuArtists: Set<String> = emptySet(),
    ): List<Pair<String, Int>> =
        withContext(Dispatchers.IO) {
            val foreignOk = !CustomHttp.isForeignNetworkDegraded()
            val norm = CustomConfigStore.buildArtistKey(artist)
            val isRu = (norm.isNotBlank() && norm in knownRuArtists) || LocalCensorshipAdvisor.isRussianTrack(artist, "")
            val (fromYandex, fromDeezer) =
                coroutineScope {
                    val ymTask =
                        async(Dispatchers.IO) {
                            runCatching { yandexProvider.fetchSimilarArtists(artist, limit = limit) }.getOrDefault(emptyList())
                        }
                    val dzTask =
                        async(Dispatchers.IO) {
                            if (!foreignOk) {
                                emptyList()
                            } else {
                                runCatching { deezerClient.fetchRelatedArtists(artist, limit = limit) }.getOrDefault(emptyList())
                            }
                        }
                    ymTask.await() to dzTask.await()
                }

            val counts = LinkedHashMap<String, Pair<String, Int>>()
            fun addAll(list: List<String>) {
                val seenInSource = HashSet<String>()
                for (name in list) {
                    val key = CustomConfigStore.buildArtistKey(name)
                    if (key.length < 2 || !seenInSource.add(key)) continue
                    val prev = counts[key]
                    counts[key] = if (prev == null) name to 1 else prev.first to (prev.second + 1)
                }
            }
            if (isRu) {
                addAll(fromYandex)
                addAll(fromDeezer)
            } else {
                addAll(fromDeezer)
                addAll(fromYandex)
            }
            counts.values
                .sortedByDescending { it.second }
                .take(limit)
        }

    /** Граф похожих артистов: консенсус Яндекса и Deezer с приоритетом подтверждённых обоими источниками. */
    private suspend fun fetchGraphSimilarArtists(
        artist: String,
        limit: Int,
        knownRuArtists: Set<String> = emptySet(),
    ): List<String> = fetchConsensusSimilarArtists(artist, limit, knownRuArtists).map { it.first }

    /** Популярные треки артиста из Яндекса (РУ) или Deezer (зарубежка) без ключей. */
    private suspend fun fetchGraphArtistTopTracks(
        artist: String,
        limit: Int,
        knownRuArtists: Set<String> = emptySet(),
    ): List<AiTrackSuggestion> {
        val norm = CustomConfigStore.buildArtistKey(artist)
        val isRu = (norm.isNotBlank() && norm in knownRuArtists) || LocalCensorshipAdvisor.isRussianTrack(artist, "")
        return if (isRu) {
            val fromYandex = yandexProvider.fetchArtistTopTracks(artist, limit = limit)
            if (fromYandex.isNotEmpty()) fromYandex else deezerClient.fetchArtistTopTracks(artist, limit = limit)
        } else {
            val fromDeezer = deezerClient.fetchArtistTopTracks(artist, limit = limit)
            if (fromDeezer.isNotEmpty()) fromDeezer else yandexProvider.fetchArtistTopTracks(artist, limit = limit)
        }
    }

    private fun SongItem.primaryArtistKey(): String =
        CustomConfigStore.buildArtistKey(artists.joinToString(", ") { it.name }.trim())

    private fun filterByEraFreshness(
        candidates: List<ResolvedWaveCandidate>,
        strictEra: WaveEra,
    ): List<ResolvedWaveCandidate> {
        if (strictEra == WaveEra.ANY) {
            return candidates
        }
        // Для FRESH / MODERN / RETRO / Y2000S / Y90S никогда не возвращаем knownStale
        val nonStale = candidates.filterNot { it.knownStale }
        val verified = nonStale.filter { it.verifiedFresh }
        val unknown = nonStale.filterNot { it.verifiedFresh }
        return if (strictEra == WaveEra.FRESH) {
            // В «Свежем» (<= 1 года) не подмешиваем треки без подтверждённой даты, пока есть хоть один проверенный свежий
            verified.ifEmpty { unknown }
        } else {
            verified + unknown
        }
    }

    /**
     * Разнообразит очередь с учётом:
     * - Пост-валидации языка (RUSSIAN / FOREIGN / INSTRUMENTAL);
     * - Исключения частых/ядровых артистов при WaveCharacter.DISCOVERY;
     * - Баланса ~50/50 РУ / зарубежка при `WaveLanguage.ANY`;
     * - Квот свежести (25% РУ до 2 лет + 25% зарубежка до 2 лет при `WaveEra.ANY`, 100% до 1 года при `FRESH`, до 5 лет при `MODERN`, 90-е/2000-е/Ретро);
     * - Ограничения на повторы одного артиста подряд и максимум 2 трека артиста в окне из 8.
     */
    private fun diversifyWaveCandidates(
        candidates: List<ResolvedWaveCandidate>,
        cfg: CustomAppConfig,
        strictEra: WaveEra,
        previousArtistKey: String? = null,
        enforceStrictLanguageBalance: Boolean = cfg.waveLanguage == WaveLanguage.ANY,
        initialRuCount: Int = 0,
        initialForeignCount: Int = 0,
        targetTotalCount: Int? = null,
    ): List<SongItem> {
        val langFiltered =
            candidates.filter { cand ->
                val art = cand.song.artists.joinToString(", ") { it.name }.trim()
                WaveQualityValidator.matchesLanguageFilter(art, cand.song.title, cfg.waveLanguage)
            }
        if (langFiltered.isEmpty()) return emptyList()

        val eraFiltered = filterByEraFreshness(langFiltered, strictEra)
        if (eraFiltered.isEmpty()) return emptyList()
        if (eraFiltered.size <= 2) return eraFiltered.map { it.song }

        val likedIds = SongLikeState.likedSongIds
        val likedKeys =
            cfg.likedTracksBackup
                .mapTo(HashSet()) { CustomConfigStore.buildTrackKey(it.artist, it.title) }

        val coreKnownArtistKeys: Set<String> =
            if (cfg.waveCharacter == WaveCharacter.DISCOVERY) {
                buildSet {
                    cfg.localArtistStats.entries
                        .filter { it.value.plays >= 2 || it.value.likes >= 1 || it.value.completes >= 1 }
                        .forEach { add(it.key) }
                    val extCounts = HashMap<String, Int>()
                    (cfg.likedTracksBackup + cfg.externalTasteProfile).forEach { item ->
                        CustomConfigStore.splitArtistNames(item.artist).forEach { single ->
                            val k = CustomConfigStore.buildArtistKey(single)
                            if (k.isNotBlank()) extCounts[k] = (extCounts[k] ?: 0) + 1
                        }
                    }
                    extCounts.filterValues { it >= 2 }.keys.forEach(::add)
                }
            } else {
                emptySet()
            }

        val maxFamiliar =
            when (cfg.waveCharacter) {
                WaveCharacter.FAVORITE -> maxOf(3, eraFiltered.size / 2)
                WaveCharacter.DISCOVERY -> 0
                else -> maxOf(1, eraFiltered.size / 5)
            }

        var familiarKept = 0
        val usable =
            eraFiltered.filter { cand ->
                val art = cand.song.artists.joinToString(", ") { it.name }.trim()
                if (cfg.waveCharacter == WaveCharacter.DISCOVERY &&
                    WaveQualityValidator.isCoreKnownArtist(art, coreKnownArtistKeys)
                ) {
                    return@filter false
                }
                val tKey = CustomConfigStore.buildTrackKey(art, cand.song.title)
                val isLiked = cand.song.id in likedIds || (tKey.isNotBlank() && tKey in likedKeys)
                if (!isLiked) {
                    true
                } else if (familiarKept < maxFamiliar) {
                    familiarKept += 1
                    true
                } else {
                    false
                }
            }.ifEmpty { eraFiltered }

        val freshRu =
            usable
                .filter { it.isRu && (it.verifiedFresh || (it.isFreshSlot && !it.knownStale)) }
                .shuffled()
                .toMutableList()
        val freshForeign =
            usable
                .filter { !it.isRu && (it.verifiedFresh || (it.isFreshSlot && !it.knownStale)) }
                .shuffled()
                .toMutableList()
        val usedIds = (freshRu + freshForeign).mapTo(HashSet()) { it.song.id }
        val otherRu = usable.filter { it.isRu && it.song.id !in usedIds }.shuffled().toMutableList()
        val otherForeign = usable.filter { !it.isRu && it.song.id !in usedIds }.shuffled().toMutableList()

        val result = mutableListOf<SongItem>()

        fun lastArtistKey(): String? =
            result.lastOrNull()?.primaryArtistKey()?.takeIf { it.isNotBlank() } ?: previousArtistKey

        fun canAddRespectingWindow(
            song: SongItem,
            forbidConsecutive: Boolean,
        ): Boolean {
            val key = song.primaryArtistKey()
            if (key.isBlank()) return true
            if (forbidConsecutive && lastArtistKey() == key) return false
            val recentWindow = result.takeLast(8)
            return recentWindow.count { it.primaryArtistKey() == key } < 2
        }

        fun pickFrom(pool: MutableList<ResolvedWaveCandidate>): SongItem? {
            if (pool.isEmpty()) return null
            val strictIdx = pool.indexOfFirst { canAddRespectingWindow(it.song, forbidConsecutive = true) }
            if (strictIdx >= 0) return pool.removeAt(strictIdx).song
            val windowIdx = pool.indexOfFirst { canAddRespectingWindow(it.song, forbidConsecutive = false) }
            if (windowIdx >= 0) return pool.removeAt(windowIdx).song
            return null
        }

        fun pickFromAny(vararg pools: MutableList<ResolvedWaveCandidate>): SongItem? {
            for (p in pools) {
                pickFrom(p)?.let { return it }
            }
            return null
        }

        val balanceBothLanguages = enforceStrictLanguageBalance && cfg.waveLanguage == WaveLanguage.ANY
        val availRu = freshRu.size + otherRu.size
        val availForeign = freshForeign.size + otherForeign.size
        val hasBothSides = (availRu + initialRuCount > 0) && (availForeign + initialForeignCount > 0)

        if (balanceBothLanguages && hasBothSides) {
            // Гарантируем ровную долю 50/50 по объёму выборки, но без искусственного чередования «через один»
            val maxBalancedTotal = minOf(initialRuCount + availRu, initialForeignCount + availForeign)
            val desiredEach =
                targetTotalCount?.let { total ->
                    minOf(maxBalancedTotal, (total + 1) / 2)
                } ?: maxBalancedTotal
            var ruRemaining = (desiredEach - initialRuCount).coerceIn(0, availRu)
            var foreignRemaining = (desiredEach - initialForeignCount).coerceIn(0, availForeign)
            if (targetTotalCount != null && targetTotalCount % 2 != 0 &&
                (initialRuCount + initialForeignCount + ruRemaining + foreignRemaining) > targetTotalCount
            ) {
                if (foreignRemaining > ruRemaining) {
                    foreignRemaining -= 1
                } else if (ruRemaining > 0) {
                    ruRemaining -= 1
                }
            }

            var ruTakenCount = 0
            var foreignTakenCount = 0
            var lastWasRu: Boolean? = null
            var consecutiveSameLang = 0

            fun takeRu(): SongItem? {
                if (ruRemaining <= 0) return null
                // ~25% свежих релизов (каждый 4-й слот), остальные 75% — любых годов
                val wantFresh = strictEra == WaveEra.FRESH || (ruTakenCount % 4 == 1)
                val picked =
                    if (wantFresh) {
                        pickFromAny(freshRu, otherRu)
                    } else {
                        pickFromAny(otherRu, freshRu)
                    }
                if (picked != null) {
                    ruRemaining -= 1
                    ruTakenCount += 1
                }
                return picked
            }

            fun takeForeign(): SongItem? {
                if (foreignRemaining <= 0) return null
                val wantFresh = strictEra == WaveEra.FRESH || (foreignTakenCount % 4 == 1)
                val picked =
                    if (wantFresh) {
                        pickFromAny(freshForeign, otherForeign)
                    } else {
                        pickFromAny(otherForeign, freshForeign)
                    }
                if (picked != null) {
                    foreignRemaining -= 1
                    foreignTakenCount += 1
                }
                return picked
            }

            while (ruRemaining > 0 || foreignRemaining > 0) {
                val pickRuSide =
                    when {
                        ruRemaining <= 0 -> false
                        foreignRemaining <= 0 -> true
                        consecutiveSameLang >= 2 && lastWasRu == true -> false
                        consecutiveSameLang >= 2 && lastWasRu == false -> true
                        else -> kotlin.random.Random.nextInt(ruRemaining + foreignRemaining) < ruRemaining
                    }
                val chosen =
                    if (pickRuSide) {
                        takeRu()?.let { it to true } ?: takeForeign()?.let { it to false }
                    } else {
                        takeForeign()?.let { it to false } ?: takeRu()?.let { it to true }
                    } ?: break

                result.add(chosen.first)
                if (lastWasRu == chosen.second) {
                    consecutiveSameLang += 1
                } else {
                    lastWasRu = chosen.second
                    consecutiveSameLang = 1
                }
            }
        } else {
            var singleLangTaken = 0
            while (freshRu.isNotEmpty() || freshForeign.isNotEmpty() || otherRu.isNotEmpty() || otherForeign.isNotEmpty()) {
                val wantFresh = strictEra == WaveEra.FRESH || (singleLangTaken % 4 == 1)
                val picked =
                    if (wantFresh) {
                        pickFromAny(freshRu, freshForeign, otherRu, otherForeign)
                    } else {
                        pickFromAny(otherRu, otherForeign, freshRu, freshForeign)
                    } ?: break
                result.add(picked)
                singleLangTaken += 1
            }
        }

        val desiredKeep =
            (targetTotalCount?.minus(initialRuCount + initialForeignCount) ?: DEFAULT_WAVE_BATCH_SIZE)
                .coerceAtLeast(10)
        val minKeep = minOf(usable.size, desiredKeep)
        val leftovers = (freshRu + freshForeign + otherRu + otherForeign).toMutableList()
        while (result.size < minKeep && leftovers.isNotEmpty()) {
            val nonConsecIdx = leftovers.indexOfFirst { it.song.primaryArtistKey() != lastArtistKey() }
            val picked = if (nonConsecIdx >= 0) leftovers.removeAt(nonConsecIdx) else leftovers.removeAt(0)
            result.add(picked.song)
        }

        return if (result.isNotEmpty()) result else usable.map { it.song }.shuffled()
    }

    private fun diversifyWaveSongs(
        songs: List<SongItem>,
        cfg: CustomAppConfig,
    ): List<SongItem> {
        val candidates =
            songs.map { song ->
                val art = song.artists.joinToString(", ") { it.name }.trim()
                ResolvedWaveCandidate(
                    song = song,
                    isRu = LocalCensorshipAdvisor.isRussianTrack(art, song.title),
                    isFreshSlot = false,
                    verifiedFresh = false,
                    knownStale = false,
                )
            }
        return diversifyWaveCandidates(candidates = candidates, cfg = cfg, strictEra = WaveEra.ANY)
    }

    /**
     * Быстро подтягивает BPM для пачки кандидатов DJ-очереди:
     * сначала из локального кэша `AutoMixAnalyzerService`, затем параллельно (до 4 запросов, бюджет 2.8 с) через `DeezerReferenceClient`.
     */
    private suspend fun resolveBatchBpmsForDjQueue(
        songs: List<SongItem>,
    ): Map<String, Double> {
        if (songs.isEmpty()) return emptyMap()
        val result = ConcurrentHashMap<String, Double>()
        val needNetwork = ArrayList<SongItem>()
        for (song in songs) {
            val cachedBpm =
                com.metrolist.android.custom.automix.AutoMixAnalyzerService
                    .getSignature(song.id)
                    ?.primaryBpm
                    ?.toDouble()
            if (cachedBpm != null && cachedBpm > 40.0) {
                result[song.id] = cachedBpm
            } else {
                needNetwork.add(song)
            }
        }
        if (needNetwork.isEmpty() ||
            !PlaybackNetworkStateStore.current.connected ||
            CustomHttp.isForeignNetworkDegraded()
        ) {
            return result
        }
        val semaphore = Semaphore(4)
        withTimeoutOrNull(2_800L) {
            coroutineScope {
                needNetwork
                    .take(16)
                    .map { song ->
                        async(Dispatchers.IO) {
                            semaphore.withPermit {
                                val artist = song.artists.joinToString(", ") { it.name }.trim()
                                val bpm =
                                    runCatching {
                                        deezerClient.lookupBpmForTrack(
                                            artist = artist,
                                            title = song.title,
                                            fallbackDurationSec = song.duration,
                                        )
                                    }.getOrNull()
                                if (bpm != null && bpm > 40.0) {
                                    result[song.id] = bpm
                                }
                            }
                        }
                    }.awaitAll()
            }
        }
        return result
    }

    /**
     * Упорядочивает пачку треков волны в плавную DJ-цепочку по BPM (±6–10%, включая х2/÷2) и колесу Камелота,
     * когда включён режим `autoMixEnabled`. Если передан `anchorSong`, первый трек пачки подбирается к нему в темп.
     */
    private suspend fun orderSongsForDjAutoMixIfNeeded(
        songs: List<SongItem>,
        cfg: CustomAppConfig,
        anchorSong: SongItem? = null,
    ): List<SongItem> {
        if (!cfg.autoMixEnabled || songs.size <= 2) return songs
        val lookupPool = if (anchorSong != null) listOf(anchorSong) + songs else songs
        val bpmById = resolveBatchBpmsForDjQueue(lookupPool)
        val bpmOf: (SongItem) -> Double? = { song ->
            com.metrolist.android.custom.automix.AutoMixAnalyzerService
                .getSignature(song.id)
                ?.primaryBpm
                ?.toDouble()
                ?: bpmById[song.id]
        }
        val keyOf: (SongItem) -> com.metrolist.android.custom.automix.CamelotKey? = { song ->
            com.metrolist.android.custom.automix.AutoMixAnalyzerService
                .getSignature(song.id)
                ?.primaryKey
        }
        if (anchorSong != null && songs.none { it.id == anchorSong.id }) {
            val anchored =
                WaveTasteModel.smoothSequenceByEnergyAndArtist(
                    items = listOf(anchorSong) + songs,
                    artistKeyOf = { it.primaryArtistKey() },
                    bpmOf = bpmOf,
                    keyOf = keyOf,
                    djAutoMixMode = true,
                )
            return anchored.drop(1)
        }
        return WaveTasteModel.smoothSequenceByEnergyAndArtist(
            items = songs,
            artistKeyOf = { it.primaryArtistKey() },
            bpmOf = bpmOf,
            keyOf = keyOf,
            djAutoMixMode = true,
        )
    }

    private fun youtubeFallbackThumbnail(videoId: String): String? {
        if (videoId.length != 11) return null
        if (videoId.startsWith("ym_") || videoId.startsWith("vk_") || videoId.startsWith("dz_") || videoId.startsWith("local_")) return null
        if (!videoId.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
        return "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
    }

    private fun withFallbackCover(song: SongItem): SongItem {
        val cachedHd = ResolverDiagnostics.hdCoverFor(song.id)
        if (!cachedHd.isNullOrBlank()) return song.copy(thumbnail = cachedHd)
        if (!song.thumbnail.isNullOrBlank() && song.thumbnail != CustomMascotAssets.fallbackCoverUri) return song
        val ytThumb = youtubeFallbackThumbnail(song.id)
        if (!ytThumb.isNullOrBlank()) return song.copy(thumbnail = ytThumb)
        val fallback = CustomMascotAssets.fallbackCoverUri ?: return song
        return song.copy(thumbnail = fallback)
    }

    private fun LikedTrackBackup.toStarterSongItem(): SongItem? {
        if (title.isBlank() || id.isBlank()) return null
        SongLikeState.likedSongs
            .firstOrNull { it.id == id && !it.thumbnail.isNullOrBlank() && it.thumbnail != CustomMascotAssets.fallbackCoverUri }
            ?.let { return it }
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
        val resolvedThumbnail =
            thumbnail?.takeIf { it.isNotBlank() && it != CustomMascotAssets.fallbackCoverUri }
                ?: ResolverDiagnostics.hdCoverFor(id)
                ?: youtubeFallbackThumbnail(id)
                ?: CustomMascotAssets.fallbackCoverUri
        return SongItem(
            id = id,
            title = title,
            thumbnail = resolvedThumbnail,
            artists = parsedArtists,
            album = null,
        )
    }

    private fun buildWavePrompt(
        cfg: CustomAppConfig,
        seedSong: SongItem?,
        profile: StructuredTasteProfile,
        vibeCluster: SessionVibeCluster? = null,
        avoidClusterFamilies: List<String> = emptyList(),
        pivotVibe: Boolean,
        isManualPivot: Boolean = false,
        softNudge: Boolean = false,
        requestCount: Int = DEFAULT_WAVE_BATCH_SIZE,
        liveFreshHints: List<AiTrackSuggestion> = emptyList(),
        recentQueueLabels: List<String> = emptyList(),
    ): String {
        val nowMs = System.currentTimeMillis()
        val fmt = SimpleDateFormat("yyyy-MM", Locale.US)
        val todayStr = fmt.format(Date(nowMs))
        val oneYearAgoStr = fmt.format(Date(nowMs - FRESH_MAX_AGE_DAYS * DAY_MS))
        val twoYearsAgoStr = fmt.format(Date(nowMs - ANY_FRESH_QUOTA_MAX_AGE_DAYS * DAY_MS))
        val fiveYearsAgoStr = fmt.format(Date(nowMs - MODERN_MAX_AGE_DAYS * DAY_MS))
        val ruTarget = requestCount / 2
        val foreignTarget = requestCount - ruTarget

        return buildString {
            appendLine("Текущая дата: $todayStr.")
            if (seedSong != null) {
                val seedArtist = seedSong.artists.joinToString(", ") { it.name }.trim()
                appendLine("Собери радио-волну, развивающую трек: \"$seedArtist — ${seedSong.title}\".")
                appendLine("Сохраняй то же звучание, темп (BPM), бас, подачу вокала и настроение, но добавляй органичные свежие треки.")
            } else {
                appendLine("Ты — точный музыкальный куратор (как «Моя волна» в Яндекс.Музыке, но с органичной зарубежкой и свежаком). Собери единый цельный поток В ОДНОМ жанре и энергетике без скачков.")
                appendLine("Характер волны: ${cfg.waveCharacter.promptHint}.")
                appendLine("Эпоха: ${cfg.waveEra.promptHint}.")
                appendLine("Язык: ${cfg.waveLanguage.promptHint}.")
                appendLine("Настроение: ${cfg.waveMood.promptHint}.")
            }

            if (vibeCluster != null && seedSong == null) {
                appendLine()
                appendLine("ЗАФИКСИРОВАННЫЙ ЖАНРОВЫЙ СРЕЗ СЕССИИ (СТРОГИЙ КОРИДОР — НЕ ВЫХОДИ ЗА ЕГО ПРЕДЕЛЫ ВСЮ ПАЧКУ):")
                val rawTagNote =
                    if (vibeCluster.rawGenres.isNotEmpty()) {
                        " (теги каталога: ${vibeCluster.rawGenres.joinToString(", ")})"
                    } else {
                        ""
                    }
                appendLine("• Целевой жанр и вайб: ${vibeCluster.genreFamily}$rawTagNote.")
                if (vibeCluster.anchorTrackLabels.isNotEmpty()) {
                    appendLine("• Опорные треки ЭТОГО среза из лайков пользователя (ориентируйся именно на их звук и темп, НЕ копируй обратно): ${vibeCluster.anchorTrackLabels.joinToString("; ")}.")
                }
                if (vibeCluster.anchorArtists.isNotEmpty()) {
                    appendLine("• Опорные артисты ЭТОГО среза: ${vibeCluster.anchorArtists.joinToString(", ")}.")
                }
                if (vibeCluster.similarArtists.isNotEmpty()) {
                    appendLine("• Реальные похожие артисты из графа каталога для ЭТОГО среза (отличная опора для РУ-слотов и соседней сцены): ${vibeCluster.similarArtists.joinToString(", ")}.")
                }
                val hasPostPunk = vibeCluster.rawGenres.any { it.contains("postpunk") || it.contains("punk") }
                val hasPhonk = vibeCluster.rawGenres.any { it.contains("phonk") }
                val forbidden =
                    buildList {
                        if (!hasPostPunk) add("постпанк/колдвейв")
                        if (!hasPhonk) add("фонк/мемфис-фонк")
                        add("шансон")
                        add("случайную радио-попсу")
                    }.joinToString(", ")
                appendLine("• СТРОГИЙ ЗАПРЕТ ЖАНРОВЫХ ПРЫЖКОВ: каждый трек в пачке (и русский, и зарубежный!) обязан строго попадать в «${vibeCluster.genreFamily}» по темпу (BPM), продакшену и подаче. КАТЕГОРИЧЕСКИ НЕ подмешивай $forbidden или треки из других жанров пользователя.")
            }

            if (pivotVibe) {
                appendLine()
                val avoidNote =
                    if (avoidClusterFamilies.isNotEmpty()) {
                        " НЕ возвращайся к жанрам, которые пользователь только что перелистнул: ${avoidClusterFamilies.joinToString(", ")}."
                    } else {
                        ""
                    }
                if (isManualPivot) {
                    appendLine("ВАЖНЫЙ ПОВОРОТ ВОЛНЫ: пользователь вручную развернул волну двойным тапом — держи ТОЛЬКО новый зафиксированный срез выше.$avoidNote")
                } else {
                    appendLine("ВАЖНЫЙ ПОВОРОТ ВОЛНЫ: пользователь пропустил несколько треков подряд — держи ТОЛЬКО новый зафиксированный срез выше.$avoidNote")
                }
            }

            val recentSkipsForDrift =
                synchronized(sessionLock) { recentQuickSkipLabels.toList() }
                    .ifEmpty {
                        sessionSkippedUntilMs
                            .filterValues { it > nowMs }
                            .keys
                            .mapNotNull { sessionSkippedLabels[it] }
                            .take(4)
                    }
                    .take(4)

            if (softNudge && !pivotVibe) {
                appendLine()
                val skippedLine =
                    if (recentSkipsForDrift.isNotEmpty()) {
                        " (только что пролистаны: ${recentSkipsForDrift.joinToString("; ")})"
                    } else {
                        ""
                    }
                appendLine("ПЛАВНАЯ ДОКРУТКА ВНУТРИ ЖАНРА (НЕ КАРДИНАЛЬНЫЙ РАЗВОРОТ): пользователь пролистал подряд 2–3 трека$skippedLine, но НЕ разворачивал волну. ОСТАВЬ зафиксированный жанровый срез выше, НЕ прыгай в другой жанр — просто плавно докрути оттенок внутри этого же жанра: чуть смени темп/энергетику, подачу вокала или перейди к другим артистам этого же среза, уводя звук подальше от пролистанных треков.")
            }

            WaveTasteModel
                .buildSessionDriftHint(
                    recentPositives = profile.sessionPositiveTracks,
                    recentQuickSkips = recentSkipsForDrift,
                    pivotVibe = pivotVibe,
                )?.let { driftHint ->
                    appendLine()
                    appendLine("SESSION DRIFT (микро-вайб текущей сессии): $driftHint.")
                }

            if (profile.isNotEmpty) {
                appendLine()
                if (vibeCluster != null && seedSong == null) {
                    appendLine("ДОПОЛНИТЕЛЬНЫЙ КОНТЕКСТ ВКУСА (только для понимания уровня продакшена и эстетики, приоритет — строго у ЗАФИКСИРОВАННОГО СРЕЗА выше):")
                    if (profile.topArtists.isNotEmpty()) {
                        appendLine("• Общие любимые артисты: ${profile.topArtists.take(8).joinToString(", ")}.")
                    }
                } else {
                    appendLine("АКТУАЛЬНЫЙ ПРОФИЛЬ ВКУСА (используй как точный эталон поджанра, продакшена и энергии, НЕ копируй эти треки обратно):")
                    if (profile.coreRecentTracks.isNotEmpty()) {
                        appendLine("• Свежие любимые и недавние треки: ${profile.coreRecentTracks.joinToString("; ")}.")
                    }
                    if (profile.topArtists.isNotEmpty()) {
                        appendLine("• Ядро любимых артистов: ${profile.topArtists.joinToString(", ")}.")
                    }
                    if (profile.graphNeighborHints.isNotEmpty()) {
                        appendLine("• Близкие соседи по сцене и фитам (для слота «новое для тебя», НЕ нарушая баланс по языку): ${profile.graphNeighborHints.joinToString(", ")}.")
                    }
                }
            }

            if (seedSong == null && cfg.waveEra == WaveEra.FRESH && liveFreshHints.isNotEmpty()) {
                val hintLine = liveFreshHints.joinToString("; ") { "${it.artist} - ${it.title}" }
                appendLine()
                appendLine("АКТУАЛЬНЫЕ СВЕЖИЕ РЕЛИЗЫ КАТАЛОГА ЗА ПОСЛЕДНИЙ ГОД (отбери ТОЛЬКО те, что совпадают с зафиксированным жанром, и дополни другими реальными релизами строго с $oneYearAgoStr по $todayStr): $hintLine.")
            }

            appendLine()
            appendLine(WaveTasteModel.buildDiscoveryLadderDirective(cfg.waveCharacter))

            if (seedSong == null) {
                val clusterDesc = vibeCluster?.genreFamily ?: "ядра вкуса"
                when (cfg.waveEra) {
                    WaveEra.FRESH -> {
                        appendLine("СТРОГАЯ СВЕЖЕСТЬ (до 1 года): 100% треков должны быть выпущены строго в период с $oneYearAgoStr по $todayStr. Ставь \"fresh\":true. НИКАКИХ хитов старше 12 месяцев!")
                    }
                    WaveEra.MODERN -> {
                        appendLine("СОВРЕМЕННОЕ (до 5 лет): 100% треков должны быть выпущены в период с $fiveYearsAgoStr по $todayStr. НЕ добавляй треки старше 5 лет!")
                    }
                    WaveEra.ANY -> {
                        if (cfg.waveLanguage == WaveLanguage.ANY) {
                            val freshRuTarget = (ruTarget / 4).coerceAtLeast(1)
                            val freshForeignTarget = (foreignTarget / 4).coerceAtLeast(1)
                            val otherRuTarget = ruTarget - freshRuTarget
                            val otherForeignTarget = foreignTarget - freshForeignTarget
                            appendLine("КВОТЫ БАЛАНСА И СВЕЖЕСТИ (СТРОГО ОБЯЗАТЕЛЬНО): из $requestCount треков выдай РОВНО $ruTarget русскоязычных и $foreignTarget зарубежных (50/50 в естественном перемешанном порядке) СТРОГО внутри жанра «$clusterDesc»:")
                            appendLine("• $freshRuTarget — свежие русские релизы не старше 2 лет (с $twoYearsAgoStr по $todayStr, ставь \"fresh\":true);")
                            appendLine("• $freshForeignTarget — свежие зарубежные релизы не старше 2 лет (с $twoYearsAgoStr по $todayStr, ставь \"fresh\":true);")
                            appendLine("• $otherRuTarget — русские треки любых годов строго под «$clusterDesc» (\"fresh\":false);")
                            appendLine("• $otherForeignTarget — зарубежные треки любых годов строго под «$clusterDesc» (\"fresh\":false).")
                            appendLine("Зарубежные слоты подбирай строго как западный аналог именно «$clusterDesc» по темпу и звуку, а НЕ случайный поп, рок, постпанк или фонк.")
                        } else {
                            appendLine("КВОТА СВЕЖЕСТИ: ~25% треков должны быть свежими релизами не старше 2 лет (с $twoYearsAgoStr по $todayStr, ставь \"fresh\":true), остальные ~75% — треки любых годов под вкус (\"fresh\":false).")
                        }
                    }
                    else -> Unit
                }

                if (cfg.waveLanguage == WaveLanguage.ANY && cfg.waveEra != WaveEra.ANY) {
                    appendLine("По языку (СТРОГО ОБЯЗАТЕЛЬНО): из $requestCount треков выдай РОВНО $ruTarget русскоязычных и $foreignTarget зарубежных (в естественном перемешанном порядке) ТОЛЬКО внутри жанра «$clusterDesc» с тем же темпом и звучанием. Зарубежные слоты обязаны быть точным западным аналогом «$clusterDesc».")
                }
            }

            appendLine("Не добавляй случайную попсу или треки из несовместимых жанров. Каждый трек должен органично переходить в следующий.")
            if (cfg.autoMixEnabled) {
                appendLine(
                    "РЕЖИМ DJ-АВТОМИКС (СТРОГИЙ ТЕМПОВЫЙ КОРИДОР): пользователь слушает бесшовный DJ-сет. " +
                        "Вся пачка ОБЯЗАНА держаться в ОДНОМ жанре, энергетике и узком коридоре темпа (±8 BPM, допустим только half/double time), " +
                        "с плавной кривой темпа без скачков. КАТЕГОРИЧЕСКИ ЗАПРЕЩЕНО мешать разные стили и темпы в одной пачке " +
                        "(например, реггетон/slowed рядом с техно или хардстайлом) — треки должны идеально сводиться бит в бит!",
                )
            }
            appendLine("Только реальные существующие студийные треки — БЕЗ slowed/reverb, sped up, nightcore, сниппетов, tiktok-ремиксов, 8D, каверов и караоке.")
            appendLine("Не ставь одного артиста подряд и максимум 2 трека одного артиста в пачке.")
            val recentPlayedHints =
                (recentQueueLabels + configStore.getRecentPlayedTrackHints(limit = 30))
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
                    .take(35)
            if (recentPlayedHints.isNotEmpty()) {
                appendLine("НЕ ПОВТОРЯЙ (уже играло за последние 12 часов или уже в очереди): ${recentPlayedHints.joinToString("; ")}.")
            }
            appendFeedbackHints(cfg, includeSessionSkips = true)
        }
    }

    private fun StringBuilder.appendFeedbackHints(
        cfg: CustomAppConfig,
        includeSessionSkips: Boolean,
    ) {
        val excludedArtists =
            (cfg.blockedArtists + cfg.artistReputation.filterValues { it.isAutoMuted }.keys)
                .distinct()
                .take(25)
        if (excludedArtists.isNotEmpty()) {
            appendLine("СТРОГО ИСКЛЮЧИ этих артистов (в чёрном списке / системные дизлайки): ${excludedArtists.joinToString(", ")}.")
        }
        val lowWeightArtists = cfg.artistReputation.filterValues { it.isLowWeight }.keys.take(12)
        if (lowWeightArtists.isNotEmpty()) {
            appendLine("Добавляй редко (не больше 1 трека и только лучшие хиты): ${lowWeightArtists.joinToString(", ")}.")
        }
        if (includeSessionSkips) {
            val now = System.currentTimeMillis()
            val recentSkips =
                sessionSkippedUntilMs
                    .filterValues { it > now }
                    .keys
                    .mapNotNull { sessionSkippedLabels[it] }
                    .take(8)
            if (recentSkips.isNotEmpty()) {
                appendLine("Недавние пропуски в этой сессии (сейчас не под настроение, избегай такого звучания): ${recentSkips.joinToString("; ")}.")
            }
        }
    }

    private fun isCandidateFeedbackClean(
        song: SongItem,
        respectSessionSkips: Boolean = true,
        respectPlayedCooldown: Boolean = false,
    ): Boolean {
        val artist = song.artists.joinToString(", ") { it.name }.trim()
        return !WaveQualityValidator.isLongAlbumOrMix(song.title, song.duration) &&
            !LocalCensorshipAdvisor.isAiSlopTrack(artist, song.title) &&
            !configStore.isTrackDisliked(artist, song.title) &&
            !configStore.isArtistSuppressed(artist) &&
            (!respectSessionSkips || !isSessionSkipped(artist, song.title)) &&
            (!respectPlayedCooldown || !configStore.isTrackInRecentCooldown(artist, song.title))
    }

    private fun filterSuggestionsByFeedback(
        suggestions: List<AiTrackSuggestion>,
        respectSessionSkips: Boolean = true,
        respectPlayedCooldown: Boolean = true,
    ): List<AiTrackSuggestion> =
        suggestions.filter { item ->
            !WaveQualityValidator.isLongAlbumOrMix(item.title, null) &&
                !LocalCensorshipAdvisor.isAiSlopTrack(item.artist, item.title) &&
                !configStore.isTrackDisliked(item.artist, item.title) &&
                !configStore.isArtistSuppressed(item.artist) &&
                (!respectSessionSkips || !isSessionSkipped(item.artist, item.title)) &&
                (!respectPlayedCooldown || !configStore.isTrackInRecentCooldown(item.artist, item.title))
        }

    private fun filterSongsByFeedback(
        songs: List<SongItem>,
        respectSessionSkips: Boolean = true,
        respectPlayedCooldown: Boolean = false,
    ): List<SongItem> =
        songs.filter { isCandidateFeedbackClean(it, respectSessionSkips, respectPlayedCooldown) }

    /**
     * Определяет всех артистов РУ/СНГ-сцены по лайкам пользователя (включая латинские ники вроде
     * PROOVY, dabbackwood, ROUSEMEBABY, Horus, ShonZi, если у них есть русские названия треков).
     */
    private fun collectKnownRussianArtists(cfg: CustomAppConfig): Set<String> {
        val ruSet = HashSet<String>()
        fun inspect(
            artist: String,
            title: String,
        ) {
            if (artist.isBlank()) return
            if (LocalCensorshipAdvisor.isRussianTrack(artist, title)) {
                CustomConfigStore.splitArtistNames(artist).forEach { single ->
                    val k = CustomConfigStore.buildArtistKey(single)
                    if (k.length >= 2) ruSet.add(k)
                }
            }
        }
        orderedLikedSongsByRecency().take(120).forEach { s ->
            inspect(s.artists.joinToString(", ") { it.name }.trim(), s.title)
        }
        cfg.likedTracksBackup.take(200).forEach { inspect(it.artist, it.title) }
        cfg.externalTasteProfile.take(200).forEach { inspect(it.artist, it.title) }
        return ruSet
    }

    private fun mapYandexGenreToFamily(rawGenres: List<String>): Pair<String, String>? {
        if (rawGenres.isEmpty()) return null
        val joined = rawGenres.joinToString(" ").lowercase()
        return when {
            joined.contains("rave") ||
                joined.contains("hyperpop") ||
                joined.contains("electronic") ||
                joined.contains("dance") ||
                joined.contains("house") ||
                joined.contains("techno") ||
                joined.contains("electro") ||
                joined.contains("dnb") ||
                joined.contains("dubstep") ||
                joined.contains("trance") ||
                joined.contains("hardstyle") ||
                joined.contains("edm") ||
                joined.contains("club") -> "rave_electro" to "Рейв / Электроника / Клуб"

            joined.contains("phonk") -> "phonk" to "Фонк / Бас"

            joined.contains("rusrap") ||
                joined.contains("rap") ||
                joined.contains("hiphop") ||
                joined.contains("trap") ||
                joined.contains("cloud") ||
                joined.contains("drill") ||
                joined.contains("grime") ||
                joined.contains("rage") -> "rap_trap" to "Рэп / Трэп / Клауд"

            joined.contains("postpunk") ||
                joined.contains("punk") ||
                joined.contains("rock") ||
                joined.contains("metal") ||
                joined.contains("alternative") ||
                joined.contains("grunge") ||
                joined.contains("emo") ||
                joined.contains("shoegaze") -> "rock_alt" to "Рок / Альтернатива"

            joined.contains("indie") ||
                joined.contains("dreampop") ||
                joined.contains("synthpop") ||
                joined.contains("bedroom") ||
                joined.contains("pop") ||
                joined.contains("ruspop") ||
                joined.contains("folk") -> "indie_pop" to "Инди / Альт-поп / Мелодика"

            joined.contains("rnb") ||
                joined.contains("soul") ||
                joined.contains("funk") ||
                joined.contains("lofi") ||
                joined.contains("chill") ||
                joined.contains("ambient") ||
                joined.contains("jazz") -> "rnb_chill" to "R&B / Соул / Чилл"

            else -> {
                val first = rawGenres.first()
                "genre_$first" to first.replaceFirstChar { it.uppercase() }
            }
        }
    }

    /**
     * Фиксирует ОДИН цельный жанровый срез на всю сессию («Session Vibe Lock»).
     * - При обычной догрузке (`pivotVibe = false`) возвращает уже зафиксированный кластер, чтобы волна держала один жанр.
     * - При развороте (`pivotVibe = true`, двойной тап по маскоту или авторазворот) переключается на ДРУГОЙ
     *   непробованный жанровый срез из лайков пользователя, перебирая разные направления, пока не попадёт в настрой.
     */
    private suspend fun selectOrReuseSessionVibeCluster(
        cfg: CustomAppConfig,
        pivotVibe: Boolean,
        knownRuArtists: Set<String>,
    ): SessionVibeCluster? =
        withContext(Dispatchers.IO) {
            val settingsKey =
                "${cfg.effectiveWaveSource.name}|${cfg.waveCharacter.name}|${cfg.waveMood.name}|${cfg.waveLanguage.name}|${cfg.waveEra.name}"
            synchronized(vibeLock) {
                if (lastClusterSettingsKey != settingsKey) {
                    activeVibeCluster = null
                    triedClusterIds.clear()
                    triedClusterFamilies.clear()
                    lastClusterSettingsKey = settingsKey
                    _activeVibeLabel.value = null
                }
                if (!pivotVibe && activeVibeCluster != null) {
                    return@withContext activeVibeCluster
                }
            }

            // Собираем свежие лайки пользователя (приоритет недавним лайкам)
            val likedPool = ArrayList<LikedTrackBackup>()
            val seenTracks = HashSet<String>()
            fun pushTrack(item: LikedTrackBackup) {
                val art = item.artist.trim()
                val title = item.title.trim()
                if (art.isBlank() || title.isBlank()) return
                if (configStore.isTrackDisliked(art, title)) return
                if (configStore.isArtistSuppressed(art)) return
                val k = CustomConfigStore.buildCanonicalTrackKey(art, title)
                if (k.isNotBlank() && seenTracks.add(k)) {
                    likedPool.add(item)
                }
            }
            orderedLikedSongsByRecency().take(45).forEach { s ->
                val art = s.artists.joinToString(", ") { it.name }.trim()
                pushTrack(
                    LikedTrackBackup(
                        id = s.id,
                        artist = art,
                        title = s.title,
                        thumbnail = s.thumbnail?.takeUnless { CustomMascotAssets.isFallbackCoverUri(it) },
                    ),
                )
            }
            cfg.likedTracksBackup.take(45).forEach(::pushTrack)
            if (likedPool.size < 10) {
                cfg.externalTasteProfile.take(30).forEach(::pushTrack)
            }
            if (likedPool.isEmpty()) return@withContext null

            // Берём до 14 разных якорных артистов из последних лайков и узнаём их реальные жанры из Яндекс.Музыки
            val artistOrder = LinkedHashMap<String, String>()
            val tracksByArtistKey = LinkedHashMap<String, MutableList<LikedTrackBackup>>()
            likedPool.forEach { item ->
                val primaryArtist = CustomConfigStore.splitArtistNames(item.artist).firstOrNull() ?: item.artist
                val aKey = CustomConfigStore.buildArtistKey(primaryArtist)
                if (aKey.length < 2) return@forEach
                artistOrder.putIfAbsent(aKey, primaryArtist)
                tracksByArtistKey.getOrPut(aKey) { mutableListOf() }.add(item)
            }

            val probeArtists = artistOrder.entries.take(14).toList()
            val profilesByKey = HashMap<String, YandexArtistProfile>()
            if (PlaybackNetworkStateStore.current.connected && !CustomMediaCacheManager.isNetworkUnstable()) {
                try {
                    withTimeoutOrNull(2_400L) {
                        coroutineScope {
                            probeArtists
                                .map { (aKey, displayName) ->
                                    async(Dispatchers.IO) {
                                        val ymProfile = yandexProvider.fetchArtistBriefProfile(displayName)
                                        val finalProfile =
                                            if (ymProfile.similarArtists.isEmpty() && ymProfile.genres.isEmpty()) {
                                                val dzRelated = deezerClient.fetchRelatedArtists(displayName, limit = 5)
                                                ymProfile.copy(similarArtists = dzRelated)
                                            } else {
                                                ymProfile
                                            }
                                        aKey to finalProfile
                                    }
                                }.awaitAll()
                                .forEach { (aKey, prof) ->
                                    profilesByKey[aKey] = prof
                                }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }

            // Группируем лайкнутых артистов по реальным жанровым семействам
            data class BucketBuilder(
                val id: String,
                val familyId: String,
                val label: String,
                val rawGenres: LinkedHashSet<String> = linkedSetOf(),
                val artists: LinkedHashSet<String> = linkedSetOf(),
                val tracks: MutableList<LikedTrackBackup> = mutableListOf(),
                val similar: LinkedHashSet<String> = linkedSetOf(),
                var firstSeenOrder: Int = Int.MAX_VALUE,
            )

            val buckets = LinkedHashMap<String, BucketBuilder>()
            probeArtists.forEachIndexed { idx, (aKey, displayName) ->
                val prof = profilesByKey[aKey] ?: YandexArtistProfile()
                val mapped = mapYandexGenreToFamily(prof.genres)
                val familyId = mapped?.first ?: "artist_$aKey"
                val familyLabel = mapped?.second ?: "Срез: $displayName"
                val bucket =
                    buckets.getOrPut(familyId) {
                        BucketBuilder(
                            id = "fam_$familyId",
                            familyId = familyId,
                            label = familyLabel,
                            firstSeenOrder = idx,
                        )
                    }
                bucket.firstSeenOrder = minOf(bucket.firstSeenOrder, idx)
                bucket.artists.add(displayName)
                prof.genres.take(4).forEach { bucket.rawGenres.add(it) }
                prof.similarArtists
                    .filter { !configStore.isArtistSuppressed(it) && !configStore.isArtistAutoMuted(it) }
                    .take(5)
                    .forEach { bucket.similar.add(it) }
                tracksByArtistKey[aKey]?.take(3)?.forEach { bucket.tracks.add(it) }
            }

            // Превращаем корзины в компактные кластеры; если жанровых семейств < 3 — нарезаем крупные на подкластеры по артистам,
            // чтобы двойной тап всегда давал разные срезы лайков.
            val clusters = ArrayList<SessionVibeCluster>()
            val sortedBuckets = buckets.values.sortedBy { it.firstSeenOrder }
            sortedBuckets.forEach { b ->
                val artistList = b.artists.toList()
                val subGroups =
                    if (sortedBuckets.size < 3 && artistList.size >= 4) {
                        artistList.chunked(3)
                    } else {
                        listOf(artistList.take(5))
                    }
                subGroups.forEachIndexed { subIdx, subArtists ->
                    val subArtistKeys = subArtists.mapTo(HashSet()) { CustomConfigStore.buildArtistKey(it) }
                    val subTracks =
                        b.tracks
                            .filter { item ->
                                CustomConfigStore.splitArtistNames(item.artist).any {
                                    CustomConfigStore.buildArtistKey(it) in subArtistKeys
                                }
                            }.ifEmpty { b.tracks.take(4) }
                            .take(6)
                    val subSimilar = LinkedHashSet<String>()
                    subArtists.forEach { artName ->
                        val k = CustomConfigStore.buildArtistKey(artName)
                        profilesByKey[k]?.similarArtists?.take(4)?.forEach { sim ->
                            if (CustomConfigStore.buildArtistKey(sim) !in subArtistKeys &&
                                !configStore.isArtistSuppressed(sim) &&
                                !configStore.isArtistAutoMuted(sim)
                            ) {
                                subSimilar.add(sim)
                            }
                        }
                    }
                    if (subSimilar.isEmpty()) subSimilar.addAll(b.similar.take(8))
                    val hasRu =
                        subArtists.any { CustomConfigStore.buildArtistKey(it) in knownRuArtists } ||
                            subTracks.any { LocalCensorshipAdvisor.isRussianTrack(it.artist, it.title) }
                    val cid = if (subIdx == 0) b.id else "${b.id}_$subIdx"
                    clusters.add(
                        SessionVibeCluster(
                            id = cid,
                            familyId = b.familyId,
                            genreFamily = b.label,
                            rawGenres = b.rawGenres.take(6),
                            anchorTrackLabels = subTracks.map { "${it.artist} - ${it.title}" },
                            anchorTrackItems = subTracks,
                            anchorArtists = subArtists,
                            similarArtists = subSimilar.take(10),
                            hasRussianCore = hasRu,
                        ),
                    )
                }
            }

            if (clusters.isEmpty()) return@withContext null

            // При выбранном настроении предпочитаем совместимые кластеры
            val moodPreferred =
                when (cfg.waveMood) {
                    WaveMood.DRIVE, WaveMood.HARD_BASS ->
                        clusters.filter { it.familyId in setOf("rave_electro", "rap_trap", "rock_alt", "phonk") }
                    WaveMood.CHILL, WaveMood.SAD, WaveMood.NIGHT ->
                        clusters.filter { it.familyId in setOf("indie_pop", "rnb_chill", "rock_alt") }
                    WaveMood.FUN ->
                        clusters.filter { it.familyId in setOf("rave_electro", "indie_pop", "rap_trap") }
                    else -> clusters
                }.ifEmpty { clusters }

            val chosen: SessionVibeCluster =
                synchronized(vibeLock) {
                    val prev = activeVibeCluster
                    val picked =
                        if (pivotVibe) {
                            // 1) Сначала ищем ещё не пробованное ДРУГОЕ жанровое семейство
                            val untriedOtherFamily =
                                moodPreferred.filter {
                                    it.id !in triedClusterIds &&
                                        it.familyId != prev?.familyId &&
                                        it.genreFamily !in triedClusterFamilies
                                }
                            // 2) Иначе — любой ещё не пробованный кластер (отличный от текущего)
                            val untriedAny =
                                moodPreferred.filter { it.id !in triedClusterIds && it.id != prev?.id }
                            when {
                                untriedOtherFamily.isNotEmpty() -> untriedOtherFamily.first()
                                untriedAny.isNotEmpty() -> untriedAny.first()
                                else -> {
                                    // Все срезы пройдены — начинаем новый круг, не повторяя сразу предыдущий
                                    triedClusterIds.clear()
                                    triedClusterFamilies.clear()
                                    moodPreferred.firstOrNull { it.familyId != prev?.familyId }
                                        ?: moodPreferred.firstOrNull { it.id != prev?.id }
                                        ?: moodPreferred.first()
                                }
                            }
                        } else {
                            // Первый запуск сессии — берём самый свежий кластер по последним лайкам
                            moodPreferred.first()
                        }

                    activeVibeCluster = picked
                    triedClusterIds.remove(picked.id)
                    triedClusterIds.addLast(picked.id)
                    while (triedClusterIds.size > 16) triedClusterIds.removeFirst()
                    triedClusterFamilies.remove(picked.genreFamily)
                    triedClusterFamilies.addLast(picked.genreFamily)
                    while (triedClusterFamilies.size > 8) triedClusterFamilies.removeFirst()
                    _activeVibeLabel.value = picked.shortBannerLabel
                    picked
                }
            chosen
        }

    /**
     * Единая модель вкуса строго на локальной базе:
     * локальные лайки + локальные скробблы + локальный топ артистов + сигналы текущей сессии + externalTasteProfile.
     */
    private suspend fun collectStructuredTasteProfile(
        cfg: CustomAppConfig,
        knownRuArtists: Set<String> = emptySet(),
    ): StructuredTasteProfile =
        withContext(Dispatchers.IO) {
            val coreRecent = LinkedHashSet<String>()
            val artistScores = HashMap<String, Double>()
            val artistDisplayNames = HashMap<String, String>()

            fun bumpArtist(
                rawArtist: String,
                weight: Double,
            ) {
                CustomConfigStore.splitArtistNames(rawArtist).forEach { single ->
                    val norm = CustomConfigStore.buildArtistKey(single)
                    if (norm.isBlank()) return@forEach
                    if (configStore.isArtistSuppressed(single)) return@forEach
                    val rep = cfg.artistReputation[norm]
                    if (rep?.isLowWeight == true) return@forEach
                    artistScores[norm] = (artistScores[norm] ?: 0.0) + weight
                    artistDisplayNames.putIfAbsent(norm, single)
                }
            }

            fun addCore(
                artist: String,
                title: String,
                artistWeight: Double,
            ) {
                val cleanTitle = title.trim()
                val cleanArtist = artist.trim()
                if (cleanTitle.isBlank()) return
                if (configStore.isTrackDisliked(cleanArtist, cleanTitle)) return
                if (cleanArtist.isNotBlank() && configStore.isArtistSuppressed(cleanArtist)) return
                val label = if (cleanArtist.isNotBlank()) "$cleanArtist - $cleanTitle" else cleanTitle
                if (coreRecent.size < 14) coreRecent.add(label)
                if (cleanArtist.isNotBlank()) bumpArtist(cleanArtist, artistWeight)
            }

            val now = System.currentTimeMillis()
            cfg.localArtistStats.forEach { (norm, stat) ->
                if (norm in cfg.blockedArtists) return@forEach
                val rep = cfg.artistReputation[norm]
                if (rep?.isAutoMuted == true || rep?.isLowWeight == true) return@forEach
                artistScores[norm] = (artistScores[norm] ?: 0.0) + WaveTasteModel.computeArtistScore(stat, rep, now)
                artistDisplayNames.putIfAbsent(norm, stat.displayName)
            }

            val recentLocalLikes = orderedLikedSongsByRecency()
            recentLocalLikes.take(12).forEach { song ->
                val art = song.artists.joinToString(", ") { it.name }.trim()
                addCore(art, song.title, artistWeight = 5.0)
            }
            recentLocalLikes.drop(12).take(80).forEach { song ->
                val art = song.artists.joinToString(", ") { it.name }.trim()
                if (art.isNotBlank()) bumpArtist(art, weight = 2.0)
            }

            // Локальная история скробблов внутри приложения (мгновенно, офлайн)
            LocalScrobbleHistory.recent(limit = 30).forEachIndexed { idx, s ->
                if (idx < 10) {
                    addCore(s.artist, s.title, artistWeight = 3.5)
                } else if (s.artist.isNotBlank()) {
                    bumpArtist(s.artist, weight = 1.5)
                }
            }

            cfg.likedTracksBackup.take(15).forEach { liked ->
                addCore(liked.artist, liked.title, artistWeight = 3.0)
            }
            cfg.likedTracksBackup.take(220).forEach { liked ->
                if (liked.artist.isNotBlank()) bumpArtist(liked.artist, weight = 1.0)
            }

            cfg.externalTasteProfile.take(250).forEach { ext ->
                if (ext.artist.isNotBlank()) bumpArtist(ext.artist, weight = 0.8)
                if (coreRecent.size < 10) addCore(ext.artist, ext.title, artistWeight = 0.5)
            }

            cfg.artistReputation.forEach { (normArtist, rep) ->
                if (!rep.isAutoMuted && !rep.isLowWeight && rep.likes > 0) {
                    val delta = (rep.likes * 3.0 - rep.dislikes * 2.0).coerceAtLeast(0.0)
                    if (delta > 0.0) {
                        artistScores[normArtist] = (artistScores[normArtist] ?: 0.0) + delta
                        artistDisplayNames.putIfAbsent(normArtist, normArtist)
                    }
                }
            }

            val topArtists =
                artistScores.entries
                    .sortedByDescending { it.value }
                    .take(14)
                    .mapNotNull { artistDisplayNames[it.key] }

            val extraContextPool = emptyList<String>()

            val sessionPositives = synchronized(sessionLock) { sessionPositiveLabels.take(5) }

            // Собираем соседей по графу из Яндекс.Музыки (РУ) + Deezer (зарубежка) + фитов
            val graphNeighbors = LinkedHashSet<String>()
            val coreNormSet = topArtists.mapTo(HashSet()) { CustomConfigStore.buildArtistKey(it) }
            sessionPositives.forEach { label ->
                val rawArtistPart = label.substringBefore(" — ", "").trim()
                val split = CustomConfigStore.splitArtistNames(rawArtistPart)
                if (split.size > 1) {
                    split.drop(1).forEach { featArtist ->
                        val k = CustomConfigStore.buildArtistKey(featArtist)
                        if (k.isNotBlank() && k !in coreNormSet && !configStore.isArtistSuppressed(featArtist)) {
                            graphNeighbors.add(featArtist)
                        }
                    }
                }
            }
            if (PlaybackNetworkStateStore.current.connected && !CustomMediaCacheManager.isNetworkUnstable()) {
                val ruAnchors =
                    topArtists
                        .filter {
                            val k = CustomConfigStore.buildArtistKey(it)
                            k in knownRuArtists || LocalCensorshipAdvisor.isRussianTrack(it, "")
                        }.shuffled()
                        .take(2)
                val foreignAnchors =
                    topArtists
                        .filterNot {
                            val k = CustomConfigStore.buildArtistKey(it)
                            k in knownRuArtists || LocalCensorshipAdvisor.isRussianTrack(it, "")
                        }.shuffled()
                        .take(2)
                val seedForGraph =
                    (
                        sessionPositives.mapNotNull { it.substringBefore(" — ", "").trim().takeIf(String::isNotBlank) }.take(1) +
                            ruAnchors +
                            foreignAnchors +
                            topArtists.shuffled().take(3)
                    ).distinct().take(4)
                if (seedForGraph.isNotEmpty()) {
                    try {
                        withTimeoutOrNull(2_200L) {
                            coroutineScope {
                                seedForGraph
                                    .map { anchor ->
                                        async(Dispatchers.IO) {
                                            fetchGraphSimilarArtists(anchor, limit = 5, knownRuArtists = knownRuArtists)
                                        }
                                    }.awaitAll()
                                    .flatten()
                                    .forEach { sim ->
                                        val k = CustomConfigStore.buildArtistKey(sim)
                                        if (k.isNotBlank() && k !in coreNormSet && !configStore.isArtistAutoMuted(sim)) {
                                            graphNeighbors.add(sim)
                                        }
                                    }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
            }

            val balancedGraphNeighbors =
                if (cfg.waveLanguage == WaveLanguage.ANY) {
                    val ruN = graphNeighbors.filter { LocalCensorshipAdvisor.isRussianTrack(it, "") }.take(6)
                    val enN = graphNeighbors.filterNot { LocalCensorshipAdvisor.isRussianTrack(it, "") }.take(6)
                    buildList {
                        val maxN = maxOf(ruN.size, enN.size)
                        for (i in 0 until maxN) {
                            if (i < ruN.size) add(ruN[i])
                            if (i < enN.size) add(enN[i])
                        }
                    }
                } else {
                    graphNeighbors.take(12)
                }

            StructuredTasteProfile(
                coreRecentTracks = coreRecent.take(14),
                topArtists = topArtists,
                extraContextTracks = extraContextPool,
                sessionPositiveTracks = sessionPositives,
                graphNeighborHints = balancedGraphNeighbors,
            )
        }

    /** Параллельный резолв для плейлистов и графового фолбэка (пачки по 8). */
    private suspend fun resolveSuggestionsToSongs(
        suggestions: List<AiTrackSuggestion>,
        maxResults: Int = DEFAULT_WAVE_BATCH_SIZE,
    ): List<SongItem> =
        resolveWaveCandidates(
            suggestions = suggestions,
            maxResults = maxResults,
            strictEra = WaveEra.ANY,
            maxAgeDays = ANY_FRESH_QUOTA_MAX_AGE_DAYS,
            knownReleaseDates = emptyMap(),
        ).map { it.song }.take(maxResults)

    private suspend fun resolveWaveCandidates(
        suggestions: List<AiTrackSuggestion>,
        maxResults: Int,
        strictEra: WaveEra,
        maxAgeDays: Int,
        knownReleaseDates: Map<String, Pair<Int?, Long?>> = emptyMap(),
        balanceLanguages: Boolean = false,
        fastMode: Boolean = false,
        onChunkResolved: ((List<ResolvedWaveCandidate>) -> Unit)? = null,
    ): List<ResolvedWaveCandidate> =
        coroutineScope {
            val found = mutableListOf<ResolvedWaveCandidate>()
            val seenKeys = HashSet<String>()
            val cap = suggestions.take(maxResults + if (balanceLanguages) 16 else 10)

            for (batch in cap.chunked(RESOLVE_CONCURRENCY)) {
                currentCoroutineContext().ensureActive()
                val batchResults =
                    batch.map { item ->
                        async(Dispatchers.IO) {
                            resolveSingleSuggestionCascade(
                                item = item,
                                strictEra = strictEra,
                                maxAgeDays = maxAgeDays,
                                knownReleaseDates = knownReleaseDates,
                                fastMode = fastMode,
                            )
                        }
                    }.awaitAll()

                val newlyAdded = mutableListOf<ResolvedWaveCandidate>()
                for (cand in batchResults) {
                    if (cand == null) continue
                    val art = cand.song.artists.joinToString(", ") { it.name }.trim()
                    val key = CustomConfigStore.buildTrackKey(art, cand.song.title).ifBlank { cand.song.id }
                    if (seenKeys.add(key)) {
                        found.add(cand)
                        newlyAdded.add(cand)
                    }
                }

                if (newlyAdded.isNotEmpty() && onChunkResolved != null) {
                    onChunkResolved(newlyAdded)
                }

                // Не тратим лишние сетевые запросы, если уже набрали нужный запас (с учётом баланса РУ/зарубежки и реальной свежести)
                val validFound =
                    when (strictEra) {
                        WaveEra.FRESH -> found.filter { it.verifiedFresh && !it.knownStale }
                        WaveEra.MODERN -> found.filter { !it.knownStale }
                        else -> found
                    }
                val hasEnough =
                    if (balanceLanguages) {
                        val needEach = (maxResults / 2).coerceAtLeast(2)
                        validFound.size >= maxResults &&
                            validFound.count { it.isRu } >= needEach &&
                            validFound.count { !it.isRu } >= needEach
                    } else {
                        validFound.size >= maxResults
                    }
                if (hasEnough) break
            }
            found
        }

    /**
     * Ускоренный каскадный резолв одного трека:
     * Deezer и основной источник (YTM / Яндекс / VK) запускаются ПАРАЛЛЕЛЬНО,
     * после чего проверяются антицензура и кросс-источниковая дата релиза (Яндекс + Deezer).
     */
    private suspend fun resolveSingleSuggestionCascade(
        item: AiTrackSuggestion,
        strictEra: WaveEra = WaveEra.ANY,
        maxAgeDays: Int = ANY_FRESH_QUOTA_MAX_AGE_DAYS,
        knownReleaseDates: Map<String, Pair<Int?, Long?>> = emptyMap(),
        fastMode: Boolean = false,
    ): ResolvedWaveCandidate? =
        coroutineScope {
            val artist = item.artist.trim()
            val title = item.title.trim()
            if (title.isBlank()) return@coroutineScope null

            val cfg = configStore.current
            val deezer = HybridStreamResolver.getDeezerClient()
            val yandex = HybridStreamResolver.getYandexProvider()
            val vk = HybridStreamResolver.getVkProvider()

            val isRu = LocalCensorshipAdvisor.isRussianTrack(artist, title)
            val isCensored =
                cfg.preferVkForExplicit &&
                    (
                        configStore.getCachedCensorship(artist, title) == true ||
                            configStore.isArtistLearnedCensored(artist) ||
                            LocalCensorshipAdvisor.isLikelyCensoredOnYandex(artist, title)
                    )

            val needFreshnessCheck =
                !fastMode && (strictEra != WaveEra.ANY || item.isFreshSlot)
            val deezerTimeout = if (fastMode) 1_400L else 2_200L
            val primaryTimeout = if (fastMode) 2_600L else 4_500L
            val fallbackTimeout = if (fastMode) 2_200L else 4_000L

            // Запускаем Deezer и первичный источник ОДНОВРЕМЕННО
            val deezerTask =
                async(Dispatchers.IO) {
                    try {
                        withTimeoutOrNull(deezerTimeout) { deezer?.searchCatalogTrack(artist, title) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }

            val primarySource =
                when {
                    isRu && isCensored && cfg.vkToken.isNotBlank() && vk != null -> "vk"
                    isRu && cfg.yandexToken.isNotBlank() && yandex != null -> "yandex"
                    !isRu -> "ytm"
                    cfg.yandexToken.isNotBlank() && yandex != null -> "yandex"
                    cfg.vkToken.isNotBlank() && vk != null -> "vk"
                    else -> "ytm"
                }

            var prefetchedYandex: ExternalCatalogTrack? = null
            var prefetchedVk: ExternalCatalogTrack? = null
            var prefetchedYtm: SongItem? = null

            val primaryTask =
                async(Dispatchers.IO) {
                    when (primarySource) {
                        "yandex" -> {
                            try {
                                withTimeoutOrNull(primaryTimeout) {
                                    yandex?.searchCatalogTrack(
                                        artist = artist,
                                        title = title,
                                        targetDurationSec = null,
                                        rejectSuspectedCensored = !isCensored && cfg.vkToken.isNotBlank(),
                                    )
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        }
                        "vk" -> {
                            try {
                                withTimeoutOrNull(primaryTimeout) {
                                    vk?.searchCatalogTrack(artist = artist, title = title, targetDurationSec = null)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        }
                        "ytm" -> {
                            withTimeoutOrNull(primaryTimeout) { searchYouTubeStrict(item, targetDurationSec = null) }
                        }
                        else -> null
                    }
                }

            val deezerTrack = deezerTask.await()
            val primaryRaw = primaryTask.await()
            when (primarySource) {
                "yandex" -> prefetchedYandex = primaryRaw as? ExternalCatalogTrack
                "vk" -> prefetchedVk = primaryRaw as? ExternalCatalogTrack
                "ytm" -> prefetchedYtm = primaryRaw as? SongItem
            }

            val targetDur = deezerTrack?.durationSec ?: prefetchedYandex?.durationSec
            val hdCover = deezerTrack?.coverUrl

            // Сохраняем метаданные Яндекса (год/дату) до возможного отклонения по цензуре
            val initialYandexRelease = prefetchedYandex?.let { it.releaseYear to it.releaseDateMs }

            // Перекрёстная проверка антицензуры для уже найденного Яндекса против Deezer:
            // уводим в VK ТОЛЬКО при реальной цензуре (иноагент/ЧС или обрезка >=4с), без ложного lostExplicit
            var detectedCut = false
            val ymCheck = prefetchedYandex
            if (ymCheck != null && isRu && cfg.preferVkForExplicit && cfg.vkToken.isNotBlank()) {
                val cutOnYandex =
                    deezerTrack?.durationSec != null &&
                        ymCheck.durationSec != null &&
                        (deezerTrack.durationSec - ymCheck.durationSec) >= 4L
                if (isCensored || cutOnYandex) {
                    detectedCut = true
                    prefetchedYandex = null
                }
            }
            val effectiveRuCensored = isCensored || detectedCut
            // Проверка длительности для предзагруженного YTM против эталона Deezer
            val ytmCheck = prefetchedYtm
            if (ytmCheck != null && targetDur != null && ytmCheck.duration != null &&
                !TrackMatcher.isDurationAcceptable(targetDur, ytmCheck.duration, toleranceSec = 8L)
            ) {
                prefetchedYtm = null
            }

            val cascade: List<String> =
                when {
                    isRu && effectiveRuCensored -> listOf("vk", "yandex", "deezer", "ytm")
                    isRu -> listOf("yandex", "vk", "deezer", "ytm")
                    else -> listOf("ytm", "deezer", "vk", "yandex")
                }

            var resolvedSong: SongItem? = null
            var resolvedYandexTrack: ExternalCatalogTrack? = prefetchedYandex

            for (source in cascade) {
                val song: SongItem? =
                    when (source) {
                        "deezer" -> deezerTrack?.toSongItem()
                        "yandex" -> {
                            val ymReady = prefetchedYandex
                            if (ymReady != null) {
                                ymReady.toSongItem()
                            } else if (primarySource == "yandex" || cfg.yandexToken.isBlank() || yandex == null) {
                                null
                            } else {
                                val ym =
                                    try {
                                        withTimeoutOrNull(fallbackTimeout) {
                                            yandex.searchCatalogTrack(
                                                artist = artist,
                                                title = title,
                                                targetDurationSec = targetDur,
                                                rejectSuspectedCensored = !effectiveRuCensored && cfg.vkToken.isNotBlank(),
                                            )
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        null
                                    }
                                if (ym != null) resolvedYandexTrack = ym
                                ym?.toSongItem()
                            }
                        }
                        "vk" -> {
                            val vkReady = prefetchedVk
                            if (vkReady != null) {
                                vkReady.toSongItem()
                            } else if (primarySource == "vk" || cfg.vkToken.isBlank() || vk == null) {
                                null
                            } else {
                                try {
                                    withTimeoutOrNull(fallbackTimeout) {
                                        vk.searchCatalogTrack(
                                            artist = artist,
                                            title = title,
                                            targetDurationSec = targetDur,
                                        )
                                    }?.toSongItem()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    null
                                }
                            }
                        }
                        "ytm" -> {
                            val ytmReady = prefetchedYtm
                            if (ytmReady != null) {
                                ytmReady
                            } else if (primarySource == "ytm") {
                                null
                            } else {
                                withTimeoutOrNull(fallbackTimeout) { searchYouTubeStrict(item, targetDurationSec = targetDur) }
                            }
                        }
                        else -> null
                    }

                if (song != null) {
                    resolvedSong = song
                    break
                }
            }

            val finalSong = resolvedSong ?: return@coroutineScope null
            val resolvedDurSec = targetDur ?: finalSong.duration?.toLong()
            if (WaveQualityValidator.isSkitOrNonTrack(
                    title = finalSong.title,
                    durationSec = resolvedDurSec,
                    minDurationSec = cfg.minWaveTrackDurationSec,
                )
            ) {
                return@coroutineScope null
            }

            // Кросс-проверка реальной даты релиза (Яндекс + Deezer + каталог)
            val trackKey = CustomConfigStore.buildTrackKey(artist, title)
            val catalogRelease = if (trackKey.isNotBlank()) knownReleaseDates[trackKey] else null
            val years = mutableListOf<Int>()
            val datesMs = mutableListOf<Long>()

            fun collectRelease(
                year: Int?,
                dateMs: Long?,
            ) {
                if (year != null && year in 1900..2100) years.add(year)
                if (dateMs != null && dateMs > 0L) datesMs.add(dateMs)
            }

            collectRelease(catalogRelease?.first, catalogRelease?.second)
            collectRelease(initialYandexRelease?.first, initialYandexRelease?.second)
            val ymFinal = resolvedYandexTrack
            collectRelease(ymFinal?.releaseYear, ymFinal?.releaseDateMs)
            collectRelease(deezerTrack?.releaseYear, deezerTrack?.releaseDateMs)

            if (needFreshnessCheck) {
                val needYandexCrossLookup =
                    yandex != null &&
                        initialYandexRelease == null &&
                        ymFinal == null &&
                        (years.isEmpty() || (strictEra == WaveEra.FRESH && datesMs.isEmpty()))
                val needDeezerDateLookup =
                    deezer != null &&
                        deezerTrack != null &&
                        datesMs.isEmpty()

                val ymProvider = yandex
                val dzProvider = deezer
                val dzTrack = deezerTrack
                if (needYandexCrossLookup || needDeezerDateLookup) {
                    val ymLookupTask =
                        if (needYandexCrossLookup && ymProvider != null) {
                            async(Dispatchers.IO) {
                                try {
                                    withTimeoutOrNull(2_200L) { ymProvider.lookupTrackReleaseInfo(artist, title) }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    null
                                }
                            }
                        } else {
                            null
                        }
                    val dzDateTask =
                        if (needDeezerDateLookup && dzProvider != null && dzTrack != null) {
                            async(Dispatchers.IO) {
                                try {
                                    withTimeoutOrNull(1_800L) { dzProvider.fetchTrackReleaseDateMs(dzTrack.externalId) }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    null
                                }
                            }
                        } else {
                            null
                        }

                    ymLookupTask?.await()?.let { (y, d) -> collectRelease(y, d) }
                    dzDateTask?.await()?.let { d -> collectRelease(null, d) }
                }
            }

            val eraCheck =
                if (years.isNotEmpty() || datesMs.isNotEmpty()) {
                    WaveQualityValidator.evaluateEra(
                        earliestDateMs = datesMs.minOrNull(),
                        earliestYear = years.minOrNull(),
                        era = strictEra,
                        maxAgeDays = maxAgeDays,
                    )
                } else {
                    EraCheckResult(verifiedMatch = false, knownMismatch = false)
                }

            val bestCover = hdCover ?: finalSong.thumbnail?.takeUnless { it == CustomMascotAssets.fallbackCoverUri }
            TrackBindingCache.put(finalSong.id, artist, title) { prev ->
                prev.copy(
                    deezerId = deezerTrack?.externalId?.removePrefix("dz_") ?: prev.deezerId,
                    yandexId = if (finalSong.id.startsWith("ym_")) finalSong.id.removePrefix("ym_") else prev.yandexId,
                    vkAudioKey = if (finalSong.id.startsWith("vk_")) finalSong.id.removePrefix("vk_") else prev.vkAudioKey,
                    youtubeId = if (!finalSong.id.startsWith("ym_") && !finalSong.id.startsWith("vk_") && !finalSong.id.startsWith("dz_")) finalSong.id else prev.youtubeId,
                    hdCoverUrl = bestCover ?: prev.hdCoverUrl,
                    durationSec = targetDur ?: finalSong.duration?.toLong() ?: prev.durationSec,
                    isExplicit = (deezerTrack?.isExplicit == true) || finalSong.isExplicit || prev.isExplicit,
                )
            }
            val decoratedSong = if (!bestCover.isNullOrBlank()) finalSong.copy(thumbnail = bestCover) else finalSong

            ResolvedWaveCandidate(
                song = decoratedSong,
                isRu = isRu,
                isFreshSlot = item.isFreshSlot,
                verifiedFresh = eraCheck.verifiedMatch,
                knownStale = eraCheck.knownMismatch,
            )
        }

    private suspend fun searchYouTubeStrict(
        suggestion: AiTrackSuggestion,
        targetDurationSec: Long? = null,
    ): SongItem? =
        try {
            val q = "${suggestion.artist} ${suggestion.title}".trim()
            val page =
                GlobalYouTubeRepository.instance.searchFiltered(
                    query = q,
                    filter = SearchFilter.SONG,
                    allowOfflineFallback = false,
                )
            pickBestSongStrict(page.items.filterIsInstance<SongItem>(), suggestion, targetDurationSec)
        } catch (e: CancellationException) {
            throw e
        } catch (err: Exception) {
            Log.d(TAG, "YTM search failed for ${suggestion.artist} - ${suggestion.title}: ${err.message}")
            null
        }

    /** Строгий отбор без `firstOrNull()` — если трек не совпал, отбрасываем его. */
    private fun pickBestSongStrict(
        candidates: List<SongItem>,
        suggestion: AiTrackSuggestion,
        targetDurationSec: Long? = null,
    ): SongItem? {
        val playable = candidates.filter { !it.isUnavailable && it.id.isNotBlank() }
        if (playable.isEmpty()) return null
        val targetLower = "${suggestion.artist} ${suggestion.title}".lowercase()
        val allowInstrumental = configStore.current.waveLanguage == WaveLanguage.INSTRUMENTAL

        return playable
            .mapNotNull { song ->
                val art = song.artists.joinToString(", ") { it.name }
                val candLower = "$art ${song.title}".lowercase()
                val durationSec = song.duration?.toLong()
                if (WaveQualityValidator.isSkitOrNonTrack(
                        title = song.title,
                        durationSec = durationSec,
                        minDurationSec = configStore.current.minWaveTrackDurationSec,
                    )
                ) {
                    return@mapNotNull null
                }
                if (WaveQualityValidator.hasUnwantedVersionTag(candLower, targetLower, allowInstrumental = allowInstrumental)) {
                    return@mapNotNull null
                }
                if (targetDurationSec != null && durationSec != null &&
                    !TrackMatcher.isDurationAcceptable(targetDurationSec, durationSec, toleranceSec = 8L)
                ) {
                    return@mapNotNull null
                }

                val score =
                    TrackMatcher.matchScore(
                        targetArtist = suggestion.artist,
                        targetTitle = suggestion.title,
                        targetDurationSec = targetDurationSec,
                        candidateArtist = art,
                        candidateTitle = song.title,
                        candidateDurationSec = durationSec,
                    )
                if (score >= 54) song to score else null
            }.maxByOrNull { it.second }
            ?.first
    }

    companion object {
        private const val TAG = "AiWaveEngine"
        const val DEFAULT_WAVE_BATCH_SIZE = 18
        const val YANDEX_SESSION_BATCH_SIZE = 7
        private const val MIN_WAVE_BATCH_SIZE = 12
        private const val MAX_WAVE_BATCH_SIZE = 22
        private const val RESOLVE_CONCURRENCY = 8
        private const val EARLY_BATCH_TRIGGER_MIN = 4
        private const val EARLY_BATCH_CANDIDATES = 8
        private const val EARLY_STARTER_COUNT = 4
        private const val FRESH_MAX_AGE_DAYS = 366 // до 1 года (фильтр «Свежее»)
        private const val ANY_FRESH_QUOTA_MAX_AGE_DAYS = 731 // до 2 лет (квота 25/25 в «Любой»)
        private const val MODERN_MAX_AGE_DAYS = 1_826 // до 5 лет (фильтр «Современное»)
        private const val DAY_MS = 24L * 3600L * 1_000L
        private const val SESSION_SKIP_COOLDOWN_MS = 210 * 60 * 1_000L // 3.5 часа
        private const val DISLIKE_SKIP_DEDUP_WINDOW_MS = 15_000L
        private const val SOFT_NUDGE_SKIP_THRESHOLD = 3
        private const val SOFT_NUDGE_COOLDOWN_MS = 35_000L
        private const val AUTO_PIVOT_SKIP_THRESHOLD = 5
        private const val AUTO_PIVOT_COOLDOWN_MS = 75_000L

        @Volatile
        var sharedInstance: AiWaveEngine? = null
            private set

        private val PLAYLIST_KEYWORD_REGEX =
            Regex(
                "(?<![\\p{L}\\p{N}])(плейлист|подборк|микс|радио|вайб|атмосфер|настроен|тренировк|ночной|ночная|ночное|playlist|vibe)",
                RegexOption.IGNORE_CASE,
            )

        private val PLAYLIST_PHRASES =
            listOf(
                "в машину",
                "для машины",
                "в дорогу",
                "под ночь",
                "на тренировку",
                "для тренировок",
                "для бега",
                "под дождь",
                "для работы",
                "для учебы",
                "для учёбы",
                "для сна",
                "похожие на",
                "в стиле",
                "моя волна",
            )

        fun isPlaylistLikeQuery(rawQuery: String): Boolean {
            val q = rawQuery.trim().lowercase()
            if (q.isBlank()) return false
            if (PLAYLIST_PHRASES.any { q.contains(it) }) return true
            return PLAYLIST_KEYWORD_REGEX.containsMatchIn(q)
        }
    }
}
