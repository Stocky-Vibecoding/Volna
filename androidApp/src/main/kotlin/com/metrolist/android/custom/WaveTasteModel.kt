package com.metrolist.android.custom

import java.util.Calendar
import kotlin.math.exp
import kotlin.math.ln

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
 * Улучшенная модель вкуса для «Моей волны»:
 * - Градиентный скоринг реакций вместо бинарного лайк/скип;
 * - Экспоненциальное затухание веса событий во времени (Time Decay, полураспад ~21 день);
 * - Поправка на время суток для режима «Любое настроение»;
 * - «Лестница открытий» (60% граф / 25% глубокие треки / 15% джокеры) и Session Drift.
 */
object WaveTasteModel {
    private const val DAY_MS = 24.0 * 3600.0 * 1000.0
    private const val HALF_LIFE_DAYS = 21.0
    private val LN2 = ln(2.0)

    fun timeDecayMultiplier(
        lastEventMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Double {
        if (lastEventMs <= 0L) return 0.35
        val ageDays = ((nowMs - lastEventMs).coerceAtLeast(0L)).toDouble() / DAY_MS
        return exp(-LN2 * (ageDays / HALF_LIFE_DAYS)).coerceIn(0.18, 1.0)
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
        val recencyBonus =
            when {
                stat.lastPlayedMs <= 0L -> 0.0
                (nowMs - stat.lastPlayedMs) <= 7L * 24 * 3600 * 1000L -> 6.0
                (nowMs - stat.lastPlayedMs) <= 21L * 24 * 3600 * 1000L -> 3.0
                else -> 0.5
            }
        val repFactor = if (reputation?.isLowWeight == true) 0.35 else 1.0
        return ((baseScore * decay) + recencyBonus) * repFactor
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
