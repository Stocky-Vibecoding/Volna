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
}
