package com.metrolist.android.custom.automix

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToLong

/**
 * Сэмпл-точный однопоточный PCM-сплайсер в цепочке живого `ExoPlayer` (ставится ДО `EdgeSilenceTrim` и `SmartLoudness`):
 * - В покое 100% pass-through (0 модификаций сэмплов).
 * - Когда для текущего трека вооружён `RenderedAutoMixTransition`, отсчитывает точный номер кадра `frame` от `StreamMetadata.positionOffsetUs`
 *   и при достижении `[startFrame, endFrame)` бесшовно подменяет PCM уходящего трека заранее отрендеренным DJ-миксом
 *   прямо в одном `AudioTrack` — 0.00 мс дрейфа между деками и никаких «копыт»!
 * - На последних 12 мс после `endFrame` мягко держит тишину/хвост, пока контроллер передаёт управление `nextPlayer` на `nextStartMs`.
 */
@OptIn(UnstableApi::class)
internal class AutoMixSpliceAudioProcessor : BaseAudioProcessor() {
    @Volatile
    private var armedTransition: RenderedAutoMixTransition? = null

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
        get() = armedTransition != null

    val armed: RenderedAutoMixTransition?
        get() = armedTransition

    /** Возвращает прогресс бленда (0..1) по точному счётчику аудиокадров. */
    fun liveBlendProgress(): Float {
        val tr = armedTransition ?: return 0f
        val span = (tr.fadeEndFrame - tr.startFrame).coerceAtLeast(1L)
        return ((currentFrame - tr.startFrame).toFloat() / span.toFloat()).coerceIn(0f, 1f)
    }

    /** Вооружает готовый сэмпл-точный стык, если частота совпадает и воспроизведение ещё не прошло `startFrame`. */
    fun arm(transition: RenderedAutoMixTransition): Boolean {
        if (configuredChannels != 2 || configuredRate != transition.sampleRate) return false
        if (currentFrame >= transition.startFrame) return false
        spliceStarted = false
        spliceFinished = false
        armedTransition = transition
        return true
    }

    fun disarm() {
        armedTransition = null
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
        return inputAudioFormat
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        val rate = inputAudioFormat.sampleRate
        currentFrame =
            if (rate > 0 && streamMetadata.positionOffsetUs != C.TIME_UNSET && streamMetadata.positionOffsetUs >= 0L) {
                (streamMetadata.positionOffsetUs * rate / 1_000_000.0).roundToLong()
            } else {
                0L
            }
        val tr = armedTransition
        if (tr != null && currentFrame >= tr.endFrame) {
            // Перемотали за пределы стыка — снимаем вооружение
            disarm()
        } else {
            spliceStarted = false
            spliceFinished = false
        }
    }

    override fun onReset() {
        disarm()
        currentFrame = 0L
        configuredRate = 0
        configuredChannels = 0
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

        val tr = armedTransition
        if (tr == null ||
            configuredChannels != 2 ||
            configuredRate != tr.sampleRate ||
            blockStart + frameCount <= tr.startFrame
        ) {
            passThrough(inputBuffer)
            return
        }

        val pcm = ByteArray(remaining)
        inputBuffer.get(pcm)
        applySpliceInPlace(tr, blockStart, pcm, frameCount)

        val out = replaceOutputBuffer(remaining)
        out.put(pcm)
        out.flip()
    }

    /** Публичный для прямого юнит-тестирования без Media3. */
    internal fun applySpliceInPlace(
        tr: RenderedAutoMixTransition,
        blockStartFrame: Long,
        pcmBytes: ByteArray,
        frameCount: Int,
    ) {
        val blockEndFrame = blockStartFrame + frameCount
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
            // После endFrame (пока контроллер переводит фокус на nextPlayer) не возвращаем старый уходящий трек!
            val afterStart = maxOf(blockStartFrame, tr.endFrame)
            val silenceOffset = ((afterStart - blockStartFrame) * 4L).toInt().coerceIn(0, pcmBytes.size)
            if (silenceOffset < pcmBytes.size) {
                pcmBytes.fill(0, silenceOffset, pcmBytes.size)
            }
        }
    }

    private fun passThrough(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return
        val out = replaceOutputBuffer(remaining)
        out.put(inputBuffer)
        out.flip()
    }
}
