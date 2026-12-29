package com.metrolist.android.custom.automix

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Сэмпл-точный однопоточный PCM-сплайсер в цепочке живого `ExoPlayer` (ставится ДО `EdgeSilenceTrim` и `SmartLoudness`):
 * - В покое 100% pass-through (0 модификаций сэмплов).
 * - Когда для текущего трека вооружён `RenderedAutoMixTransition`, отсчитывает точный номер кадра `currentFrame`
 *   от `StreamMetadata.positionOffsetUs` и при достижении `[startFrame, endFrame)` бесшовно подменяет PCM
 *   уходящего трека заранее отрендеренным DJ-миксом прямо в одном `AudioTrack` (0.00 мс дрейфа!).
 * - После `endFrame` отбрасывает остаток уходящего трека (0 байт на выход), чтобы декодер `ExoPlayer` за ~20 мс
 *   дошёл до EOF и бесшовно переключился на следующий элемент плейлиста (`defaultPositionUs = nextStartMs`).
 * - При входе следующего трека (`periodUid != outgoingPeriodUid`) подрезает возможный keyframe-preroll
 *   до `nextStartMs` и делает 10-мс сэмпл-точный кроссфейд из `resumePcm` в живой PCM (0 щелчков).
 * - Встроенный `resampler` (`SonicAudioProcessor`) держит единую частоту `AudioTrack` при переходе 44.1 ↔ 48 кГц.
 */
@OptIn(UnstableApi::class)
internal class AutoMixSpliceAudioProcessor : BaseAudioProcessor() {
    private class ArmedSplice(
        val transition: RenderedAutoMixTransition,
        val outgoingPeriodUid: Any?,
    ) {
        @Volatile
        var writtenUntil: Long = 0L
    }

    private class SpliceJoin(
        private val transition: RenderedAutoMixTransition,
        private val incomingRate: Int,
    ) {
        val expectedFrame: Long = (transition.nextStartMs * incomingRate / 1_000.0).roundToLong()
        private val fadeFrames: Int = (incomingRate / 100).coerceIn(64, 1024) // 10 мс
        private var faded: Int = 0
        val isDone: Boolean get() = faded >= fadeFrames

        fun process(
            blockStartFrame: Long,
            input: ByteBuffer,
            outputFactory: (Int) -> ByteBuffer,
        ) {
            val remainingBytes = input.remaining()
            val totalFrames = remainingBytes / 4
            if (totalFrames <= 0) {
                input.position(input.limit())
                return
            }
            val blockEndFrame = blockStartFrame + totalFrames
            if (blockEndFrame <= expectedFrame) {
                // Весь пакет — это keyframe-preroll раньше nextStartMs, отбрасываем целиком
                input.position(input.limit())
                return
            }

            val skipFrames = (expectedFrame - blockStartFrame).coerceIn(0L, totalFrames.toLong()).toInt()
            if (skipFrames > 0) {
                input.position(input.position() + skipFrames * 4)
            }
            val keepFrames = totalFrames - skipFrames
            if (keepFrames <= 0) return

            val out = outputFactory(keepFrames * 4).order(ByteOrder.LITTLE_ENDIAN)
            input.order(ByteOrder.LITTLE_ENDIAN)

            val blendCount = minOf(keepFrames, fadeFrames - faded)
            val resumeCenterFrame = transition.resumePcm.size / 4 // середина resumePcm = точный endInFrame
            val rateRatio = transition.sampleRate.toDouble() / incomingRate.toDouble()

            for (i in 0 until blendCount) {
                val weight = (faded + i + 1).toFloat() / fadeFrames.toFloat()
                val resumeFrame = (resumeCenterFrame + ((faded + i) * rateRatio).roundToInt()).coerceIn(0, (transition.resumePcm.size / 2) - 1)
                for (ch in 0..1) {
                    val decoded = input.short.toInt()
                    val fromRender = (transition.resumePcm[resumeFrame * 2 + ch] * 32767f).roundToInt().coerceIn(-32768, 32767)
                    val blended = (fromRender + (decoded - fromRender) * weight).roundToInt().coerceIn(-32768, 32767)
                    out.putShort(blended.toShort())
                }
            }
            faded += blendCount

            if (input.hasRemaining()) {
                out.put(input)
            }
            out.flip()
        }
    }

    /** Держит постоянную частоту `AudioTrack` при склейке 44.1 кГц ↔ 48 кГц без перезапуска синка. */
    val resampler = SonicAudioProcessor()

    @Volatile
    private var lockedOutputRate: Int = SonicAudioProcessor.SAMPLE_RATE_NO_CHANGE

    @Volatile
    private var armedSplice: ArmedSplice? = null

    @Volatile
    private var activeJoin: SpliceJoin? = null

    @Volatile
    private var currentPeriodUid: Any? = null

    @Volatile
    private var configuredRate: Int = 0

    @Volatile
    private var configuredChannels: Int = 0

    @Volatile
    var currentFrame: Long = 0L
        private set

    @Volatile
    var spliceStarted: Boolean = false
        private set

    @Volatile
    var spliceFinished: Boolean = false
        private set

    val activeSampleRate: Int
        get() = configuredRate.takeIf { it > 0 && configuredChannels == 2 } ?: 0

    val isArmedOrSplicing: Boolean
        get() = armedSplice != null || activeJoin != null

    val armed: RenderedAutoMixTransition?
        get() = armedSplice?.transition

    fun canArm(transition: RenderedAutoMixTransition): Boolean =
        configuredChannels == 2 &&
            configuredRate == transition.sampleRate &&
            currentFrame < transition.startFrame - (transition.sampleRate / 4)

    /** Вооружает готовый сэмпл-точный стык на текущем элементе плейлиста (`outgoingPeriodUid`). */
    fun arm(
        transition: RenderedAutoMixTransition,
        outgoingPeriodUid: Any? = currentPeriodUid,
    ): Boolean {
        if (!canArm(transition)) return false
        spliceStarted = false
        spliceFinished = false
        activeJoin = null
        armedSplice = ArmedSplice(transition, outgoingPeriodUid ?: currentPeriodUid)
        return true
    }

    fun disarm() {
        armedSplice = null
        activeJoin = null
        spliceStarted = false
        spliceFinished = false
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT || inputAudioFormat.channelCount !in 1..2) {
            configuredRate = 0
            configuredChannels = 0
            return AudioProcessor.AudioFormat.NOT_SET
        }
        configuredRate = inputAudioFormat.sampleRate
        configuredChannels = inputAudioFormat.channelCount
        if (!AutoMixController.isEnabled) {
            lockedOutputRate = SonicAudioProcessor.SAMPLE_RATE_NO_CHANGE
        } else if (lockedOutputRate == SonicAudioProcessor.SAMPLE_RATE_NO_CHANGE) {
            lockedOutputRate = inputAudioFormat.sampleRate
        }
        resampler.setOutputSampleRateHz(lockedOutputRate)
        return inputAudioFormat
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        val rate = inputAudioFormat.sampleRate
        val newUid = streamMetadata.periodUid
        currentPeriodUid = newUid
        currentFrame =
            if (rate > 0 && streamMetadata.positionOffsetUs != C.TIME_UNSET && streamMetadata.positionOffsetUs >= 0L) {
                (streamMetadata.positionOffsetUs * rate / 1_000_000.0).roundToLong()
            } else {
                0L
            }

        val active = armedSplice
        if (active != null) {
            val isSamePeriod =
                active.outgoingPeriodUid == null ||
                    newUid == null ||
                    newUid == active.outgoingPeriodUid
            when {
                !isSamePeriod && active.writtenUntil > 0L && inputAudioFormat.channelCount == 2 -> {
                    // Входящий трек сменил период ровно после сплайса — запускаем 10-мс сэмпл-точную стыковку!
                    activeJoin = SpliceJoin(active.transition, rate)
                    armedSplice = null
                    spliceStarted = false
                    spliceFinished = false
                }

                !isSamePeriod -> {
                    // Перешли на другой трек без сплайса (ручной skip) — снимаем вооружение
                    disarm()
                }

                currentFrame >= active.transition.startFrame -> {
                    // Перемотали внутрь/за точку старта сплайса — снимаем вооружение
                    disarm()
                }

                else -> {
                    // Перемотка ДО точки старта сплайса — оставляем стык вооружённым!
                    active.writtenUntil = 0L
                    spliceStarted = false
                    spliceFinished = false
                }
            }
        } else {
            activeJoin = null
        }
    }

    override fun onReset() {
        disarm()
        currentFrame = 0L
        currentPeriodUid = null
        configuredRate = 0
        configuredChannels = 0
        lockedOutputRate = SonicAudioProcessor.SAMPLE_RATE_NO_CHANGE
        resampler.setOutputSampleRateHz(SonicAudioProcessor.SAMPLE_RATE_NO_CHANGE)
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val bytesPerFrame = inputAudioFormat.bytesPerFrame
        if (bytesPerFrame <= 0) {
            passThrough(inputBuffer)
            return
        }

        val frameCount = remaining / bytesPerFrame
        val blockStart = currentFrame
        currentFrame += frameCount

        val join = activeJoin
        if (join != null && configuredChannels == 2) {
            join.process(blockStart, inputBuffer, ::replaceOutputBuffer)
            if (join.isDone) activeJoin = null
            return
        }

        val active = armedSplice
        val tr = active?.transition
        val isOutgoingPeriod =
            active != null && (active.outgoingPeriodUid == null || currentPeriodUid == null || currentPeriodUid == active.outgoingPeriodUid)
        if (tr == null ||
            !isOutgoingPeriod ||
            configuredChannels != 2 ||
            configuredRate != tr.sampleRate ||
            blockStart + frameCount <= tr.startFrame
        ) {
            passThrough(inputBuffer)
            return
        }

        if (blockStart >= tr.endFrame) {
            // Стык завершён: отбрасываем остаток уходящего трека (0 байт на выход),
            // чтобы декодер ExoPlayer за ~20 мс дошёл до EOF и бесшовно перешёл на nextPlaylistIndex!
            spliceFinished = true
            inputBuffer.position(inputBuffer.limit())
            return
        }

        val pcm = ByteArray(remaining)
        inputBuffer.get(pcm)
        val outFrames = applySpliceInPlace(tr, blockStart, pcm, frameCount)
        if (outFrames > 0) {
            active.writtenUntil = blockStart + outFrames
            val outBytes = outFrames * 4
            val out = replaceOutputBuffer(outBytes)
            out.put(pcm, 0, outBytes)
            out.flip()
        }
    }

    /**
     * Заменяет участок `[startFrame, endFrame)` в `pcmBytes` и возвращает число валидных кадров на выход
     * (кадры после `endFrame` отсекаются — никакой тишины на стыке!). Публичный для прямого юнит-тестирования.
     */
    internal fun applySpliceInPlace(
        tr: RenderedAutoMixTransition,
        blockStartFrame: Long,
        pcmBytes: ByteArray,
        frameCount: Int,
    ): Int {
        val blockEndFrame = blockStartFrame + frameCount
        val validOutFrames = (tr.endFrame - blockStartFrame).coerceIn(0L, frameCount.toLong()).toInt()
        val mixStart = maxOf(blockStartFrame, tr.startFrame)
        val mixEnd = minOf(blockEndFrame, tr.endFrame)

        if (mixStart < mixEnd) {
            spliceStarted = true
            val dstByteOffset = ((mixStart - blockStartFrame) * 4L).toInt()
            val srcByteOffset = ((mixStart - tr.startFrame) * 4L).toInt()
            val copyBytes = ((mixEnd - mixStart) * 4L).toInt()
            if (srcByteOffset >= 0 && srcByteOffset + copyBytes <= tr.pcm.size && dstByteOffset + copyBytes <= pcmBytes.size) {
                System.arraycopy(tr.pcm, srcByteOffset, pcmBytes, dstByteOffset, copyBytes)
            }
        }

        if (blockEndFrame >= tr.endFrame) {
            spliceFinished = true
        }
        return validOutFrames
    }

    private fun passThrough(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val out = replaceOutputBuffer(remaining)
        out.put(inputBuffer)
        out.flip()
    }
}
