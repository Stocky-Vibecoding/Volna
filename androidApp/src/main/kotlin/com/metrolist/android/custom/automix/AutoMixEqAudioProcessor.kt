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
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Поканальный DJ DSP-процессор для Volna AutoMix (`PCM16` в цепочке ExoPlayer, ПОСЛЕ `SmartLoudness`):
 * - 4-й порядок (24 дБ/окт, каскад 2x Butterworth) High-Pass (`12 Гц → 260 Гц`) — чистый DJ-изолятор баса (Bass-Swap);
 * - голосовая выемка Mid-Scoop (`1.4 кГц`, `Q = 0.85`, до `-10 дБ`) — мягко уводит вокал уходящего трека вглубь, убирая «кашу»;
 * - мягкий клубный Low-Pass (`18 кГц → 620 Гц`, `Q` до `1.22`) — чистый «Фильтр-уход» и тормоз винила;
 * - тёплый стерео ритм-дилей **Echo-Out** (1 доля, feedback `0.48`, тёплый LPF `2.2 кГц` в петле, плавный dry-cut `32 мс`);
 * - 100% bit-identical байпас в покое;
 * - живой замер RMS мощности (`currentRmsPower`) для `AutoMixLevelGuide`;
 * - мягкий антиклип-лимитер (`tanh` выше 0.94).
 */
@OptIn(UnstableApi::class)
internal class AutoMixEqAudioProcessor : BaseAudioProcessor() {
    @Volatile
    private var targetBass = 1f

    @Volatile
    private var targetMid = 1f

    @Volatile
    private var targetTreble = 1f

    @Volatile
    private var measurePower = false

    @Volatile
    private var echoEnabled = false

    @Volatile
    private var echoDryCut = false

    @Volatile
    private var echoDelayMs = 440L

    @Volatile
    var currentRmsPower: Double = 0.0
        private set

    private var smoothedBass = 1f
    private var smoothedMid = 1f
    private var smoothedTreble = 1f
    private var engagement = 0f
    private var dryGainSmoothed = 1f
    private var echoWetSmoothed = 0f
    private var sampleRate = 0
    private var channelCount = 0
    private val highPass1 = BiquadSection()
    private val highPass2 = BiquadSection()
    private val midDuck = BiquadSection()
    private val lowPass = BiquadSection()
    private val echoDelay = StereoFeedbackEcho()
    private var pcmScratch = ShortArray(0)

    fun setLevels(
        bass: Float,
        treble: Float,
        mid: Float = 1f,
        activeMix: Boolean = true,
    ) {
        targetBass = bass.coerceIn(0f, 1f)
        targetMid = mid.coerceIn(0f, 1f)
        targetTreble = treble.coerceIn(0f, 1f)
        measurePower = activeMix
    }

    fun setEchoThrow(
        enabled: Boolean,
        delayMs: Long = 440L,
        dryCut: Boolean = false,
    ) {
        echoDelayMs = delayMs.coerceIn(240L, 700L)
        echoDryCut = enabled && dryCut
        echoEnabled = enabled
        if (enabled) {
            measurePower = true
        }
    }

    fun resetToOpen() {
        targetBass = 1f
        targetMid = 1f
        targetTreble = 1f
        echoEnabled = false
        echoDryCut = false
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
        echoDelay.reset()
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val bassTarget = targetBass
        val midTarget = targetMid
        val trebleTarget = targetTreble
        val needMeasure = measurePower
        val needEcho = echoEnabled || echoWetSmoothed > 0.001f || dryGainSmoothed < 0.999f
        val idle =
            !needMeasure && !needEcho &&
                bassTarget >= 0.999f && midTarget >= 0.999f && trebleTarget >= 0.999f &&
                engagement <= 0f && smoothedBass >= 0.999f && smoothedMid >= 0.999f && smoothedTreble >= 0.999f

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
            echoDelay.reset()
        }
        val frames = sampleCount / channels
        val bassGoal = targetBass
        val midGoal = targetMid
        val trebleGoal = targetTreble
        val isEchoOn = echoEnabled
        val isDryCut = echoDryCut
        val delaySamples = ((echoDelayMs * sr) / 1_000L).toInt().coerceIn(sr / 6, sr)

        if (isEchoOn) {
            echoDelay.configure(sr, delaySamples)
        }

        val engageStep = 1f / (ENGAGE_MS * sr / 1000f).coerceAtLeast(1f)
        val paramStep = 1f / (PARAM_SLEW_MS * sr / 1000f).coerceAtLeast(1f)
        val cutStep = 1f / (DRY_CUT_MS * sr / 1000f).coerceAtLeast(1f)
        val dryGoal = if (isDryCut) 0f else 1f
        val wetGoal =
            when {
                isEchoOn && isDryCut -> ECHO_WET_AFTER_CUT
                isEchoOn -> ECHO_WET_PREROLL
                else -> 0f
            }

        var powerSum = 0.0

        for (frame in 0 until frames) {
            smoothedBass = moveToward(smoothedBass, bassGoal, paramStep)
            smoothedMid = moveToward(smoothedMid, midGoal, paramStep)
            smoothedTreble = moveToward(smoothedTreble, trebleGoal, paramStep)
            dryGainSmoothed = moveToward(dryGainSmoothed, dryGoal, cutStep)
            echoWetSmoothed = moveToward(echoWetSmoothed, wetGoal, cutStep)

            val filterNeeded = smoothedBass < 0.995f || smoothedMid < 0.995f || smoothedTreble < 0.995f
            engagement =
                if (filterNeeded) {
                    minOf(1f, engagement + engageStep)
                } else {
                    maxOf(0f, engagement - engageStep)
                }

            if (frame % COEFF_BLOCK_FRAMES == 0 && (filterNeeded || engagement > 0f)) {
                val hpHz = BASS_OPEN_HZ * (BASS_CUT_HZ / BASS_OPEN_HZ).pow((1f - smoothedBass).toDouble())
                val lpHz = TREBLE_OPEN_HZ * (TREBLE_CUT_HZ / TREBLE_OPEN_HZ).pow((1f - smoothedTreble).toDouble())
                val sweepDepth = (1f - smoothedTreble).coerceIn(0f, 1f)
                val lpQ = BUTTERWORTH_Q + 0.14 * sin(sweepDepth * PI)
                val midCutDb = MID_VOCAL_CUT_DB * (1f - smoothedMid).toDouble()
                highPass1.tuneFilter(sr, hpHz, highPass = true, q = BUTTERWORTH_Q)
                highPass2.tuneFilter(sr, hpHz, highPass = true, q = BUTTERWORTH_Q)
                midDuck.tunePeaking(sr, MID_VOCAL_CENTER_HZ, q = MID_VOCAL_Q, gainDb = midCutDb)
                lowPass.tuneFilter(sr, lpHz, highPass = false, q = lpQ)
            }

            val echoPathActive = isEchoOn || echoWetSmoothed > 0.001f || dryGainSmoothed < 0.999f

            for (ch in 0 until channels) {
                val idx = frame * channels + ch
                val dry = samples[idx] / 32768.0
                val eqOut =
                    if (engagement > 0f || filterNeeded) {
                        val hp = highPass2.process(ch, highPass1.process(ch, dry))
                        val midShaped = midDuck.process(ch, hp)
                        val wet = lowPass.process(ch, midShaped)
                        dry + engagement * (wet - dry)
                    } else {
                        dry
                    }

                val out =
                    if (echoPathActive) {
                        val feed = eqOut * dryGainSmoothed.toDouble()
                        val delayed = echoDelay.processSample(ch, feed, ECHO_FEEDBACK)
                        softLimit(eqOut * dryGainSmoothed.toDouble() + delayed * echoWetSmoothed.toDouble())
                    } else if (engagement > 0f || filterNeeded) {
                        softLimit(eqOut)
                    } else {
                        eqOut
                    }

                if (measurePower) {
                    powerSum += out * out
                }
                if (engagement > 0f || filterNeeded || echoPathActive) {
                    samples[idx] = (out * 32767.0).roundToInt().coerceIn(-32768, 32767).toShort()
                }
            }
            if (echoPathActive) {
                echoDelay.advance()
            }
        }

        if (measurePower && sampleCount > 0) {
            val blockPower = powerSum / sampleCount
            currentRmsPower = if (currentRmsPower == 0.0) blockPower else currentRmsPower * 0.65 + blockPower * 0.35
        } else {
            currentRmsPower = 0.0
        }

        if (engagement <= 0f && bassGoal >= 0.999f && midGoal >= 0.999f && trebleGoal >= 0.999f) {
            resetFilters(invalidate = false)
        }
        if (!isEchoOn && echoWetSmoothed <= 0.001f && dryGainSmoothed >= 0.999f) {
            echoDelay.reset()
        }
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        resetFilters(invalidate = false)
        echoDelay.reset()
        currentRmsPower = 0.0
    }

    override fun onReset() {
        resetFilters(invalidate = true)
        echoDelay.reset()
        targetBass = 1f
        targetMid = 1f
        targetTreble = 1f
        smoothedBass = 1f
        smoothedMid = 1f
        smoothedTreble = 1f
        engagement = 0f
        dryGainSmoothed = 1f
        echoWetSmoothed = 0f
        echoEnabled = false
        echoDryCut = false
        measurePower = false
        currentRmsPower = 0.0
        sampleRate = 0
        channelCount = 0
    }

    private fun resetFilters(invalidate: Boolean) {
        highPass1.reset()
        highPass2.reset()
        midDuck.reset()
        lowPass.reset()
        if (invalidate) {
            highPass1.invalidate()
            highPass2.invalidate()
            midDuck.invalidate()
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

    /**
     * Тёплый стерео ритмический дилей с мягким однополюсным LPF ~2.2 кГц в обратной связи
     * (эхо мягко тает на заднем плане, не перекрикивая новый трек).
     */
    private class StereoFeedbackEcho {
        private var bufL = FloatArray(0)
        private var bufR = FloatArray(0)
        private var length = 0
        private var pos = 0
        private var dampAlpha = 0.22
        private val dampState = DoubleArray(2)

        fun configure(
            sampleRate: Int,
            delayFrames: Int,
        ) {
            val wanted = delayFrames.coerceIn(1024, maxOf(sampleRate, 48_000))
            if (wanted != length || bufL.size != wanted) {
                bufL = FloatArray(wanted)
                bufR = FloatArray(wanted)
                length = wanted
                pos = 0
                dampState.fill(0.0)
            }
            dampAlpha = 1.0 - exp(-2.0 * PI * 2_200.0 / sampleRate.coerceAtLeast(8_000))
        }

        fun reset() {
            if (bufL.isNotEmpty()) bufL.fill(0f)
            if (bufR.isNotEmpty()) bufR.fill(0f)
            pos = 0
            dampState.fill(0.0)
        }

        fun processSample(
            channel: Int,
            feed: Double,
            feedback: Double,
        ): Double {
            if (length <= 0) return 0.0
            val delayed = if (channel == 0) bufL[pos].toDouble() else bufR[pos].toDouble()
            dampState[channel] += dampAlpha * (delayed - dampState[channel])
            val damped = dampState[channel]
            val nextWrite = (feed + damped * feedback).coerceIn(-1.4, 1.4).toFloat()
            if (channel == 0) bufL[pos] = nextWrite else bufR[pos] = nextWrite
            return damped
        }

        fun advance() {
            if (length > 0) {
                pos = (pos + 1) % length
            }
        }
    }

    private class BiquadSection {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private var tunedKey = Double.NaN
        private var tunedSecondary = Double.NaN
        private val z1 = DoubleArray(2)
        private val z2 = DoubleArray(2)

        fun invalidate() {
            tunedKey = Double.NaN
            tunedSecondary = Double.NaN
        }

        fun reset() {
            z1.fill(0.0)
            z2.fill(0.0)
        }

        fun tuneFilter(
            sampleRate: Int,
            cutoffHz: Double,
            highPass: Boolean,
            q: Double = BUTTERWORTH_Q,
        ) {
            val hz = cutoffHz.coerceIn(10.0, sampleRate * 0.45)
            val safeQ = q.coerceIn(0.5, 2.5)
            if (hz == tunedKey && abs(safeQ - tunedSecondary) < 1e-4) return
            tunedKey = hz
            tunedSecondary = safeQ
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

        fun tunePeaking(
            sampleRate: Int,
            centerHz: Double,
            q: Double,
            gainDb: Double,
        ) {
            val safeDb = gainDb.coerceIn(-15.0, 6.0)
            if (centerHz == tunedKey && abs(safeDb - tunedSecondary) < 1e-2) return
            tunedKey = centerHz
            tunedSecondary = safeDb
            if (abs(safeDb) < 0.05) {
                b0 = 1.0
                b1 = 0.0
                b2 = 0.0
                a1 = 0.0
                a2 = 0.0
                return
            }
            val a = 10.0.pow(safeDb / 40.0)
            val w0 = 2.0 * PI * centerHz.coerceIn(100.0, sampleRate * 0.4) / sampleRate
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q.coerceIn(0.4, 4.0))
            val a0 = 1.0 + alpha / a
            b0 = (1.0 + alpha * a) / a0
            b1 = (-2.0 * cosW0) / a0
            b2 = (1.0 - alpha * a) / a0
            a1 = (-2.0 * cosW0) / a0
            a2 = (1.0 - alpha / a) / a0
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
        private const val MID_VOCAL_CENTER_HZ = 1_400.0
        private const val MID_VOCAL_Q = 0.85
        private const val MID_VOCAL_CUT_DB = -9.0
        private const val TREBLE_OPEN_HZ = 18_000.0
        private const val TREBLE_CUT_HZ = 850.0
        private const val ENGAGE_MS = 18f
        private const val PARAM_SLEW_MS = 28f
        private const val DRY_CUT_MS = 32f
        private const val ECHO_FEEDBACK = 0.48
        private const val ECHO_WET_PREROLL = 0.12f
        private const val ECHO_WET_AFTER_CUT = 0.54f
        private const val COEFF_BLOCK_FRAMES = 32
        private const val SOFT_CLIP_KNEE = 0.94
    }
}
