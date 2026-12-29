package com.metrolist.android.custom.automix

import android.util.Log
import com.metrolist.android.custom.CommunityListsManager
import com.metrolist.android.custom.CustomConfigStore
import com.metrolist.android.custom.CustomMediaCacheManager
import com.metrolist.android.custom.TrackBindingCache
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.isLive
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.playback.songsShareAlbum
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Центральный контроллер Volna AutoMix:
 * - держит публичный `phase: StateFlow<AutoMixPhase>` для UI-капсулы и таймлайна в плеере;
 * - запускает фоновый нейросетевой анализ пары `(currentSong, nextSong)` (`beats.mbm`);
 * - строит `AutoMixPlan`, декодирует стерео-окна и заранее рендерит сэмпл-точный DJ-стык
 *   `RenderedAutoMixTransition` (WSOLA + 4th-order Linkwitz-Riley + SweepFilter + ClubReverbWash);
 * - вооружает готовый стык на однопоточном `AutoMixSpliceAudioProcessor` живого `ExoPlayer`.
 */
object AutoMixController {
    private const val TAG = "VolnaAutoMix"
    private const val ANALYSIS_POLL_MS = 250L
    private const val MAX_WAIT_FOR_ANALYSIS_MS = 18_000L
    private const val RENDER_TIMEOUT_MS = 12_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _phase = MutableStateFlow<AutoMixPhase>(AutoMixPhase.Idle)
    val phase: StateFlow<AutoMixPhase> = _phase.asStateFlow()

    @Volatile
    private var activePairKey: String? = null

    @Volatile
    private var activePlan: AutoMixPlan? = null

    @Volatile
    private var activeRendered: RenderedAutoMixTransition? = null

    @Volatile
    private var activeExpectedInstanceId: Long = 0L

    @Volatile
    private var prepareJob: Job? = null

    val isEnabled: Boolean
        get() = CustomConfigStore.sharedInstance?.current?.autoMixEnabled == true

    fun armedPlanFor(
        playbackInstanceId: Long,
        nextSongId: String,
    ): AutoMixPlan? {
        if (!isEnabled) return null
        if (activeExpectedInstanceId != playbackInstanceId) return null
        val cur = _phase.value
        return when (cur) {
            is AutoMixPhase.Armed -> cur.plan.takeIf { cur.nextSongId == nextSongId }
            is AutoMixPhase.Mixing -> cur.plan.takeIf { cur.nextSongId == nextSongId }
            else -> null
        }
    }

    fun armedRenderedFor(
        playbackInstanceId: Long,
        nextSongId: String,
    ): RenderedAutoMixTransition? {
        if (!isEnabled) return null
        if (activeExpectedInstanceId != playbackInstanceId) return null
        val cur = _phase.value
        return when (cur) {
            is AutoMixPhase.Armed -> cur.rendered?.takeIf { cur.nextSongId == nextSongId }
            is AutoMixPhase.Mixing -> activeRendered?.takeIf { cur.nextSongId == nextSongId }
            else -> null
        }
    }

    fun prepareForPair(
        playbackInstanceId: Long,
        outgoingSong: SongItem,
        outgoingResource: PlaybackResource?,
        outgoingDurationMs: Long,
        incomingSong: SongItem,
        incomingResource: PlaybackResource?,
        userSpeed: Float = 1f,
        userPitch: Float = 1f,
        targetSampleRateProvider: () -> Int = { 48_000 },
        onRenderedReady: ((Long, String, RenderedAutoMixTransition) -> Unit)? = null,
    ) {
        if (!isEnabled) {
            clear()
            return
        }
        val pairKey = "$playbackInstanceId::${outgoingSong.id}->${incomingSong.id}"
        if (activePairKey == pairKey && (prepareJob?.isActive == true || activePlan != null)) {
            return
        }

        prepareJob?.cancel()
        activePairKey = pairKey
        activePlan = null
        activeRendered = null
        activeExpectedInstanceId = playbackInstanceId

        val isSameAlbum = songsShareAlbum(outgoingSong, incomingSong)
        val outMeta =
            AutoMixTrackMeta(
                id = outgoingSong.id,
                title = outgoingSong.title,
                artist = outgoingSong.artists.joinToString(", ") { it.name },
                durationMs = outgoingDurationMs.takeIf { it > 0L } ?: outgoingSong.duration?.times(1000L) ?: 0L,
                albumId = outgoingSong.album?.id,
                albumName = outgoingSong.album?.name,
                isPodcastOrLive = outgoingSong.isPodcast || outgoingSong.isLive,
            )
        val inMeta =
            AutoMixTrackMeta(
                id = incomingSong.id,
                title = incomingSong.title,
                artist = incomingSong.artists.joinToString(", ") { it.name },
                durationMs =
                    incomingResource?.durationSeconds?.takeIf { it > 0L }?.times(1000L)
                        ?: incomingSong.duration?.times(1000L)
                        ?: 0L,
                albumId = incomingSong.album?.id,
                albumName = incomingSong.album?.name,
                isPodcastOrLive = incomingSong.isPodcast || incomingSong.isLive,
            )

        if (outMeta.isPodcastOrLive || inMeta.isPodcastOrLive || isSameAlbum || outMeta.durationMs < AutoMixTransitionPlanner.MIN_TRACK_MS) {
            _phase.value = AutoMixPhase.Idle
            return
        }

        _phase.value = AutoMixPhase.Preparing(nextSongId = incomingSong.id, nextTitle = incomingSong.title)

        val lrcProvider: suspend (SongItem) -> String? = { song ->
            val artist = song.artists.joinToString(", ") { it.name }.trim()
            val binding = TrackBindingCache.get(song.id, artist, song.title)
            val ymId =
                song.id.takeIf { it.startsWith("ym_") && !it.startsWith("ym_alb_") }?.removePrefix("ym_")
                    ?: binding?.yandexId
            CommunityListsManager.fetchUncensoredLyrics(ymId, artist, song.title)
        }

        AutoMixAnalyzerService.requestAnalysis(outgoingSong, outgoingResource, lrcProvider)
        AutoMixAnalyzerService.requestAnalysis(incomingSong, incomingResource, lrcProvider)

        prepareJob =
            scope.launch {
                try {
                    val startedAt = System.currentTimeMillis()
                    while (
                        activePairKey == pairKey &&
                        (!AutoMixAnalyzerService.isSettled(outgoingSong.id) || !AutoMixAnalyzerService.isSettled(incomingSong.id)) &&
                        (System.currentTimeMillis() - startedAt) < MAX_WAIT_FOR_ANALYSIS_MS
                    ) {
                        delay(ANALYSIS_POLL_MS)
                    }
                    if (activePairKey != pairKey || !isEnabled) return@launch

                    val outSig = AutoMixAnalyzerService.getSignature(outgoingSong.id)
                    val inSig = AutoMixAnalyzerService.getSignature(incomingSong.id)
                    val decision =
                        AutoMixTransitionPlanner.plan(
                            AutoMixPlanInput(
                                outgoing = outMeta,
                                incoming = inMeta,
                                outgoingSignature = outSig,
                                incomingSignature = inSig,
                                beatMatchEnabled = true,
                                bassSwapEnabled = true,
                                userSpeed = userSpeed,
                                userPitch = userPitch,
                                isConsecutiveAlbumTrack = isSameAlbum,
                            ),
                        )

                    if (activePairKey != pairKey || !isEnabled) return@launch
                    when (decision) {
                        is AutoMixPlan -> {
                            activePlan = decision
                            _phase.value =
                                AutoMixPhase.Armed(
                                    plan = decision,
                                    nextSongId = incomingSong.id,
                                    nextTitle = incomingSong.title,
                                    rendered = null,
                                )
                            Log.d(
                                TAG,
                                "Armed ${decision.technique.name} for '${outgoingSong.title}' -> '${incomingSong.title}': " +
                                    "cueOut=${decision.cueOutMs}ms cueIn=${decision.cueInMs}ms len=${decision.overlapMs}ms " +
                                    "ratio=${"%.3f".format(decision.tempoRatio)} bpm=${decision.bpm} key=${decision.keyPair}",
                            )

                            // Рендерим сэмпл-точный стерео-стык в фоне на точной частоте живого ExoPlayer
                            val targetSr = targetSampleRateProvider().takeIf { it in 22_050..96_000 } ?: 48_000
                            val rendered =
                                renderTransitionOffline(
                                    plan = decision,
                                    outgoingSong = outgoingSong,
                                    outgoingResource = outgoingResource,
                                    outgoingDurationMs = outMeta.durationMs,
                                    incomingSong = incomingSong,
                                    incomingResource = incomingResource,
                                    incomingDurationMs = inMeta.durationMs,
                                    targetSampleRate = targetSr,
                                    isCancelled = { activePairKey != pairKey || !isEnabled },
                                )
                            if (rendered != null && activePairKey == pairKey && isEnabled) {
                                activeRendered = rendered
                                if (_phase.value is AutoMixPhase.Armed) {
                                    _phase.value =
                                        AutoMixPhase.Armed(
                                            plan = decision,
                                            nextSongId = incomingSong.id,
                                            nextTitle = incomingSong.title,
                                            rendered = rendered,
                                        )
                                }
                                Log.d(
                                    TAG,
                                    "Rendered sample-accurate splice (${rendered.sampleRate}Hz, ${rendered.totalFrames} frames, " +
                                        "nextStartMs=${rendered.nextStartMs}) for '${outgoingSong.title}' -> '${incomingSong.title}'",
                                )
                                onRenderedReady?.invoke(playbackInstanceId, incomingSong.id, rendered)
                            }
                        }

                        is AutoMixBypass -> {
                            activePlan = null
                            activeRendered = null
                            _phase.value = AutoMixPhase.Idle
                            Log.d(TAG, "Bypass AutoMix (${decision.reason})")
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to plan AutoMix: ${e.message}")
                    if (activePairKey == pairKey) {
                        activePlan = null
                        activeRendered = null
                        _phase.value = AutoMixPhase.Idle
                    }
                }
            }
    }

    private suspend fun renderTransitionOffline(
        plan: AutoMixPlan,
        outgoingSong: SongItem,
        outgoingResource: PlaybackResource?,
        outgoingDurationMs: Long,
        incomingSong: SongItem,
        incomingResource: PlaybackResource?,
        incomingDurationMs: Long,
        targetSampleRate: Int,
        isCancelled: () -> Boolean,
    ): RenderedAutoMixTransition? =
        withTimeoutOrNull(RENDER_TIMEOUT_MS) {
            withContext(Dispatchers.IO) {
                val outSpec = buildSourceSpec(outgoingSong.id, outgoingResource) ?: return@withContext null
                val inSpec = buildSourceSpec(incomingSong.id, incomingResource) ?: return@withContext null
                val tempDir = AutoMixAnalyzerService.workDirectory

                // Декодируем оба стерео-окна параллельно с запасом под 2с WSOLA release + handoff pad
                val outStartMs = (plan.cueOutMs - 400L).coerceAtLeast(0L)
                val outWinMs = (plan.overlapMs + 4_000L).coerceIn(5_000L, 26_000L)
                val inStartMs = (plan.cueInMs - 400L).coerceAtLeast(0L)
                val inWinMs = ((plan.overlapMs * plan.tempoRatio).toLong() + 5_000L).coerceIn(6_000L, 28_000L)

                val (outWin, inWin) =
                    coroutineScope {
                        val a =
                            async {
                                AutoMixPcmDecoder.decodeStereoWindow(
                                    source = outSpec,
                                    startMs = outStartMs,
                                    windowMs = outWinMs,
                                    targetSampleRate = targetSampleRate,
                                    knownDurationMs = outgoingDurationMs,
                                    tempDir = tempDir,
                                    isCancelled = isCancelled,
                                )
                            }
                        val b =
                            async {
                                AutoMixPcmDecoder.decodeStereoWindow(
                                    source = inSpec,
                                    startMs = inStartMs,
                                    windowMs = inWinMs,
                                    targetSampleRate = targetSampleRate,
                                    knownDurationMs = incomingDurationMs,
                                    tempDir = tempDir,
                                    isCancelled = isCancelled,
                                )
                            }
                        a.await() to b.await()
                    }
                if (outWin == null || inWin == null || isCancelled()) return@withContext null

                withContext(Dispatchers.Default) {
                    AutoMixOfflineRenderer.render(
                        plan = plan,
                        outgoing = outWin,
                        incoming = inWin,
                        outgoingDurationMs = outgoingDurationMs,
                        isCancelled = isCancelled,
                    )
                }
            }
        }

    private fun buildSourceSpec(
        songId: String,
        resource: PlaybackResource?,
    ): AutoMixPcmDecoder.SourceSpec? {
        val local = CustomMediaCacheManager.findLocalAudioFile(songId)?.first
        if (local != null && local.isFile) {
            return AutoMixPcmDecoder.SourceSpec(urlOrPath = local.absolutePath)
        }
        if (resource != null && resource.url.isNotBlank() && !resource.isSabr) {
            return AutoMixPcmDecoder.SourceSpec(
                urlOrPath = resource.url,
                headers = resource.headers,
                mimeType = resource.mimeType,
            )
        }
        return null
    }

    fun markMixing(
        plan: AutoMixPlan,
        nextSongId: String,
        nextTitle: String,
        progress: Float,
    ) {
        _phase.value =
            AutoMixPhase.Mixing(
                plan = plan,
                nextSongId = nextSongId,
                nextTitle = nextTitle,
                progress = progress.coerceIn(0f, 1f),
            )
    }

    fun clear() {
        prepareJob?.cancel()
        prepareJob = null
        activePairKey = null
        activePlan = null
        activeRendered = null
        activeExpectedInstanceId = 0L
        _phase.value = AutoMixPhase.Idle
    }
}
