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
 * Кандидат в окне опережающего просмотра очереди (`i+1 .. i+5`) для живого DJ-перестановщика.
 */
data class AutoMixQueueCandidate(
    val queueIndex: Int,
    val songId: String,
    val artistKey: String,
    val signature: TrackAcousticSignature?,
)

/**
 * Планировщик бесшовных DJ-переходов Volna AutoMix (на базе нейросети `beats.mbm`):
 *
 * Автоматика использует ТОЛЬКО 3 чистых бесшовных перехода (никаких заикающихся `ECHO_OUT` и резких `VINYL_BRAKE`):
 * 1. **`BASS_SWAP`** (4–8 тактов, 4.5–11.5 с): когда `beats.mbm` уверен в сетке (`≥ 0.65`), темпы в пределах `±7.5%`
 *    (включая ×2/÷2), нет гармонического конфликта (`!= CLASH`) и на краях нет голой речи / `startsHot`.
 *    - на инструментальном/чистом аутро — плавный клубный 4–8-тактовый бит-микс;
 *    - если есть плотный вокал на краю — собранный 4-тактовый свап с мягкой выемкой голоса `-9 дБ` на `1.4 кГц`.
 * 2. **`FILTER_SWEEP`** («Фильтр-микс», 4–5 с): когда темпы умеренно близки (`≤ 14%`) или есть конфликт тональности /
 *    двойной плотный вокал — мягкий клубный LPF-уход (`18 кГц → 850 Гц`, `Q ≤ 0.85`) + чистый вход нового трека с `0:00`.
 * 3. **`SMOOTH_FADE`** (3.2–3.8 с): когда треки в случайном плейлисте совсем далеки по темпу (`> 14%`) или на краю
 *    речь/резкий старт — ровный equal-power кроссфейд с обрезкой мёртвой тишины и выравниванием громкости.
 *
 * Строгое правило входа: `cueInMs` обрезает только мёртвую тишину (`≤ 3 с`, при бит-локе `≤ 4.2 с` до ближайшей сильной доли)
 * — никогда не прыгаем в середину куплета.
 */
object AutoMixTransitionPlanner {
    const val MIN_TRACK_MS = 30_000L
    private const val MIN_BEAT_CONFIDENCE = 0.65f
    private const val MIN_KEY_CONFIDENCE = 0.45f
    private const val MAX_TEMPO_STRETCH = 0.075f
    private const val MAX_FILTER_MIX_TEMPO_DIFF = 0.14f
    private const val MAX_SILENCE_TRIM_IN_MS = 3_000L
    private const val MAX_BEAT_CUE_IN_MS = 4_200L
    private const val MAX_OUTRO_TRIM_MS = 18_000L
    private const val MAX_INSTRUMENTAL_BEATMIX_MS = 11_500L
    private const val MAX_VOCAL_BEATMIX_MS = 7_200L
    private const val MAX_PHRASE_SEARCH_BARS = 4
    private const val MAX_VOCAL_CLASH_FOR_BEATMIX_MS = 1_500L
    private const val DEFAULT_FILTER_MIX_MS = 4_400L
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
            ?: planSeamlessFallback(input, outDur, inDur, outro, intro, outAudibleEnd, inAudibleStart)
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

        // При речевом аутро, резком hot-start или двойном плотном вокале не делаем нахлёст в бит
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
        // При конфликте тональностей уходим в мягкий «Фильтр-микс», чтобы не сталкивать гармонии
        if (harmonic == HarmonicCompatibility.CLASH) return null

        val barMs = outGrid.barMs
        val hasVocalEdge = outro.isDenseVocalEdge || intro.isDenseVocalEdge
        val autoCapMs = if (hasVocalEdge) MAX_VOCAL_BEATMIX_MS else MAX_INSTRUMENTAL_BEATMIX_MS
        val maxAllowedMs =
            if (input.preferredDurationSec > 0) {
                (input.preferredDurationSec * 1_000L).coerceIn(3_200L, autoCapMs)
            } else {
                autoCapMs
            }

        val candidateBars = if (hasVocalEdge) listOf(4, 2) else listOf(8, 4, 2)
        val barOptions =
            candidateBars
                .filter { it * barMs in 3_200.0..maxAllowedMs.toDouble() }
                .ifEmpty { listOf(4).filter { it * barMs <= maxAllowedMs * 1.15 }.ifEmpty { listOf(2) } }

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
                    .filter { it >= outro.startMs && it >= outDur * 0.62 && it + overlap <= outDur + 300.0 }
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
                            !hasVocalEdge && bars == 8 -> 1.1
                            bars == 4 -> 0.9
                            else -> 0.3
                        }
                    val vocalPenalty = (clashMs / 1000.0) * 3.5
                    val totalScore =
                        closenessToEnd * 3.0 +
                            (1.0 - outEnergy) * 2.4 +
                            harmonicBonus +
                            lengthBonus -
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
            overlapMs = chosen.overlap.roundToLong().coerceIn(3_000L, MAX_INSTRUMENTAL_BEATMIX_MS),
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
     * Бесшовный фолбэк без резких эффектов (`ECHO_OUT` / `VINYL_BRAKE` полностью исключены из автоматики):
     * - **`FILTER_SWEEP`** («Фильтр-микс», 4–5 с): мягкий клубный LPF-уход + выемка голоса 1.4 кГц при близком/среднем
     *   темпе (≤ 14%), конфликте тональностей или двойном плотном вокале;
     * - **`SMOOTH_FADE`** (3.2–3.8 с): чистый equal-power кроссфейд с обрезкой тишины при большом разрыве BPM (> 14%),
     *   речевом аутро, резком `startsHot` или выключенном EQ-сведении.
     */
    private fun planSeamlessFallback(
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

        // Строго обрезаем только мёртвую тишину (макс 3 с) — никогда не срезаем начало куплета
        val cueIn =
            inAudibleStart.coerceIn(
                0L,
                minOf(MAX_SILENCE_TRIM_IN_MS, if (inDur > 0L) inDur / 10L else MAX_SILENCE_TRIM_IN_MS),
            )

        val outBpm = outro?.grid?.bpm
        val inBpm = intro?.grid?.bpm
        val temposFarApart =
            outBpm != null && inBpm != null && computeSafeTempoRatio(outBpm, inBpm, maxStretch = MAX_FILTER_MIX_TEMPO_DIFF) == null
        val useSmoothFade =
            !input.bassSwapEnabled ||
                temposFarApart ||
                outro?.isSpokenOrVocalEdge == true ||
                intro?.startsHot == true

        if (useSmoothFade) {
            val overlap =
                when {
                    input.preferredDurationSec > 0 -> (input.preferredDurationSec * 1_000L).coerceIn(3_200L, 4_200L)
                    else -> DEFAULT_SMOOTH_FADE_MS
                }.coerceAtMost(outDur / 5L)
                    .coerceAtLeast(3_000L)
            val cueOut = (outAudibleEnd - overlap).coerceAtLeast(outDur / 2L)
            val actualOverlap = (outAudibleEnd - cueOut).coerceAtLeast(2_800L)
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

        // Мягкий клубный «Фильтр-микс» (4–5 с)
        val filterOverlap =
            when {
                input.preferredDurationSec > 0 -> (input.preferredDurationSec * 1_000L).coerceIn(3_800L, 5_200L)
                else -> DEFAULT_FILTER_MIX_MS
            }.coerceAtMost(outDur / 5L)
                .coerceAtLeast(3_600L)
        val cueOut = (outAudibleEnd - filterOverlap).coerceAtLeast(outDur / 2L)
        val actualOverlap = (outAudibleEnd - cueOut).coerceAtLeast(3_400L)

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
     * Живой нейронный lookahead-оптимизатор очереди: оценивает ближайшие треки (`i+1 .. i+5`) по сигнатурам `beats.mbm`
     * и возвращает индекс лучшего кандидата для перестановки на место `i+1`, если текущий `i+1` не попадает в темп/тональность,
     * а среди ближайших 5 треков есть настоящее совпадение по BPM (±7.5%, включая ×2/÷2) и Камелоту.
     * Возвращает `null`, если перестановка не нужна.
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

        fun scoreCandidate(cand: AutoMixQueueCandidate): Pair<Double, Boolean> {
            val sig = cand.signature ?: return -10.0 to false
            val intro = sig.intro
            val inGrid = intro?.grid ?: sig.outro?.grid
            val inBpm = inGrid?.bpm ?: sig.primaryBpm ?: return -10.0 to false
            val ratio = computeSafeTempoRatio(outGrid.bpm, inBpm, maxStretch = 1.0f) ?: return -60.0 to false
            val diff = abs(ratio - 1f)
            val isBeatMatch =
                diff <= MAX_TEMPO_STRETCH &&
                    (inGrid?.confidence ?: 0f) >= MIN_BEAT_CONFIDENCE &&
                    intro?.startsHot != true

            var score =
                when {
                    diff <= 0.040f -> 100.0
                    diff <= MAX_TEMPO_STRETCH -> 82.0
                    diff <= 0.12f -> 35.0
                    diff <= MAX_FILTER_MIX_TEMPO_DIFF -> 10.0
                    else -> -60.0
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
                    HarmonicCompatibility.CLASH -> -30.0
                    null -> 0.0
                }
            if ((inGrid?.confidence ?: 0f) >= MIN_BEAT_CONFIDENCE) score += 12.0
            if (currentArtistKey.isNotBlank() && cand.artistKey.isNotBlank() && cand.artistKey == currentArtistKey) {
                score -= 120.0
            }
            if (intro?.startsHot == true) score -= 18.0
            if (intro?.isDenseVocalEdge == true && outOutro.isDenseVocalEdge) score -= 14.0
            return score to (isBeatMatch && harmonic != HarmonicCompatibility.CLASH)
        }

        val (immediateScore, immediateIsMatch) = scoreCandidate(immediate)
        // Если ближайший трек уже идеально стыкуется в бит и без конфликта тональностей — не трогаем очередь
        if (immediateIsMatch && immediateScore >= 90.0) return null

        var bestCand: AutoMixQueueCandidate? = null
        var bestScore = immediateScore
        for (cand in upcoming.drop(1)) {
            val (s, isMatch) = scoreCandidate(cand)
            if (isMatch && s >= 85.0 && s > bestScore + 35.0) {
                bestScore = s
                bestCand = cand
            }
        }
        return bestCand?.queueIndex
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
