package com.metrolist.shared.playback

import kotlin.time.Duration.Companion.milliseconds

internal val WARM_REPLACEMENT_STALL = 1_500.milliseconds

enum class PlaybackStallAction {
    RECOVER,

    /** Только последние мгновения трека не дошли — переоткрывать поток не нужно, завершаем трек. */
    FINISH,
}

class PlaybackProgressWatchdog(
    private val timeoutMs: Long = 12_000L,
    private val endToleranceMs: Long = 2_000L,
) {
    private var playbackInstanceId = 0L
    private var positionMs = -1L
    private var lastProgressAtMs = 0L
    private var timeoutStartMs = 0L
    private var lastObservedAtMs = 0L
    private var reported = false
    private var expectingProgress = false

    fun isNearEnd(
        positionMs: Long,
        durationMs: Long,
    ): Boolean = durationMs > 0L && durationMs - positionMs <= minOf(endToleranceMs, durationMs / 2)

    fun observe(
        playbackInstanceId: Long,
        positionMs: Long,
        durationMs: Long,
        expectProgress: Boolean,
        nowMs: Long,
        deferTimeout: Boolean = false,
    ): PlaybackStallAction? {
        val suspendedMs = (nowMs - lastObservedAtMs - MAX_OBSERVATION_GAP_MS).coerceAtLeast(0L)
        lastProgressAtMs += suspendedMs
        timeoutStartMs += suspendedMs
        lastObservedAtMs = nowMs
        if (
            playbackInstanceId != this.playbackInstanceId ||
            positionMs != this.positionMs ||
            !expectProgress || !expectingProgress ||
            playbackInstanceId <= 0L
        ) {
            this.playbackInstanceId = playbackInstanceId
            this.positionMs = positionMs
            lastProgressAtMs = nowMs
            timeoutStartMs = nowMs
            reported = false
            expectingProgress = expectProgress
            return null
        }
        val nearEnd = isNearEnd(positionMs, durationMs)
        if (deferTimeout && !nearEnd) {
            timeoutStartMs = nowMs
            reported = false
            return null
        }
        if (reported || nowMs - timeoutStartMs < timeoutMs) return null
        reported = true
        return if (nearEnd) PlaybackStallAction.FINISH else PlaybackStallAction.RECOVER
    }

    fun rearm(nowMs: Long) {
        lastProgressAtMs = nowMs
        timeoutStartMs = nowMs
        reported = false
    }

    fun stalledForMs(nowMs: Long): Long = if (expectingProgress && playbackInstanceId > 0L) nowMs - lastProgressAtMs else 0L

    private companion object {
        const val MAX_OBSERVATION_GAP_MS = 6_000L
    }
}
