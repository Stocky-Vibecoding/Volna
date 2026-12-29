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
    /** Предпочтительная длительность перехода (сек), 0 = авто. */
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
 * Кандидат в окне опережающего просмотра очереди (`i+1 .. i+7`) для живого DJ-перестановщика.
 */
data class AutoMixQueueCandidate(
    val queueIndex: Int,
    val songId: String,
    val artistKey: String,
    val signature: TrackAcousticSignature?,
)

/**
 * Планировщик сэмпл-точных DJ-переходов Volna AutoMix (нейросеть `beats.mbm` + WSOLA + 4th-order Linkwitz-Riley):
 *
 * 1. **`BASS_SWAP`** (4–8 тактов, 4.0–12.5 с, строго в бит `beatLocked = true`):
 *    когда `beats.mbm` поймала сетку (`confidence >= 0.58`), темпы в пределах **±12%** (включая ×2/÷2 —
 *    WSOLA тянет темп без искажения питча голоса!), нет гармонического конфликта (`!= CLASH`) и нет голой речи.
 *    - Обе точки (`cueOut` и `cueIn`) жёстко посажены на сильные доли (`downbeat`/`beat`) из `beats.mbm`.
 *    - При инструментальном разгоне (3–14 с без вокала) выравнивает дроп входящего прямо на `bassSwapAtMs`.
 * 2. **`FILTER_SWEEP`** («Фильтр-микс», 4 такта, `beatLocked = true` при темпе ≤ 12%):
 *    когда темпы в пределах ±12%, но есть гармонический конфликт (`CLASH`) — WSOLA всё равно держит биты
 *    в такт, пока уходящий трек улетает под резонансный LPF + реверб, а входящий чисто заходит в долю.
 * 3. **`REVERB_WASH_DROP`** («Реверб-дроп», 2.6 с):
 *    когда темпы реально несовместимы (`> 12%`), нет ритма на краю или звучит голая речь — НЕ накладывает
 *    два разных ритма друг на друга: тёплый LPF + клубное реверб-облако на уходящем, чистый срез сухого сигнала
 *    и удар нового трека ровно с `cueIn` (`0:00` / первая доля) поверх тающего хвоста!
 */
object AutoMixTransitionPlanner {
    const val MIN_TRACK_MS = 30_000L
    private const val MIN_BEAT_CONFIDENCE = 0.58f
    private const val MIN_KEY_CONFIDENCE = 0.45f
    private const val MAX_TEMPO_STRETCH = 0.12f
    private const val MAX_SILENCE_TRIM_IN_MS = 3_000L
    private const val MAX_BEAT_CUE_IN_MS = 4_500L
    private const val MAX_DROP_ALIGN_ANCHOR_MS = 14_000L
    private const val MIN_DROP_ALIGN_ANCHOR_MS = 3_000L
    private const val MAX_OUTRO_TRIM_MS = 18_000L
    private const val MAX_INSTRUMENTAL_BEATMIX_MS = 12_500L
    private const val MAX_VOCAL_BEATMIX_MS = 8_200L
    private const val MAX_PHRASE_SEARCH_BARS = 4
    private const val MAX_VOCAL_CLASH_FOR_BEATMIX_MS = 2_200L
    private const val DEFAULT_REVERB_WASH_MS = 2_600L
    private const val DEFAULT_SMOOTH_FADE_MS = 3_500L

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

        // Блокируем битматчинг ТОЛЬКО на реальной голой речи/акапелле без ритма и баса
        if (outro.isSpokenOrVocalEdge || intro.isSpokenOrVocalEdge) return null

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

        val isHarmonicClash = harmonic == HarmonicCompatibility.CLASH
        val technique =
            when {
                !input.bassSwapEnabled -> AutoMixTechnique.SMOOTH_FADE
                isHarmonicClash -> AutoMixTechnique.FILTER_SWEEP
                else -> AutoMixTechnique.BASS_SWAP
            }

        val barMs = outGrid.barMs
        val hasVocalEdge = outro.isDenseVocalEdge || intro.isDenseVocalEdge
        val autoCapMs =
            when {
                isHarmonicClash -> MAX_VOCAL_BEATMIX_MS
                hasVocalEdge -> MAX_VOCAL_BEATMIX_MS
                else -> MAX_INSTRUMENTAL_BEATMIX_MS
            }
        val maxAllowedMs =
            if (input.preferredDurationSec > 0) {
                (input.preferredDurationSec * 1_000L).coerceIn(3_200L, autoCapMs)
            } else {
                autoCapMs
            }

        val candidateBars =
            when {
                isHarmonicClash -> listOf(4, 2)
                hasVocalEdge -> listOf(4, 2)
                else -> listOf(8, 4, 2)
            }
        val barOptions =
            candidateBars
                .filter { it * barMs in 3_000.0..maxAllowedMs.toDouble() }
                .ifEmpty { listOf(4).filter { it * barMs <= maxAllowedMs * 1.18 }.ifEmpty { listOf(2) } }

        data class Candidate(
            val bars: Int,
            val cueOut: Double,
            val cueIn: Double,
            val overlap: Double,
            val vocalClashMs: Long,
            val dropAligned: Boolean,
            val score: Double,
        )

        var best: Candidate? = null
        val outVocals = input.outgoingSignature?.vocals
        val inVocals = input.incomingSignature?.vocals

        // Если у нового трека чисто инструментальный разгон (3..14 с) до дропа без вокала — выравниваем дроп на точку свапа
        val anchorMs = intro.energyAnchorMs
        val vocalsBeforeAnchor =
            inVocals?.any { it.startMs < anchorMs - 300L } == true
        val hasInstrumentalBuildUp =
            anchorMs in MIN_DROP_ALIGN_ANCHOR_MS..MAX_DROP_ALIGN_ANCHOR_MS &&
                !vocalsBeforeAnchor &&
                intro.vocalTailRatio < 0.44f &&
                !intro.isDenseVocalEdge

        // Строгая привязка cueIn к сетке beats.mbm (сильная доля <= 4.5с, иначе ближайшая доля)
        val firstInDownbeat = inGrid.downbeatAtOrAfter(inAudibleStart.toDouble())
        val baseCueIn =
            when {
                firstInDownbeat <= MAX_BEAT_CUE_IN_MS -> firstInDownbeat
                else -> inGrid.nearestBeat(inAudibleStart.toDouble()).coerceIn(0.0, MAX_BEAT_CUE_IN_MS.toDouble())
            }

        for (bars in barOptions) {
            val overlap = bars * barMs
            val latestCueOut = outGrid.downbeatAtOrBefore(outAudibleEnd - overlap)
            val cueOutList =
                (0..MAX_PHRASE_SEARCH_BARS)
                    .map { latestCueOut - it * barMs }
                    .filter { it >= outro.startMs && it >= outDur * 0.58 && it + overlap <= outDur - 450.0 }
            if (cueOutList.isEmpty()) continue

            val cueInOptions =
                buildList {
                    add(baseCueIn to false)
                    if (hasInstrumentalBuildUp && technique == AutoMixTechnique.BASS_SWAP) {
                        val halfMixInTrackMs = (bars / 2.0) * barMs * ratio
                        val rawDropCueIn = (anchorMs - halfMixInTrackMs).coerceAtLeast(inAudibleStart.toDouble())
                        val snappedDropCueIn = inGrid.downbeatAtOrBefore(rawDropCueIn).coerceAtLeast(inAudibleStart.toDouble())
                        if (snappedDropCueIn <= MAX_DROP_ALIGN_ANCHOR_MS &&
                            abs(snappedDropCueIn - baseCueIn) >= 500.0 &&
                            (inDur <= 0L || snappedDropCueIn < inDur * 0.18)
                        ) {
                            add(snappedDropCueIn to true)
                        }
                    }
                }.filter { (c, _) -> c >= 0.0 && (inDur <= 0L || c < inDur * 0.18) }
            if (cueInOptions.isEmpty()) continue

            for (cueOut in cueOutList) {
                for ((cueIn, isDropAligned) in cueInOptions) {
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
                    val closenessToEnd =
                        1.0 - ((outAudibleEnd - (cueOut + overlap)).coerceAtLeast(0.0) / 18_000.0).coerceIn(0.0, 1.0)
                    val harmonicBonus =
                        when (harmonic) {
                            HarmonicCompatibility.PERFECT -> 1.5
                            HarmonicCompatibility.ADJACENT -> 1.1
                            HarmonicCompatibility.ENERGY_BOOST -> 0.8
                            else -> 0.0
                        }
                    val lengthBonus =
                        when {
                            !hasVocalEdge && !isHarmonicClash && bars == 8 -> 1.1
                            bars == 4 -> 0.95
                            else -> 0.3
                        }
                    val dropBonus = if (isDropAligned) 1.35 else 0.0
                    val vocalPenalty = (clashMs / 1000.0) * 3.0
                    val totalScore =
                        closenessToEnd * 3.0 +
                            (1.0 - outEnergy) * 2.4 +
                            harmonicBonus +
                            lengthBonus +
                            dropBonus -
                            vocalPenalty

                    val cand = Candidate(bars, cueOut, cueIn, overlap, clashMs, isDropAligned, totalScore)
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
            overlapMs = chosen.overlap.roundToLong().coerceIn(2_800L, MAX_INSTRUMENTAL_BEATMIX_MS),
            technique = technique,
            tempoRatio = ratio,
            beatLocked = true,
            bassSwapAtMs = swapAt,
            bassSwapRampMs = outGrid.beatMs.roundToLong().coerceIn(140L, 480L),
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
     * Переход без бит-лока (когда темпы отличаются > 12%, нет ритма на краю или звучит голая речь):
     * - **`SMOOTH_FADE`**: только если пользователь явно выключил EQ-сведение (`!bassSwapEnabled`);
     * - **`REVERB_WASH_DROP`** (2.6 с): НИКАКОГО наложения двух несовместимых ритмов! Уходящий уходит в тёплый LPF
     *   + клубное реверб-облако, сухой сигнал чисто срезается на доле, и входящий трек бьёт ровно с `cueIn` (`0:00`)!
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

        val cueIn =
            inAudibleStart.coerceIn(
                0L,
                minOf(MAX_SILENCE_TRIM_IN_MS, if (inDur > 0L) inDur / 10L else MAX_SILENCE_TRIM_IN_MS),
            )

        val outBpm = outro?.grid?.bpm ?: input.outgoingSignature?.primaryBpm
        val inBpm = intro?.grid?.bpm ?: input.incomingSignature?.primaryBpm

        if (!input.bassSwapEnabled) {
            val overlap =
                when {
                    input.preferredDurationSec > 0 -> (input.preferredDurationSec * 1_000L).coerceIn(3_000L, 4_200L)
                    else -> DEFAULT_SMOOTH_FADE_MS
                }.coerceAtMost(outDur / 5L)
                    .coerceAtLeast(2_800L)
            val cueOut = (outAudibleEnd - overlap).coerceAtLeast(outDur / 2L)
            val actualOverlap = (outAudibleEnd - cueOut).coerceAtLeast(2_600L)
            return AutoMixPlan(
                cueOutMs = cueOut,
                cueInMs = cueIn,
                overlapMs = actualOverlap,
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

        val washMs = DEFAULT_REVERB_WASH_MS.coerceAtMost(outDur / 5L).coerceAtLeast(2_000L)
        val rawCueOut = (outAudibleEnd - washMs).coerceAtLeast(outDur / 2L)
        val dropOffsetMs = (washMs * AutoMixOfflineRenderer.REVERB_DROP_AT).roundToLong()
        val alignedCueOut =
            outro?.grid
                ?.takeIf { it.confidence >= 0.50f && !outro.isSpokenOrVocalEdge }
                ?.let { grid ->
                    val dropTarget = grid.nearestBeat((rawCueOut + dropOffsetMs).toDouble()).roundToLong()
                    (dropTarget - dropOffsetMs).coerceIn(outDur / 2L, (outDur - washMs - 450L).coerceAtLeast(outDur / 2L))
                } ?: rawCueOut
        val actualOverlap = minOf(washMs, (outDur - alignedCueOut - 400L).coerceAtLeast(1_800L))

        return AutoMixPlan(
            cueOutMs = alignedCueOut,
            cueInMs = cueIn,
            overlapMs = actualOverlap,
            technique = AutoMixTechnique.REVERB_WASH_DROP,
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

    /**
     * Живой нейронный lookahead-оптимизатор очереди: оценивает ближайшие треки (`i+1 .. i+7`) по сигнатурам `beats.mbm`
     * и возвращает индекс лучшего кандидата для перестановки на место `i+1`, если текущий `i+1` не попадает в темп/тональность,
     * а среди ближайших треков есть реальное совпадение по BPM (±12%, включая ×2/÷2) и Камелоту.
     */
    fun selectBestNextIndex(
        currentSignature: TrackAcousticSignature?,
        currentArtistKey: String,
        upcoming: List<AutoMixQueueCandidate>,
    ): Int? {
        val outOutro = currentSignature?.outro ?: return null
        val outGrid = outOutro.grid?.takeIf { it.confidence >= MIN_BEAT_CONFIDENCE } ?: return null
        if (upcoming.size < 2) return null

        val immediate = upcoming.first()
        val outKey = outOutro.camelotKey?.takeIf { outOutro.keyConfidence >= MIN_KEY_CONFIDENCE }

        val (immediateScore, immediateIsMatch) = scorePair(outGrid.bpm, outKey, currentArtistKey, immediate)
        if (immediateIsMatch && immediateScore >= 90.0) return null

        var bestCand: AutoMixQueueCandidate? = null
        var bestScore = immediateScore
        for (cand in upcoming.drop(1)) {
            val (s, isMatch) = scorePair(outGrid.bpm, outKey, currentArtistKey, cand)
            if (isMatch && s >= 80.0 && s > bestScore + 28.0) {
                bestScore = s
                bestCand = cand
            }
        }
        return bestCand?.queueIndex
    }

    /**
     * Выстраивает окно ближайших треков (`upcoming`) в плотную DJ-цепочку по реальным BPM из `beats.mbm`
     * (±12%, включая ×2/÷2) и колесу Камелота от заданного якоря `(anchorSignature, anchorArtistKey)`.
     * Возвращает новый упорядоченный список исходных `queueIndex` (или `null`, если порядок не изменился).
     */
    fun orderUpcomingWindow(
        anchorSignature: TrackAcousticSignature?,
        anchorArtistKey: String,
        upcoming: List<AutoMixQueueCandidate>,
    ): List<Int>? {
        if (upcoming.size < 2) return null
        val analyzedCount = upcoming.count { it.signature?.primaryBpm != null }
        if (analyzedCount < 2) return null

        val remaining = upcoming.toMutableList()
        val ordered = ArrayList<AutoMixQueueCandidate>(upcoming.size)

        var curBpm = anchorSignature?.outro?.grid?.bpm ?: anchorSignature?.primaryBpm
        var curKey = anchorSignature?.outro?.camelotKey ?: anchorSignature?.primaryKey
        var curArtist = anchorArtistKey

        while (remaining.isNotEmpty()) {
            val pickedIdx =
                if (curBpm != null) {
                    var bestIdx = 0
                    var bestScore = Double.NEGATIVE_INFINITY
                    for (i in remaining.indices) {
                        val (score, _) = scorePair(curBpm, curKey, curArtist, remaining[i])
                        // Небольшой бонус за сохранение естественного порядка, если оценки равны
                        val positionalBias = -i * 1.5
                        if (score + positionalBias > bestScore) {
                            bestScore = score + positionalBias
                            bestIdx = i
                        }
                    }
                    bestIdx
                } else {
                    0
                }
            val chosen = remaining.removeAt(pickedIdx)
            ordered.add(chosen)
            val chosenBpm = chosen.signature?.outro?.grid?.bpm ?: chosen.signature?.primaryBpm
            if (chosenBpm != null) {
                curBpm = chosenBpm
                curKey = chosen.signature?.outro?.camelotKey ?: chosen.signature?.primaryKey
            }
            if (chosen.artistKey.isNotBlank()) curArtist = chosen.artistKey
        }

        val newOrder = ordered.map { it.queueIndex }
        val originalOrder = upcoming.map { it.queueIndex }
        return if (newOrder != originalOrder) newOrder else null
    }

    private fun scorePair(
        outBpm: Float,
        outKey: CamelotKey?,
        outArtistKey: String,
        cand: AutoMixQueueCandidate,
    ): Pair<Double, Boolean> {
        val sig = cand.signature ?: return -15.0 to false
        val intro = sig.intro
        val inGrid = intro?.grid ?: sig.outro?.grid
        val inBpm = inGrid?.bpm ?: sig.primaryBpm ?: return -15.0 to false
        val ratio = computeSafeTempoRatio(outBpm, inBpm, maxStretch = 1.0f) ?: return -65.0 to false
        val diff = abs(ratio - 1f)
        val isBeatMatch =
            diff <= MAX_TEMPO_STRETCH &&
                (inGrid?.confidence ?: 0f) >= MIN_BEAT_CONFIDENCE &&
                intro?.isSpokenOrVocalEdge != true

        var score =
            when {
                diff <= 0.045f -> 105.0
                diff <= 0.085f -> 92.0
                diff <= MAX_TEMPO_STRETCH -> 80.0
                diff <= 0.18f -> 20.0
                else -> -65.0
            }
        val inKey = intro?.camelotKey?.takeIf { intro.keyConfidence >= MIN_KEY_CONFIDENCE } ?: sig.primaryKey
        val harmonic =
            if (outKey != null && inKey != null) CamelotWheel.evaluate(outKey, inKey) else null
        score +=
            when (harmonic) {
                HarmonicCompatibility.PERFECT -> 28.0
                HarmonicCompatibility.ADJACENT -> 22.0
                HarmonicCompatibility.ENERGY_BOOST -> 14.0
                HarmonicCompatibility.NEUTRAL -> 0.0
                HarmonicCompatibility.CLASH -> -28.0
                null -> 0.0
            }
        if ((inGrid?.confidence ?: 0f) >= MIN_BEAT_CONFIDENCE) score += 12.0
        if (outArtistKey.isNotBlank() && cand.artistKey.isNotBlank() && cand.artistKey == outArtistKey) {
            score -= 120.0
        }
        return score to (isBeatMatch && harmonic != HarmonicCompatibility.CLASH)
    }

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
