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
    /** Предпочтительная длительность перехода (сек), 0 = авто (короткие чистые 2–4 такта). */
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
 * Планировщик DJ-переходов Volna AutoMix (с нейросетью `beats.mbm` и защитой от вокальной каши):
 *
 * Жёсткие музыкальные правила:
 * 1. **Никогда не прыгаем в середину куплета:** `cueInMs` обрезает только мёртвую тишину в начале (≤ 3 с,
 *    для бит-лока ≤ 4.2 с до ближайшей первой сильной доли).
 * 2. **Никаких 14-секундных нахлёстов на вокальных треках:**
 *    - `BASS_SWAP` в бит срабатывает ТОЛЬКО при высокой уверенности нейросети (`≥ 0.72`),
 *      близком темпе (`≤ 5.5%`, включая ×2/÷2), совместимой тональности и отсутствии двойного плотного вокала;
 *      длина короткая и собранная — **2 или 4 такта (`3.0–6.8 с`)**.
 * 3. **Чистые короткие DJ-переходы для всех остальных пар:**
 *    - `VINYL_BRAKE` (`1.65 с`) — при жёсткой концовке уходящего + резкий старт нового или большой спад BPM;
 *    - `ECHO_OUT` (`2.6 с`) — при разном темпе (> 8%), речевом аутро, конфликте тональностей или резком `startsHot`;
 *    - `FILTER_SWEEP` («Фильтр-уход», `3.5 с`) — мягкий уход уходящего «под воду» (LPF + срез вокальной середины)
 *      и чистый вход нового трека с `0:00` без наложения двух вокалов.
 */
object AutoMixTransitionPlanner {
    const val MIN_TRACK_MS = 30_000L
    private const val MIN_BEAT_CONFIDENCE = 0.72f
    private const val MIN_KEY_CONFIDENCE = 0.45f
    private const val MAX_TEMPO_STRETCH = 0.055f
    private const val MAX_SILENCE_TRIM_IN_MS = 3_000L
    private const val MAX_BEAT_CUE_IN_MS = 4_200L
    private const val MAX_OUTRO_TRIM_MS = 18_000L
    private const val MAX_BEATMIX_OVERLAP_MS = 6_800L
    private const val MAX_PHRASE_SEARCH_BARS = 4
    private const val MAX_VOCAL_CLASH_FOR_BEATMIX_MS = 1_500L
    private const val DEFAULT_FILTER_WASH_MS = 3_500L
    private const val DEFAULT_SMOOTH_FADE_MS = 4_500L
    private const val ECHO_OUT_TOTAL_MS = 2_600L
    private const val VINYL_BRAKE_TOTAL_MS = 1_650L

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
            intro?.audibleStartMs?.coerceIn(0L, MAX_SILENCE_TRIM_IN_MS) ?: 0L

        return planBeatMatched(input, outDur, inDur, outro, intro, outAudibleEnd, inAudibleStart)
            ?: planCleanDjTransition(input, outDur, inDur, outro, intro, outAudibleEnd, inAudibleStart)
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

        // Защита от каши: при речевом аутро, резком hot-start или когда оба края — плотный громкий вокал,
        // уходим в чистый короткий «Фильтр-уход» / «Эхо-сброс»!
        if (outro.isSpokenOrVocalEdge || intro.startsHot) return null
        if (outro.isDenseVocalEdge && intro.isDenseVocalEdge) return null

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
        // При конфликте тональностей не накладываем 2 гармонии в бит — чище сделать короткий Echo-Out!
        if (harmonic == HarmonicCompatibility.CLASH) return null

        val barMs = outGrid.barMs
        val maxAllowedMs =
            if (input.preferredDurationSec > 0) {
                (input.preferredDurationSec * 1_000L).coerceIn(3_000L, 8_500L)
            } else {
                MAX_BEATMIX_OVERLAP_MS
            }
        val barOptions =
            listOf(4, 2)
                .filter { it * barMs in 2_800.0..maxAllowedMs.toDouble() }
                .ifEmpty { listOf(2) }

        val technique =
            if (input.bassSwapEnabled) AutoMixTechnique.BASS_SWAP else AutoMixTechnique.SMOOTH_FADE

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

        // Строго НЕ прыгаем в середину куплета: только начало слышимого звука (0..4.2с до ближайшей сильной доли)
        val firstInDownbeat = inGrid.downbeatAtOrAfter(inAudibleStart.toDouble())
        val cueInCandidates =
            buildList {
                if (firstInDownbeat <= MAX_BEAT_CUE_IN_MS) {
                    add(firstInDownbeat)
                } else {
                    add(inAudibleStart.toDouble())
                }
            }.filter { it >= 0.0 && (inDur <= 0L || it < inDur * 0.15) }
        if (cueInCandidates.isEmpty()) return null

        for (bars in barOptions) {
            val overlap = bars * barMs
            val latestCueOut = outGrid.downbeatAtOrBefore(outAudibleEnd - overlap)
            val cueOutList =
                (0..MAX_PHRASE_SEARCH_BARS)
                    .map { latestCueOut - it * barMs }
                    .filter { it >= outro.startMs && it >= outDur * 0.65 && it + overlap <= outDur + 400.0 }
            if (cueOutList.isEmpty()) continue

            for (cueOut in cueOutList) {
                for (cueIn in cueInCandidates) {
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

                    val outEnergy = outro.averageEnergy(cueOutL, cueOutL + overlapL)
                    val closenessToEnd = 1.0 - ((outAudibleEnd - (cueOut + overlap)).coerceAtLeast(0.0) / 16_000.0).coerceIn(0.0, 1.0)
                    val harmonicBonus =
                        when (harmonic) {
                            HarmonicCompatibility.PERFECT -> 1.5
                            HarmonicCompatibility.ADJACENT -> 1.1
                            HarmonicCompatibility.ENERGY_BOOST -> 0.8
                            else -> 0.0
                        }
                    val vocalPenalty = (clashMs / 1000.0) * 3.5
                    val totalScore =
                        closenessToEnd * 3.2 +
                            (1.0 - outEnergy) * 2.4 +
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
            if (technique == AutoMixTechnique.BASS_SWAP) {
                (chosen.cueOut + (chosen.bars / 2) * barMs).roundToLong()
            } else {
                null
            }
        val keyPairStr =
            if (outKey != null && inKey != null) "${outKey.label} → ${inKey.label}" else null

        return AutoMixPlan(
            cueOutMs = chosen.cueOut.roundToLong().coerceAtLeast(0L),
            cueInMs = chosen.cueIn.roundToLong().coerceAtLeast(0L),
            overlapMs = chosen.overlap.roundToLong().coerceIn(2_800L, 8_500L),
            technique = technique,
            tempoRatio = ratio,
            beatLocked = true,
            bassSwapAtMs = swapAt,
            bassSwapRampMs = outGrid.beatMs.roundToLong().coerceIn(220L, 700L),
            bpm = outGrid.bpm,
            incomingBpm = inGrid.bpm,
            keyPair = keyPairStr,
            vocalSafe = chosen.vocalClashMs == 0L,
            bars = chosen.bars,
            outGrid = outGrid,
            inGrid = inGrid,
        )
    }

    /**
     * Короткие чистые DJ-переходы (без 14-секундных нахлёстов и прыжков в куплет):
     * - `VINYL_BRAKE` (1.65 с): резкая концовка уходящего + резкий старт нового / большой спад темпа;
     * - `ECHO_OUT` (2.6 с): заметный разрыв BPM (> 8%), речевое аутро, конфликт тональностей или `startsHot`;
     * - `FILTER_SWEEP` («Фильтр-уход», 3.5 с): мягкий уход под воду + вокальная выемка и чистый вход нового трека с `0:00`.
     */
    private fun planCleanDjTransition(
        input: AutoMixPlanInput,
        outDur: Long,
        inDur: Long,
        outro: WindowAcousticAnalysis?,
        intro: WindowAcousticAnalysis?,
        outAudibleEnd: Long,
        inAudibleStart: Long,
    ): AutoMixPlan {
        val outKey = outro?.camelotKey?.takeIf { outro.keyConfidence >= MIN_KEY_CONFIDENCE }
        val inKey = intro?.camelotKey?.takeIf { intro.keyConfidence >= MIN_KEY_CONFIDENCE }
        val keyPairStr = if (outKey != null && inKey != null) "${outKey.label} → ${inKey.label}" else null
        val harmonic = if (outKey != null && inKey != null) CamelotWheel.evaluate(outKey, inKey) else null

        // Строго обрезаем только мёртвую тишину (макс 3с) — никогда не срезаем начало куплета!
        val cueIn = inAudibleStart.coerceIn(0L, minOf(MAX_SILENCE_TRIM_IN_MS, if (inDur > 0L) inDur / 10L else MAX_SILENCE_TRIM_IN_MS))

        val outBpm = outro?.grid?.bpm
        val inBpm = intro?.grid?.bpm

        if (!input.bassSwapEnabled) {
            val overlap = DEFAULT_SMOOTH_FADE_MS.coerceAtMost(outDur / 5L).coerceAtLeast(2_500L)
            val cueOut = (outAudibleEnd - overlap).coerceAtLeast(outDur / 2L)
            return AutoMixPlan(
                cueOutMs = cueOut,
                cueInMs = cueIn,
                overlapMs = (outAudibleEnd - cueOut).coerceAtLeast(2_500L),
                technique = AutoMixTechnique.SMOOTH_FADE,
                tempoRatio = 1f,
                beatLocked = false,
                bpm = outBpm,
                incomingBpm = inBpm,
                keyPair = keyPairStr,
                vocalSafe = true,
                outGrid = outro?.grid,
                inGrid = intro?.grid,
            )
        }

        val bigDownwardDrop = outBpm != null && inBpm != null && outBpm > inBpm * 1.22f
        val userNormalSpeed = abs(input.userSpeed - 1f) <= 0.005f

        // 1. Тормоз винила (1.65 с): жёсткая концовка уходящего + резкий старт нового или резкий сброс темпа
        if (userNormalSpeed && outro?.isHardEnding == true && !outro.isSpokenOrVocalEdge &&
            (intro?.startsHot == true || bigDownwardDrop)
        ) {
            val totalMs = VINYL_BRAKE_TOTAL_MS
            val brakePartMs = (totalMs * AutoMixCurves.BRAKE_DROP_PROGRESS).roundToLong()
            val targetDrop = (outAudibleEnd - 200L).coerceAtLeast(outDur / 2L)
            val cueOut = (targetDrop - brakePartMs).coerceAtLeast(outDur / 2L)
            return AutoMixPlan(
                cueOutMs = cueOut,
                cueInMs = cueIn,
                overlapMs = totalMs,
                technique = AutoMixTechnique.VINYL_BRAKE,
                tempoRatio = 1f,
                beatLocked = false,
                bpm = outBpm,
                incomingBpm = inBpm,
                keyPair = keyPairStr,
                vocalSafe = true,
                outGrid = outro.grid,
                inGrid = intro?.grid,
            )
        }

        val temposFarApart =
            outBpm != null && inBpm != null && computeSafeTempoRatio(outBpm, inBpm, maxStretch = 0.085f) == null
        val preferEchoOut =
            temposFarApart ||
                outro?.isSpokenOrVocalEdge == true ||
                intro?.startsHot == true ||
                harmonic == HarmonicCompatibility.CLASH

        // 2. Тёплый Эхо-сброс (2.6 с): при смене темпа/жанра, речевом аутро, конфликте тональности или резком старте
        if (preferEchoOut) {
            val echoBeatMs =
                outro?.grid?.beatMs?.roundToLong()?.coerceIn(300L, 560L)
                    ?: 430L
            val totalMs = ECHO_OUT_TOTAL_MS
            val preRollMs = (totalMs * AutoMixCurves.ECHO_CUT_PROGRESS).roundToLong()
            val rawCutTarget = (outAudibleEnd - 1_800L).coerceIn(outDur / 2L, (outDur - totalMs + preRollMs).coerceAtLeast(outDur / 2L))
            val alignedCut =
                outro?.grid
                    ?.takeIf { it.confidence >= 0.55f && !outro.isSpokenOrVocalEdge }
                    ?.nearestBeat(rawCutTarget.toDouble())
                    ?.roundToLong()
                    ?.coerceIn(outDur / 2L, (outDur - 1_500L).coerceAtLeast(outDur / 2L))
                    ?: rawCutTarget
            val cueOut = (alignedCut - preRollMs).coerceAtLeast(outDur / 2L)
            val actualOverlap = minOf(totalMs, (outDur - cueOut).coerceAtLeast(1_800L))
            return AutoMixPlan(
                cueOutMs = cueOut,
                cueInMs = cueIn,
                overlapMs = actualOverlap,
                technique = AutoMixTechnique.ECHO_OUT,
                tempoRatio = 1f,
                beatLocked = false,
                echoBeatMs = echoBeatMs,
                bpm = outBpm,
                incomingBpm = inBpm,
                keyPair = keyPairStr,
                vocalSafe = true,
                outGrid = outro?.grid,
                inGrid = intro?.grid,
            )
        }

        // 3. Чистый короткий «Фильтр-уход» (3.5 с): уходящий плавно уходит под воду с вокальной выемкой,
        //    новый чисто вступает с 0:00 — звучит ровно и музыкально на любых треках!
        val washOverlap =
            when {
                input.preferredDurationSec > 0 -> (input.preferredDurationSec * 1_000L).coerceIn(2_800L, 5_000L)
                else -> DEFAULT_FILTER_WASH_MS
            }.coerceAtMost(outDur / 5L)
                .coerceAtLeast(2_600L)
        val cueOut = (outAudibleEnd - washOverlap).coerceAtLeast(outDur / 2L)
        val actualOverlap = (outAudibleEnd - cueOut).coerceAtLeast(2_600L)

        return AutoMixPlan(
            cueOutMs = cueOut,
            cueInMs = cueIn,
            overlapMs = actualOverlap,
            technique = AutoMixTechnique.FILTER_SWEEP,
            tempoRatio = 1f,
            beatLocked = false,
            bassSwapAtMs = cueOut + actualOverlap / 2L,
            bassSwapRampMs = 700L,
            bpm = outBpm,
            incomingBpm = inBpm,
            keyPair = keyPairStr,
            vocalSafe = true,
            outGrid = outro?.grid,
            inGrid = intro?.grid,
        )
    }

    /**
     * Подбирает коэффициент скорости для входящего трека (включая х2 / ÷2 октавы темпа),
     * если он укладывается в безопасный предел без искажения звучания.
     */
    internal fun computeSafeTempoRatio(
        outBpm: Float,
        inBpm: Float,
        maxStretch: Float = MAX_TEMPO_STRETCH,
    ): Float? {
        if (outBpm <= 0f || inBpm <= 0f) return null
        val candidates = listOf(outBpm / inBpm, outBpm / (inBpm * 2f), (outBpm * 2f) / inBpm)
        val best = candidates.minByOrNull { abs(it - 1f) } ?: return null
        return best.takeIf { abs(it - 1f) <= maxStretch }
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
