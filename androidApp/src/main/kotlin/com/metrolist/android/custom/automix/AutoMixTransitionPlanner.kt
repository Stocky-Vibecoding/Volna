package com.metrolist.android.custom.automix

import kotlin.math.abs
import kotlin.math.roundToLong

data class AutoMixTrackMeta(
    val id: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val albumId: String? = null,
    val albumName: String? = null,
    val isPodcastOrLive: Boolean = false,
)

data class AutoMixPlanInput(
    val outgoing: AutoMixTrackMeta,
    val incoming: AutoMixTrackMeta,
    val outgoingSignature: TrackAcousticSignature? = null,
    val incomingSignature: TrackAcousticSignature? = null,
    /** Предпочтительная длительность перехода (сек), 0 = авто (4 или 8 тактов). */
    val preferredDurationSec: Int = 0,
    val beatMatchEnabled: Boolean = true,
    val bassSwapEnabled: Boolean = true,
    /** Не мешаем пользовательской скорости/питчу, если они изменены вручную. */
    val userSpeed: Float = 1f,
    val userPitch: Float = 1f,
    /** Если true — оба трека подряд из одного альбома (не режем авторский gapless-переход). */
    val isConsecutiveAlbumTrack: Boolean = false,
)

/**
 * Планировщик DJ-переходов Volna AutoMix:
 * - Выбирает технику под конкретную пару треков:
 *   1) `BASS_SWAP` (Бас-свап эквалайзером) — уверенный бит у обоих треков, темпы в пределах ±6.5%, гармонически совместимы;
 *   2) `FILTER_SWEEP` (Фильтр-переход) — бит совпал, но тональности конфликтуют по Камелоту (короткая фраза 4 такта);
 *   3) `SMOOTH_FADE` (Плавное сведение) — темпы слишком разные или нет чёткой сетки долей (баллада/акустика);
 *   4) `AutoMixBypass` — подкаст, лайв, короткий трек < 30с или соседние треки одного альбома.
 * - Обрезает мёртвую тишину и пустые вступления (`cueInMs`), как в Sonolys / Apple Music AutoMix.
 * - Учитывает вокальные интервалы из синхронных LRC-текстов, избегая наложения вокала на вокал.
 */
object AutoMixTransitionPlanner {
    const val MIN_TRACK_MS = 30_000L
    private const val MIN_BEAT_CONFIDENCE = 0.35f
    private const val MIN_KEY_CONFIDENCE = 0.45f
    private const val MAX_TEMPO_STRETCH = 0.09f
    private const val MAX_INTRO_TRIM_MS = 22_000L
    private const val MAX_OUTRO_TRIM_MS = 24_000L
    private const val AUTO_BEATMIX_MAX_MS = 20_000L
    private const val MAX_PHRASE_SEARCH_BARS = 8
    private const val MAX_VOCAL_CLASH_FOR_BEATMIX_MS = 3_500L
    private const val DEFAULT_SMOOTH_FADE_MS = 7_500L

    fun plan(input: AutoMixPlanInput): AutoMixDecision {
        if (input.outgoing.isPodcastOrLive || input.incoming.isPodcastOrLive) {
            return AutoMixBypass("podcast_or_live")
        }
        val outDur = input.outgoing.durationMs.takeIf { it > 0L } ?: input.outgoingSignature?.durationMs ?: 0L
        val inDur = input.incoming.durationMs.takeIf { it > 0L } ?: input.incomingSignature?.durationMs ?: 0L
        if (outDur < MIN_TRACK_MS || (inDur in 1L until MIN_TRACK_MS)) {
            return AutoMixBypass("short_track")
        }
        if (input.isConsecutiveAlbumTrack) {
            return AutoMixBypass("album_sequence")
        }

        val outro = input.outgoingSignature?.outro
        val intro = input.incomingSignature?.intro
        val outAudibleEnd =
            outro?.audibleEndMs?.coerceIn(outDur - MAX_OUTRO_TRIM_MS, outDur) ?: outDur
        val inAudibleStart =
            intro?.audibleStartMs?.coerceIn(0L, MAX_INTRO_TRIM_MS) ?: 0L

        return planBeatMatched(input, outDur, inDur, outro, intro, outAudibleEnd, inAudibleStart)
            ?: planSmoothFade(input, outDur, inDur, outro, intro, outAudibleEnd, inAudibleStart)
    }

    private fun planBeatMatched(
        input: AutoMixPlanInput,
        outDur: Long,
        inDur: Long,
        outro: WindowAcousticAnalysis?,
        intro: WindowAcousticAnalysis?,
        outAudibleEnd: Long,
        inAudibleStart: Long,
    ): AutoMixPlan? {
        if (!input.beatMatchEnabled) return null
        if (abs(input.userSpeed - 1f) > 0.005f || abs(input.userPitch - 1f) > 0.005f) return null
        if (outro == null || intro == null) return null

        val outGrid = outro.grid?.takeIf { it.confidence >= MIN_BEAT_CONFIDENCE } ?: return null
        val inGrid = intro.grid?.takeIf { it.confidence >= MIN_BEAT_CONFIDENCE } ?: return null
        val ratio = computeSafeTempoRatio(outGrid.bpm, inGrid.bpm) ?: return null

        val outKey = outro.camelotKey?.takeIf { outro.keyConfidence >= MIN_KEY_CONFIDENCE }
        val inKey = intro.camelotKey?.takeIf { intro.keyConfidence >= MIN_KEY_CONFIDENCE }
        val harmonic =
            if (outKey != null && inKey != null) {
                CamelotWheel.evaluate(outKey, inKey)
            } else {
                null
            }
        val keyClash = harmonic == HarmonicCompatibility.CLASH

        val barMs = outGrid.barMs
        val preferredBars =
            when {
                input.preferredDurationSec > 0 ->
                    listOf(4, 8, 16).minBy { abs(it * barMs - input.preferredDurationSec * 1000.0) }
                8 * barMs <= AUTO_BEATMIX_MAX_MS -> 8
                else -> 4
            }
        val maxBars = if (keyClash) 4 else preferredBars
        val barOptions = listOf(8, 4).filter { it <= maxBars }.ifEmpty { listOf(4) }

        val technique =
            when {
                !input.bassSwapEnabled -> AutoMixTechnique.SMOOTH_FADE
                keyClash -> AutoMixTechnique.FILTER_SWEEP
                else -> AutoMixTechnique.BASS_SWAP
            }

        data class Candidate(
            val bars: Int,
            val cueOut: Double,
            val cueIn: Double,
            val overlap: Double,
            val vocalClashMs: Long,
            val score: Double,
        )

        var best: Candidate? = null
        val outVocals = input.outgoingSignature?.vocals
        val inVocals = input.incomingSignature?.vocals
        val inMinAllowed = inAudibleStart.toDouble()
        val inMaxAllowed = minOf(MAX_INTRO_TRIM_MS.toDouble(), (if (inDur > 0L) inDur * 0.25 else MAX_INTRO_TRIM_MS.toDouble()))

        for (bars in barOptions) {
            val overlap = bars * barMs
            val latestCueOut = outGrid.downbeatAtOrBefore(outAudibleEnd - overlap)
            val cueOutList =
                (0..MAX_PHRASE_SEARCH_BARS)
                    .map { latestCueOut - it * barMs }
                    .filter { it >= outro.startMs && it >= outDur * 0.55 && it + overlap <= outDur + 500.0 }
            if (cueOutList.isEmpty()) continue

            val firstInDownbeat = inGrid.downbeatAtOrAfter(inMinAllowed)
            val anchorInDownbeat = inGrid.downbeatAtOrBefore(intro.energyAnchorMs.toDouble().coerceIn(inMinAllowed, inMaxAllowed))
            val cueInList =
                buildList {
                    add(firstInDownbeat)
                    if (anchorInDownbeat >= inMinAllowed && anchorInDownbeat <= inMaxAllowed) {
                        add(anchorInDownbeat)
                    }
                    var cursor = firstInDownbeat + barMs
                    while (cursor <= inMaxAllowed) {
                        add(cursor)
                        cursor += barMs
                    }
                }.filter { it >= 0.0 && (inDur <= 0L || it + overlap * ratio < inDur * 0.7) }
                    .distinctBy { it.roundToLong() }
            if (cueInList.isEmpty()) continue

            for (cueOut in cueOutList) {
                for (cueIn in cueInList) {
                    val cueOutL = cueOut.roundToLong()
                    val cueInL = cueIn.roundToLong()
                    val overlapL = overlap.roundToLong()
                    val clashMs =
                        estimateVocalClashMs(
                            outVocals = outVocals,
                            inVocals = inVocals,
                            cueOutMs = cueOutL,
                            cueInMs = cueInL,
                            overlapMs = overlapL,
                            tempoRatio = ratio,
                        )
                    if (clashMs > MAX_VOCAL_CLASH_FOR_BEATMIX_MS) continue

                    // Оценка кандидата: меньше вокального наложения, ниже энергия в аутро, увереннее вход в интро, ближе к концу трека
                    val outEnergy = outro.averageEnergy(cueOutL, cueOutL + overlapL)
                    val inEnergy = intro.averageEnergy(cueInL, cueInL + (overlapL * ratio).roundToLong())
                    val closenessToEnd = 1.0 - ((outAudibleEnd - (cueOut + overlap)).coerceAtLeast(0.0) / 30_000.0).coerceIn(0.0, 1.0)
                    val anchorBonus = if (abs(cueIn - intro.energyAnchorMs) <= barMs) 1.4 else 0.0
                    val barMatchBonus = if (bars == preferredBars) 1.0 else 0.2
                    val harmonicBonus =
                        when (harmonic) {
                            HarmonicCompatibility.PERFECT -> 1.5
                            HarmonicCompatibility.ADJACENT -> 1.1
                            HarmonicCompatibility.ENERGY_BOOST -> 0.8
                            else -> 0.0
                        }
                    val vocalPenalty = (clashMs / 1000.0) * 2.4
                    val totalScore =
                        closenessToEnd * 3.0 +
                            (1.0 - outEnergy) * 2.2 +
                            inEnergy * 1.6 +
                            anchorBonus +
                            barMatchBonus +
                            harmonicBonus -
                            vocalPenalty

                    val cand = Candidate(bars, cueOut, cueIn, overlap, clashMs, totalScore)
                    if (best == null || cand.score > best.score) {
                        best = cand
                    }
                }
            }
        }

        val chosen = best ?: return null
        val swapAt =
            if (technique == AutoMixTechnique.BASS_SWAP || technique == AutoMixTechnique.FILTER_SWEEP) {
                (chosen.cueOut + (chosen.bars / 2) * barMs).roundToLong()
            } else {
                null
            }
        val keyPairStr =
            if (outKey != null && inKey != null) "${outKey.label} → ${inKey.label}" else null

        return AutoMixPlan(
            cueOutMs = chosen.cueOut.roundToLong().coerceAtLeast(0L),
            cueInMs = chosen.cueIn.roundToLong().coerceAtLeast(0L),
            overlapMs = chosen.overlap.roundToLong().coerceIn(3_000L, 24_000L),
            technique = technique,
            tempoRatio = ratio,
            beatLocked = true,
            bassSwapAtMs = swapAt,
            bassSwapRampMs = outGrid.beatMs.roundToLong().coerceIn(250L, 900L),
            bpm = outGrid.bpm,
            incomingBpm = inGrid.bpm,
            keyPair = keyPairStr,
            vocalSafe = chosen.vocalClashMs == 0L,
            bars = chosen.bars,
            outGrid = outGrid,
            inGrid = inGrid,
        )
    }

    private fun planSmoothFade(
        input: AutoMixPlanInput,
        outDur: Long,
        inDur: Long,
        outro: WindowAcousticAnalysis?,
        intro: WindowAcousticAnalysis?,
        outAudibleEnd: Long,
        inAudibleStart: Long,
    ): AutoMixPlan {
        val targetOverlap =
            when {
                input.preferredDurationSec > 0 -> (input.preferredDurationSec * 1000L).coerceIn(3_000L, 12_000L)
                outro != null && outro.audibleEndMs - outro.energyAnchorMs in 4_000L..11_000L ->
                    (outro.audibleEndMs - outro.energyAnchorMs)
                else -> DEFAULT_SMOOTH_FADE_MS
            }.coerceAtMost(outDur / 4L)
                .coerceAtLeast(3_000L)

        val cueIn =
            if (intro != null) {
                // Обрезаем тишину/вялое вступление, чтобы трек входил живо
                val candidate = if (intro.energyAnchorMs - inAudibleStart in 1_000L..12_000L) intro.energyAnchorMs else inAudibleStart
                candidate.coerceIn(0L, minOf(14_000L, if (inDur > 0L) inDur / 6L else 14_000L))
            } else {
                0L
            }
        val cueOut = (outAudibleEnd - targetOverlap).coerceAtLeast(outDur / 2L)
        val actualOverlap = (outAudibleEnd - cueOut).coerceAtLeast(3_000L)
        val clash =
            estimateVocalClashMs(
                outVocals = input.outgoingSignature?.vocals,
                inVocals = input.incomingSignature?.vocals,
                cueOutMs = cueOut,
                cueInMs = cueIn,
                overlapMs = actualOverlap,
                tempoRatio = 1f,
            )

        val outKey = outro?.camelotKey?.takeIf { outro.keyConfidence >= MIN_KEY_CONFIDENCE }
        val inKey = intro?.camelotKey?.takeIf { intro.keyConfidence >= MIN_KEY_CONFIDENCE }
        val useDjFilter = input.bassSwapEnabled

        return AutoMixPlan(
            cueOutMs = cueOut,
            cueInMs = cueIn,
            overlapMs = actualOverlap,
            technique = if (useDjFilter) AutoMixTechnique.FILTER_SWEEP else AutoMixTechnique.SMOOTH_FADE,
            tempoRatio = 1f,
            beatLocked = false,
            bassSwapAtMs = if (useDjFilter) cueOut + actualOverlap / 2L else null,
            bassSwapRampMs = if (useDjFilter) 900L else 0L,
            bpm = outro?.grid?.bpm,
            incomingBpm = intro?.grid?.bpm,
            keyPair = if (outKey != null && inKey != null) "${outKey.label} → ${inKey.label}" else null,
            vocalSafe = clash == 0L,
            bars = null,
            outGrid = outro?.grid,
            inGrid = intro?.grid,
        )
    }

    /**
     * Подбирает коэффициент скорости для входящего трека (включая х2 / ÷2 октавы темпа),
     * если он укладывается в безопасный предел ±6.5% без искажения звучания.
     */
    internal fun computeSafeTempoRatio(
        outBpm: Float,
        inBpm: Float,
    ): Float? {
        if (outBpm <= 0f || inBpm <= 0f) return null
        val candidates = listOf(outBpm / inBpm, outBpm / (inBpm * 2f), (outBpm * 2f) / inBpm)
        val best = candidates.minByOrNull { abs(it - 1f) } ?: return null
        return best.takeIf { abs(it - 1f) <= MAX_TEMPO_STRETCH }
    }

    /**
     * Вычисляет миллисекунды одновременного пения обоих треков в окне перехода (по LRC).
     */
    internal fun estimateVocalClashMs(
        outVocals: List<VocalSpan>?,
        inVocals: List<VocalSpan>?,
        cueOutMs: Long,
        cueInMs: Long,
        overlapMs: Long,
        tempoRatio: Float,
    ): Long {
        if (outVocals.isNullOrEmpty() || inVocals.isNullOrEmpty() || overlapMs <= 0L) return 0L
        val outEnd = cueOutMs + overlapMs
        var clash = 0L
        for (oSpan in outVocals) {
            if (oSpan.endMs <= cueOutMs || oSpan.startMs >= outEnd) continue
            val oStart = maxOf(oSpan.startMs, cueOutMs)
            val oEnd = minOf(oSpan.endMs, outEnd)
            for (iSpan in inVocals) {
                // Переводим интервал входящего трека на шкалу уходящего трека
                val mappedInStart = cueOutMs + ((iSpan.startMs - cueInMs) / tempoRatio).roundToLong()
                val mappedInEnd = cueOutMs + ((iSpan.endMs - cueInMs) / tempoRatio).roundToLong()
                if (mappedInEnd <= oStart || mappedInStart >= oEnd) continue
                val s = maxOf(oStart, mappedInStart)
                val e = minOf(oEnd, mappedInEnd)
                if (e > s) clash += (e - s)
            }
        }
        return clash
    }
}
