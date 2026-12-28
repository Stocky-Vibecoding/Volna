package com.metrolist.android.custom.automix

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Поканальный DJ EQ процессор для Volna AutoMix (`PCM16` в цепочке ExoPlayer, ПОСЛЕ `SmartLoudness`):
 * - 4-й порядок (24 дБ/окт, каскад 2x Butterworth) High-Pass (`12 Гц → 260 Гц`) — настоящий DJ-изолятор баса для чёткого Bass-Swap;
 * - резонансный DJ Low-Pass (`18 кГц → 850 Гц`, Q до `1.65` в середине свипа) — слышимый клубный Filter-Sweep;
 * - плавное включение/выключение (`engagement` за 18 мс) без щелчков;
 * - 100% bit-identical байпас в покое (`bass >= 0.999f && treble >= 0.999f && engagement <= 0f`);
 * - живой замер RMS мощности (`currentRmsPower`) для выравнивания громкости между деками (`AutoMixLevelGuide`);
 * - мягкий антиклип-лимитер (`tanh` выше 0.94) при активном сведении.
 */
@OptIn(UnstableApi::class)
internal class AutoMixEqAudioProcessor : BaseAudioProcessor() {
    @Volatile
    private var targetBass = 1f

    @Volatile
    private var targetTreble = 1f

    @Volatile
    private var measurePower = false

    @Volatile
    var currentRmsPower: Double = 0.0
        private set

    private var smoothedBass = 1f
    private var smoothedTreble = 1f
    private var engagement = 0f
    private var sampleRate = 0
    private var channelCount = 0
    private val highPass1 = BiquadSection()
    private val highPass2 = BiquadSection()
    private val lowPass = BiquadSection()
    private var pcmScratch = ShortArray(0)

    fun setLevels(
        bass: Float,
        treble: Float,
        activeMix: Boolean = true,
    ) {
        targetBass = bass.coerceIn(0f, 1f)
        targetTreble = treble.coerceIn(0f, 1f)
        measurePower = activeMix
    }

    fun resetToOpen() {
        targetBass = 1f
        targetTreble = 1f
        measurePower = false
        currentRmsPower = 0.0
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount !in 1..2) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        sampleRate = inputAudioFormat.sampleRate
        channelCount = inputAudioFormat.channelCount
        resetFilters(invalidate = true)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val bassTarget = targetBass
        val trebleTarget = targetTreble
        val needMeasure = measurePower
        val idle = !needMeasure && bassTarget >= 0.999f && trebleTarget >= 0.999f && engagement <= 0f &&
            smoothedBass >= 0.999f && smoothedTreble >= 0.999f

        val output = replaceOutputBuffer(remaining)
        if (idle) {
            output.put(inputBuffer)
            output.flip()
            return
        }

        val count = remaining / 2
        if (pcmScratch.size < count) pcmScratch = ShortArray(count)
        inputBuffer.asShortBuffer().get(pcmScratch, 0, count)
        inputBuffer.position(inputBuffer.limit())

        processPcm16InPlace(pcmScratch, count, sampleRate, channelCount)

        output.asShortBuffer().put(pcmScratch, 0, count)
        output.position(count * 2)
        output.flip()
    }

    /** Публичный для прямого юнит-тестирования DSP без обёртки Media3. */
    internal fun processPcm16InPlace(
        samples: ShortArray,
        sampleCount: Int,
        sr: Int,
        channels: Int,
    ) {
        if (sr <= 0 || channels !in 1..2 || sampleCount <= 0) return
        if (sr != sampleRate) {
            sampleRate = sr
            resetFilters(invalidate = true)
        }
        val frames = sampleCount / channels
        val bassGoal = targetBass
        val trebleGoal = targetTreble
        val engageStep = 1f / (ENGAGE_MS * sr / 1000f).coerceAtLeast(1f)
        val paramStep = 1f / (PARAM_SLEW_MS * sr / 1000f).coerceAtLeast(1f)
        var powerSum = 0.0

        for (frame in 0 until frames) {
            smoothedBass = moveToward(smoothedBass, bassGoal, paramStep)
            smoothedTreble = moveToward(smoothedTreble, trebleGoal, paramStep)

            val filterNeeded = smoothedBass < 0.995f || smoothedTreble < 0.995f
            engagement =
                if (filterNeeded) {
                    minOf(1f, engagement + engageStep)
                } else {
                    maxOf(0f, engagement - engageStep)
                }

            if (frame % COEFF_BLOCK_FRAMES == 0 && (filterNeeded || engagement > 0f)) {
                val hpHz = BASS_OPEN_HZ * (BASS_CUT_HZ / BASS_OPEN_HZ).pow((1f - smoothedBass).toDouble())
                val lpHz = TREBLE_OPEN_HZ * (TREBLE_CUT_HZ / TREBLE_OPEN_HZ).pow((1f - smoothedTreble).toDouble())
                // Резонансный пик DJ-фильтра в середине свипа (0.707 на краях, до 1.65 в центре хода)
                val sweepDepth = (1f - smoothedTreble).coerceIn(0f, 1f)
                val lpQ = BUTTERWORTH_Q + 0.94 * sin(sweepDepth * PI)
                highPass1.tune(sr, hpHz, highPass = true, q = BUTTERWORTH_Q)
                highPass2.tune(sr, hpHz, highPass = true, q = BUTTERWORTH_Q)
                lowPass.tune(sr, lpHz, highPass = false, q = lpQ)
            }

            for (ch in 0 until channels) {
                val idx = frame * channels + ch
                val dry = samples[idx] / 32768.0
                val out =
                    if (engagement > 0f || filterNeeded) {
                        val hp = highPass2.process(ch, highPass1.process(ch, dry))
                        val wet = lowPass.process(ch, hp)
                        val mixed = dry + engagement * (wet - dry)
                        softLimit(mixed)
                    } else {
                        dry
                    }
                if (measurePower) {
                    powerSum += out * out
                }
                if (engagement > 0f || filterNeeded) {
                    samples[idx] = (out * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
                }
            }
        }

        if (measurePower && sampleCount > 0) {
            val blockPower = powerSum / sampleCount
            currentRmsPower = if (currentRmsPower == 0.0) blockPower else currentRmsPower * 0.65 + blockPower * 0.35
        } else {
            currentRmsPower = 0.0
        }

        if (engagement <= 0f && bassGoal >= 0.999f && trebleGoal >= 0.999f) {
            resetFilters(invalidate = false)
        }
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        resetFilters(invalidate = false)
        currentRmsPower = 0.0
    }

    override fun onReset() {
        resetFilters(invalidate = true)
        targetBass = 1f
        targetTreble = 1f
        smoothedBass = 1f
        smoothedTreble = 1f
        engagement = 0f
        measurePower = false
        currentRmsPower = 0.0
        sampleRate = 0
        channelCount = 0
    }

    private fun resetFilters(invalidate: Boolean) {
        highPass1.reset()
        highPass2.reset()
        lowPass.reset()
        if (invalidate) {
            highPass1.invalidate()
            highPass2.invalidate()
            lowPass.invalidate()
        }
    }

    private fun moveToward(
        current: Float,
        target: Float,
        step: Float,
    ): Float =
        when {
            abs(target - current) <= step -> target
            target > current -> current + step
            else -> current - step
        }

    private fun softLimit(x: Double): Double {
        val ax = abs(x)
        if (ax <= SOFT_CLIP_KNEE) return x
        val bent = SOFT_CLIP_KNEE + (1.0 - SOFT_CLIP_KNEE) * tanh((ax - SOFT_CLIP_KNEE) / (1.0 - SOFT_CLIP_KNEE))
        return if (x < 0.0) -bent else bent
    }

    private class BiquadSection {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private var tunedHz = Double.NaN
        private var tunedQ = Double.NaN
        private val z1 = DoubleArray(2)
        private val z2 = DoubleArray(2)

        fun invalidate() {
            tunedHz = Double.NaN
            tunedQ = Double.NaN
        }

        fun reset() {
            z1.fill(0.0)
            z2.fill(0.0)
        }

        fun tune(
            sampleRate: Int,
            cutoffHz: Double,
            highPass: Boolean,
            q: Double = BUTTERWORTH_Q,
        ) {
            val hz = cutoffHz.coerceIn(10.0, sampleRate * 0.45)
            val safeQ = q.coerceIn(0.5, 2.5)
            if (hz == tunedHz && abs(safeQ - tunedQ) < 1e-4) return
            tunedHz = hz
            tunedQ = safeQ
            val w0 = 2.0 * PI * hz / sampleRate
            val alpha = sin(w0) / (2.0 * safeQ)
            val cosW0 = cos(w0)
            val a0 = 1.0 + alpha
            if (highPass) {
                b0 = (1.0 + cosW0) / 2.0 / a0
                b1 = -(1.0 + cosW0) / a0
            } else {
                b0 = (1.0 - cosW0) / 2.0 / a0
                b1 = (1.0 - cosW0) / a0
            }
            b2 = b0
            a1 = -2.0 * cosW0 / a0
            a2 = (1.0 - alpha) / a0
        }

        fun process(
            channel: Int,
            x: Double,
        ): Double {
            val y = b0 * x + z1[channel]
            z1[channel] = b1 * x - a1 * y + z2[channel]
            z2[channel] = b2 * x - a2 * y
            return y
        }
    }

    companion object {
        private const val BUTTERWORTH_Q = 0.7071067811865476
        private const val BASS_OPEN_HZ = 12.0
        private const val BASS_CUT_HZ = 260.0
        private const val TREBLE_OPEN_HZ = 18_000.0
        private const val TREBLE_CUT_HZ = 850.0
        private const val ENGAGE_MS = 18f
        private const val PARAM_SLEW_MS = 30f
        private const val COEFF_BLOCK_FRAMES = 32
        private const val SOFT_CLIP_KNEE = 0.94
    }
}
