package com.metrolist.android.custom.automix

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToLong

/**
 * Тональность по колесу Камелота (`1A`..`12A` минор, `1B`..`12B` мажор).
 */
data class CamelotKey(
    val number: Int,
    val letter: Char,
) {
    val label: String get() = "$number$letter"

    override fun toString(): String = label

    companion object {
        // Отображение 12 полутонов (0 = C, 1 = C#, ..., 11 = B) в колесо Камелота.
        private val MAJOR_NUMBERS = intArrayOf(8, 3, 10, 5, 12, 7, 2, 9, 4, 11, 6, 1)
        private val MINOR_NUMBERS = intArrayOf(5, 12, 7, 2, 9, 4, 11, 6, 1, 8, 3, 10)

        fun fromPitchClass(
            pitchClass: Int,
            isMajor: Boolean,
        ): CamelotKey {
            val pc = ((pitchClass % 12) + 12) % 12
            return if (isMajor) {
                CamelotKey(MAJOR_NUMBERS[pc], 'B')
            } else {
                CamelotKey(MINOR_NUMBERS[pc], 'A')
            }
        }

        fun parse(raw: String?): CamelotKey? {
            val clean = raw?.trim()?.uppercase().orEmpty()
            if (clean.length !in 2..3) return null
            val letter = clean.last()
            if (letter != 'A' && letter != 'B') return null
            val num = clean.dropLast(1).toIntOrNull() ?: return null
            if (num !in 1..12) return null
            return CamelotKey(num, letter)
        }
    }
}

enum class HarmonicCompatibility {
    PERFECT,      // Та же тональность или параллельная (8A <-> 8B)
    ADJACENT,     // ±1 по колесу Камелота (8A <-> 7A / 9A)
    ENERGY_BOOST, // +2 (подъём энергии) или диагональ (±1 с другой буквой)
    NEUTRAL,      // Умеренная дистанция (3..4)
    CLASH,        // Резкий гармонический диссонанс (5..6 шагов)
}

object CamelotWheel {
    fun evaluate(
        outgoing: CamelotKey,
        incoming: CamelotKey,
    ): HarmonicCompatibility {
        val rawDiff = abs(outgoing.number - incoming.number)
        val dist = minOf(rawDiff, 12 - rawDiff)
        val sameMode = outgoing.letter == incoming.letter
        return when {
            dist == 0 -> HarmonicCompatibility.PERFECT
            dist == 1 && sameMode -> HarmonicCompatibility.ADJACENT
            dist == 1 && !sameMode -> HarmonicCompatibility.ENERGY_BOOST
            dist == 2 && sameMode -> HarmonicCompatibility.ENERGY_BOOST
            dist <= 4 -> HarmonicCompatibility.NEUTRAL
            else -> HarmonicCompatibility.CLASH
        }
    }
}

/**
 * Сетка долей и тактов (4/4) внутри проанализированного окна трека.
 */
data class BeatGrid(
    val bpm: Float,
    val firstDownbeatMs: Double,
    val confidence: Float,
    val barConfidence: Float = 0.5f,
) {
    val beatMs: Double get() = 60_000.0 / bpm.toDouble().coerceIn(50.0, 220.0)
    val barMs: Double get() = beatMs * BEATS_PER_BAR

    fun downbeatAtOrBefore(targetMs: Double): Double {
        val bar = barMs
        val k = floor((targetMs - firstDownbeatMs) / bar)
        return firstDownbeatMs + k * bar
    }

    fun downbeatAtOrAfter(targetMs: Double): Double {
        val prev = downbeatAtOrBefore(targetMs)
        return if (targetMs - prev < 1.0) prev else prev + barMs
    }

    fun nearestBeat(targetMs: Double): Double {
        val beat = beatMs
        val k = ((targetMs - firstDownbeatMs) / beat).roundToLong()
        return firstDownbeatMs + k * beat
    }

    companion object {
        const val BEATS_PER_BAR = 4
    }
}

/**
 * Интервал вокала (из синхронизированного текста LRC), в миллисекундах от начала трека.
 */
data class VocalSpan(
    val startMs: Long,
    val endMs: Long,
) {
    fun overlapMs(
        rangeStartMs: Long,
        rangeEndMs: Long,
    ): Long {
        val s = maxOf(startMs, rangeStartMs)
        val e = minOf(endMs, rangeEndMs)
        return (e - s).coerceAtLeast(0L)
    }
}

/**
 * Результат локального акустического анализа окна (intro или outro).
 */
@Suppress("ArrayInDataClass")
data class WindowAcousticAnalysis(
    val startMs: Long,
    val endMs: Long,
    val audibleStartMs: Long,
    val audibleEndMs: Long,
    /** Предпочтительная точка входа после тишины/разгона (для intro) или спада (для outro). */
    val energyAnchorMs: Long,
    val meanRmsDb: Float,
    /** Нормированный профиль энергии 0..1 (~40 точек по длине окна) для планировщика и визуализации. */
    val energyProfile: FloatArray,
    val grid: BeatGrid?,
    val camelotKey: CamelotKey?,
    val keyConfidence: Float,
    /** Доля энергии голосовой полосы 300–3400 Гц на краю трека (0..1) для детекта вокала/речи без LRC. */
    val vocalTailRatio: Float = 0f,
    /** Доля низкочастотной энергии (<180 Гц) на краю трека (0..1) — отличает речь/акапеллу от бита. */
    val lowEndTailRatio: Float = 0.5f,
    /** True если трек с первых 1.2 с слышимого звука сразу бьёт в полный уровень (нельзя наваливать долгий кроссфейд). */
    val startsHot: Boolean = false,
    /** True если уходящий трек держит плотный уровень вплоть до последнего 1.5 с (резкая концовка). */
    val isHardEnding: Boolean = false,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(1L)

    /** Речь или чистый вокал без баса на краю окна (например, голосовой автоответчик/скит в аутро). */
    val isSpokenOrVocalEdge: Boolean
        get() = vocalTailRatio >= 0.56f && lowEndTailRatio <= 0.30f

    /** Плотный громкий вокал поверх бита на краю окна — нельзя наваливать долгий нахлёст без каши. */
    val isDenseVocalEdge: Boolean
        get() = vocalTailRatio >= 0.46f && meanRmsDb >= -16.5f

    /** Средняя нормированная энергия (0..1) на отрезке `[fromMs, toMs]` внутри окна. */
    fun averageEnergy(
        fromMs: Long,
        toMs: Long,
    ): Float {
        if (energyProfile.isEmpty() || toMs <= fromMs) return 0.5f
        val len = durationMs.toDouble()
        val i0 = (((fromMs - startMs) / len) * energyProfile.size).toInt().coerceIn(0, energyProfile.lastIndex)
        val i1 = (((toMs - startMs) / len) * energyProfile.size).toInt().coerceIn(i0, energyProfile.lastIndex)
        var sum = 0f
        var count = 0
        for (i in i0..i1) {
            sum += energyProfile[i]
            count++
        }
        return if (count > 0) sum / count else 0.5f
    }
}

/**
 * Кэшируемая акустическая сигнатура трека (intro + outro + вокальные интервалы из LRC).
 */
data class TrackAcousticSignature(
    val trackKey: String,
    val durationMs: Long,
    val intro: WindowAcousticAnalysis?,
    val outro: WindowAcousticAnalysis?,
    val vocals: List<VocalSpan>?,
    val analyzedAtMs: Long = System.currentTimeMillis(),
) {
    val primaryBpm: Float?
        get() =
            when {
                outro?.grid != null && intro?.grid != null ->
                    if (outro.grid.confidence >= intro.grid.confidence) outro.grid.bpm else intro.grid.bpm
                else -> outro?.grid?.bpm ?: intro?.grid?.bpm
            }

    val primaryKey: CamelotKey?
        get() =
            when {
                outro?.camelotKey != null && intro?.camelotKey != null ->
                    if (outro.keyConfidence >= intro.keyConfidence) outro.camelotKey else intro.camelotKey
                else -> outro?.camelotKey ?: intro?.camelotKey
            }
}

/**
 * Техника сведения пары треков (с человекочитаемой подписью для капсулы в плеере).
 */
enum class AutoMixTechnique(
    val uiLabel: String,
) {
    BASS_SWAP("Бас-свап эквалайзером"),
    FILTER_SWEEP("Фильтр-микс"),
    REVERB_WASH_DROP("Реверб-дроп"),
    ECHO_OUT("Эхо-сброс"),
    VINYL_BRAKE("Тормоз винила"),
    SMOOTH_FADE("Плавное сведение"),
}

sealed interface AutoMixDecision

data class AutoMixBypass(
    val reason: String,
) : AutoMixDecision

/**
 * Готовый план сведения пары треков (уходящий -> входящий).
 */
data class AutoMixPlan(
    /** Точка старта перехода на шкале уходящего трека (мс). */
    val cueOutMs: Long,
    /** Точка входа на шкале входящего трека (мс) — пропускает тишину и пустое вступление. */
    val cueInMs: Long,
    /** Длительность перекрытия в шкале уходящего трека (мс). */
    val overlapMs: Long,
    val technique: AutoMixTechnique,
    /** Коэффициент скорости входящего трека на время битматчинга (1.0f если без подгона). */
    val tempoRatio: Float = 1f,
    val beatLocked: Boolean = false,
    /** Момент передачи баса на шкале уходящего трека (мс), если используется BASS_SWAP / FILTER_SWEEP. */
    val bassSwapAtMs: Long? = null,
    val bassSwapRampMs: Long = 0L,
    /** Длина 1 доли (или 3/4 доли) в мс для ритмического стерео-дилея `ECHO_OUT`. */
    val echoBeatMs: Long = 0L,
    val bpm: Float? = null,
    val incomingBpm: Float? = null,
    val keyPair: String? = null,
    val vocalSafe: Boolean = true,
    val bars: Int? = null,
    val outGrid: BeatGrid? = null,
    val inGrid: BeatGrid? = null,
) : AutoMixDecision {
    val endOutMs: Long get() = cueOutMs + overlapMs

    /** Точка переключения отображаемой обложки/названия в UI (момент передачи баса или середина фейда). */
    val handOverOutMs: Long
        get() = bassSwapAtMs ?: (cueOutMs + overlapMs / 2L)

    /** Позиция входящего трека, синхронная позиции `outgoingMs` уходящего трека. */
    fun incomingTimeFor(outgoingMs: Long): Long =
        cueInMs + ((outgoingMs - cueOutMs) * tempoRatio).roundToLong()
}

/**
 * Предварительно отрендеренный сэмпл-точный DJ-стык (interleaved S16LE stereo PCM на частоте живого `ExoPlayer`).
 * Вклеивается в один поток уходящего трека на кадрах `[startFrame, endFrame)`, после чего плеер бесшовно
 * продолжает входящий трек с позиции `nextStartMs`.
 */
@Suppress("ArrayInDataClass")
data class RenderedAutoMixTransition(
    val sampleRate: Int,
    val startFrame: Long,
    val fadeEndFrame: Long,
    val endFrame: Long,
    val pcm: ByteArray,
    val fadeStartMs: Long,
    val fadeEndMs: Long,
    val nextStartMs: Long,
    /** Оригинальный стерео-PCM входящего трека вокруг `nextStartMs` (±40 мс) для бесшовного стыка пакетов. */
    val resumePcm: FloatArray,
    val plan: AutoMixPlan,
) {
    val totalFrames: Long get() = (endFrame - startFrame).coerceAtLeast(0L)
    val endOutMs: Long get() = (endFrame * 1_000L) / sampleRate.coerceAtLeast(1)
}

/**
 * Состояние автомикса для UI-капсулы плеера (Этап 3).
 */
sealed interface AutoMixPhase {
    data object Idle : AutoMixPhase

    data class Preparing(
        val nextSongId: String,
        val nextTitle: String,
    ) : AutoMixPhase

    data class Armed(
        val plan: AutoMixPlan,
        val nextSongId: String,
        val nextTitle: String,
        val rendered: RenderedAutoMixTransition? = null,
    ) : AutoMixPhase

    data class Mixing(
        val plan: AutoMixPlan,
        val nextSongId: String,
        val nextTitle: String,
        val progress: Float,
    ) : AutoMixPhase
}
