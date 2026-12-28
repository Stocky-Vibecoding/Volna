package com.metrolist.android.custom.automix

import android.util.Log
import com.metrolist.android.custom.CommunityListsManager
import com.metrolist.android.custom.CustomConfigStore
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Центральный контроллер состояния Volna AutoMix:
 * - держит публичный `phase: StateFlow<AutoMixPhase>` для UI-капсулы и таймлайна в плеере;
 * - запускает фоновый анализ пары `(currentSong, nextSong)` как только следующий трек предзагружен;
 * - собирает `AutoMixPlan` и переводит состояние `Idle -> Preparing -> Armed -> Mixing -> Idle`.
 */
object AutoMixController {
    private const val TAG = "VolnaAutoMix"
    private const val ANALYSIS_POLL_MS = 250L
    private const val MAX_WAIT_FOR_ANALYSIS_MS = 18_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _phase = MutableStateFlow<AutoMixPhase>(AutoMixPhase.Idle)
    val phase: StateFlow<AutoMixPhase> = _phase.asStateFlow()

    @Volatile
    private var activePairKey: String? = null

    @Volatile
    private var activePlan: AutoMixPlan? = null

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
                                )
                            Log.d(
                                TAG,
                                "Armed ${decision.technique.name} for '${outgoingSong.title}' -> '${incomingSong.title}': " +
                                    "cueOut=${decision.cueOutMs}ms cueIn=${decision.cueInMs}ms len=${decision.overlapMs}ms " +
                                    "ratio=${"%.3f".format(decision.tempoRatio)} bpm=${decision.bpm} key=${decision.keyPair}",
                            )
                        }

                        is AutoMixBypass -> {
                            activePlan = null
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
                        _phase.value = AutoMixPhase.Idle
                    }
                }
            }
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
        activeExpectedInstanceId = 0L
        _phase.value = AutoMixPhase.Idle
    }
}
