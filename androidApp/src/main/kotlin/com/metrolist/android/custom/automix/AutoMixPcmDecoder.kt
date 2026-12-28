package com.metrolist.android.custom.automix

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import java.io.File
import java.nio.ByteOrder

data class DecodedPcmWindow(
    val pcm: FloatArray,
    val sampleRate: Int,
    val startMs: Long,
)

/**
 * Декодирует короткое окно (до 42 с) локального файла или HTTPS-потока в лёгкий моно-PCM (~22 кГц)
 * через системный Android `MediaExtractor` + `MediaCodec` (0 внешних библиотек).
 * Работает только на фоновом потоке с жёсткими лимитами памяти и времени.
 */
object AutoMixPcmDecoder {
    private const val TAG = "AutoMixDecoder"
    private const val TARGET_RATE_THRESHOLD_HZ = 36_000
    private const val DEQUEUE_TIMEOUT_US = 15_000L
    private const val MAX_WINDOW_MS = 42_000L
    private const val MAX_WALL_TIME_MS = 12_000L

    data class SourceSpec(
        val urlOrPath: String,
        val headers: Map<String, String> = emptyMap(),
    )

    fun decodeIntroAndOutro(
        source: SourceSpec,
        knownDurationMs: Long = 0L,
        windowMs: Long = 40_000L,
        isCancelled: () -> Boolean = { false },
    ): Triple<Long, DecodedPcmWindow?, DecodedPcmWindow?>? {
        val safeWindow = windowMs.coerceIn(10_000L, MAX_WINDOW_MS)
        val extractor = MediaExtractor()
        return try {
            if (!configureDataSource(extractor, source)) return null
            val trackIndex = selectAudioTrack(extractor)
            if (trackIndex < 0) return null
            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            val durationUs =
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    format.getLong(MediaFormat.KEY_DURATION)
                } else {
                    0L
                }
            val durationMs =
                (durationUs / 1_000L).takeIf { it > 0L }
                    ?: knownDurationMs.takeIf { it > 0L }
                    ?: return null
            if (durationMs < AutoMixTransitionPlanner.MIN_TRACK_MS) return null
            if (isCancelled()) return null

            val intro = decodeWindow(extractor, format, startMs = 0L, windowMs = minOf(safeWindow, durationMs / 2L), isCancelled = isCancelled)
            if (isCancelled()) return null

            val outroStart = (durationMs - safeWindow).coerceAtLeast(durationMs / 2L)
            val outroLen = (durationMs - outroStart).coerceAtLeast(5_000L)
            val outro = decodeWindow(extractor, format, startMs = outroStart, windowMs = outroLen, isCancelled = isCancelled)

            Triple(durationMs, intro, outro)
        } catch (e: Exception) {
            Log.w(TAG, "Decode failed: ${e.message}")
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun configureDataSource(
        extractor: MediaExtractor,
        source: SourceSpec,
    ): Boolean {
        val raw = source.urlOrPath.trim()
        if (raw.isBlank()) return false
        return runCatching {
            when {
                raw.startsWith("file://", ignoreCase = true) -> {
                    val path = Uri.parse(raw).path ?: return@runCatching false
                    val file = File(path)
                    if (!file.isFile || file.length() <= 16_384L) return@runCatching false
                    extractor.setDataSource(file.absolutePath)
                    true
                }
                raw.startsWith("/") -> {
                    val file = File(raw)
                    if (!file.isFile || file.length() <= 16_384L) return@runCatching false
                    extractor.setDataSource(file.absolutePath)
                    true
                }
                raw.startsWith("https://", ignoreCase = true) -> {
                    extractor.setDataSource(raw, source.headers)
                    true
                }
                else -> false
            }
        }.getOrDefault(false)
    }

    private fun selectAudioTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("audio/")) return i
        }
        return -1
    }

    private fun decodeWindow(
        extractor: MediaExtractor,
        format: MediaFormat,
        startMs: Long,
        windowMs: Long,
        isCancelled: () -> Boolean,
    ): DecodedPcmWindow? {
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
        val srcSampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 192_000)
        val srcChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
        val decimate = if (srcSampleRate >= TARGET_RATE_THRESHOLD_HZ) 2 else 1
        val outSampleRate = srcSampleRate / decimate
        val maxOutSamples = ((outSampleRate * (windowMs + 1_500L)) / 1_000L).toInt().coerceIn(outSampleRate * 4, outSampleRate * 45)

        val pcmOut = FloatArray(maxOutSamples)
        var outCount = 0
        var actualStartMs = startMs
        var gotFirstFrame = false

        var codec: MediaCodec? = null
        return try {
            extractor.seekTo(startMs * 1_000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val endUs = (startMs + windowMs) * 1_000L
            val deadlineMs = System.currentTimeMillis() + MAX_WALL_TIME_MS
            var currentChannels = srcChannels
            var decimateCounter = 0

            while (!outputDone && outCount < maxOutSamples) {
                if (isCancelled() || System.currentTimeMillis() > deadlineMs) return null

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            val sampleTimeUs = extractor.sampleTime
                            if (sampleSize < 0 || sampleTimeUs > endUs + 500_000L) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, sampleTimeUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFmt = codec.outputFormat
                        if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            currentChannels = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            val ptsMs = (bufferInfo.presentationTimeUs / 1_000L).coerceAtLeast(0L)
                            if (ptsMs + 100L >= startMs) {
                                if (!gotFirstFrame) {
                                    actualStartMs = ptsMs
                                    gotFirstFrame = true
                                }
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                val shorts = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                val totalShorts = shorts.remaining()
                                val frames = totalShorts / currentChannels
                                for (f in 0 until frames) {
                                    var sum = 0f
                                    for (c in 0 until currentChannels) {
                                        sum += shorts.get(f * currentChannels + c) / 32768f
                                    }
                                    if (decimate == 1 || (decimateCounter++ % decimate == 0)) {
                                        if (outCount < maxOutSamples) {
                                            pcmOut[outCount++] = sum / currentChannels
                                        }
                                    }
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 ||
                            bufferInfo.presentationTimeUs >= endUs
                        ) {
                            outputDone = true
                        }
                    }
                }
            }

            if (outCount < outSampleRate * 4) return null
            DecodedPcmWindow(
                pcm = if (outCount == pcmOut.size) pcmOut else pcmOut.copyOf(outCount),
                sampleRate = outSampleRate,
                startMs = actualStartMs,
            )
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }
}
