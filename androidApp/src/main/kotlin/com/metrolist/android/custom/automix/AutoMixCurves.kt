package com.metrolist.android.custom.automix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Состояние обеих дек в конкретный момент перехода (`progress` 0..1).
 */
data class AutoMixFrameState(
    val outgoingGain: Float,
    val incomingGain: Float,
    val outgoingBass: Float,
    val outgoingTreble: Float,
    val incomingBass: Float,
    val incomingTreble: Float,
    val outgoingMid: Float = 1f,
    val incomingMid: Float = 1f,
    val outgoingEchoActive: Boolean = false,
    val outgoingDryCut: Boolean = false,
    /** Множитель скорости уходящей деки (для `VINYL_BRAKE` плавно тормозит 1.0 → 0.48). */
    val outgoingSpeedFactor: Float = 1f,
)

/**
 * Кривые громкости, DJ EQ и эффектов (`BASS_SWAP`, `FILTER_SWEEP`, `ECHO_OUT`, `VINYL_BRAKE`, `SMOOTH_FADE`).
 */
object AutoMixCurves {
    private const val MAX_SUM_SMOOTH = 1.18f
    private const val MAX_SUM_BASS_SWAP = 1.24f
    const val ECHO_CUT_PROGRESS = 0.24f
    const val BRAKE_DROP_PROGRESS = 0.54f

    fun evaluate(
        progress: Float,
        technique: AutoMixTechnique,
        bassSwapPoint: Float = 0.5f,
        bassSwapHalfWidth: Float = 0.08f,
    ): AutoMixFrameState {
        val t = progress.coerceIn(0f, 1f)
        val swapCenter = bassSwapPoint.coerceIn(0.30f, 0.70f)
        val halfW = bassSwapHalfWidth.coerceIn(0.04f, 0.18f)

        return when (technique) {
            AutoMixTechnique.BASS_SWAP -> {
                // Короткий чистый бит-свап (2–4 такта):
                // - до точки свапа новый трек мягко заходит без баса;
                // - на сильной доле бас переходит на новый трек, а у уходящего сразу прижимается вокальная середина (1.4 кГц)
                //   и прикрывается верх, чтобы не было «двух треков поверх друг друга».
                val outG =
                    if (t < swapCenter) {
                        1f - 0.15f * smoothStep(t / swapCenter)
                    } else {
                        0.85f * cos(((t - swapCenter) / (1f - swapCenter)) * (PI / 2.0)).toFloat()
                    }
                val inG =
                    if (t < swapCenter) {
                        0.82f * sin((t / swapCenter) * (PI / 2.0)).toFloat()
                    } else {
                        0.82f + 0.18f * smoothStep((t - swapCenter) / (1f - swapCenter))
                    }
                val swap = smoothStep((t - (swapCenter - halfW)) / (2f * halfW))
                val outMid = (1f - 0.78f * smoothStep((t - swapCenter * 0.65f) / (1f - swapCenter * 0.65f))).coerceIn(0.22f, 1f)
                val outTreble = (1f - 0.55f * smoothStep((t - swapCenter) / (1f - swapCenter))).coerceIn(0.45f, 1f)
                val (gOut, gIn) = capSum(outG, inG, MAX_SUM_BASS_SWAP)
                AutoMixFrameState(
                    outgoingGain = gOut,
                    incomingGain = gIn,
                    outgoingBass = (1f - swap).coerceIn(0f, 1f),
                    outgoingTreble = outTreble,
                    incomingBass = swap.coerceIn(0f, 1f),
                    incomingTreble = 1f,
                    outgoingMid = outMid,
                    incomingMid = 1f,
                )
            }

            AutoMixTechnique.FILTER_SWEEP -> {
                // Мягкий клубный «Фильтр-микс» (4–5 с):
                // уходящий плавно закрывается мягким LPF (18 кГц -> 850 Гц, Q<=0.85) + выемкой голоса 1.4 кГц,
                // а новый трек бесшовно вступает с 0.18..0.82 в полный спектр без каши и визга резонанса.
                val outFade = (1f - smoothStep(t / 0.90f)).coerceIn(0f, 1f)
                val outG = cos((1f - outFade) * (PI / 2.0)).toFloat()
                val inPhase = ((t - 0.18f) / 0.64f).coerceIn(0f, 1f)
                val inG = sin(inPhase * (PI / 2.0)).toFloat()
                val outTreble = (1f - 0.92f * smoothStep(t / 0.86f)).coerceIn(0.08f, 1f)
                val outMid = (1f - 0.82f * smoothStep(t / 0.78f)).coerceIn(0.18f, 1f)
                val outBass = (1f - smoothStep((t - 0.30f) / 0.38f)).coerceIn(0f, 1f)
                val (gOut, gIn) = capSum(outG, inG, MAX_SUM_SMOOTH)
                AutoMixFrameState(
                    outgoingGain = gOut,
                    incomingGain = gIn,
                    outgoingBass = outBass,
                    outgoingTreble = outTreble,
                    incomingBass = 1f,
                    incomingTreble = 1f,
                    outgoingMid = outMid,
                    incomingMid = 1f,
                )
            }

            AutoMixTechnique.REVERB_WASH_DROP -> {
                // Фолбэк на 2 деки, если оффлайн-рендер недоступен: быстрый LPF-уход уходящего к 0.48 + чистый вход нового
                val dropAt = 0.48f
                val outG = if (t < dropAt) (1f - 0.85f * smoothStep(t / dropAt)).coerceIn(0.15f, 1f) else (0.15f * (1f - smoothStep((t - dropAt) / 0.14f))).coerceIn(0f, 1f)
                val inG = if (t < dropAt) 0f else smoothStep((t - dropAt) / 0.08f).coerceIn(0f, 1f)
                val outTreble = (1f - 0.90f * smoothStep(t / dropAt)).coerceIn(0.10f, 1f)
                AutoMixFrameState(
                    outgoingGain = outG,
                    incomingGain = inG,
                    outgoingBass = (1f - smoothStep(t / dropAt)).coerceIn(0f, 1f),
                    outgoingTreble = outTreble,
                    incomingBass = 1f,
                    incomingTreble = 1f,
                    outgoingMid = (1f - 0.75f * smoothStep(t / dropAt)).coerceIn(0.25f, 1f),
                )
            }

            AutoMixTechnique.ECHO_OUT -> {
                // 0..0.24: преролл (~0.6с), заряжаем тёплый стерео-дилей последним битом уходящего трека;
                // 0.24..1.0: плавный 32мс dry-cut уходящего (звучит только тёплый затухающий эхо-хвост) + чистый вход нового!
                val afterCut = t >= ECHO_CUT_PROGRESS
                val outGain =
                    when {
                        !afterCut -> 1f
                        t < 0.82f -> 1f
                        else -> (1f - smoothStep((t - 0.82f) / 0.18f)).coerceIn(0f, 1f)
                    }
                val inGain =
                    if (!afterCut) {
                        0f
                    } else {
                        smoothStep((t - ECHO_CUT_PROGRESS) / 0.05f).coerceIn(0f, 1f)
                    }
                AutoMixFrameState(
                    outgoingGain = outGain,
                    incomingGain = inGain,
                    outgoingBass = if (afterCut) 0.12f else 1f,
                    outgoingTreble = 1f,
                    incomingBass = 1f,
                    incomingTreble = 1f,
                    outgoingMid = if (afterCut) 0.55f else 1f,
                    incomingMid = 1f,
                    outgoingEchoActive = true,
                    outgoingDryCut = afterCut,
                )
            }

            AutoMixTechnique.VINYL_BRAKE -> {
                // 0..0.54 (~0.9с): уходящий тормозит по скорости (1.0 -> 0.48) + закрывает LPF;
                // 0.54..1.0: на остановке сразу чисто вступает новый трек!
                val brakeFrac = (t / BRAKE_DROP_PROGRESS).coerceIn(0f, 1f)
                val speedFactor = (1f - 0.52f * (brakeFrac * brakeFrac)).coerceIn(0.48f, 1f)
                val outGain =
                    if (t < BRAKE_DROP_PROGRESS - 0.08f) {
                        1f
                    } else {
                        (1f - smoothStep((t - (BRAKE_DROP_PROGRESS - 0.08f)) / 0.10f)).coerceIn(0f, 1f)
                    }
                val outTreble = (1f - 0.90f * smoothStep(brakeFrac)).coerceIn(0.10f, 1f)
                val inGain =
                    if (t < BRAKE_DROP_PROGRESS) {
                        0f
                    } else {
                        smoothStep((t - BRAKE_DROP_PROGRESS) / 0.06f).coerceIn(0f, 1f)
                    }
                AutoMixFrameState(
                    outgoingGain = outGain,
                    incomingGain = inGain,
                    outgoingBass = 1f,
                    outgoingTreble = outTreble,
                    incomingBass = 1f,
                    incomingTreble = 1f,
                    outgoingSpeedFactor = speedFactor,
                )
            }

            AutoMixTechnique.SMOOTH_FADE -> {
                val outG = cos(t * (PI / 2.0)).toFloat()
                val inG = sin(t * (PI / 2.0)).toFloat()
                val (gOut, gIn) = capSum(outG, inG, MAX_SUM_SMOOTH)
                AutoMixFrameState(
                    outgoingGain = gOut,
                    incomingGain = gIn,
                    outgoingBass = 1f,
                    outgoingTreble = 1f,
                    incomingBass = 1f,
                    incomingTreble = 1f,
                )
            }
        }
    }

    private fun capSum(
        outG: Float,
        inG: Float,
        cap: Float,
    ): Pair<Float, Float> {
        val sum = outG + inG
        val trim = if (sum > cap && sum > 0f) cap / sum else 1f
        return (outG * trim).coerceIn(0f, 1f) to (inG * trim).coerceIn(0f, 1f)
    }

    private fun smoothStep(x: Float): Float {
        val c = x.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }
}

/**
 * Держит входящую деку точно в фазе сетки долей уходящего трека во время битматчинга:
 * - если в начале (пока входящая дека тихая, `progress < 0.18`) рассинхрон > 35 мс — отдаёт точечный seek;
 * - дальше подстраивает скорость в пределах ±1.5% (`tempoRatio * (1 + nudge)`), чтобы убрать дрейф часов двух ExoPlayer.
 */
class AutoMixPhaseLock(
    private val plan: AutoMixPlan,
) {
    sealed interface Action {
        data object None : Action

        data class SeekIncoming(
            val targetMs: Long,
        ) : Action

        data class SetIncomingSpeed(
            val speed: Float,
        ) : Action
    }

    private var smoothedErrorMs = 0.0
    private var samples = 0
    private var seeks = 0
    private var lastSpeed = plan.tempoRatio
    private var givenUp = false

    fun update(
        outgoingPosMs: Long,
        incomingPosMs: Long,
        progress: Float,
    ): Action {
        if (!plan.beatLocked || givenUp) return Action.None
        if (progress >= RELEASE_PROGRESS) {
            return if (abs(lastSpeed - plan.tempoRatio) >= MIN_SPEED_STEP) {
                lastSpeed = plan.tempoRatio
                Action.SetIncomingSpeed(plan.tempoRatio)
            } else {
                Action.None
            }
        }
        val expectedInMs = plan.incomingTimeFor(outgoingPosMs)
        val err = (incomingPosMs - expectedInMs).toDouble()
        smoothedErrorMs = if (samples == 0) err else smoothedErrorMs * 0.70 + err * 0.30
        samples++
        if (samples < SETTLE_SAMPLES) return Action.None

        if (abs(smoothedErrorMs) > SEEK_THRESHOLD_MS && seeks < MAX_SEEKS && progress < SEEK_WINDOW_PROGRESS) {
            seeks++
            samples = 0
            val corrected = (incomingPosMs - smoothedErrorMs).toLong().coerceAtLeast(0L)
            return Action.SeekIncoming(corrected)
        }
        if (abs(smoothedErrorMs) > GIVE_UP_MS && progress >= SEEK_WINDOW_PROGRESS) {
            givenUp = true
            lastSpeed = plan.tempoRatio
            return Action.SetIncomingSpeed(plan.tempoRatio)
        }

        val nudge =
            if (abs(smoothedErrorMs) < DEADBAND_MS) {
                0.0
            } else {
                (-smoothedErrorMs / CORRECTION_HORIZON_MS).coerceIn(-MAX_NUDGE, MAX_NUDGE)
            }
        val nextSpeed = (plan.tempoRatio * (1.0 + nudge)).toFloat().coerceIn(0.85f, 1.15f)
        if (abs(nextSpeed - lastSpeed) >= MIN_SPEED_STEP) {
            lastSpeed = nextSpeed
            return Action.SetIncomingSpeed(nextSpeed)
        }
        return Action.None
    }

    companion object {
        private const val SETTLE_SAMPLES = 5
        private const val SEEK_THRESHOLD_MS = 35.0
        private const val MAX_SEEKS = 2
        private const val SEEK_WINDOW_PROGRESS = 0.18f
        private const val RELEASE_PROGRESS = 0.90f
        private const val DEADBAND_MS = 6.0
        private const val CORRECTION_HORIZON_MS = 1_400.0
        private const val MAX_NUDGE = 0.015
        private const val MIN_SPEED_STEP = 0.0015f
        private const val GIVE_UP_MS = 160.0
    }
}

/**
 * Автоматически удерживает ровную суммарную громкость во время сведения
 * (не даёт провала при входе тихого интро под громкое аутро и не перегружает сумму).
 */
class AutoMixLevelGuide {
    private var smoothed = 1f

    fun correction(
        progress: Float,
        outGain: Float,
        inGain: Float,
        outPower: Double,
        inPower: Double,
    ): Float {
        val wanted =
            if (outPower < MIN_POWER || inPower < MIN_POWER) {
                1f
            } else {
                val predicted = outGain * outGain * outPower + inGain * inGain * inPower
                val target = (1.0 - progress) * outPower + progress * inPower
                val raw = sqrt(target / predicted.coerceAtLeast(MIN_POWER)).toFloat().coerceIn(MIN_TRIM, MAX_TRIM)
                val edge = (minOf(progress, 1f - progress) / EDGE_PROGRESS).coerceIn(0f, 1f)
                val taper = sin(edge * (PI / 2.0)).toFloat().let { it * it }
                1f + (raw - 1f) * taper
            }
        smoothed += (wanted - smoothed) * SMOOTHING
        return smoothed
    }

    companion object {
        private const val MIN_POWER = 1e-7
        private const val MIN_TRIM = 0.74f // ~ -2.6 dB
        private const val MAX_TRIM = 1.26f // ~ +2.0 dB
        private const val EDGE_PROGRESS = 0.10f
        private const val SMOOTHING = 0.16f
    }
}
