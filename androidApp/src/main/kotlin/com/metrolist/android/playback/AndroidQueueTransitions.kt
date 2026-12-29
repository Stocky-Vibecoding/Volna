package com.metrolist.android.playback

import android.os.SystemClock
import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.Player
import com.metrolist.android.custom.AiWaveEngine
import com.metrolist.android.custom.CustomConfigStore
import com.metrolist.android.custom.CustomMediaCacheManager
import com.metrolist.android.custom.automix.AutoMixAnalyzerService
import com.metrolist.android.custom.automix.AutoMixController
import com.metrolist.android.custom.automix.AutoMixCurves
import com.metrolist.android.custom.automix.AutoMixLevelGuide
import com.metrolist.android.custom.automix.AutoMixPhase
import com.metrolist.android.custom.automix.AutoMixPhaseLock
import com.metrolist.android.custom.automix.AutoMixPlan
import com.metrolist.android.custom.automix.AutoMixQueueCandidate
import com.metrolist.android.custom.automix.AutoMixTechnique
import com.metrolist.android.custom.automix.AutoMixTransitionPlanner
import com.metrolist.android.custom.automix.RenderedAutoMixTransition
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.canSwitchToAudioTrack
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.model.isVideoSong
import com.metrolist.shared.playback.PlaybackCrossfadeController
import com.metrolist.shared.playback.SleepTimerController
import com.metrolist.shared.playback.ffmpeg.DirectPlaybackCache
import com.metrolist.shared.playback.playbackCrossfadeDurationMs
import com.metrolist.shared.playback.playbackCrossfadeGains
import com.metrolist.shared.playback.playbackCrossfadeProgress
import com.metrolist.shared.playback.songsShareAlbum
import com.metrolist.shared.settings.BlockedContent
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.SongMetadataState
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import kotlin.time.Duration.Companion.milliseconds

internal const val DEFAULT_SMOOTH_CROSSFADE_MS = 3_000L
internal const val MANUAL_SKIP_CROSSFADE_MS = 450L

internal fun effectiveCrossfadeEnabled(isWaveQueue: Boolean = false): Boolean =
    AutoMixController.isEnabled || CustomConfigStore.sharedInstance?.current?.waveCrossfadeEnabled == true

internal fun effectiveCrossfadeDurationMs(isWaveQueue: Boolean = false): Long {
    val sec = CustomConfigStore.sharedInstance?.current?.waveCrossfadeDurationSec?.coerceIn(2, 4) ?: 3
    return sec * 1_000L
}

internal class AndroidQueueTransitions(
    private val player: AndroidPlaybackPlayer,
    private val scope: CoroutineScope,
    private val audioCacheManager: AudioCacheManager,
    private val queue: AndroidQueueCoordinator,
    private val fetchPlaybackResource: suspend (SongItem, Boolean) -> PlaybackResource?,
    private val onPreloadFailure: suspend (PlaybackResource, SongItem, Boolean, Throwable) -> Unit,
    private val onAdvance: suspend () -> Unit,
    private val episodeResumePosition: suspend (SongItem, Long) -> Long,
) {
    companion object {
        private const val TAG = "MusicService"
        private const val NEXT_RENDER_WAIT_TIMEOUT_MS = 5_000L
        private const val MANUAL_RENDER_WAIT_TIMEOUT_MS = 1_000L
        private const val MAX_PRELOAD_RETRIES = 2
        private const val PRELOAD_RETRY_BASE_DELAY_MS = 4_000L
    }

    private var nextTrackPreloadJob: Job? = null
    private var nextTrackPreloadRetryJob: Job? = null
    private var nextTrackPreloadRetryCount = 0
    private var nextTrackPreloadRetryKey: String? = null
    private var nextTrackPreloadToken: AndroidPlaybackPlayer.PlaybackPreloadToken? = null
    private val nextTrackPreloadResourceState = MutableStateFlow<PlaybackResource?>(null)
    private var nextTrackPreloadResource: PlaybackResource?
        get() = nextTrackPreloadResourceState.value
        set(value) {
            nextTrackPreloadResourceState.value = value
        }
    private var nextTrackPreloadSong: SongItem? = null
    private var nextTrackPreloadSourceSong: SongItem? = null
    private var nextTrackPreloadExpectedInstanceId = 0L
    private var nextTrackPreloadAttempt: NextTrackPreloadAttempt? = null
    private val nextTrackPreloadInvalidation = MutableStateFlow(0L)
    private var crossfadeJob: Job? = null
    var isCrossfading = false
        private set
    private val crossfadeCompletionGuard = CrossfadeCompletionGuard()
    private val crossfadeController = PlaybackCrossfadeController<SongItem>()
    val crossfadeState: StateFlow<AndroidCrossfadeState?> = crossfadeController.state
    private val queuePreCacheScheduler = QueuePreCacheScheduler(scope)
    private val deferredSabrCacheSongs = linkedMapOf<String, SongItem>()
    private val pendingAutomaticCacheSongs = linkedMapOf<String, SongItem>()
    private val cacheRetryPolicy = CacheRetryPolicy(SystemClock::elapsedRealtime)
    private var cacheQueueSessionId: Long? = null
    private var preCacheJob: Job? = null
    private var djLookaheadJob: Job? = null
    private var lastDjLookaheadInstanceId = 0L

    fun observe(sleepTimer: SleepTimerController) {
        player.consumePreloadedNext = { startQuickManualCrossfadeOrSwap(player.currentPlaybackInstanceId) }

        scope.launch {
            nextTrackPreloadTriggers(
                playbackPosition = player.currentPosition,
                currentMediaItemIndex = player.currentMediaItemIndex,
                songQueue = player.songQueue,
                repeatMode = queue.repeatMode,
                invalidation = nextTrackPreloadInvalidation,
                currentPlaybackInstanceId = { player.currentPlaybackInstanceId },
                hasMore = { queue.playlistPage?.hasMore == true },
                stopAfterCurrentSong = { sleepTimer.isStopAfterCurrentSong },
                isPreloadedTargetActive = { instanceId, nextVideoId ->
                    val token = nextTrackPreloadToken
                    token != null && token.queueSongId == nextVideoId &&
                        nextTrackPreloadExpectedInstanceId == instanceId &&
                        player.isPreloadedPlaybackActive(token)
                },
            ).collectLatest { trigger ->
                if (trigger.shouldPreload && trigger.nextVideoId != null) {
                    if (!trigger.hasValidPreload) {
                        while (isCrossfading) delay(CROSSFADE_UPDATE_INTERVAL_MS.milliseconds)
                        if (nextTrackPreloadToken != null) cancelNextTrackPreload(resetAttempt = false)
                        delay(NEXT_TRACK_PRELOAD_SETTLE_DELAY_MS.milliseconds)
                        scheduleNextTrackPreload(trigger)
                    }
                } else if (nextTrackPreloadToken != null || nextTrackPreloadJob?.isActive == true) {
                    cancelNextTrackPreload()
                }
            }
        }

        // При восстановлении интернета сбрасываем неудачную попытку предзагрузки, чтобы сразу подтянуть следующий трек
        scope.launch {
            var wasConnected = PlaybackNetworkStateStore.current.connected
            PlaybackNetworkStateStore.state.collect { state ->
                val reconnected = !wasConnected && state.connected
                wasConnected = state.connected
                if (reconnected) {
                    if (nextTrackPreloadToken == null && nextTrackPreloadAttempt != null) {
                        nextTrackPreloadAttempt = null
                        nextTrackPreloadRetryCount = 0
                        nextTrackPreloadInvalidation.value++
                    }
                    triggerCustomUpcomingPreload()
                }
            }
        }

        scope.launch {
            combine(
                player.currentPosition,
                player.duration,
                player.isPlaying,
            ) { position, duration, isPlaying ->
                Triple(position, duration, isPlaying)
            }.collect { (position, duration, isPlaying) ->
                val songs = player.songQueue.value
                val next =
                    nextQueuedIndex(
                        songs.size,
                        player.currentMediaItemIndex.value,
                        queue.repeatMode.value,
                        queue.playlistPage?.hasMore == true,
                    )?.let(songs::getOrNull)
                        ?: return@collect
                val current = player.currentSong.value
                val isGapless =
                    Settings.shared.crossfadeGapless && songsShareAlbum(current, next)
                if (AutoMixController.isEnabled &&
                    !isCrossfading &&
                    isPlaying &&
                    !isGapless &&
                    queue.repeatMode.value != Player.REPEAT_MODE_ONE &&
                    !sleepTimer.isStopAfterCurrentSong
                ) {
                    val armedPlan = AutoMixController.armedPlanFor(player.currentPlaybackInstanceId, next.id)
                    if (armedPlan != null) {
                        val armedRendered = AutoMixController.armedRenderedFor(player.currentPlaybackInstanceId, next.id)
                        if (armedRendered != null) {
                            if (!player.isAutoMixSpliceArmed() && position < armedRendered.fadeStartMs) {
                                if (player.armAutoMixSplice(armedRendered)) {
                                    player.seekNextPlayback(armedRendered.nextStartMs)
                                }
                            }
                            if (player.isAutoMixSpliceArmed() &&
                                (player.isAutoMixSpliceStarted() || position >= armedRendered.fadeStartMs - 150L)
                            ) {
                                startSpliceAutoMixTransition(armedRendered)
                                return@collect
                            }
                            if (position < armedRendered.fadeStartMs) {
                                return@collect
                            }
                        }
                        if (position >= armedPlan.cueOutMs) {
                            startAutoMixTransition(armedPlan)
                        }
                        return@collect
                    }
                    // Если анализ ещё идёт — ждём до последних 8 секунд, прежде чем откатиться к обычному кроссфейду
                    if (AutoMixController.phase.value is AutoMixPhase.Preparing && duration > 0L && duration - position > 8_000L) {
                        return@collect
                    }
                }
                val isWave = queue.isMyWaveQueue()
                val crossfadeActive = effectiveCrossfadeEnabled(isWaveQueue = isWave)
                val crossfadeDurationMs =
                    playbackCrossfadeDurationMs(
                        enabled = crossfadeActive,
                        preserveSameAlbumGapless = Settings.shared.crossfadeGapless,
                        sameAlbum = isGapless,
                        configuredDurationMs = effectiveCrossfadeDurationMs(isWaveQueue = isWave),
                        outgoingDurationMs = duration,
                        incomingDurationMs = next.duration?.times(1_000L) ?: duration,
                    )
                if (
                    shouldStartAndroidCrossfade(
                        playbackPositionMs = position,
                        durationMs = duration,
                        crossfadeDurationMs = crossfadeDurationMs,
                        isPlaying = isPlaying,
                        crossfadeEnabled = crossfadeActive,
                        isCrossfading = isCrossfading,
                        repeatMode = queue.repeatMode.value,
                        isGapless = isGapless,
                        stopAfterCurrentSong = sleepTimer.isStopAfterCurrentSong,
                    )
                ) {
                    startAndroidCrossfade()
                }
            }
        }

        scope.launch {
            combine(
                player.currentMediaItemIndex,
                player.songQueue,
                player.currentPlaybackResource,
                player.playbackStateFlow,
                nextTrackPreloadResourceState,
            ) { currentIndex, queue, resource, playbackState, preloaded ->
                val currentSongId = queue.getOrNull(currentIndex)?.id
                listOf(resource?.videoId, currentSongId, playbackState, preloaded?.videoId)
            }.combine(queue.repeatMode) { targets, repeat -> targets to repeat }
                .distinctUntilChanged()
                .collect { scheduleQueuePreCache(queue.queueSessionId) }
        }

        scope.launch {
            combine(player.isPlaying, player.currentSong) { playing, song -> playing to song }
                .distinctUntilChanged()
                .collect { (playing, _) ->
                    if (playing) {
                        scheduleQueuePreCache(queue.queueSessionId)
                        scheduleDjQueueLookahead(player.currentPlaybackInstanceId)
                    }
                }
        }

        scope.launch {
            snapshotFlow { Triple(Settings.shared.videoViewerVisible, Settings.shared.crossfadeEnabled, Settings.shared.crossfadeGapless) }
                .distinctUntilChanged()
                .collect { cancelNextTrackPreload() }
        }

        scope.launch {
            CustomConfigStore.sharedInstance?.config?.collect { cfg ->
                if (!cfg.autoMixEnabled) {
                    AutoMixController.clear()
                    if (!isCrossfading) {
                        player.resetAutoMixEq()
                        if (nextTrackPreloadToken != null && !player.hasSeparateNextDeck() &&
                            effectiveCrossfadeEnabled(isWaveQueue = queue.isMyWaveQueue())
                        ) {
                            cancelNextTrackPreload(resetAttempt = true)
                        }
                    }
                } else {
                    val curSong = player.currentSong.value
                    val nextSong = nextTrackPreloadSong
                    val nextRes = nextTrackPreloadResource
                    val expectedInst = nextTrackPreloadExpectedInstanceId
                    if (nextTrackPreloadToken != null && player.hasSeparateNextDeck() && !isCrossfading) {
                        // AutoMix работает в одном потоке ExoPlayer (плейлист без второй деки) — пересоздаём предзагрузку
                        cancelNextTrackPreload(resetAttempt = true)
                    } else if (curSong != null && nextSong != null && nextRes != null &&
                        expectedInst == player.currentPlaybackInstanceId && !isCrossfading
                    ) {
                        AutoMixController.prepareForPair(
                            playbackInstanceId = expectedInst,
                            outgoingSong = curSong,
                            outgoingResource = player.currentPlaybackResource.value,
                            outgoingDurationMs = player.duration.value,
                            incomingSong = nextSong,
                            incomingResource = nextRes,
                            userSpeed = player.playbackSpeed.value,
                            userPitch = player.playbackPitch.value,
                            targetSampleRateProvider = { player.currentAudioSampleRate() },
                            onRenderedReady = ::onRenderedAutoMixReady,
                        )
                    }
                }
            }
        }

        scope.launch {
            snapshotFlow { Settings.shared.maxSongCacheSize }
                .distinctUntilChanged()
                .collect { cacheSize ->
                    withContext(Dispatchers.IO) { DirectPlaybackCache.clear() }
                    audioCacheManager.sabrPlaybackCache.clear()
                    if (cacheSize == 0) {
                        preCacheJob?.cancel()
                        preCacheJob = null
                        deferredSabrCacheSongs.clear()
                        pendingAutomaticCacheSongs.clear()
                        cancelSongCache()
                    } else {
                        scheduleQueuePreCache(queue.queueSessionId)
                        nextTrackPreloadResource?.let { resource ->
                            preCacheJob?.cancel()
                            preCacheJob =
                                scope.launch(Dispatchers.IO) {
                                    audioCacheManager.prefetchPlayback(resource)
                                }
                        }
                    }
                }
        }
    }

    private fun triggerCustomUpcomingPreload() {
        val index = player.currentMediaItemIndex.value
        val songs = player.songQueue.value
        if (index !in songs.indices) return
        val upcoming = songs.drop(index).take(8)
        val vibeTag = if (queue.isMyWaveQueue()) AiWaveEngine.sharedInstance?.currentVibeTag() else null
        CustomMediaCacheManager.preloadUpcomingTracks(songs = upcoming, vibeTag = vibeTag)
    }

    /**
     * Живой нейронный DJ-перестановщик очереди для «Моей волны» (работает на VK, Яндекс, YouTube и Gemini):
     * пока играет текущий трек, `beats.mbm` в фоне анализирует до 7 ближайших треков (`i+1 .. i+7`) —
     * из локального кэша или по прямым ссылкам потока — и выстраивает всё окно в плотную DJ-цепочку
     * по реальным BPM (±12% и ×2/÷2) и колесу Камелота.
     * Если `i+1` уже вооружён на стык или до конца трека меньше 22 с — не трогает `i+1`, но перестраивает хвост `i+2 .. i+7`!
     */
    private fun scheduleDjQueueLookahead(playbackInstanceId: Long) {
        if (!AutoMixController.isEnabled || !queue.isMyWaveQueue() || isCrossfading) return
        if (queue.repeatMode.value == Player.REPEAT_MODE_ONE) return
        if (playbackInstanceId <= 0L || playbackInstanceId == lastDjLookaheadInstanceId) return
        val currentIdx = player.currentMediaItemIndex.value
        val initialSongs = player.songQueue.value
        val currentSong = initialSongs.getOrNull(currentIdx) ?: return
        if (currentIdx + 2 >= initialSongs.size) return

        djLookaheadJob?.cancel()
        djLookaheadJob =
            scope.launch {
                delay(900.milliseconds)
                if (!AutoMixController.isEnabled || !queue.isMyWaveQueue() || isCrossfading) return@launch
                if (player.currentPlaybackInstanceId != playbackInstanceId) return@launch

                val songs = player.songQueue.value
                val idxNow = player.currentMediaItemIndex.value
                if (idxNow != currentIdx || songs.getOrNull(idxNow)?.id != currentSong.id) return@launch

                val windowEnd = minOf(songs.lastIndex, idxNow + 7)
                if (windowEnd <= idxNow + 1) return@launch
                val immediateNext = songs[idxNow + 1]
                // Не ломаем авторскую последовательность альбома
                if (songsShareAlbum(currentSong, immediateNext)) {
                    lastDjLookaheadInstanceId = playbackInstanceId
                    return@launch
                }

                // 1. Запускаем анализ текущего трека и всех уже закэшированных кандидатов
                AutoMixAnalyzerService.requestAnalysis(currentSong, player.currentPlaybackResource.value)
                val windowIndices = (idxNow + 1)..windowEnd
                val needResolve = ArrayList<SongItem>()
                for (i in windowIndices) {
                    val s = songs[i]
                    if (AutoMixAnalyzerService.getSignature(s.id) != null) continue
                    if (CustomMediaCacheManager.findLocalAudioFile(s.id) != null) {
                        AutoMixAnalyzerService.requestAnalysis(s, resource = null)
                    } else if (i == idxNow + 1 && nextTrackPreloadSong?.id == s.id && nextTrackPreloadResource != null) {
                        AutoMixAnalyzerService.requestAnalysis(s, resource = nextTrackPreloadResource)
                    } else {
                        needResolve.add(s)
                    }
                }

                // 2. Для ещё не закэшированных треков (например, свежая пачка VK/Яндекс) быстро резолвим URL и кормим beats.mbm
                if (needResolve.isNotEmpty() && PlaybackNetworkStateStore.current.connected) {
                    withTimeoutOrNull(6_000L) {
                        coroutineScope {
                            needResolve.take(6).map { s ->
                                async(Dispatchers.IO) {
                                    if (player.currentPlaybackInstanceId != playbackInstanceId || !AutoMixController.isEnabled) {
                                        return@async
                                    }
                                    val localNow = CustomMediaCacheManager.findLocalAudioFile(s.id)
                                    if (localNow != null) {
                                        AutoMixAnalyzerService.requestAnalysis(s, resource = null)
                                    } else {
                                        val res = runCatching { fetchPlaybackResource(s, false) }.getOrNull()
                                        if (res != null && !res.isSabr) {
                                            AutoMixAnalyzerService.requestAnalysis(s, resource = res)
                                        }
                                    }
                                }
                            }.awaitAll()
                        }
                    }
                }

                // 3. Ждём готовности сигнатур beats.mbm (до 14 с)
                val deadlineMs = SystemClock.elapsedRealtime() + 14_000L
                while (isActive && SystemClock.elapsedRealtime() < deadlineMs) {
                    if (player.currentPlaybackInstanceId != playbackInstanceId || isCrossfading) return@launch
                    val curSig = AutoMixAnalyzerService.getSignature(currentSong.id)
                    if (curSig != null) {
                        val analyzedCount = windowIndices.count { i -> AutoMixAnalyzerService.getSignature(songs[i].id) != null }
                        val settledCount = windowIndices.count { i -> AutoMixAnalyzerService.isSettled(songs[i].id) }
                        if (settledCount >= windowIndices.count() || analyzedCount >= minOf(5, windowIndices.count())) break
                    }
                    delay(400.milliseconds)
                }

                if (!AutoMixController.isEnabled || !queue.isMyWaveQueue() || isCrossfading) return@launch
                if (player.currentPlaybackInstanceId != playbackInstanceId) return@launch

                val latestSongs = player.songQueue.value
                val latestIdx = player.currentMediaItemIndex.value
                if (latestIdx != idxNow || latestSongs.getOrNull(latestIdx)?.id != currentSong.id) return@launch

                val curSig = AutoMixAnalyzerService.getSignature(currentSong.id) ?: return@launch
                val finalDur = player.duration.value
                val finalPos = player.currentPosition.value
                val canReorderImmediate =
                    !player.isAutoMixSpliceArmed() &&
                        !player.isAutoMixSpliceStarted() &&
                        (finalDur <= 0L || finalDur - finalPos >= 22_000L)

                val sliceStart = if (canReorderImmediate) latestIdx + 1 else latestIdx + 2
                val sliceEnd = minOf(latestSongs.lastIndex, latestIdx + 7)
                if (sliceEnd <= sliceStart) {
                    lastDjLookaheadInstanceId = playbackInstanceId
                    return@launch
                }

                val anchorSong = if (canReorderImmediate) currentSong else latestSongs[latestIdx + 1]
                val anchorSig = if (canReorderImmediate) curSig else (AutoMixAnalyzerService.getSignature(anchorSong.id) ?: curSig)
                val anchorArtistKey = CustomConfigStore.buildArtistKey(anchorSong.artists.firstOrNull()?.name.orEmpty())

                val candidates =
                    (sliceStart..sliceEnd).map { i ->
                        val s = latestSongs[i]
                        AutoMixQueueCandidate(
                            queueIndex = i,
                            songId = s.id,
                            artistKey = CustomConfigStore.buildArtistKey(s.artists.firstOrNull()?.name.orEmpty()),
                            signature = AutoMixAnalyzerService.getSignature(s.id),
                        )
                    }

                lastDjLookaheadInstanceId = playbackInstanceId
                val desiredOriginalIndices =
                    AutoMixTransitionPlanner.orderUpcomingWindow(
                        anchorSignature = anchorSig,
                        anchorArtistKey = anchorArtistKey,
                        upcoming = candidates,
                    ) ?: return@launch

                val desiredIds = desiredOriginalIndices.map { latestSongs[it].id }
                val previousImmediateId = latestSongs.getOrNull(latestIdx + 1)?.id
                for ((offset, targetId) in desiredIds.withIndex()) {
                    if (isCrossfading || player.currentPlaybackInstanceId != playbackInstanceId) break
                    val targetSlot = sliceStart + offset
                    val curQueue = player.songQueue.value
                    val curPosIdx =
                        (targetSlot..minOf(curQueue.lastIndex, sliceEnd))
                            .firstOrNull { curQueue[it].id == targetId }
                            ?: continue
                    if (curPosIdx != targetSlot) {
                        player.moveQueueItem(curPosIdx, targetSlot)
                    }
                }
                val newImmediateId = player.songQueue.value.getOrNull(latestIdx + 1)?.id
                Timber.tag(TAG).d(
                    "DJ lookahead chained %d upcoming tracks from '%s' (BPM=%.1f, immediateChanged=%s)",
                    desiredIds.size,
                    anchorSong.title,
                    anchorSig.primaryBpm ?: 0f,
                    previousImmediateId != newImmediateId,
                )
            }
    }

    private fun schedulePreloadRetryIfEligible(
        sessionId: Long,
        attempt: NextTrackPreloadAttempt,
    ) {
        val key = "${attempt.currentPlaybackInstanceId}::${attempt.nextVideoId}"
        if (nextTrackPreloadRetryKey != key) {
            nextTrackPreloadRetryKey = key
            nextTrackPreloadRetryCount = 0
        }
        if (nextTrackPreloadRetryCount >= MAX_PRELOAD_RETRIES) return
        if (!PlaybackNetworkStateStore.current.connected) return

        nextTrackPreloadRetryCount += 1
        val delayMs = PRELOAD_RETRY_BASE_DELAY_MS * nextTrackPreloadRetryCount
        nextTrackPreloadRetryJob?.cancel()
        nextTrackPreloadRetryJob =
            scope.launch {
                delay(delayMs.milliseconds)
                if (
                    sessionId == queue.queueSessionId &&
                    player.currentPlaybackInstanceId == attempt.currentPlaybackInstanceId &&
                    nextTrackPreloadToken == null &&
                    nextTrackPreloadAttempt == attempt
                ) {
                    nextTrackPreloadAttempt = null
                    nextTrackPreloadInvalidation.value++
                }
            }
    }

    fun scheduleNextTrackPreload(trigger: NextTrackPreloadTrigger) {
        if (trigger.invalidationGeneration != nextTrackPreloadInvalidation.value) return
        val nextVideoId = trigger.nextVideoId ?: return
        val preloadToken = nextTrackPreloadToken
        if (
            preloadToken?.queueSongId == trigger.nextVideoId &&
            nextTrackPreloadExpectedInstanceId == trigger.currentPlaybackInstanceId &&
            player.isPreloadedPlaybackActive(preloadToken)
        ) {
            return
        }
        val sessionId = queue.queueSessionId
        val currentVideoId = player.currentPlaybackResource.value?.videoId ?: return
        val nextSong =
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.takeIf { it.id == trigger.nextVideoId } ?: return
        val sourceSong = SongMetadataState.apply(nextSong)
        val wantNextVideo =
            shouldRequestQueueVideo(
                isVideoSong = nextSong.isVideoSong,
                isVideoModeActive = Settings.shared.videoViewerVisible,
                isLocal = nextSong.isLocal || nextSong.id.startsWith("local_"),
                isPodcast = nextSong.isPodcast,
                videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
            )
        val attempt = NextTrackPreloadAttempt(trigger.currentPlaybackInstanceId, nextSong.id, wantNextVideo)
        if (nextTrackPreloadAttempt == attempt) return
        cancelNextTrackPreload(resetAttempt = false)
        nextTrackPreloadAttempt = attempt
        nextTrackPreloadJob =
            scope.launch {
                if (!isCurrentPreloadTarget(sessionId, trigger, currentVideoId, nextSong, wantNextVideo)) return@launch
                val cachedAudio =
                    if (!wantNextVideo && nextSong.canSwitchToAudioTrack) {
                        audioCacheManager.getCachedPlaybackResource(sourceSong)
                    } else {
                        null
                    }
                val selection =
                    resolveAndroidAudioTrackSelection(
                        sourceSong = sourceSong,
                        positionMs = 0L,
                        wantVideo = wantNextVideo,
                        cachedAudio = cachedAudio,
                        sourceIsDownloaded = cachedAudio != null && audioCacheManager.isDownloaded(sourceSong.id),
                        allowCounterpartLookup =
                            canSwapToAudioCounterpart(
                                videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
                                networkConnected = PlaybackNetworkStateStore.current.connected,
                                remotePlaybackActive = false,
                                guestPlaybackLocked = false,
                            ),
                        isCounterpartAllowed = { !BlockedContent.isBlocked(it) },
                    )
                var playbackSong = selection.song
                var playbackPositionMs = selection.positionMs
                var resource = selection.cachedAudio ?: fetchPlaybackResource(playbackSong, wantNextVideo)
                if (resource == null && playbackSong.id != nextSong.id) {
                    playbackSong = sourceSong
                    playbackPositionMs = 0L
                    resource = cachedAudio ?: fetchPlaybackResource(playbackSong, wantNextVideo)
                }
                if (!isCurrentPreloadTarget(sessionId, trigger, currentVideoId, nextSong, wantNextVideo)) {
                    return@launch
                }
                if (resource == null) {
                    schedulePreloadRetryIfEligible(sessionId, attempt)
                    return@launch
                }
                if (playbackSong.isPodcast && episodeResumePosition(playbackSong, resource.durationSeconds?.times(1000L) ?: 0L) > 0L) {
                    return@launch
                }
                var token =
                    withContext(Dispatchers.IO) {
                        player.prepareNextTrack(
                            resource = resource,
                            expectedCurrentPlaybackInstanceId = trigger.currentPlaybackInstanceId,
                            expectedCurrentVideoId = currentVideoId,
                            startPaused = true,
                            queueSongId = nextSong.id,
                            positionMs = playbackPositionMs,
                            playbackSong = playbackSong,
                            sourceSong = sourceSong,
                            onFailure = preloadFailureHandler(resource, playbackSong, wantNextVideo, sessionId, attempt),
                        )
                    }
                if (token == null && playbackSong.id != nextSong.id) {
                    playbackSong = sourceSong
                    playbackPositionMs = 0L
                    resource = cachedAudio ?: fetchPlaybackResource(playbackSong, wantNextVideo)
                    if (resource == null) {
                        schedulePreloadRetryIfEligible(sessionId, attempt)
                        return@launch
                    }
                    token =
                        withContext(Dispatchers.IO) {
                            player.prepareNextTrack(
                                resource = resource,
                                expectedCurrentPlaybackInstanceId = trigger.currentPlaybackInstanceId,
                                expectedCurrentVideoId = currentVideoId,
                                startPaused = true,
                                queueSongId = nextSong.id,
                                positionMs = playbackPositionMs,
                                playbackSong = playbackSong,
                                sourceSong = sourceSong,
                                onFailure = preloadFailureHandler(resource, playbackSong, wantNextVideo, sessionId, attempt),
                            )
                        }
                }
                val preparedToken =
                    token ?: run {
                        schedulePreloadRetryIfEligible(sessionId, attempt)
                        return@launch
                    }
                if (!isCurrentPreloadTarget(sessionId, trigger, currentVideoId, nextSong, wantNextVideo)) {
                    if (player.isPreloadedPlaybackActive(preparedToken)) player.cancelNext()
                    return@launch
                }
                nextTrackPreloadRetryCount = 0
                nextTrackPreloadRetryJob?.cancel()
                nextTrackPreloadRetryJob = null
                nextTrackPreloadToken = preparedToken
                nextTrackPreloadResource = resource
                nextTrackPreloadSong = playbackSong
                nextTrackPreloadSourceSong = sourceSong
                nextTrackPreloadExpectedInstanceId = trigger.currentPlaybackInstanceId
                if (AutoMixController.isEnabled) {
                    val currentSongNow = player.currentSong.value
                    if (currentSongNow != null) {
                        AutoMixController.prepareForPair(
                            playbackInstanceId = trigger.currentPlaybackInstanceId,
                            outgoingSong = currentSongNow,
                            outgoingResource = player.currentPlaybackResource.value,
                            outgoingDurationMs = player.duration.value,
                            incomingSong = playbackSong,
                            incomingResource = resource,
                            userSpeed = player.playbackSpeed.value,
                            userPitch = player.playbackPitch.value,
                            targetSampleRateProvider = { player.currentAudioSampleRate() },
                            onRenderedReady = ::onRenderedAutoMixReady,
                        )
                    }
                }
                preCacheJob?.cancel()
                preCacheJob =
                    scope.launch(Dispatchers.IO) {
                        audioCacheManager.prefetchPlayback(resource)
                    }
            }
    }

    private fun preloadFailureHandler(
        resource: PlaybackResource,
        song: SongItem,
        wantVideo: Boolean,
        sessionId: Long,
        attempt: NextTrackPreloadAttempt,
    ): (Throwable) -> Unit =
        { error ->
            scope.launch(Dispatchers.IO) { onPreloadFailure(resource, song, wantVideo, error) }
            scope.launch { schedulePreloadRetryIfEligible(sessionId, attempt) }
        }

    fun cancelNextTrackPreload(resetAttempt: Boolean = true) {
        preCacheJob?.cancel()
        preCacheJob = null
        nextTrackPreloadJob?.cancel()
        nextTrackPreloadJob = null
        nextTrackPreloadRetryJob?.cancel()
        nextTrackPreloadRetryJob = null
        nextTrackPreloadToken = null
        nextTrackPreloadResource = null
        nextTrackPreloadSong = null
        nextTrackPreloadSourceSong = null
        nextTrackPreloadExpectedInstanceId = 0L
        if (resetAttempt) {
            nextTrackPreloadAttempt = null
            nextTrackPreloadRetryCount = 0
            nextTrackPreloadRetryKey = null
            nextTrackPreloadInvalidation.value++
        }
        AutoMixController.clear()
        player.resetAutoMixEq()
        player.cancelNext()
    }

    private fun startQuickManualCrossfadeOrSwap(completedPlaybackInstanceId: Long): Boolean {
        if (isCrossfading) return false
        val token = nextTrackPreloadToken ?: return false
        val resource = nextTrackPreloadResource ?: return false
        if (!isPreloadedPlaybackModeCurrent() || nextTrackPreloadExpectedInstanceId != completedPlaybackInstanceId) {
            cancelNextTrackPreload()
            return false
        }
        val nextSong = nextTrackPreloadSong ?: player.songQueue.value.firstOrNull { it.id == token.queueSongId } ?: return false
        if (!player.isPreloadedPlaybackActive(token)) return false

        // Пробуем запустить отдельный предзагруженный плеер для мягкого перехлёста 450 мс
        player.setCrossfadeVolumes(100f, 0f)
        if (!player.startNextPlayback()) {
            player.setCrossfadeVolumes(100f, 0f)
            return consumePreloadedNext(completedPlaybackInstanceId)
        }

        isCrossfading = true
        crossfadeCompletionGuard.arm(completedPlaybackInstanceId)
        crossfadeJob?.cancel()
        crossfadeJob =
            scope.launch {
                val waitStart = SystemClock.elapsedRealtime()
                while (
                    isActive &&
                    isPreloadedPlaybackModeCurrent() &&
                    player.isPreloadedPlaybackActive(token) &&
                    !player.isNextPlaybackRendering &&
                    SystemClock.elapsedRealtime() - waitStart < MANUAL_RENDER_WAIT_TIMEOUT_MS
                ) {
                    delay(16L.milliseconds)
                }
                if (!isPreloadedPlaybackModeCurrent() || !player.isPreloadedPlaybackActive(token)) {
                    crossfadeCompletionGuard.clear()
                    player.setCrossfadeVolumes(100f, 0f)
                    cancelNextTrackPreload(resetAttempt = false)
                    isCrossfading = false
                    crossfadeJob = null
                    return@launch
                }

                crossfadeController.start(
                    nextSong = nextSong,
                    outgoingSong = player.currentSong.value,
                    positionMs = player.nextPlaybackPositionMs,
                    durationMs = player.nextPlaybackDurationMs,
                )

                val startedAt = SystemClock.elapsedRealtime()
                while (isActive && isPreloadedPlaybackModeCurrent() && player.isPreloadedPlaybackActive(token)) {
                    val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0L)
                    val progress = (elapsed.toFloat() / MANUAL_SKIP_CROSSFADE_MS.toFloat()).coerceIn(0f, 1f)
                    val (outgoingGain, incomingGain) = playbackCrossfadeGains(progress)
                    player.setCrossfadeVolumes(outgoingGain * 100f, incomingGain * 100f)
                    crossfadeController.update(
                        progress = progress,
                        positionMs = player.nextPlaybackPositionMs,
                        durationMs = player.nextPlaybackDurationMs,
                    )
                    if (progress >= 1f) break
                    delay(16L.milliseconds)
                }

                crossfadeController.complete()
                if (
                    completedPlaybackInstanceId == player.currentPlaybackInstanceId &&
                    isPreloadedPlaybackModeCurrent() &&
                    player.swapToPreloadedQueueNext(token, resource, preloadedQueueSongForPromotion())
                ) {
                    crossfadeCompletionGuard.discardConsumedCompletion()
                    nextTrackPreloadJob = null
                    nextTrackPreloadToken = null
                    nextTrackPreloadResource = null
                    nextTrackPreloadSong = null
                    nextTrackPreloadSourceSong = null
                    nextTrackPreloadExpectedInstanceId = 0L
                    nextTrackPreloadAttempt = null
                } else {
                    crossfadeController.cancel()
                    crossfadeCompletionGuard.clear()
                    player.setCrossfadeVolumes(100f, 0f)
                    cancelNextTrackPreload(resetAttempt = false)
                }
                isCrossfading = false
                crossfadeJob = null
            }
        return true
    }

    fun startAndroidCrossfade() {
        val token = nextTrackPreloadToken ?: return
        val resource = nextTrackPreloadResource ?: return
        val expectedInstanceId = nextTrackPreloadExpectedInstanceId
        if (player.currentSong.value == null) return
        val nextSong = nextTrackPreloadSong ?: player.songQueue.value.firstOrNull { it.id == token.queueSongId } ?: return
        if (expectedInstanceId != player.currentPlaybackInstanceId) return
        if (!isPreloadedPlaybackModeCurrent()) {
            cancelNextTrackPreload()
            return
        }
        isCrossfading = true
        crossfadeCompletionGuard.arm(expectedInstanceId)
        crossfadeJob?.cancel()
        crossfadeJob =
            scope.launch {
                if (!isPreloadedPlaybackModeCurrent() || !player.startNextPlayback()) {
                    val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                    crossfadeCompletionGuard.clear()
                    cancelNextTrackPreload(resetAttempt = false)
                    isCrossfading = false
                    if (advanceAfterAbort) onAdvance()
                    return@launch
                }
                val endPositionMs = player.duration.value
                val renderWaitStartedAt = SystemClock.elapsedRealtime()
                while (
                    isActive && isPreloadedPlaybackModeCurrent() && player.isPreloadedPlaybackActive(token) &&
                    !player.isNextPlaybackRendering &&
                    SystemClock.elapsedRealtime() - renderWaitStartedAt < NEXT_RENDER_WAIT_TIMEOUT_MS
                ) {
                    delay(CROSSFADE_UPDATE_INTERVAL_MS.milliseconds)
                }
                if (!isPreloadedPlaybackModeCurrent() || !player.isPreloadedPlaybackActive(token) || !player.isNextPlaybackRendering) {
                    val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                    crossfadeCompletionGuard.clear()
                    cancelNextTrackPreload()
                    isCrossfading = false
                    crossfadeJob = null
                    if (advanceAfterAbort) onAdvance()
                    return@launch
                }
                val startPositionMs = player.getRealtimePositionMs()
                var progress = if (crossfadeCompletionGuard.hasConsumedCompletion) 1f else 0f
                crossfadeController.start(
                    nextSong = nextSong,
                    outgoingSong = player.currentSong.value,
                    positionMs = player.nextPlaybackPositionMs,
                    durationMs = player.nextPlaybackDurationMs,
                )
                val playbackActive =
                    combine(player.wantsPlaybackState, player.isPlaying, player.playbackStateFlow) { requested, playing, state ->
                        requested && (playing || state == Player.STATE_ENDED)
                    }
                runCrossfadeFrames(playbackActive) {
                    if (!isPreloadedPlaybackModeCurrent() || !player.isPreloadedPlaybackActive(token)) {
                        val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                        player.setTransitionVolume(100f)
                        crossfadeController.cancel()
                        crossfadeCompletionGuard.clear()
                        cancelNextTrackPreload()
                        isCrossfading = false
                        crossfadeJob = null
                        if (advanceAfterAbort) onAdvance()
                        return@launch
                    }
                    progress =
                        maxOf(
                            progress,
                            playbackCrossfadeProgress(
                                startPositionMs,
                                endPositionMs,
                                player.getRealtimePositionMs(),
                                outgoingHasEnded = crossfadeCompletionGuard.hasConsumedCompletion,
                            ),
                        )
                    val (outgoingGain, incomingGain) = playbackCrossfadeGains(progress)
                    player.setCrossfadeVolumes(outgoingGain * 100f, incomingGain * 100f)
                    crossfadeController.update(
                        progress = progress,
                        positionMs = player.nextPlaybackPositionMs,
                        durationMs = player.nextPlaybackDurationMs,
                    )
                    progress < 1f
                }
                crossfadeController.complete()
                var advanceAfterAbort = false
                if (
                    expectedInstanceId == player.currentPlaybackInstanceId && isPreloadedPlaybackModeCurrent() &&
                    player.swapToPreloadedQueueNext(token, resource, preloadedQueueSongForPromotion())
                ) {
                    crossfadeCompletionGuard.discardConsumedCompletion()
                    nextTrackPreloadJob = null
                    nextTrackPreloadToken = null
                    nextTrackPreloadResource = null
                    nextTrackPreloadSong = null
                    nextTrackPreloadSourceSong = null
                    nextTrackPreloadExpectedInstanceId = 0L
                    nextTrackPreloadAttempt = null
                } else {
                    crossfadeController.cancel()
                    advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                    player.setCrossfadeVolumes(100f, 0f)
                    cancelNextTrackPreload(resetAttempt = false)
                    if (!advanceAfterAbort && expectedInstanceId == player.currentPlaybackInstanceId) player.skipToNext()
                }
                isCrossfading = false
                crossfadeJob = null
                if (advanceAfterAbort) onAdvance()
            }
    }

    private fun onRenderedAutoMixReady(
        playbackInstanceId: Long,
        nextSongId: String,
        rendered: RenderedAutoMixTransition,
    ) {
        scope.launch {
            if (isCrossfading) return@launch
            if (player.currentPlaybackInstanceId != playbackInstanceId) return@launch
            val token = nextTrackPreloadToken ?: return@launch
            if (token.queueSongId != nextSongId && nextTrackPreloadSong?.id != nextSongId) return@launch
            if (player.armAutoMixSplice(rendered)) {
                Timber.tag(TAG).d(
                    "Armed single-stream DJ splice (%s, start=%dms, nextStart=%dms)",
                    rendered.plan.technique.name,
                    rendered.fadeStartMs,
                    rendered.nextStartMs,
                )
            }
        }
    }

    /**
     * Сэмпл-точный однопоточный DJ-переход:
     * весь микс (`BASS_SWAP` / `FILTER_SWEEP` / `REVERB_WASH_DROP` + 2с WSOLA release) уже вклеен
     * прямо в PCM-поток основного `exo` через `AutoMixSpliceAudioProcessor` (один `AudioTrack`, 0.00 мс дрейфа).
     * В конце 0.65с чистого хвоста входящего трека (на скорости 1.0x) бесшовно разогреваем `nextPlayer` в тишине
     * и за 30 мс передаём эстафету без щелчков и пауз.
     */
    fun startSpliceAutoMixTransition(rendered: RenderedAutoMixTransition) {
        val token = nextTrackPreloadToken ?: return
        val resource = nextTrackPreloadResource ?: return
        val expectedInstanceId = nextTrackPreloadExpectedInstanceId
        if (player.currentSong.value == null) return
        val nextSong = nextTrackPreloadSong ?: player.songQueue.value.firstOrNull { it.id == token.queueSongId } ?: return
        if (expectedInstanceId != player.currentPlaybackInstanceId) return
        if (!isPreloadedPlaybackModeCurrent()) {
            player.disarmAutoMixSplice()
            cancelNextTrackPreload()
            return
        }

        val plan = rendered.plan
        isCrossfading = true
        crossfadeCompletionGuard.arm(expectedInstanceId)
        crossfadeJob?.cancel()
        crossfadeJob =
            scope.launch {
                val cushionMs = minOf(120L, ((rendered.endOutMs - rendered.fadeEndMs) / 3L).coerceAtLeast(0L))
                val handoffOutMs = (rendered.endOutMs - cushionMs).coerceAtLeast(rendered.fadeEndMs + 40L)
                val handoffNextMs = (rendered.nextStartMs - cushionMs).coerceAtLeast(0L)
                val warmupLeadMs = minOf(240L, handoffNextMs)
                val nextSeekStartMs = (handoffNextMs - warmupLeadMs).coerceAtLeast(0L)

                player.setCrossfadeVolumes(100f, 0f)
                player.seekNextPlayback(nextSeekStartMs)
                player.setNextPlaybackSpeed(player.playbackSpeed.value)

                var nextWarmingUp = false
                var nextWarmupStartedAt = 0L
                var progress = 0f

                crossfadeController.start(
                    nextSong = nextSong,
                    outgoingSong = player.currentSong.value,
                    positionMs = plan.cueInMs,
                    durationMs = player.nextPlaybackDurationMs,
                )
                AutoMixController.markMixing(plan, nextSong.id, nextSong.title, progress = 0f)

                val playbackActive =
                    combine(player.wantsPlaybackState, player.isPlaying, player.playbackStateFlow) { requested, playing, state ->
                        requested && (playing || state == Player.STATE_ENDED)
                    }
                runCrossfadeFrames(playbackActive) {
                    if (!isPreloadedPlaybackModeCurrent() || !player.isPreloadedPlaybackActive(token)) {
                        val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                        player.setTransitionVolume(100f)
                        player.resetAutoMixEq()
                        AutoMixController.clear()
                        crossfadeController.cancel()
                        crossfadeCompletionGuard.clear()
                        cancelNextTrackPreload()
                        isCrossfading = false
                        crossfadeJob = null
                        if (advanceAfterAbort) onAdvance()
                        return@launch
                    }

                    val outPos = player.getRealtimePositionMs()
                    val blendSpanMs = (rendered.fadeEndMs - rendered.fadeStartMs).coerceAtLeast(1L)
                    val blendProgress =
                        if (crossfadeCompletionGuard.hasConsumedCompletion) {
                            1f
                        } else {
                            ((outPos - rendered.fadeStartMs).toFloat() / blendSpanMs.toFloat()).coerceIn(0f, 1f)
                        }
                    progress = maxOf(progress, blendProgress)

                    val estimatedIncomingPos =
                        if (nextWarmingUp && player.isNextPlaybackRendering) {
                            player.nextPlaybackPositionMs
                        } else {
                            plan.incomingTimeFor(outPos.coerceAtLeast(rendered.fadeStartMs)).coerceAtLeast(0L)
                        }

                    AutoMixController.markMixing(plan, nextSong.id, nextSong.title, progress)
                    crossfadeController.update(
                        progress = progress,
                        positionMs = estimatedIncomingPos,
                        durationMs = player.nextPlaybackDurationMs,
                    )

                    val remainingToHandoffMs = handoffOutMs - outPos
                    if (!nextWarmingUp && (remainingToHandoffMs <= warmupLeadMs || crossfadeCompletionGuard.hasConsumedCompletion)) {
                        nextWarmingUp = true
                        nextWarmupStartedAt = SystemClock.elapsedRealtime()
                        if (!player.startNextPlayback()) {
                            return@runCrossfadeFrames false
                        }
                    }

                    val readyToSwap =
                        crossfadeCompletionGuard.hasConsumedCompletion ||
                            (
                                remainingToHandoffMs <= 20L &&
                                    (
                                        player.isNextPlaybackRendering ||
                                            (nextWarmupStartedAt > 0L && SystemClock.elapsedRealtime() - nextWarmupStartedAt >= 180L)
                                    )
                            )
                    !readyToSwap
                }

                // 30мс бесшовная передача между двумя одинаковыми копиями чистого входящего трека (на 1.0x)
                if (!nextWarmingUp && player.isPreloadedPlaybackActive(token)) {
                    player.seekNextPlayback(handoffNextMs)
                    player.startNextPlayback()
                }
                if (player.isPreloadedPlaybackActive(token) && !crossfadeCompletionGuard.hasConsumedCompletion) {
                    val handoffSteps = 3
                    for (step in 1..handoffSteps) {
                        val frac = step.toFloat() / handoffSteps.toFloat()
                        player.setCrossfadeVolumes((1f - frac) * 100f, frac * 100f)
                        delay(10.milliseconds)
                    }
                } else {
                    player.setCrossfadeVolumes(0f, 100f)
                }

                crossfadeController.complete()
                var advanceAfterAbort = false
                if (
                    expectedInstanceId == player.currentPlaybackInstanceId && isPreloadedPlaybackModeCurrent() &&
                    player.swapToPreloadedQueueNext(token, resource, preloadedQueueSongForPromotion())
                ) {
                    crossfadeCompletionGuard.discardConsumedCompletion()
                    player.resetAutoMixEq()
                    AutoMixController.clear()
                    nextTrackPreloadJob = null
                    nextTrackPreloadToken = null
                    nextTrackPreloadResource = null
                    nextTrackPreloadSong = null
                    nextTrackPreloadSourceSong = null
                    nextTrackPreloadExpectedInstanceId = 0L
                    nextTrackPreloadAttempt = null
                } else {
                    crossfadeController.cancel()
                    advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                    player.setCrossfadeVolumes(100f, 0f)
                    player.resetAutoMixEq()
                    AutoMixController.clear()
                    cancelNextTrackPreload(resetAttempt = false)
                    if (!advanceAfterAbort && expectedInstanceId == player.currentPlaybackInstanceId) player.skipToNext()
                }
                isCrossfading = false
                crossfadeJob = null
                if (advanceAfterAbort) onAdvance()
            }
    }

    fun startAutoMixTransition(plan: AutoMixPlan) {
        val token = nextTrackPreloadToken ?: return
        val resource = nextTrackPreloadResource ?: return
        val expectedInstanceId = nextTrackPreloadExpectedInstanceId
        if (player.currentSong.value == null) return
        val nextSong = nextTrackPreloadSong ?: player.songQueue.value.firstOrNull { it.id == token.queueSongId } ?: return
        if (expectedInstanceId != player.currentPlaybackInstanceId) return
        if (!isPreloadedPlaybackModeCurrent()) {
            cancelNextTrackPreload()
            return
        }
        isCrossfading = true
        crossfadeCompletionGuard.arm(expectedInstanceId)
        crossfadeJob?.cancel()
        crossfadeJob =
            scope.launch {
                val bassSwapFraction =
                    plan.bassSwapAtMs
                        ?.let { ((it - plan.cueOutMs).toFloat() / plan.overlapMs.coerceAtLeast(1L).toFloat()).coerceIn(0.25f, 0.75f) }
                        ?: 0.5f
                val swapHalfWidth =
                    if (plan.bassSwapRampMs > 0L && plan.overlapMs > 0L) {
                        ((plan.bassSwapRampMs.toFloat() / plan.overlapMs.toFloat()) * 0.5f).coerceIn(0.03f, 0.16f)
                    } else {
                        0.08f
                    }
                val initialFrame = AutoMixCurves.evaluate(0f, plan.technique, bassSwapFraction, swapHalfWidth)
                val isDelayedEntry =
                    plan.technique == AutoMixTechnique.ECHO_OUT || plan.technique == AutoMixTechnique.VINYL_BRAKE
                val entryThreshold =
                    when (plan.technique) {
                        AutoMixTechnique.ECHO_OUT -> AutoMixCurves.ECHO_CUT_PROGRESS
                        AutoMixTechnique.VINYL_BRAKE -> AutoMixCurves.BRAKE_DROP_PROGRESS
                        else -> 0f
                    }

                player.setCrossfadeVolumes(100f, 0f)
                player.setAutoMixEq(
                    outgoingBass = initialFrame.outgoingBass,
                    outgoingTreble = initialFrame.outgoingTreble,
                    incomingBass = initialFrame.incomingBass,
                    incomingTreble = initialFrame.incomingTreble,
                )
                if (plan.technique == AutoMixTechnique.ECHO_OUT) {
                    player.setOutgoingEchoThrow(
                        enabled = true,
                        delayMs = plan.echoBeatMs.takeIf { it > 0L } ?: 440L,
                        dryCut = false,
                    )
                }
                if (plan.cueInMs > 0L) {
                    player.seekNextPlayback(plan.cueInMs)
                }
                if (plan.beatLocked) {
                    player.setNextPlaybackSpeed(plan.tempoRatio)
                }

                var nextDeckStarted = false
                if (!isDelayedEntry) {
                    if (!isPreloadedPlaybackModeCurrent() || !player.startNextPlayback()) {
                        val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                        crossfadeCompletionGuard.clear()
                        AutoMixController.clear()
                        player.resetAutoMixEq()
                        cancelNextTrackPreload(resetAttempt = false)
                        isCrossfading = false
                        if (advanceAfterAbort) onAdvance()
                        return@launch
                    }
                    nextDeckStarted = true
                    val renderWaitStartedAt = SystemClock.elapsedRealtime()
                    while (
                        isActive && isPreloadedPlaybackModeCurrent() && player.isPreloadedPlaybackActive(token) &&
                        !player.isNextPlaybackRendering &&
                        SystemClock.elapsedRealtime() - renderWaitStartedAt < NEXT_RENDER_WAIT_TIMEOUT_MS
                    ) {
                        delay(CROSSFADE_UPDATE_INTERVAL_MS.milliseconds)
                    }
                    if (!isPreloadedPlaybackModeCurrent() || !player.isPreloadedPlaybackActive(token) || !player.isNextPlaybackRendering) {
                        val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                        crossfadeCompletionGuard.clear()
                        AutoMixController.clear()
                        player.resetAutoMixEq()
                        cancelNextTrackPreload()
                        isCrossfading = false
                        crossfadeJob = null
                        if (advanceAfterAbort) onAdvance()
                        return@launch
                    }

                    // Silent-Sync бит-лок: nextPlayer уже рендерит кадры в полной тишине (inVol = 0),
                    // компенсируем задержку старта AudioTrack точным seek'ом до поднятия громкости!
                    if (plan.beatLocked) {
                        val outNow = player.getRealtimePositionMs()
                        val expectedIn = plan.incomingTimeFor(outNow).coerceAtLeast(0L)
                        val drift = kotlin.math.abs(player.nextPlaybackPositionMs - expectedIn)
                        if (drift > 18L) {
                            player.seekNextPlayback(expectedIn)
                            delay(45.milliseconds)
                            if (!isPreloadedPlaybackModeCurrent() || !player.isPreloadedPlaybackActive(token)) {
                                val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                                crossfadeCompletionGuard.clear()
                                AutoMixController.clear()
                                player.resetAutoMixEq()
                                cancelNextTrackPreload()
                                isCrossfading = false
                                crossfadeJob = null
                                if (advanceAfterAbort) onAdvance()
                                return@launch
                            }
                        }
                    }
                }

                val startPosMs = player.getRealtimePositionMs()
                val startWallMs = SystemClock.elapsedRealtime()
                val effectiveDurationMs = plan.overlapMs.coerceIn(1_800L, 24_000L)
                val playerDur = player.duration.value
                val safeUpperEndMs =
                    if (playerDur > 0L) {
                        (playerDur - 350L).coerceAtLeast(startPosMs + 1_500L)
                    } else {
                        plan.endOutMs
                    }
                val effectiveEndMs = maxOf(plan.endOutMs, startPosMs + 2_000L).coerceAtMost(safeUpperEndMs)
                val phaseLock = AutoMixPhaseLock(plan)
                val levelGuide = AutoMixLevelGuide()
                var progress = if (crossfadeCompletionGuard.hasConsumedCompletion) 1f else 0f
                var lastBrakeSpeed = 1f
                var nextDeckStartedAtWallMs = 0L
                val userSpeedBase = player.playbackSpeed.value

                crossfadeController.start(
                    nextSong = nextSong,
                    outgoingSong = player.currentSong.value,
                    positionMs = player.nextPlaybackPositionMs,
                    durationMs = player.nextPlaybackDurationMs,
                )
                AutoMixController.markMixing(plan, nextSong.id, nextSong.title, progress = 0f)

                val playbackActive =
                    combine(player.wantsPlaybackState, player.isPlaying, player.playbackStateFlow) { requested, playing, state ->
                        requested && (playing || state == Player.STATE_ENDED)
                    }
                runCrossfadeFrames(playbackActive) {
                    if (!isPreloadedPlaybackModeCurrent() || !player.isPreloadedPlaybackActive(token)) {
                        val advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                        player.setTransitionVolume(100f)
                        player.resetAutoMixEq()
                        AutoMixController.clear()
                        crossfadeController.cancel()
                        crossfadeCompletionGuard.clear()
                        cancelNextTrackPreload()
                        isCrossfading = false
                        crossfadeJob = null
                        if (advanceAfterAbort) onAdvance()
                        return@launch
                    }

                    val outPos = player.getRealtimePositionMs()
                    val inPos = player.nextPlaybackPositionMs
                    val computedProgress =
                        if (isDelayedEntry) {
                            val wallElapsed = (SystemClock.elapsedRealtime() - startWallMs).coerceAtLeast(0L)
                            if (crossfadeCompletionGuard.hasConsumedCompletion) {
                                1f
                            } else {
                                (wallElapsed.toFloat() / effectiveDurationMs.toFloat()).coerceIn(0f, 1f)
                            }
                        } else {
                            playbackCrossfadeProgress(
                                startPosMs,
                                effectiveEndMs,
                                outPos,
                                outgoingHasEnded = crossfadeCompletionGuard.hasConsumedCompletion,
                            )
                        }
                    progress = maxOf(progress, computedProgress)

                    // Для ECHO_OUT и VINYL_BRAKE стартуем вторую деку ровно в момент среза/остановки!
                    if (isDelayedEntry && !nextDeckStarted && progress >= entryThreshold) {
                        nextDeckStarted = true
                        nextDeckStartedAtWallMs = SystemClock.elapsedRealtime()
                        if (!player.startNextPlayback()) {
                            progress = 1f
                        }
                    }

                    if (plan.beatLocked && nextDeckStarted) {
                        when (val lockAction = phaseLock.update(outPos, inPos, progress)) {
                            is AutoMixPhaseLock.Action.SeekIncoming -> player.seekNextPlayback(lockAction.targetMs)
                            is AutoMixPhaseLock.Action.SetIncomingSpeed -> player.setNextPlaybackSpeed(lockAction.speed)
                            AutoMixPhaseLock.Action.None -> Unit
                        }
                    }

                    val frame = AutoMixCurves.evaluate(progress, plan.technique, bassSwapFraction, swapHalfWidth)
                    // Нулевая пауза при ECHO_OUT: держим сухой сигнал уходящего до первого реального кадра nextPlayer (макс 280 мс)
                    val nextReadyForCut =
                        !isDelayedEntry ||
                            player.isNextPlaybackRendering ||
                            (nextDeckStartedAtWallMs > 0L && SystemClock.elapsedRealtime() - nextDeckStartedAtWallMs >= 280L)
                    if (plan.technique == AutoMixTechnique.ECHO_OUT) {
                        player.setOutgoingEchoThrow(
                            enabled = frame.outgoingEchoActive,
                            delayMs = plan.echoBeatMs.takeIf { it > 0L } ?: 430L,
                            dryCut = frame.outgoingDryCut && nextReadyForCut,
                        )
                    }
                    if (plan.technique == AutoMixTechnique.VINYL_BRAKE) {
                        val targetSpeed = (userSpeedBase * frame.outgoingSpeedFactor).coerceIn(0.45f, 1.15f)
                        if (kotlin.math.abs(targetSpeed - lastBrakeSpeed) >= 0.015f) {
                            lastBrakeSpeed = targetSpeed
                            player.setOutgoingTransitionSpeed(targetSpeed)
                        }
                    }

                    val levelTrim =
                        if (isDelayedEntry) {
                            1f
                        } else {
                            val (outPow, inPow) = player.currentDeckRmsPower()
                            levelGuide.correction(progress, frame.outgoingGain, frame.incomingGain, outPow, inPow)
                        }
                    val outVol = (frame.outgoingGain * levelTrim * 100f).coerceIn(0f, 100f)
                    val inVol = (frame.incomingGain * levelTrim * 100f).coerceIn(0f, 100f)

                    player.setAutoMixEq(
                        outgoingBass = frame.outgoingBass,
                        outgoingTreble = frame.outgoingTreble,
                        incomingBass = frame.incomingBass,
                        incomingTreble = frame.incomingTreble,
                        outgoingMid = frame.outgoingMid,
                        incomingMid = frame.incomingMid,
                    )
                    player.setCrossfadeVolumes(outVol, inVol)
                    AutoMixController.markMixing(plan, nextSong.id, nextSong.title, progress)
                    crossfadeController.update(
                        progress = progress,
                        positionMs = inPos,
                        durationMs = player.nextPlaybackDurationMs,
                    )
                    progress < 1f
                }

                // Если трек успел завершиться раньше порога старта для delayed entry — запускаем вторую деку перед swap
                if (isDelayedEntry && !nextDeckStarted && player.isPreloadedPlaybackActive(token)) {
                    player.setCrossfadeVolumes(0f, 100f)
                    player.startNextPlayback()
                }

                crossfadeController.complete()
                var advanceAfterAbort = false
                if (
                    expectedInstanceId == player.currentPlaybackInstanceId && isPreloadedPlaybackModeCurrent() &&
                    player.swapToPreloadedQueueNext(token, resource, preloadedQueueSongForPromotion())
                ) {
                    crossfadeCompletionGuard.discardConsumedCompletion()
                    player.resetAutoMixEq()
                    if (plan.beatLocked) {
                        player.glideCurrentPlaybackSpeedToUser(durationMs = 3_500L)
                    }
                    AutoMixController.clear()
                    nextTrackPreloadJob = null
                    nextTrackPreloadToken = null
                    nextTrackPreloadResource = null
                    nextTrackPreloadSong = null
                    nextTrackPreloadSourceSong = null
                    nextTrackPreloadExpectedInstanceId = 0L
                    nextTrackPreloadAttempt = null
                } else {
                    crossfadeController.cancel()
                    advanceAfterAbort = crossfadeCompletionGuard.takeConsumedCompletion()
                    player.setCrossfadeVolumes(100f, 0f)
                    player.resetAutoMixEq()
                    AutoMixController.clear()
                    cancelNextTrackPreload(resetAttempt = false)
                    if (!advanceAfterAbort && expectedInstanceId == player.currentPlaybackInstanceId) player.skipToNext()
                }
                isCrossfading = false
                crossfadeJob = null
                if (advanceAfterAbort) onAdvance()
            }
    }

    fun cancelAndroidCrossfade() {
        crossfadeJob?.cancel()
        crossfadeJob = null
        crossfadeController.cancel()
        crossfadeCompletionGuard.clear()
        AutoMixController.clear()
        player.resetAutoMixEq()
        if (isCrossfading) {
            player.setCrossfadeVolumes(100f, 0f)
        }
        player.cancelNext()
        isCrossfading = false
    }

    fun cancelSongCache() {
        queuePreCacheScheduler.cancel()
    }

    private fun activeSabrCacheIds(): Set<String> =
        activeSabrCacheTargets(
            current = player.currentPlaybackResource.value,
            currentSongId = player.currentSong.value?.id,
            playbackState = player.playbackStateFlow.value,
            preloaded = nextTrackPreloadResource,
            preloadedSongId = nextTrackPreloadToken?.queueSongId,
        )

    fun scheduleQueuePreCache(sessionId: Long) {
        if (cacheQueueSessionId != sessionId) {
            cacheQueueSessionId = sessionId
            deferredSabrCacheSongs.clear()
            cacheRetryPolicy.reset()
        }
        if (Settings.shared.maxSongCacheSize == 0) {
            deferredSabrCacheSongs.clear()
            cancelSongCache()
            return
        }
        val currentResource = player.currentPlaybackResource.value
        val currentSong = player.currentSong.value
        pendingAutomaticCacheSongs.clear()
        automaticCacheTracks(currentSong, currentResource, player.isPlaying.value)
            .forEach { pendingAutomaticCacheSongs[it.id] = it }
        val targets = (deferredSabrCacheSongs.values + pendingAutomaticCacheSongs.values).distinctBy { it.id }
        if (targets.isEmpty()) return
        queuePreCacheScheduler.schedule {
            cacheQueueSequentially(
                targets = targets.filter { cacheRetryPolicy.canAttempt(it.id) },
                isCurrent = { sessionId == queue.queueSessionId },
                isCached = { id ->
                    audioCacheManager.isCached(id).also { cached ->
                        if (cached) {
                            audioCacheManager.sabrPlaybackCache.discard(id)
                            deferredSabrCacheSongs.remove(id)
                            pendingAutomaticCacheSongs.remove(id)
                            cacheRetryPolicy.succeeded(id)
                        }
                    }
                },
                cache = { song ->
                    if (!song.isLocal) {
                        cacheWhenSabrReleased(
                            song = song,
                            deferred = deferredSabrCacheSongs,
                            activeIds = ::activeSabrCacheIds,
                            resolve = {
                                val direct =
                                    player.currentPlaybackResource.value?.takeIf { it.videoId == song.id && !it.isSabr }
                                        ?: nextTrackPreloadResource?.takeIf { it.videoId == song.id && !it.isSabr }
                                val sabr = audioCacheManager.sabrPlaybackCache.candidate(song.id)
                                if (direct != null) {
                                    direct
                                } else if (sabr?.capture != null) {
                                    sabr.resource
                                } else if ((sabr != null || deferredSabrCacheSongs.containsKey(song.id)) &&
                                    sabr?.canDownload(Settings.shared.historyDuration) != true
                                ) {
                                    deferredSabrCacheSongs.remove(song.id)
                                    null
                                } else {
                                    fetchPlaybackResource(song, false).also { if (it == null) cacheRetryPolicy.failed(song.id) }
                                }
                            },
                            store = { resource ->
                                audioCacheManager.cacheSong(
                                    song = song,
                                    resource = resource,
                                    playbackInstanceId = player.currentPlaybackInstanceId,
                                    isCurrentSong = song.id == player.currentSong.value?.id,
                                )
                                audioCacheManager.isCached(resource.musicVideoId ?: song.id).also { cached ->
                                    if (cached) {
                                        pendingAutomaticCacheSongs.remove(song.id)
                                        cacheRetryPolicy.succeeded(song.id)
                                    } else if (resource.isSabr) {
                                        cacheRetryPolicy.failed(song.id)
                                    }
                                }
                            },
                        )
                    }
                },
                onFailure = { song, error ->
                    cacheRetryPolicy.failed(song.id)
                    Timber.tag(TAG).w(error, "Failed to cache song in queue: %s", song.id)
                },
            )
        }
    }

    fun consumeCrossfadeCompletion(completedPlaybackInstanceId: Long?): Boolean =
        crossfadeCompletionGuard.consume(completedPlaybackInstanceId)

    fun startPreloadedNextAtEof(completedPlaybackInstanceId: Long): Boolean {
        val token = nextTrackPreloadToken ?: return false
        if (!isPreloadedPlaybackModeCurrent()) {
            cancelNextTrackPreload()
            return false
        }
        if (nextTrackPreloadResource == null || nextTrackPreloadExpectedInstanceId != completedPlaybackInstanceId ||
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.id != token.queueSongId ||
            !player.isPreloadedPlaybackActive(token)
        ) {
            return false
        }
        player.setNextVolume(100f)
        return player.startNextPlayback().also { if (!it) player.setNextVolume(0f) }
    }

    fun consumePreloadedNext(completedPlaybackInstanceId: Long): Boolean {
        val token = nextTrackPreloadToken ?: return false
        val resource = nextTrackPreloadResource ?: return false
        if (!isPreloadedPlaybackModeCurrent() || nextTrackPreloadExpectedInstanceId != completedPlaybackInstanceId) {
            cancelNextTrackPreload()
            return false
        }
        val swapped = player.swapToPreloadedQueueNext(token, resource, preloadedQueueSongForPromotion())
        nextTrackPreloadJob = null
        nextTrackPreloadToken = null
        nextTrackPreloadResource = null
        nextTrackPreloadSong = null
        nextTrackPreloadSourceSong = null
        nextTrackPreloadExpectedInstanceId = 0L
        nextTrackPreloadAttempt = null
        AutoMixController.clear()
        if (swapped) crossfadeController.cancel() else player.cancelNext()
        return swapped
    }

    private fun isPreloadedPlaybackModeCurrent(): Boolean {
        val sourceSong = nextTrackPreloadSourceSong ?: return false
        val attempt = nextTrackPreloadAttempt ?: return false
        return isQueuePlaybackModeCurrent(
            song = sourceSong,
            requestedWantVideo = attempt.wantVideo,
            currentVideoViewerVisible = Settings.shared.videoViewerVisible,
            videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
        )
    }

    private fun preloadedQueueSongForPromotion(): SongItem? {
        val sourceSong = nextTrackPreloadSourceSong ?: return nextTrackPreloadSong
        val selectedSong = nextTrackPreloadSong ?: return null
        val queueSong =
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.takeIf { it.id == nextTrackPreloadToken?.queueSongId }
                ?.let(SongMetadataState::apply) ?: return selectedSong
        return mergeSelectedQueueSong(selectedSong, sourceSong, queueSong)
    }

    private fun isCurrentPreloadTarget(
        sessionId: Long,
        trigger: NextTrackPreloadTrigger,
        currentVideoId: String,
        nextSong: SongItem,
        wantVideo: Boolean,
    ): Boolean =
        sessionId == queue.queueSessionId &&
            trigger.invalidationGeneration == nextTrackPreloadInvalidation.value &&
            player.currentPlaybackInstanceId == trigger.currentPlaybackInstanceId &&
            player.currentPlaybackResource.value?.videoId == currentVideoId &&
            player.songQueue.value
                .getOrNull(player.currentMediaItemIndex.value + 1)
                ?.id == nextSong.id &&
            shouldRequestQueueVideo(
                isVideoSong = nextSong.isVideoSong,
                isVideoModeActive = Settings.shared.videoViewerVisible,
                isLocal = nextSong.isLocal || nextSong.id.startsWith("local_"),
                isPodcast = nextSong.isPodcast,
                videoPlaybackEnabled = Settings.shared.musicVideoPlaybackEnabled,
            ) == wantVideo

    internal data class NextTrackPreloadAttempt(
        val currentPlaybackInstanceId: Long,
        val nextVideoId: String,
        val wantVideo: Boolean,
    )
}

internal suspend fun cacheQueueSequentially(
    targets: List<SongItem>,
    isCurrent: () -> Boolean,
    isCached: suspend (String) -> Boolean,
    cache: suspend (SongItem) -> Unit,
    onFailure: (SongItem, Exception) -> Unit,
) {
    for (song in targets) {
        if (!isCurrent()) return
        try {
            if (!isCached(song.id)) cache(song)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            onFailure(song, error)
        }
    }
}
