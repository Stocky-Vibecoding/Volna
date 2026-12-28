package com.metrolist.android.custom

import com.metrolist.android.custom.automix.CamelotKey
import com.metrolist.android.custom.automix.CamelotWheel
import com.metrolist.android.custom.automix.HarmonicCompatibility
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow

enum class TrackReactionType(
    val weight: Double,
) {
    QUICK_SKIP_INSTANT(-2.0), // < 10 сек
    QUICK_SKIP_EARLY(-0.8), // 10–28 сек
    PARTIAL_LISTEN(0.3), // > 28 сек, < 75%
    COMPLETED(1.0), // > 75%
    ARTIST_VISIT(1.5),
    REPLAY_OR_BACK(2.5),
    LIKE(4.0),
    DISLIKE(-5.0),
}

/**
 * Сигналы кандидата для локального ранжировщика Wave 2.0 (по мотивам Post-Radio + GrooveIQ):
 * - multiSourceCount: сколько источников (Яндекс brief-info / Яндекс similar / Deezer related / Deezer radio) подтвердили артиста или трек;
 * - isTrackSimilarToLike: трек пришёл напрямую из `/tracks/{id}/similar` от свежего лайка;
 * - normalizedPopularity: 0.0 (глубокий андеграунд) .. 1.0 (мегахит);
 * - artistTasteScore: 0.0+ из 3-оконной модели вкуса;
 * - isDislikedArtistPenalty: мягкое затухание для артистов с негативной репутацией;
 * - bpm: темп трека (если известен из Deezer) для плавной кривой энергии.
 */
data class WaveCandidateSignal(
    val artistKey: String,
    val titleKey: String,
    val isAnchorArtist: Boolean = false,
    val multiSourceCount: Int = 1,
    val isTrackSimilarToLike: Boolean = false,
    val isFromArtistRadio: Boolean = false,
    val normalizedPopularity: Double? = null,
    val artistTasteScore: Double = 0.0,
    val isLowWeightArtist: Boolean = false,
    val isPlayedRecently: Boolean = false,
    val bpm: Double? = null,
    val channelTag: String = "граф",
)

data class WaveScoreResult(
    val score: Double,
    val reason: String,
)

/**
 * Улучшенная модель вкуса Wave 2.0 для «Моей волны»:
 * - Градиентный скоринг реакций вместо бинарного лайк/скип;
 * - 3 временных окна памяти вкуса (7 дн. / 30 дн. / вся база) вместо одного полураспада;
 * - Формула ранжирования Post-Radio: консенсус источников (×1.20+), потолок популярности, распространение лайков (×1.5) и дизлайков (×0.3);
 * - Плавное упорядочивание пачки по темпу/BPM без повторения артиста подряд.
 */
object WaveTasteModel {
    private const val DAY_MS = 24.0 * 3600.0 * 1000.0
    private const val SHORT_HALF_LIFE_DAYS = 7.0
    private const val MID_HALF_LIFE_DAYS = 30.0
    private const val LONG_HALF_LIFE_DAYS = 180.0
    private const val LOVE_FACTOR = 1.5
    private const val HATE_FACTOR = 0.3
    private val LN2 = ln(2.0)

    /**
     * Трёхшкальный коэффициент свежести интереса (GrooveIQ):
     * 45% вес окна 7 дн. (текущий настрой) + 35% вес окна 30 дн. + 20% долгосрочное ядро.
     */
    fun timeDecayMultiplier(
        lastEventMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Double {
        if (lastEventMs <= 0L) return 0.35
        val ageDays = ((nowMs - lastEventMs).coerceAtLeast(0L)).toDouble() / DAY_MS
        val shortTerm = exp(-LN2 * (ageDays / SHORT_HALF_LIFE_DAYS))
        val midTerm = exp(-LN2 * (ageDays / MID_HALF_LIFE_DAYS))
        val longTerm = exp(-LN2 * (ageDays / LONG_HALF_LIFE_DAYS)).coerceAtLeast(0.25)
        return (shortTerm * 0.45 + midTerm * 0.35 + longTerm * 0.20).coerceIn(0.18, 1.0)
    }

    fun computeArtistScore(
        stat: LocalArtistStat,
        reputation: ArtistReputation?,
        nowMs: Long = System.currentTimeMillis(),
    ): Double {
        if (reputation?.isAutoMuted == true) return 0.0
        val decay = timeDecayMultiplier(stat.lastPlayedMs, nowMs)
        val baseScore =
            (stat.plays * 0.9 + stat.completes * 2.4 + stat.likes * 4.0 + stat.gradientScore)
                .coerceAtLeast(0.0)
        val ageMs = (nowMs - stat.lastPlayedMs).coerceAtLeast(0L)
        val recencyBonus =
            when {
                stat.lastPlayedMs <= 0L -> 0.0
                ageMs <= 7L * 24 * 3600 * 1000L -> 7.0
                ageMs <= 30L * 24 * 3600 * 1000L -> 3.5
                else -> 0.8
            }
        val repFactor = if (reputation?.isLowWeight == true) 0.3 else 1.0
        return ((baseScore * decay) + recencyBonus) * repFactor
    }

    /**
     * Локальное ранжирование кандидата в пачке Wave 2.0 (по мотивам Post-Radio):
     * affinity × pop_fit × familiarity × artist_taste × track_taste × consensus_bonus × jitter.
     */
    fun scoreWaveCandidate(
        signal: WaveCandidateSignal,
        character: WaveCharacter,
        seedPopularityCeiling: Double = 0.82,
        jitterFactor: Double = 1.0,
    ): WaveScoreResult {
        val reasons = mutableListOf<String>()

        // Базовая близость (affinity)
        var affinity =
            when {
                signal.isTrackSimilarToLike -> 1.32
                signal.isAnchorArtist -> if (character == WaveCharacter.FAVORITE) 1.35 else 1.08
                signal.isFromArtistRadio -> 1.12
                else -> 1.0
            }
        if (signal.isTrackSimilarToLike) {
            reasons.add("похож на лайк")
        } else if (signal.isFromArtistRadio) {
            reasons.add("радио Deezer")
        } else {
            reasons.add(signal.channelTag)
        }

        // Консенсус нескольких графов (Яндекс + Deezer)
        val consensusBonus =
            if (signal.multiSourceCount >= 2) {
                reasons.add("граф ×${signal.multiSourceCount}")
                (1.20 + (signal.multiSourceCount - 2).coerceAtLeast(0) * 0.12).coerceAtMost(1.44)
            } else {
                1.0
            }

        // Контроль потолка популярности: не пускаем мейнстримную попсу в нишевый андеграунд
        val popFit =
            when {
                character == WaveCharacter.POPULAR -> {
                    val p = signal.normalizedPopularity ?: 0.5
                    0.75 + p * 0.55
                }
                signal.normalizedPopularity == null -> 1.0
                signal.normalizedPopularity <= seedPopularityCeiling -> 1.05
                else -> {
                    val excess = (signal.normalizedPopularity - seedPopularityCeiling).coerceIn(0.0, 1.0)
                    (1.0 - excess * 0.45).coerceAtLeast(0.55)
                }
            }

        // Знакомство (familiarity) — в DISCOVERY понижаем уже знакомых артистов и треки
        val familiarity =
            when {
                signal.isPlayedRecently -> 0.55
                character == WaveCharacter.DISCOVERY && signal.isAnchorArtist -> 0.35
                character == WaveCharacter.FAVORITE && signal.isAnchorArtist -> 1.25
                else -> 1.0
            }

        // Распространение позитивных и негативных реакций (love × 1.5, hate × 0.3)
        val tastePower = (signal.artistTasteScore / 18.0).coerceIn(0.0, 1.4)
        val artistTaste =
            if (signal.isLowWeightArtist) {
                HATE_FACTOR
            } else if (tastePower > 0.0) {
                LOVE_FACTOR.pow(tastePower * 0.65)
            } else {
                1.0
            }
        val trackTaste = if (signal.isTrackSimilarToLike) 1.22 else 1.0

        val safeJitter = jitterFactor.coerceIn(0.90, 1.12)
        val score = affinity * consensusBonus * popFit * familiarity * artistTaste * trackTaste * safeJitter
        return WaveScoreResult(
            score = score,
            reason = reasons.joinToString(" • "),
        )
    }

    /**
     * Плавное упорядочивание пачки:
     * - не ставит одного артиста подряд;
     * - если известны BPM, выбирает следующий трек с ближайшим темпом (плавная кривая энергии без скачков);
     * - в режиме `djAutoMixMode = true` расширяет окно поиска и строит DJ-цепочку по совместимому BPM (±6–8%, включая х2/÷2)
     *   и гармонической совместимости по колесу Камелота (`CamelotKey`).
     */
    fun <T> smoothSequenceByEnergyAndArtist(
        items: List<T>,
        artistKeyOf: (T) -> String,
        bpmOf: (T) -> Double? = { null },
        keyOf: (T) -> CamelotKey? = { null },
        djAutoMixMode: Boolean = false,
    ): List<T> {
        if (items.size <= 2) return items
        val remaining = items.toMutableList()
        val ordered = ArrayList<T>(items.size)
        ordered.add(remaining.removeAt(0))

        while (remaining.isNotEmpty()) {
            val prev = ordered.last()
            val prevArtist = artistKeyOf(prev)
            val prevBpm = bpmOf(prev)
            val prevKey = keyOf(prev)

            // Сначала берём кандидатов другого артиста (если есть)
            val poolIndices =
                remaining.indices.filter { artistKeyOf(remaining[it]) != prevArtist }.ifEmpty { remaining.indices.toList() }

            val bestIdx =
                if (djAutoMixMode && (prevBpm != null && prevBpm > 40.0 || prevKey != null)) {
                    val window = poolIndices.take(14)
                    window.minByOrNull { idx ->
                        val cand = remaining[idx]
                        val candBpm = bpmOf(cand)
                        val candKey = keyOf(cand)
                        val bpmCost =
                            if (prevBpm != null && prevBpm > 40.0 && candBpm != null && candBpm > 40.0) {
                                val ratios = listOf(prevBpm / candBpm, prevBpm / (candBpm * 2.0), (prevBpm * 2.0) / candBpm)
                                val minRatioDiff = ratios.minOf { abs(it - 1.0) }
                                when {
                                    minRatioDiff <= 0.065 -> minRatioDiff * 40.0
                                    minRatioDiff <= 0.10 -> 4.0 + (minRatioDiff - 0.065) * 120.0
                                    else -> 12.0 + minRatioDiff * 80.0
                                }
                            } else {
                                8.5
                            }
                        val keyCost =
                            if (prevKey != null && candKey != null) {
                                when (CamelotWheel.evaluate(prevKey, candKey)) {
                                    HarmonicCompatibility.PERFECT -> -2.2
                                    HarmonicCompatibility.ADJACENT -> -1.4
                                    HarmonicCompatibility.ENERGY_BOOST -> -0.8
                                    HarmonicCompatibility.NEUTRAL -> 0.5
                                    HarmonicCompatibility.CLASH -> 3.5
                                }
                            } else {
                                0.0
                            }
                        val rankPenalty = idx * 0.15
                        bpmCost + keyCost + rankPenalty
                    } ?: poolIndices.first()
                } else if (prevBpm != null && prevBpm > 40.0) {
                    // Смотрим в верхнем окне (топ-6 по скору), чтобы сохранять качество и выравнивать темп
                    val window = poolIndices.take(6)
                    window.minByOrNull { idx ->
                        val candBpm = bpmOf(remaining[idx])
                        if (candBpm != null && candBpm > 40.0) abs(candBpm - prevBpm) else 18.0
                    } ?: poolIndices.first()
                } else {
                    poolIndices.first()
                }
            ordered.add(remaining.removeAt(bestIdx))
        }
        return ordered
    }

    fun timeOfDayVibeHint(hourOfDay: Int = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)): String =
        when (hourOfDay) {
            in 23..23, in 0..4 ->
                "сейчас поздняя ночь — слегка сгладь резкие перепады, добавь глубины и ночной атмосферы (в рамках вкуса пользователя)"
            in 5..9 ->
                "сейчас утро — свежая, ритмичная и чистая подача без излишней тяжести"
            in 10..17 ->
                "сейчас день — уверенный темп, живой грув и сбалансированная динамика"
            else ->
                "сейчас вечер — насыщенный звук, плотный бас и выразительный вайб"
        }

    fun buildDiscoveryLadderDirective(character: WaveCharacter): String =
        when (character) {
            WaveCharacter.FAVORITE ->
                "СТРУКТУРА ПАЧКИ («Любимое»): ~70% сильных и любимых треков от артистов из ядра + ~30% ближайших соседей по сцене и фитам строго в том же звучании."

            WaveCharacter.DISCOVERY ->
                "СТРУКТУРА ПАЧКИ («Незнакомое»): 0% треков и главных артистов из ядра! 100% новых для пользователя артистов и треков (ближайшие соседи по сцене, общие продюсеры и фиты), строго в его поджанре и энергии."

            WaveCharacter.POPULAR ->
                "СТРУКТУРА ПАЧКИ («Популярное»): громкие проверенные хиты и чартовые треки строго внутри жанров и звучания пользователя, без случайной попсы."

            WaveCharacter.DEFAULT ->
                "СТРУКТУРА ПАЧКИ (ПРОСТО И ТОЧНО): ~75% — сильные, проверенные треки из ядра любимых артистов пользователя и их ближайшего круга (в точном его звучании и поджанре); ~25% — «новое для тебя» (артисты и треки, которых пользователь вряд ли слышал раньше, строго того же стиля, темпа и подачи — без случайных жанров и экспериментов в сторону)."
        }

    fun buildSessionDriftHint(
        recentPositives: List<String>,
        recentQuickSkips: List<String>,
        pivotVibe: Boolean,
    ): String? {
        if (pivotVibe) return null
        val parts = mutableListOf<String>()
        if (recentPositives.isNotEmpty()) {
            parts.add("в этой сессии зашли до конца (держи близкий темп, плотность баса и подачу): ${recentPositives.take(5).joinToString("; ")}")
        }
        if (recentQuickSkips.isNotEmpty()) {
            parts.add("быстро пролистали (уводи звук подальше от них): ${recentQuickSkips.take(4).joinToString("; ")}")
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" | ")
    }
}
