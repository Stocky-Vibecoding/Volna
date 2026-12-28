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
 * - **Совместимые по темпу пары (±10%, включая х2/÷2)** без речевого аутро и без резкого hot-start:
 *   1) `BASS_SWAP` («Бас-свап эквалайзером») — 4/8 тактов в бит, плато + 24 дБ/окт передача баса на сильной доле;
 *   2) `FILTER_SWEEP` («Фильтр-переход») — 4 такта в бит с резонансным свипом при конфликте тональностей Camelot.
 * - **Несовместимые по темпу (>10%), речевые аутро (как автоответчик/скит) или hot-start вступления:**
 *   3) `VINYL_BRAKE` («Тормоз винила») — при жёсткой концовке уходящего и резком старте нового (или сильном сбросе BPM);
 *   4) `ECHO_OUT` («Эхо-сброс») — ритмический стерео-дилей на 1 долю + чистый dry-cut уходящего и мгновенный вход нового без каши!
 * - `SMOOTH_FADE` — только если EQ/DJ-эффекты явно отключены (`bassSwapEnabled = false`).
 * - `AutoMixBypass` — подкаст, лайв, короткий трек < 30 с или соседние треки одного альбома.
 */
object AutoMixTransitionPlanner {
    const val MIN_TRACK_MS = 30_000L
    private const val MIN_BEAT_CONFIDENCE = 0.35f
    private const val MIN_KEY_CONFIDENCE = 0.45f
    private const val MAX_TEMPO_STRETCH = 0.10f
    private const val MAX_INTRO_TRIM_MS = 22_000L
    private const val MAX_OUTRO_TRIM_MS = 24_000L
    private const val AUTO_BEATMIX_MAX_MS = 20_000L
    private const val MAX_PHRASE_SEARCH_BARS = 8
    private const val MAX_VOCAL_CLASH_FOR_BEATMIX_MS = 3_000L
    private const val DEFAULT_SMOOTH_FADE_MS = 6_000L
    private const val ECHO_OUT_TOTAL_MS = 3_400L
    private const val VINYL_BRAKE_TOTAL_MS = 2_200L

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
            ?: planNonBeatDjTransition(input, outDur, inDur, outro, intro, outAudibleEnd, inAudibleStart)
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

        // Если в конце уходящего чистая речь/акапелла без бита или входящий резко бьёт сразу — не делаем долгий нахлёст!
        if (outro.isSpokenOrVocalEdge || intro.startsHot) return null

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

    /**
     * DJ-переход для пар с разным темпом (>10%), речевым аутро или резким стартом (`startsHot`):
     * вместо мутного кроссфейда — чистый **Эхо-сброс** (`ECHO_OUT`) или **Тормоз винила** (`VINYL_BRAKE`)!
     */
    private fun planNonBeatDjTransition(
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

        // Чисто обрезаем только мёртвую тишину в начале входящего трека (не срезаем первый вокал)
        val cueIn =
            if (intro != null) {
                inAudibleStart.coerceIn(0L, minOf(10_000L, if (inDur > 0L) inDur / 6L else 10_000L))
            } else {
                0L
            }

        if (!input.bassSwapEnabled) {
            val overlap = DEFAULT_SMOOTH_FADE_MS.coerceAtMost(outDur / 4L).coerceAtLeast(2_500L)
            val cueOut = (outAudibleEnd - overlap).coerceAtLeast(outDur / 2L)
            return AutoMixPlan(
                cueOutMs = cueOut,
                cueInMs = cueIn,
                overlapMs = (outAudibleEnd - cueOut).coerceAtLeast(2_500L),
                technique = AutoMixTechnique.SMOOTH_FADE,
                tempoRatio = 1f,
                beatLocked = false,
                bpm = outro?.grid?.bpm,
                incomingBpm = intro?.grid?.bpm,
                keyPair = keyPairStr,
                vocalSafe = true,
                outGrid = outro?.grid,
                inGrid = intro?.grid,
            )
        }

        val outBpm = outro?.grid?.bpm
        val inBpm = intro?.grid?.bpm
        val bigDownwardDrop = outBpm != null && inBpm != null && outBpm > inBpm * 1.24f
        val userNormalSpeed = abs(input.userSpeed - 1f) <= 0.005f

        // Тормоз винила: когда уходящий заканчивается жёстко в полный уровень + резкий старт нового или сильный спад темпа
        if (userNormalSpeed && outro?.isHardEnding == true && !outro.isSpokenOrVocalEdge &&
            (intro?.startsHot == true || bigDownwardDrop)
        ) {
            val totalMs = VINYL_BRAKE_TOTAL_MS
            val brakePartMs = (totalMs * AutoMixCurves.BRAKE_DROP_PROGRESS).roundToLong()
            val targetDrop = (outAudibleEnd - 300L).coerceAtLeast(outDur / 2L)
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

        // Эхо-сброс (основной DJ-переход при смене темпа / жанра / речевом аутро):
        // ставим точку среза (t = 0.28) на сильной доле ближе к концу звука или на спаде энергии,
        // заряжаем 1-битовый стерео-дилей и чисто срезаем уходящий трек в эхо в момент входа нового!
        val echoBeatMs =
            outro?.grid?.beatMs?.roundToLong()?.coerceIn(300L, 580L)
                ?: 440L
        val totalMs = ECHO_OUT_TOTAL_MS
        val preRollMs = (totalMs * AutoMixCurves.ECHO_CUT_PROGRESS).roundToLong()

        val rawCutTarget =
            when {
                // Если в аутро спад энергии — срезаем прямо перед концом активного звука (не ждём пустой хвост)
                outro != null && outro.energyAnchorMs in (outDur / 2L)..(outAudibleEnd - 1_500L) && !outro.isSpokenOrVocalEdge ->
                    minOf(outAudibleEnd - 2_200L, outro.energyAnchorMs + 3_500L)
                else ->
                    outAudibleEnd - 2_400L
            }.coerceIn(outDur / 2L, (outDur - totalMs + preRollMs).coerceAtLeast(outDur / 2L))

        val alignedCut =
            outro?.grid
                ?.takeIf { it.confidence >= MIN_BEAT_CONFIDENCE && !outro.isSpokenOrVocalEdge }
                ?.nearestBeat(rawCutTarget.toDouble())
                ?.roundToLong()
                ?.coerceIn(outDur / 2L, (outDur - 1_800L).coerceAtLeast(outDur / 2L))
                ?: rawCutTarget

        val cueOut = (alignedCut - preRollMs).coerceAtLeast(outDur / 2L)
        val actualOverlap = minOf(totalMs, (outDur - cueOut).coerceAtLeast(2_200L))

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

    /**
     * Подбирает коэффициент скорости для входящего трека (включая х2 / ÷2 октавы темпа),
     * если он укладывается в безопасный предел ±10% без искажения звучания.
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
