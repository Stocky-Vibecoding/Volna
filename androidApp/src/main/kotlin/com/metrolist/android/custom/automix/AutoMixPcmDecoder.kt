package com.metrolist.android.custom.automix

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.ByteOrder

data class DecodedPcmWindow(
    val pcm: FloatArray,
    val sampleRate: Int,
    val startMs: Long,
)

/**
 * Декодированное стерео-окно (interleaved S16 stereo: L, R, L, R...) на точной частоте [sampleRate]
 * с привязкой первого сэмпла к кадру [startFrame] исходного трека.
 */
@Suppress("ArrayInDataClass")
data class DecodedStereoWindow(
    val pcm: ShortArray,
    val sampleRate: Int,
    val startFrame: Long,
    val durationMs: Long,
) {
    val frameCount: Int get() = pcm.size / 2
    val endFrame: Long get() = startFrame + frameCount

    /** Читает [count] стерео-кадров (`FloatArray(count * 2)`) начиная с глобального кадра [frame], вне границ — 0f. */
    fun read(
        frame: Long,
        count: Int,
    ): FloatArray {
        val output = FloatArray(count * 2)
        val totalShorts = pcm.size
        val fromShort = ((frame - startFrame) * 2L).coerceIn(-output.size.toLong(), totalShorts.toLong()).toInt()
        val startOut = maxOf(0, -fromShort)
        val endOut = minOf(output.size, totalShorts - fromShort)
        for (i in startOut until endOut) {
            output[i] = pcm[fromShort + i] / 32768f
        }
        return output
    }
}

/**
 * Декодирует короткие окна intro и outro (по ~24 с) локального файла, HTTP/HTTPS-потока
 * или HLS `.m3u8` (VK Music / SoundCloud) в лёгкий моно-PCM (~22 кГц) через системный Android
 * `MediaExtractor` + `MediaCodec` (0 внешних библиотек).
 */
object AutoMixPcmDecoder {
    private const val TAG = "AutoMixDecoder"
    private const val TARGET_RATE_THRESHOLD_HZ = 36_000
    private const val DEQUEUE_TIMEOUT_US = 15_000L
    private const val MAX_WINDOW_MS = 32_000L
    private const val MAX_WALL_TIME_MS = 10_000L
    private const val HLS_CONNECT_TIMEOUT_MS = 6_000
    private const val HLS_READ_TIMEOUT_MS = 8_000
    private const val HLS_MAX_SEGMENT_BYTES = 4 * 1024 * 1024

    data class SourceSpec(
        val urlOrPath: String,
        val headers: Map<String, String> = emptyMap(),
        val mimeType: String? = null,
    ) {
        val isHls: Boolean
            get() =
                urlOrPath.substringBefore('?').endsWith(".m3u8", ignoreCase = true) ||
                    mimeType?.contains("mpegURL", ignoreCase = true) == true
    }

    fun decodeIntroAndOutro(
        source: SourceSpec,
        knownDurationMs: Long = 0L,
        windowMs: Long = 24_000L,
        tempDir: File? = null,
        isCancelled: () -> Boolean = { false },
    ): Triple<Long, DecodedPcmWindow?, DecodedPcmWindow?>? {
        val safeWindow = windowMs.coerceIn(10_000L, MAX_WINDOW_MS)
        if (source.isHls) {
            return decodeHlsIntroAndOutro(source, knownDurationMs, safeWindow, tempDir, isCancelled)
        }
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

    /**
     * Поддержка HLS `.m3u8` (VK Music / SoundCloud):
     * скачивает только первые ~24с сегментов (intro) и последние ~24с сегментов (outro),
     * склеивает их во временный файл, декодирует через `MediaExtractor` и сразу удаляет temp-файлы.
     */
    private fun decodeHlsIntroAndOutro(
        source: SourceSpec,
        knownDurationMs: Long,
        windowMs: Long,
        tempDir: File?,
        isCancelled: () -> Boolean,
    ): Triple<Long, DecodedPcmWindow?, DecodedPcmWindow?>? {
        val workDir = (tempDir ?: File(System.getProperty("java.io.tmpdir") ?: ".")).apply { mkdirs() }
        val manifest = fetchText(source.urlOrPath, source.headers) ?: return null
        if (isCancelled()) return null

        // Если это master-плейлист — переходим к первому variant-плейлисту
        var mediaUrl = source.urlOrPath
        var mediaText = manifest
        if (manifest.contains("#EXT-X-STREAM-INF")) {
            val variantRel =
                manifest
                    .lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    ?: return null
            mediaUrl = resolveRelativeUrl(source.urlOrPath, variantRel) ?: return null
            mediaText = fetchText(mediaUrl, source.headers) ?: return null
        }

        // Зашифрованные AES-128 HLS-потоки без ключа пропускаем чисто (чтобы не тратить время)
        if (mediaText.contains("#EXT-X-KEY:METHOD=AES-128", ignoreCase = true)) {
            Log.d(TAG, "Skipping encrypted HLS playlist for automix analysis")
            return null
        }

        data class HlsSeg(
            val url: String,
            val durationMs: Long,
            val startMs: Long,
        )

        val segments = ArrayList<HlsSeg>()
        var pendingDurMs = 0L
        var runningMs = 0L
        var initMapUrl: String? = null
        for (rawLine in mediaText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-MAP:")) {
                val uriMatch = Regex("""URI="([^"]+)"""").find(line)
                if (uriMatch != null) {
                    initMapUrl = resolveRelativeUrl(mediaUrl, uriMatch.groupValues[1])
                }
                continue
            }
            if (line.startsWith("#EXTINF:")) {
                val secStr = line.removePrefix("#EXTINF:").substringBefore(',').trim()
                pendingDurMs = ((secStr.toDoubleOrNull() ?: 4.0) * 1000.0).toLong().coerceIn(500L, 30_000L)
                continue
            }
            if (!line.startsWith("#")) {
                val segUrl = resolveRelativeUrl(mediaUrl, line) ?: continue
                val dur = if (pendingDurMs > 0L) pendingDurMs else 6_000L
                segments.add(HlsSeg(segUrl, dur, runningMs))
                runningMs += dur
                pendingDurMs = 0L
            }
        }
        if (segments.isEmpty()) return null
        val totalDurationMs = runningMs.takeIf { it > 0L } ?: knownDurationMs
        if (totalDurationMs < AutoMixTransitionPlanner.MIN_TRACK_MS) return null

        val introSegs = ArrayList<HlsSeg>()
        var acc = 0L
        for (seg in segments) {
            introSegs.add(seg)
            acc += seg.durationMs
            if (acc >= windowMs || introSegs.size >= 5) break
        }

        val outroSegs = ArrayList<HlsSeg>()
        acc = 0L
        for (seg in segments.asReversed()) {
            outroSegs.add(0, seg)
            acc += seg.durationMs
            if (acc >= windowMs || outroSegs.size >= 5) break
        }

        val initBytes = initMapUrl?.let { fetchBytes(it, source.headers) }
        val introWin =
            decodeHlsGroup(
                segments = introSegs.map { it.url },
                windowStartMs = introSegs.first().startMs,
                windowMs = windowMs,
                headers = source.headers,
                initBytes = initBytes,
                workDir = workDir,
                tag = "intro",
                isCancelled = isCancelled,
            )
        if (isCancelled()) return null
        val outroWin =
            decodeHlsGroup(
                segments = outroSegs.map { it.url },
                windowStartMs = outroSegs.first().startMs,
                windowMs = windowMs,
                headers = source.headers,
                initBytes = initBytes,
                workDir = workDir,
                tag = "outro",
                isCancelled = isCancelled,
            )
        if (introWin == null && outroWin == null) return null
        return Triple(totalDurationMs, introWin, outroWin)
    }

    private fun decodeHlsGroup(
        segments: List<String>,
        windowStartMs: Long,
        windowMs: Long,
        headers: Map<String, String>,
        initBytes: ByteArray?,
        workDir: File,
        tag: String,
        isCancelled: () -> Boolean,
    ): DecodedPcmWindow? {
        val ext =
            segments
                .firstOrNull()
                ?.substringBefore('?')
                ?.substringAfterLast('.', "")
                ?.lowercase()
                ?.takeIf { it in setOf("ts", "aac", "m4s", "mp4", "mp3") }
                ?: "ts"
        val tmpFile = File.createTempFile("amix_${tag}_", ".$ext", workDir)
        return try {
            tmpFile.outputStream().use { out ->
                if (initBytes != null) out.write(initBytes)
                for (segUrl in segments) {
                    if (isCancelled()) return null
                    val bytes = fetchBytes(segUrl, headers) ?: continue
                    out.write(bytes)
                }
            }
            if (tmpFile.length() < 4096L) return null
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(tmpFile.absolutePath)
                val idx = selectAudioTrack(extractor)
                if (idx < 0) return null
                extractor.selectTrack(idx)
                val fmt = extractor.getTrackFormat(idx)
                val decoded = decodeWindow(extractor, fmt, startMs = 0L, windowMs = windowMs, isCancelled = isCancelled)
                decoded?.copy(startMs = windowStartMs)
            } finally {
                runCatching { extractor.release() }
            }
        } catch (e: Exception) {
            Log.w(TAG, "HLS group decode failed ($tag): ${e.message}")
            null
        } finally {
            runCatching { tmpFile.delete() }
        }
    }

    private fun fetchText(
        url: String,
        headers: Map<String, String>,
    ): String? = fetchBytes(url, headers, maxBytes = 512 * 1024)?.toString(Charsets.UTF_8)

    private fun fetchBytes(
        url: String,
        headers: Map<String, String>,
        maxBytes: Int = HLS_MAX_SEGMENT_BYTES,
    ): ByteArray? =
        runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection)
            conn.connectTimeout = HLS_CONNECT_TIMEOUT_MS
            conn.readTimeout = HLS_READ_TIMEOUT_MS
            conn.instanceFollowRedirects = true
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                conn.inputStream.use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > maxBytes) return@runCatching null
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()

    private fun resolveRelativeUrl(
        baseUrl: String,
        relative: String,
    ): String? =
        runCatching {
            if (relative.startsWith("http://", ignoreCase = true) || relative.startsWith("https://", ignoreCase = true)) {
                relative
            } else {
                URI(baseUrl).resolve(relative).toString()
            }
        }.getOrNull()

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
                raw.startsWith("https://", ignoreCase = true) || raw.startsWith("http://", ignoreCase = true) -> {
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
        val maxOutSamples = ((outSampleRate * (windowMs + 1_500L)) / 1_000L).toInt().coerceIn(outSampleRate * 4, outSampleRate * 36)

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

    /**
     * Декодирует стерео-окно `[startMs, startMs + windowMs]` в interleaved S16 stereo PCM
     * на точной частоте [targetSampleRate] (44.1 / 48 кГц) для сэмпл-точного DJ-рендера.
     * Поддерживает локальные файлы, HTTP/HTTPS и HLS `.m3u8` (VK Music / SoundCloud).
     */
    fun decodeStereoWindow(
        source: SourceSpec,
        startMs: Long,
        windowMs: Long,
        targetSampleRate: Int,
        knownDurationMs: Long = 0L,
        tempDir: File? = null,
        isCancelled: () -> Boolean = { false },
    ): DecodedStereoWindow? {
        val safeRate = targetSampleRate.coerceIn(22_050, 96_000)
        val safeStartMs = startMs.coerceAtLeast(0L)
        val safeWindowMs = windowMs.coerceIn(2_000L, 36_000L)
        if (source.isHls) {
            return decodeHlsStereoWindow(source, safeStartMs, safeWindowMs, safeRate, knownDurationMs, tempDir, isCancelled)
        }
        val extractor = MediaExtractor()
        return try {
            if (!configureDataSource(extractor, source)) return null
            val trackIndex = selectAudioTrack(extractor)
            if (trackIndex < 0) return null
            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            val durationMs =
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    (format.getLong(MediaFormat.KEY_DURATION) / 1_000L).takeIf { it > 0L } ?: knownDurationMs
                } else {
                    knownDurationMs
                }
            decodeStereoFromExtractor(
                extractor = extractor,
                format = format,
                seekStartMs = safeStartMs,
                windowMs = safeWindowMs,
                targetSampleRate = safeRate,
                timelineOffsetMs = 0L,
                knownDurationMs = durationMs,
                isCancelled = isCancelled,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Stereo decode failed: ${e.message}")
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun decodeHlsStereoWindow(
        source: SourceSpec,
        startMs: Long,
        windowMs: Long,
        targetSampleRate: Int,
        knownDurationMs: Long,
        tempDir: File?,
        isCancelled: () -> Boolean,
    ): DecodedStereoWindow? {
        val workDir = (tempDir ?: File(System.getProperty("java.io.tmpdir") ?: ".")).apply { mkdirs() }
        val manifest = fetchText(source.urlOrPath, source.headers) ?: return null
        if (isCancelled()) return null

        var mediaUrl = source.urlOrPath
        var mediaText = manifest
        if (manifest.contains("#EXT-X-STREAM-INF")) {
            val variantRel =
                manifest
                    .lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    ?: return null
            mediaUrl = resolveRelativeUrl(source.urlOrPath, variantRel) ?: return null
            mediaText = fetchText(mediaUrl, source.headers) ?: return null
        }
        if (mediaText.contains("#EXT-X-KEY:METHOD=AES-128", ignoreCase = true)) return null

        data class HlsSeg(
            val url: String,
            val durationMs: Long,
            val startMs: Long,
        )

        val segments = ArrayList<HlsSeg>()
        var pendingDurMs = 0L
        var runningMs = 0L
        var initMapUrl: String? = null
        for (rawLine in mediaText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-MAP:")) {
                val uriMatch = Regex("""URI="([^"]+)"""").find(line)
                if (uriMatch != null) initMapUrl = resolveRelativeUrl(mediaUrl, uriMatch.groupValues[1])
                continue
            }
            if (line.startsWith("#EXTINF:")) {
                val secStr = line.removePrefix("#EXTINF:").substringBefore(',').trim()
                pendingDurMs = ((secStr.toDoubleOrNull() ?: 4.0) * 1000.0).toLong().coerceIn(500L, 30_000L)
                continue
            }
            if (!line.startsWith("#")) {
                val segUrl = resolveRelativeUrl(mediaUrl, line) ?: continue
                val dur = if (pendingDurMs > 0L) pendingDurMs else 6_000L
                segments.add(HlsSeg(segUrl, dur, runningMs))
                runningMs += dur
                pendingDurMs = 0L
            }
        }
        if (segments.isEmpty()) return null
        val totalDur = runningMs.takeIf { it > 0L } ?: knownDurationMs
        val wantEnd = startMs + windowMs + 1_000L
        val selected =
            segments.filter { seg ->
                val segEnd = seg.startMs + seg.durationMs
                segEnd >= (startMs - 500L) && seg.startMs <= wantEnd
            }
        if (selected.isEmpty()) return null

        val groupStartMs = selected.first().startMs
        val localSeekMs = (startMs - groupStartMs).coerceAtLeast(0L)
        val ext =
            selected
                .first()
                .url
                .substringBefore('?')
                .substringAfterLast('.', "")
                .lowercase()
                .takeIf { it in setOf("ts", "aac", "m4s", "mp4", "mp3") }
                ?: "ts"
        val tmpFile = File.createTempFile("amix_stereo_", ".$ext", workDir)
        return try {
            val initBytes = initMapUrl?.let { fetchBytes(it, source.headers) }
            tmpFile.outputStream().use { out ->
                if (initBytes != null) out.write(initBytes)
                for (seg in selected) {
                    if (isCancelled()) return null
                    val bytes = fetchBytes(seg.url, source.headers) ?: continue
                    out.write(bytes)
                }
            }
            if (tmpFile.length() < 4096L) return null
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(tmpFile.absolutePath)
                val idx = selectAudioTrack(extractor)
                if (idx < 0) return null
                extractor.selectTrack(idx)
                val fmt = extractor.getTrackFormat(idx)
                decodeStereoFromExtractor(
                    extractor = extractor,
                    format = fmt,
                    seekStartMs = localSeekMs,
                    windowMs = windowMs,
                    targetSampleRate = targetSampleRate,
                    timelineOffsetMs = groupStartMs,
                    knownDurationMs = totalDur,
                    isCancelled = isCancelled,
                )
            } finally {
                runCatching { extractor.release() }
            }
        } catch (e: Exception) {
            Log.w(TAG, "HLS stereo decode failed: ${e.message}")
            null
        } finally {
            runCatching { tmpFile.delete() }
        }
    }

    private fun decodeStereoFromExtractor(
        extractor: MediaExtractor,
        format: MediaFormat,
        seekStartMs: Long,
        windowMs: Long,
        targetSampleRate: Int,
        timelineOffsetMs: Long,
        knownDurationMs: Long,
        isCancelled: () -> Boolean,
    ): DecodedStereoWindow? {
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
        var srcSampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 192_000)
        var srcChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
        val maxSrcFrames = ((srcSampleRate.toLong() * (windowMs + 2_000L)) / 1_000L).toInt().coerceIn(srcSampleRate * 2, srcSampleRate * 40)
        val rawStereo = ShortArray(maxSrcFrames * 2)
        var srcFrameCount = 0
        var actualStartUs = -1L

        var codec: MediaCodec? = null
        return try {
            val seekUs = (seekStartMs - 150L).coerceAtLeast(0L) * 1_000L
            extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val targetStartUs = seekStartMs * 1_000L
            val targetEndUs = (seekStartMs + windowMs) * 1_000L
            val deadlineMs = System.currentTimeMillis() + MAX_WALL_TIME_MS

            while (!outputDone && srcFrameCount < maxSrcFrames) {
                if (isCancelled() || System.currentTimeMillis() > deadlineMs) return null

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            val sampleTimeUs = extractor.sampleTime
                            if (sampleSize < 0 || sampleTimeUs > targetEndUs + 600_000L) {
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
                            srcChannels = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 8)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            srcSampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8_000, 192_000)
                        }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            val ptsUs = bufferInfo.presentationTimeUs.coerceAtLeast(0L)
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val shorts = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val frames = shorts.remaining() / srcChannels
                            val packetEndUs = ptsUs + (frames.toLong() * 1_000_000L) / srcSampleRate
                            if (packetEndUs >= targetStartUs) {
                                val skipFrames =
                                    if (actualStartUs < 0L && ptsUs < targetStartUs) {
                                        (((targetStartUs - ptsUs) * srcSampleRate) / 1_000_000L).toInt().coerceIn(0, frames)
                                    } else {
                                        0
                                    }
                                if (actualStartUs < 0L && skipFrames < frames) {
                                    actualStartUs = ptsUs + (skipFrames.toLong() * 1_000_000L) / srcSampleRate
                                }
                                for (f in skipFrames until frames) {
                                    if (srcFrameCount >= maxSrcFrames) break
                                    val l = shorts.get(f * srcChannels)
                                    val r = if (srcChannels >= 2) shorts.get(f * srcChannels + 1) else l
                                    rawStereo[srcFrameCount * 2] = l
                                    rawStereo[srcFrameCount * 2 + 1] = r
                                    srcFrameCount++
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 ||
                            bufferInfo.presentationTimeUs >= targetEndUs
                        ) {
                            outputDone = true
                        }
                    }
                }
            }

            if (srcFrameCount < srcSampleRate) return null
            val effectiveStartUs = (actualStartUs.takeIf { it >= 0L } ?: targetStartUs) + timelineOffsetMs * 1_000L
            val outPcm = resampleStereoLinear(rawStereo, srcFrameCount, srcSampleRate, targetSampleRate)
            val startFrame = Math.round(effectiveStartUs * targetSampleRate / 1_000_000.0)
            DecodedStereoWindow(
                pcm = outPcm,
                sampleRate = targetSampleRate,
                startFrame = startFrame,
                durationMs = knownDurationMs,
            )
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    internal fun resampleStereoLinear(
        src: ShortArray,
        srcFrames: Int,
        srcRate: Int,
        dstRate: Int,
    ): ShortArray {
        if (srcFrames <= 0) return ShortArray(0)
        if (srcRate == dstRate) return src.copyOf(srcFrames * 2)
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val dstFrames = ((srcFrames - 1) / ratio).toInt().coerceAtLeast(1)
        val out = ShortArray(dstFrames * 2)
        for (i in 0 until dstFrames) {
            val pos = i * ratio
            val idx = pos.toInt().coerceIn(0, srcFrames - 1)
            val nextIdx = (idx + 1).coerceAtMost(srcFrames - 1)
            val frac = (pos - idx).toFloat()
            val l0 = src[idx * 2].toFloat()
            val r0 = src[idx * 2 + 1].toFloat()
            val l1 = src[nextIdx * 2].toFloat()
            val r1 = src[nextIdx * 2 + 1].toFloat()
            out[i * 2] = (l0 + (l1 - l0) * frac).toInt().coerceIn(-32768, 32767).toShort()
            out[i * 2 + 1] = (r0 + (r1 - r0) * frac).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }
}
