package com.metrolist.android.custom.automix

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Сэмпл-точный оффлайн DJ-рендерер для Volna AutoMix (чистый Kotlin, 0 нативных библиотек):
 *
 * Вместо двух отдельных `ExoPlayer` с плавающей аппаратной задержкой AudioTrack заранее рендерит
 * готовый S16LE стерео-стык с точностью до **1 сэмпла (0.02 мс)** на частоте живого плеера:
 * - **WSOLA `TimeStretch`**: подгоняет темп входящего трека бит в бит БЕЗ искажения питча голоса,
 *   а после завершения микса за 2.0 с аналитически плавно возвращает скорость к `1.00x`;
 * - **4-й порядок Linkwitz-Riley `BassSplit` (190 Гц)**: два баса никогда не звучат одновременно;
 * - **Резонансный DJ `SweepFilter`** (LPF `16 кГц → 240 Гц`, HPF `20 Гц → 2.8 кГц`, `Q` до `1.65`)
 *   + полосовая выемка вокала (`1.4 кГц`, до `-9 дБ`);
 * - **Клубный `ClubReverbWash`** (4 задемпфированных Schroeder comb + 2 all-pass на канал со стерео-расстройкой);
 * - **RMS `levelMatch`** (выравнивает громкость входящего под уходящий и плавно возвращает к `1.0x` к моменту handoff);
 * - **`PeakLimiter` + `softClip`** (`ceiling 0.975f`);
 * - 3 настоящих диджейских рецепта: **`BASS_SWAP`**, **`FILTER_SWEEP`**, **`REVERB_WASH_DROP`** (+ `SMOOTH_FADE`).
 */
object AutoMixOfflineRenderer {
    const val REVERB_DROP_AT = 0.44
    private const val BLOCK_FRAMES = 4096
    private const val CONTROL_STEP_FRAMES = 32
    private const val BASS_CROSSOVER_HZ = 190.0
    private const val VOCAL_SCOOP_HZ = 1_400.0
    private const val VOCAL_SCOOP_Q = 0.85
    private const val BUTTERWORTH_Q = 0.7071067811865476
    private const val ENTRY_BLEND_MS = 12
    private const val RELEASE_SECONDS = 2.0
    private const val HANDOFF_PAD_SECONDS = 0.50
    private const val RESUME_WINDOW_MS = 40
    private const val MIN_LEVEL_MATCH = 0.62f
    private const val MAX_LEVEL_MATCH = 1.48f
    private const val LIMITER_CEILING = 0.975f
    private const val SOFT_CLIP_KNEE = 0.94f

    fun render(
        plan: AutoMixPlan,
        outgoing: DecodedStereoWindow,
        incoming: DecodedStereoWindow,
        outgoingDurationMs: Long = 0L,
        isCancelled: () -> Boolean = { false },
    ): RenderedAutoMixTransition? {
        val sr = outgoing.sampleRate
        if (sr < 22_050 || incoming.sampleRate != sr) return null
        if (outgoing.frameCount < sr || incoming.frameCount < sr) return null

        val startFrame = (plan.cueOutMs * sr / 1_000.0).roundToLong().coerceAtLeast(outgoing.startFrame)
        val rawFadeEndFrame = ((plan.cueOutMs + plan.overlapMs) * sr / 1_000.0).roundToLong()
        val maxOutgoingFrame =
            if (outgoingDurationMs > 0L) {
                minOf(outgoing.endFrame, ((outgoingDurationMs - 300L).coerceAtLeast(plan.cueOutMs + 1_500L) * sr / 1_000.0).roundToLong())
            } else {
                outgoing.endFrame
            }
        val fadeEndFrame = rawFadeEndFrame.coerceAtMost(maxOutgoingFrame - (sr / 8))
        if (fadeEndFrame <= startFrame + sr) return null

        val isDropEntry =
            plan.technique == AutoMixTechnique.REVERB_WASH_DROP ||
                plan.technique == AutoMixTechnique.ECHO_OUT ||
                plan.technique == AutoMixTechnique.VINYL_BRAKE
        val needStretch = !isDropEntry && plan.beatLocked && abs(plan.tempoRatio - 1f) > 0.002f
        val wantedReleaseFrames = if (needStretch) (RELEASE_SECONDS * sr).roundToLong() else 0L
        val wantedPadFrames = (HANDOFF_PAD_SECONDS * sr).roundToLong()
        val availableTail = (maxOutgoingFrame - fadeEndFrame).coerceAtLeast(0L)
        val releaseFrames = minOf(wantedReleaseFrames, (availableTail * 3L) / 4L)
        val padFrames = minOf(wantedPadFrames, (availableTail - releaseFrames).coerceAtLeast(0L))
        val endFrame = fadeEndFrame + releaseFrames + padFrames
        if (endFrame <= startFrame + sr) return null

        val cueInFrame = (plan.cueInMs * sr / 1_000.0).roundToLong().coerceAtLeast(incoming.startFrame)
        val ratio = if (!isDropEntry && plan.beatLocked) plan.tempoRatio.toDouble().coerceIn(0.84, 1.18) else 1.0

        // Точное аналитическое отображение кадра выхода -> кадр входящего трека (без дрейфа фазы!)
        // Для REVERB_WASH_DROP входящий трек НЕ съедает вступление — стартует строго с cueInFrame ровно на dropFrame!
        val blendLenFrames = (fadeEndFrame - startFrame).toDouble()
        val dropFrame = if (isDropEntry) startFrame + (blendLenFrames * REVERB_DROP_AT).roundToLong() else startFrame
        val inAtFadeEnd =
            if (isDropEntry) {
                cueInFrame + (fadeEndFrame - dropFrame).coerceAtLeast(0L).toDouble()
            } else {
                cueInFrame + blendLenFrames * ratio
            }
        val inAtReleaseEnd =
            if (releaseFrames > 0L) {
                // Интеграл smoothstep(u) = 3u^2 - 2u^3 на [0, 1] равен 0.5 -> средняя скорость = (ratio + 1.0) / 2.0
                inAtFadeEnd + releaseFrames.toDouble() * ((ratio + 1.0) * 0.5)
            } else {
                inAtFadeEnd
            }

        fun incomingFrameFor(outFrame: Long): Long {
            if (isDropEntry) {
                return if (outFrame <= dropFrame) cueInFrame else cueInFrame + (outFrame - dropFrame)
            }
            if (outFrame <= startFrame) return cueInFrame
            if (outFrame <= fadeEndFrame) {
                return (cueInFrame + (outFrame - startFrame) * ratio).roundToLong()
            }
            if (releaseFrames > 0L && outFrame < fadeEndFrame + releaseFrames) {
                val u = (outFrame - fadeEndFrame).toDouble() / releaseFrames.toDouble()
                val integrated = ratio * u + (1.0 - ratio) * (u * u * u - 0.5 * u * u * u * u)
                return (inAtFadeEnd + releaseFrames.toDouble() * integrated).roundToLong()
            }
            return (inAtReleaseEnd + (outFrame - (fadeEndFrame + releaseFrames))).roundToLong()
        }

        val endInFrame = incomingFrameFor(endFrame)
        if (endInFrame > incoming.endFrame + sr / 2) return null

        val levelMatch =
            computeLevelMatch(
                outgoing = outgoing,
                incoming = incoming,
                startFrame = startFrame,
                fadeEndFrame = fadeEndFrame,
                incomingFrameFor = { f ->
                    if (isDropEntry) cueInFrame + (f - startFrame) else incomingFrameFor(f)
                },
                isCancelled = isCancelled,
            )
        if (isCancelled()) return null

        val swapPoint =
            plan.bassSwapAtMs
                ?.let { ((it - plan.cueOutMs).toDouble() / plan.overlapMs.coerceAtLeast(1L).toDouble()).coerceIn(0.28, 0.72) }
                ?: 0.50

        val totalFrames = (endFrame - startFrame).toInt()
        val pcmBytes = ByteBuffer.allocate(totalFrames * 4).order(ByteOrder.LITTLE_ENDIAN)
        val stretcher =
            if (needStretch) {
                WsolaTimeStretch(
                    sampleRate = sr,
                    origin = startFrame,
                    sourceFrame = ::incomingFrameFor,
                    source = incoming::read,
                )
            } else {
                null
            }

        val splitA = LinkwitzRileyBassSplit(sr, BASS_CROSSOVER_HZ)
        val splitB = LinkwitzRileyBassSplit(sr, BASS_CROSSOVER_HZ)
        val sweepA = DjSweepFilter(sr)
        val sweepB = DjSweepFilter(sr)
        val vocalDuckA = PeakingBiquad(sr)
        val reverbA = ClubReverbWash(sr)
        val limiter = PeakLimiter(sr)

        val entryBlendFrames = (sr * ENTRY_BLEND_MS / 1_000).coerceAtLeast(1)
        val mixedBlock = FloatArray(BLOCK_FRAMES * 2)
        val incomingBlock = FloatArray(BLOCK_FRAMES * 2)
        val sampleOut = DoubleArray(2)

        var volA = 1.0
        var volB = 0.0
        var bassA = 1.0
        var bassB = 0.0
        var filterCtrlA = 0.5
        var filterCtrlB = 0.5
        var vocalDuckDbA = 0.0
        var reverbWetA = 0.0
        var dryCutA = 1.0
        var currentLevelB = levelMatch.toDouble()

        var frame = startFrame
        while (frame < endFrame) {
            if (isCancelled()) return null
            val count = minOf(BLOCK_FRAMES.toLong(), endFrame - frame).toInt()
            val outAudio = outgoing.read(frame, count)
            if (stretcher != null) {
                stretcher.read(incomingBlock, 0, count)
            } else if (isDropEntry) {
                if (frame + count <= dropFrame) {
                    incomingBlock.fill(0f, 0, count * 2)
                } else if (frame < dropFrame) {
                    val silentFrames = (dropFrame - frame).toInt()
                    incomingBlock.fill(0f, 0, silentFrames * 2)
                    val activeFrames = count - silentFrames
                    val rawIn = incoming.read(cueInFrame, activeFrames)
                    rawIn.copyInto(incomingBlock, silentFrames * 2, 0, activeFrames * 2)
                } else {
                    val srcStart = incomingFrameFor(frame)
                    val rawIn = incoming.read(srcStart, count)
                    rawIn.copyInto(incomingBlock, 0, 0, count * 2)
                }
            } else {
                val srcStart = incomingFrameFor(frame)
                val rawIn = incoming.read(srcStart, count)
                rawIn.copyInto(incomingBlock, 0, 0, count * 2)
            }

            for (i in 0 until count) {
                val curFrame = frame + i
                if ((i and (CONTROL_STEP_FRAMES - 1)) == 0) {
                    val u = ((curFrame - startFrame).toDouble() / blendLenFrames).coerceIn(0.0, 1.0)
                    // К моменту handoff плавно возвращаем уровень входящего к 1.0, чтобы не было скачка при передаче
                    val levelEase = ((curFrame - startFrame).toDouble() / (endFrame - startFrame).coerceAtLeast(1L).toDouble()).coerceIn(0.0, 1.0)
                    currentLevelB = levelMatch + (1.0 - levelMatch) * smoothStep(levelEase)

                    when (plan.technique) {
                        AutoMixTechnique.BASS_SWAP -> {
                            // Настоящий клубный DJ Bass-Swap:
                            // 0..swap: уходящий 100%, входящий заходит в бит с убитым басом через открывающийся DJ HPF;
                            // на swapPoint: резкий обмен баса за 1/8 доли;
                            // swap..1: уходящий улетает вверх через резонансный DJ HPF (20Гц->2.6кГц) + вокальная выемка + лёгкий реверб.
                            val swapHalf = 0.035
                            val swap = smoothStep((u - (swapPoint - swapHalf)) / (2.0 * swapHalf))
                            bassA = 1.0 - swap
                            bassB = swap
                            volA =
                                if (u < swapPoint) {
                                    1.0
                                } else {
                                    cos(((u - swapPoint) / (1.0 - swapPoint).coerceAtLeast(0.05)) * (PI / 2.0))
                                }
                            volB =
                                if (u < swapPoint) {
                                    sin((u / swapPoint.coerceAtLeast(0.05)) * (PI / 2.0))
                                } else {
                                    1.0
                                }
                            // Входящий открывает HPF с ~500 Гц до байпаса (0.50) к точке свапа
                            filterCtrlB =
                                if (u < swapPoint) {
                                    0.50 + 0.24 * (1.0 - smoothStep(u / swapPoint.coerceAtLeast(0.05)))
                                } else {
                                    0.50
                                }
                            // Уходящий улетает вверх через резонансный HPF (0.50 -> 0.80) после точки свапа
                            filterCtrlA =
                                if (u < swapPoint) {
                                    0.50
                                } else {
                                    0.50 + 0.30 * smoothStep((u - swapPoint) / (1.0 - swapPoint).coerceAtLeast(0.05))
                                }
                            vocalDuckDbA = -9.0 * smoothStep((u - swapPoint * 0.6) / (1.0 - swapPoint * 0.6))
                            reverbWetA =
                                if (u < swapPoint) {
                                    0.0
                                } else {
                                    0.28 * sin(((u - swapPoint) / (1.0 - swapPoint).coerceAtLeast(0.05)) * PI)
                                }
                            dryCutA = 1.0
                        }

                        AutoMixTechnique.FILTER_SWEEP -> {
                            // Клубный резонансный Low-Pass уход + реверб-облако + чистый вход нового трека
                            val swap = smoothStep((u - 0.44) / 0.12)
                            bassA = 1.0 - swap
                            bassB = swap
                            volA = cos(smoothStep(u / 0.90) * (PI / 2.0))
                            val inPhase = ((u - 0.24) / 0.56).coerceIn(0.0, 1.0)
                            volB = sin(inPhase * (PI / 2.0))
                            filterCtrlA = 0.50 - 0.40 * smoothStep(u / 0.86) // 16 кГц -> ~280 Гц
                            filterCtrlB = 0.50
                            vocalDuckDbA = -8.5 * smoothStep(u / 0.72)
                            reverbWetA = 0.34 * sin(u * PI)
                            dryCutA = 1.0
                        }

                        AutoMixTechnique.REVERB_WASH_DROP,
                        AutoMixTechnique.ECHO_OUT,
                        AutoMixTechnique.VINYL_BRAKE,
                        -> {
                            // Никаких наложений несовместимых ритмов и НИКАКОГО съедания вступления!
                            // 0..dropAt: уходящий уходит в тёплый LPF + нарастающий клубный реверб;
                            // ровно на dropAt: сухой сигнал уходящего чисто срезается (остаётся тающее реверб-облако),
                            // а входящий стартует точно с cueInFrame (0:00 / 1-я доля) с полным басом!
                            val dropAt = REVERB_DROP_AT
                            val pre = (u / dropAt).coerceIn(0.0, 1.0)
                            val post = ((u - dropAt) / (1.0 - dropAt)).coerceIn(0.0, 1.0)
                            bassA = 1.0 - smoothStep((u - 0.16) / (dropAt - 0.16))
                            bassB = 1.0
                            volA = if (u < dropAt) 1.0 - 0.12 * smoothStep(pre) else 0.0
                            dryCutA = if (u < dropAt - 0.025) 1.0 else (1.0 - smoothStep((u - (dropAt - 0.025)) / 0.035))
                            volB = if (u < dropAt) 0.0 else smoothStep(post / 0.025)
                            filterCtrlA = 0.50 - 0.34 * smoothStep(pre)
                            filterCtrlB = 0.50
                            vocalDuckDbA = -6.0 * smoothStep(pre)
                            reverbWetA =
                                if (u < dropAt) {
                                    0.56 * smoothStep(pre)
                                } else {
                                    0.56 * (1.0 - smoothStep(post))
                                }
                        }

                        AutoMixTechnique.SMOOTH_FADE -> {
                            bassA = 1.0
                            bassB = 1.0
                            volA = cos(u * (PI / 2.0))
                            volB = sin(u * (PI / 2.0))
                            filterCtrlA = 0.50
                            filterCtrlB = 0.50
                            vocalDuckDbA = 0.0
                            reverbWetA = 0.0
                            dryCutA = 1.0
                        }
                    }

                    // После окончания бленда (в хвосте release/handoff) уходящий гарантированно = 0, входящий = 1
                    if (curFrame >= fadeEndFrame) {
                        volA = 0.0
                        bassA = 0.0
                        dryCutA = 0.0
                        reverbWetA = 0.0
                        volB = 1.0
                        bassB = 1.0
                        filterCtrlB = 0.50
                    }

                    sweepA.setControl(filterCtrlA)
                    sweepB.setControl(filterCtrlB)
                    vocalDuckA.tune(VOCAL_SCOOP_HZ, VOCAL_SCOOP_Q, vocalDuckDbA)
                }

                for (ch in 0..1) {
                    val idx = 2 * i + ch
                    val rawA = outAudio[idx].toDouble()
                    val rawB = incomingBlock[idx].toDouble()

                    // Уходящий тракт: Linkwitz-Riley бас -> вокальная выемка -> резонансный SweepFilter -> Reverb send
                    val aSplit = splitA.process(ch, rawA, bass = bassA * volA, rest = volA)
                    val aVocal = vocalDuckA.process(ch, aSplit)
                    val aFiltered = sweepA.process(ch, aVocal)
                    val aDry = aFiltered * dryCutA
                    val aRevSend = aFiltered * (if (dryCutA > 0.01) 1.0 else 0.0)
                    val aWet = if (reverbWetA > 0.001 || curFrame < fadeEndFrame + sr / 4) reverbA.process(ch, aRevSend.toFloat()) * reverbWetA else 0.0

                    // Входящий тракт: Linkwitz-Riley бас -> резонансный HPF -> RMS levelMatch
                    val bSplit = splitB.process(ch, rawB, bass = bassB * volB, rest = volB)
                    val bFiltered = sweepB.process(ch, bSplit) * currentLevelB

                    sampleOut[ch] = aDry + aWet + bFiltered
                }

                val peak = maxOf(abs(sampleOut[0]), abs(sampleOut[1])).toFloat()
                val limGain = limiter.next(peak)
                val entryOffset = (curFrame - startFrame).toInt()
                val entryMix = if (entryOffset < entryBlendFrames) entryOffset.toFloat() / entryBlendFrames.toFloat() else 1f
                for (ch in 0..1) {
                    val idx = 2 * i + ch
                    val processed = softClip((sampleOut[ch] * limGain).toFloat())
                    val finalSample =
                        if (entryMix < 1f) {
                            outAudio[idx] + (processed - outAudio[idx]) * entryMix
                        } else {
                            processed
                        }
                    mixedBlock[idx] = finalSample
                }
            }

            for (k in 0 until count * 2) {
                pcmBytes.putShort(toS16(mixedBlock[k]))
            }
            frame += count
        }

        val resumeRadiusFrames = (sr * RESUME_WINDOW_MS / 1_000).coerceAtLeast(256)
        val resumePcm = incoming.read(endInFrame - resumeRadiusFrames, resumeRadiusFrames * 2)
        val nextStartMs = (endInFrame * 1_000.0 / sr).roundToLong().coerceAtLeast(0L)

        return RenderedAutoMixTransition(
            sampleRate = sr,
            startFrame = startFrame,
            fadeEndFrame = fadeEndFrame,
            endFrame = endFrame,
            pcm = pcmBytes.array(),
            fadeStartMs = (startFrame * 1_000.0 / sr).roundToLong(),
            fadeEndMs = (fadeEndFrame * 1_000.0 / sr).roundToLong(),
            nextStartMs = nextStartMs,
            resumePcm = resumePcm,
            plan = plan,
        )
    }

    private fun computeLevelMatch(
        outgoing: DecodedStereoWindow,
        incoming: DecodedStereoWindow,
        startFrame: Long,
        fadeEndFrame: Long,
        incomingFrameFor: (Long) -> Long,
        isCancelled: () -> Boolean,
    ): Float {
        var sumA = 0.0
        var sumB = 0.0
        var f = startFrame
        while (f < fadeEndFrame) {
            if (isCancelled()) return 1f
            val count = minOf(BLOCK_FRAMES.toLong(), fadeEndFrame - f).toInt()
            val a = outgoing.read(f, count)
            val b = incoming.read(incomingFrameFor(f), count)
            for (i in a.indices) {
                sumA += a[i] * a[i]
                sumB += b[i] * b[i]
            }
            f += count
        }
        if (sumA < 1e-6 || sumB < 1e-6) return 1f
        return sqrt(sumA / sumB).toFloat().coerceIn(MIN_LEVEL_MATCH, MAX_LEVEL_MATCH)
    }

    private fun smoothStep(x: Double): Double {
        val t = x.coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    private fun softClip(sample: Float): Float {
        val ax = abs(sample)
        if (ax <= SOFT_CLIP_KNEE) return sample
        val bent = SOFT_CLIP_KNEE + (1f - SOFT_CLIP_KNEE) * tanh((ax - SOFT_CLIP_KNEE) / (1f - SOFT_CLIP_KNEE))
        return if (sample < 0f) -bent else bent
    }

    private fun toS16(sample: Float): Short =
        (sample.coerceIn(-1f, 1f) * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()

    /**
     * WSOLA time-stretcher (pitch-preserving): подгоняет темп входящего трека бит в бит без смещения тональности голоса.
     */
    internal class WsolaTimeStretch(
        sampleRate: Int,
        private val origin: Long,
        private val sourceFrame: (Long) -> Long,
        private val source: (Long, Int) -> FloatArray,
    ) {
        private val hop = (sampleRate * 0.02).roundToInt().coerceAtLeast(256) // 20 мс шаг (40 мс зерно)
        private val seek = (sampleRate * 0.003).roundToInt().coerceAtLeast(32) // ±3 мс поиск лучшей фазы
        private val window = FloatArray(hop * 2) { (0.5 - 0.5 * cos(PI * it / hop)).toFloat() }
        private val tail = FloatArray(hop * 2)
        private val ready = FloatArray(hop * 2)
        private var used = hop
        private var grains = 0L
        private var previous = 0L

        fun read(
            output: FloatArray,
            offset: Int,
            frames: Int,
        ) {
            var done = 0
            while (done < frames) {
                if (used == hop) produce()
                val count = minOf(frames - done, hop - used)
                ready.copyInto(output, (offset + done) * 2, used * 2, (used + count) * 2)
                used += count
                done += count
            }
        }

        private fun produce() {
            val ideal = sourceFrame(origin + grains * hop)
            val start = if (grains == 0L) ideal else findBestContinuation(ideal)
            val grain = source(start, hop * 2)
            for (i in 0 until hop * 2) {
                val rise = if (grains == 0L) 1f else window[i / 2]
                ready[i] = tail[i] + grain[i] * rise
                tail[i] = grain[hop * 2 + i] * window[hop + i / 2]
            }
            previous = start
            grains++
            used = 0
        }

        private fun findBestContinuation(ideal: Long): Long {
            if (abs(previous + hop - ideal) <= seek) return previous + hop
            val wanted = source(previous + hop, hop)
            val around = source(ideal - seek, hop + seek * 2)
            var bestLag = seek
            var bestScore = -Float.MAX_VALUE
            var lag = 0
            while (lag <= seek * 2) {
                var product = 0f
                var energy = 1e-9f
                var i = 0
                while (i < hop) {
                    val x = wanted[2 * i] + wanted[2 * i + 1]
                    val y = around[2 * (lag + i)] + around[2 * (lag + i) + 1]
                    product += x * y
                    energy += y * y
                    i += 8
                }
                val score = product / sqrt(energy)
                if (score > bestScore) {
                    bestScore = score
                    bestLag = lag
                }
                lag += 2
            }
            return ideal - seek + bestLag
        }
    }

    private class Biquad2(
        private val sampleRate: Int,
    ) {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private val x1 = DoubleArray(2)
        private val x2 = DoubleArray(2)
        private val y1 = DoubleArray(2)
        private val y2 = DoubleArray(2)

        fun set(
            lowPass: Boolean,
            hz: Double,
            q: Double,
        ) {
            val w = 2.0 * PI * hz.coerceIn(12.0, sampleRate * 0.45) / sampleRate
            val alpha = sin(w) / (2.0 * q.coerceIn(0.5, 2.5))
            val c = cos(w)
            val a0 = 1.0 + alpha
            if (lowPass) {
                b0 = (1.0 - c) / 2.0 / a0
                b1 = (1.0 - c) / a0
            } else {
                b0 = (1.0 + c) / 2.0 / a0
                b1 = -(1.0 + c) / a0
            }
            b2 = b0
            a1 = -2.0 * c / a0
            a2 = (1.0 - alpha) / a0
        }

        fun process(
            ch: Int,
            x: Double,
        ): Double {
            val y = b0 * x + b1 * x1[ch] + b2 * x2[ch] - a1 * y1[ch] - a2 * y2[ch]
            x2[ch] = x1[ch]
            x1[ch] = x
            y2[ch] = y1[ch]
            y1[ch] = y
            return y
        }
    }

    private class PeakingBiquad(
        private val sampleRate: Int,
    ) {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private var lastDb = 0.0
        private val z1 = DoubleArray(2)
        private val z2 = DoubleArray(2)

        fun tune(
            centerHz: Double,
            q: Double,
            gainDb: Double,
        ) {
            val safeDb = gainDb.coerceIn(-12.0, 4.0)
            if (abs(safeDb - lastDb) < 0.05) return
            lastDb = safeDb
            if (abs(safeDb) < 0.05) {
                b0 = 1.0
                b1 = 0.0
                b2 = 0.0
                a1 = 0.0
                a2 = 0.0
                return
            }
            val a = 10.0.pow(safeDb / 40.0)
            val w0 = 2.0 * PI * centerHz.coerceIn(150.0, sampleRate * 0.4) / sampleRate
            val c = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha / a
            b0 = (1.0 + alpha * a) / a0
            b1 = (-2.0 * c) / a0
            b2 = (1.0 - alpha * a) / a0
            a1 = (-2.0 * c) / a0
            a2 = (1.0 - alpha / a) / a0
        }

        fun process(
            ch: Int,
            x: Double,
        ): Double {
            if (abs(lastDb) < 0.05) return x
            val y = b0 * x + z1[ch]
            z1[ch] = b1 * x - a1 * y + z2[ch]
            z2[ch] = b2 * x - a2 * y
            return y
        }
    }

    /** 4-й порядок Linkwitz-Riley (два каскада Butterworth) — фазово-согласованный кроссовер баса 190 Гц. */
    private class LinkwitzRileyBassSplit(
        sampleRate: Int,
        hz: Double,
    ) {
        private val lp1 = Biquad2(sampleRate).apply { set(lowPass = true, hz = hz, q = BUTTERWORTH_Q) }
        private val lp2 = Biquad2(sampleRate).apply { set(lowPass = true, hz = hz, q = BUTTERWORTH_Q) }
        private val hp1 = Biquad2(sampleRate).apply { set(lowPass = false, hz = hz, q = BUTTERWORTH_Q) }
        private val hp2 = Biquad2(sampleRate).apply { set(lowPass = false, hz = hz, q = BUTTERWORTH_Q) }
        private val bypassStep = 1.0 / (sampleRate * 0.01)
        private var wet = 0.0

        fun process(
            ch: Int,
            x: Double,
            bass: Double,
            rest: Double,
        ): Double {
            val low = lp2.process(ch, lp1.process(ch, x))
            val high = hp2.process(ch, hp1.process(ch, x))
            val neutral = abs(bass - rest) < 1e-5
            if (neutral && wet == 0.0) return x * rest
            if (!neutral && wet == 1.0) return low * bass + high * rest
            if (ch == 0) wet = (wet + if (neutral) -bypassStep else bypassStep).coerceIn(0.0, 1.0)
            val dry = x * rest
            val filtered = low * bass + high * rest
            return dry + (filtered - dry) * wet
        }
    }

    /** Резонансный DJ Sweep Filter: `< 0.5` Low-Pass, `0.5` bypass, `> 0.5` High-Pass. */
    private class DjSweepFilter(
        sampleRate: Int,
    ) {
        private val lowPass = Biquad2(sampleRate).apply { set(true, 16_000.0, BUTTERWORTH_Q) }
        private val highPass = Biquad2(sampleRate).apply { set(false, 20.0, BUTTERWORTH_Q) }
        private var lowHz = 16_000
        private var highHz = 20
        private var wet = 0.0

        fun setControl(control: Double) {
            val u = control.coerceIn(0.0, 1.0)
            if (abs(u - 0.5) < 1e-4) {
                wet = 0.0
                return
            }
            val depth = if (u < 0.5) (0.5 - u) * 2.0 else (u - 0.5) * 2.0
            val q = BUTTERWORTH_Q + 0.94 * sin(depth.coerceIn(0.0, 1.0) * PI)
            if (u < 0.5) {
                val hz = (240.0 * (16_000.0 / 240.0).pow(2.0 * u)).roundToInt()
                if (hz != lowHz) {
                    lowHz = hz
                    lowPass.set(true, hz.toDouble(), q)
                }
                wet = -((0.5 - u) / 0.015).coerceIn(0.0, 1.0)
            } else {
                val hz = (20.0 * (2_800.0 / 20.0).pow(2.0 * (u - 0.5))).roundToInt()
                if (hz != highHz) {
                    highHz = hz
                    highPass.set(false, hz.toDouble(), q)
                }
                wet = ((u - 0.5) / 0.015).coerceIn(0.0, 1.0)
            }
        }

        fun process(
            ch: Int,
            x: Double,
        ): Double {
            val lo = lowPass.process(ch, x)
            val hi = highPass.process(ch, x)
            return when {
                wet == 0.0 -> x
                wet < 0.0 -> x + (x - lo) * wet
                else -> x + (hi - x) * wet
            }
        }
    }

    /** Тёплый клубный Schroeder стерео-реверб для мягкого растворения уходящего трека. */
    private class ClubReverbWash(
        sampleRate: Int,
    ) {
        private val scale = sampleRate / 44_100.0
        private val combs = Array(2) { ch -> COMBS.map { Comb(((it + ch * 23) * scale).roundToInt()) } }
        private val allPasses = Array(2) { ch -> ALLPASSES.map { AllPass(((it + ch * 23) * scale).roundToInt()) } }

        fun process(
            ch: Int,
            x: Float,
        ): Double {
            val input = x * 0.28f
            var sum = 0f
            for (c in combs[ch]) sum += c.process(input)
            for (a in allPasses[ch]) sum = a.process(sum)
            return sum.toDouble()
        }

        private class Comb(
            size: Int,
        ) {
            private val buf = FloatArray(size.coerceAtLeast(1))
            private var idx = 0
            private var damped = 0f

            fun process(x: Float): Float {
                val out = buf[idx]
                damped = out * 0.78f + damped * 0.22f
                buf[idx] = x + damped * 0.82f
                idx = (idx + 1) % buf.size
                return out
            }
        }

        private class AllPass(
            size: Int,
        ) {
            private val buf = FloatArray(size.coerceAtLeast(1))
            private var idx = 0

            fun process(x: Float): Float {
                val held = buf[idx]
                buf[idx] = x + held * 0.5f
                idx = (idx + 1) % buf.size
                return held - x
            }
        }

        companion object {
            private val COMBS = intArrayOf(1116, 1188, 1277, 1356)
            private val ALLPASSES = intArrayOf(556, 441)
        }
    }

    private class PeakLimiter(
        sampleRate: Int,
    ) {
        private val release = (1.0 - exp(-1.0 / (0.2 * sampleRate))).toFloat()
        private var gain = 1f

        fun next(peak: Float): Float {
            val target = if (peak > LIMITER_CEILING) LIMITER_CEILING / peak else 1f
            gain = if (target < gain) target else gain + (target - gain) * release
            return gain
        }
    }
}
