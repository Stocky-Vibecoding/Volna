package com.metrolist.android.custom.automix

import android.content.Context
import android.os.Process
import android.util.Log
import com.metrolist.android.custom.CustomMediaCacheManager
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

@Serializable
private data class StoredBeatGrid(
    val bpm: Float,
    val firstDownbeatMs: Double,
    val confidence: Float,
    val barConfidence: Float,
)

@Serializable
private data class StoredWindow(
    val startMs: Long,
    val endMs: Long,
    val audibleStartMs: Long,
    val audibleEndMs: Long,
    val energyAnchorMs: Long,
    val meanRmsDb: Float,
    val energyProfile: List<Float>,
    val grid: StoredBeatGrid? = null,
    val camelot: String? = null,
    val keyConfidence: Float = 0f,
    val vocalTailRatio: Float = 0f,
    val lowEndTailRatio: Float = 0.5f,
    val startsHot: Boolean = false,
    val isHardEnding: Boolean = false,
)

@Serializable
private data class StoredVocalSpan(
    val s: Long,
    val e: Long,
)

@Serializable
private data class StoredSignature(
    val schema: Int = 1,
    val trackKey: String,
    val durationMs: Long,
    val intro: StoredWindow? = null,
    val outro: StoredWindow? = null,
    val vocals: List<StoredVocalSpan>? = null,
    val analyzedAtMs: Long = 0L,
)

/**
 * Потокобезопасный кэш акустических сигнатур треков (RAM + диск в `cacheDir/automix_signatures`,
 * автоматически исключён из облачного бэкапа Android, FIFO-ротация до 300 треков).
 */
class AutoMixSignatureStore(
    private val cacheDir: File,
) {
    private val memory = ConcurrentHashMap<String, TrackAcousticSignature>()
    private val diskLock = Any()

    fun get(trackKey: String): TrackAcousticSignature? {
        if (trackKey.isBlank()) return null
        memory[trackKey]?.let { return it }
        val file = fileFor(trackKey)
        if (!file.isFile || file.length() <= 16L || file.length() > MAX_SIGNATURE_FILE_BYTES) return null
        val loaded =
            runCatching {
                deserialize(file.readText(Charsets.UTF_8))
            }.getOrNull() ?: return null
        if (memory.size > MAX_MEMORY_ENTRIES) memory.clear()
        memory[trackKey] = loaded
        return loaded
    }

    fun put(signature: TrackAcousticSignature) {
        if (signature.trackKey.isBlank()) return
        if (memory.size > MAX_MEMORY_ENTRIES) memory.clear()
        memory[signature.trackKey] = signature
        synchronized(diskLock) {
            runCatching {
                if (!cacheDir.exists()) cacheDir.mkdirs()
                val target = fileFor(signature.trackKey)
                val tmp = File(cacheDir, "${target.name}.tmp")
                tmp.writeText(serialize(signature), Charsets.UTF_8)
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                evictOverflowLocked()
            }
        }
    }

    fun clear() {
        memory.clear()
        synchronized(diskLock) {
            runCatching { cacheDir.listFiles()?.forEach { it.delete() } }
        }
    }

    private fun fileFor(trackKey: String): File {
        val hash =
            MessageDigest
                .getInstance("SHA-256")
                .digest(trackKey.toByteArray(Charsets.UTF_8))
                .take(12)
                .joinToString("") { "%02x".format(it) }
        return File(cacheDir, "sig_$hash.json")
    }

    private fun evictOverflowLocked() {
        val files =
            cacheDir
                .listFiles { f -> f.isFile && f.name.startsWith("sig_") && f.name.endsWith(".json") }
                ?: return
        if (files.size <= MAX_DISK_ENTRIES) return
        files
            .sortedBy { it.lastModified() }
            .take(files.size - MAX_DISK_ENTRIES)
            .forEach { runCatching { it.delete() } }
    }

    companion object {
        private const val MAX_MEMORY_ENTRIES = 160
        private const val MAX_DISK_ENTRIES = 300
        private const val MAX_SIGNATURE_FILE_BYTES = 256L * 1024L

        private val json =
            Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            }

        fun serialize(sig: TrackAcousticSignature): String =
            json.encodeToString(
                StoredSignature.serializer(),
                StoredSignature(
                    trackKey = sig.trackKey,
                    durationMs = sig.durationMs,
                    intro = sig.intro?.toStored(),
                    outro = sig.outro?.toStored(),
                    vocals = sig.vocals?.map { StoredVocalSpan(it.startMs, it.endMs) },
                    analyzedAtMs = sig.analyzedAtMs,
                ),
            )

        fun deserialize(raw: String): TrackAcousticSignature? =
            runCatching {
                val s = json.decodeFromString(StoredSignature.serializer(), raw)
                if (s.trackKey.isBlank() || s.durationMs <= 0L) return null
                TrackAcousticSignature(
                    trackKey = s.trackKey,
                    durationMs = s.durationMs,
                    intro = s.intro?.toDomain(),
                    outro = s.outro?.toDomain(),
                    vocals = s.vocals?.map { VocalSpan(it.s, it.e) },
                    analyzedAtMs = s.analyzedAtMs,
                )
            }.getOrNull()

        private fun WindowAcousticAnalysis.toStored() =
            StoredWindow(
                startMs = startMs,
                endMs = endMs,
                audibleStartMs = audibleStartMs,
                audibleEndMs = audibleEndMs,
                energyAnchorMs = energyAnchorMs,
                meanRmsDb = meanRmsDb,
                energyProfile = energyProfile.toList(),
                grid = grid?.let { StoredBeatGrid(it.bpm, it.firstDownbeatMs, it.confidence, it.barConfidence) },
                camelot = camelotKey?.label,
                keyConfidence = keyConfidence,
                vocalTailRatio = vocalTailRatio,
                lowEndTailRatio = lowEndTailRatio,
                startsHot = startsHot,
                isHardEnding = isHardEnding,
            )

        private fun StoredWindow.toDomain() =
            WindowAcousticAnalysis(
                startMs = startMs,
                endMs = endMs,
                audibleStartMs = audibleStartMs,
                audibleEndMs = audibleEndMs,
                energyAnchorMs = energyAnchorMs,
                meanRmsDb = meanRmsDb,
                energyProfile = energyProfile.toFloatArray(),
                grid = grid?.let { BeatGrid(it.bpm, it.firstDownbeatMs, it.confidence, it.barConfidence) },
                camelotKey = CamelotKey.parse(camelot),
                keyConfidence = keyConfidence,
                vocalTailRatio = vocalTailRatio,
                lowEndTailRatio = lowEndTailRatio,
                startsHot = startsHot,
                isHardEnding = isHardEnding,
            )
    }
}

/**
 * Фоновый однопоточный анализатор Volna AutoMix (приоритет `THREAD_PRIORITY_BACKGROUND`).
 * Анализирует по одному треку за раз, не мешая воспроизведению и UI; результат кэшируется на диск.
 */
object AutoMixAnalyzerService {
    private const val TAG = "AutoMixAnalyzer"
    private const val ANALYSIS_TIMEOUT_MS = 18_000L
    private const val RETRY_COOLDOWN_MS = 60_000L

    private val workerScope =
        CoroutineScope(
            SupervisorJob() +
                Executors.newFixedThreadPool(2) { runnable ->
                    Thread({
                        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                        runnable.run()
                    }, "VolnaAutoMixAnalyzer")
                }.asCoroutineDispatcher(),
        )

    @Volatile
    private var store: AutoMixSignatureStore? = null

    @Volatile
    private var tempWorkDir: File? = null

    val workDirectory: File?
        get() = tempWorkDir

    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val failedUntilMs = ConcurrentHashMap<String, Long>()

    fun init(context: Context) {
        AutoMixNeuralBeatEngine.init(context)
        if (store != null) return
        val baseCache = context.applicationContext.cacheDir
        // v2: сбрасываем старый эвристический кэш BPM после перехода на нейросеть beats.mbm
        store = AutoMixSignatureStore(File(baseCache, "automix_signatures_v2"))
        tempWorkDir = File(baseCache, "automix_tmp")
    }

    fun getSignature(trackKey: String): TrackAcousticSignature? = store?.get(trackKey)

    fun isSettled(trackKey: String): Boolean {
        if (store?.get(trackKey) != null) return true
        val until = failedUntilMs[trackKey] ?: return false
        return System.currentTimeMillis() < until
    }

    fun requestAnalysis(
        song: SongItem,
        resource: PlaybackResource?,
        lyricsLrcProvider: (suspend (SongItem) -> String?)? = null,
        onCompleted: ((TrackAcousticSignature?) -> Unit)? = null,
    ) {
        val activeStore = store ?: return
        val key = song.id.trim()
        if (key.isBlank()) return
        activeStore.get(key)?.let { cached ->
            onCompleted?.invoke(cached)
            return
        }
        val cooldownUntil = failedUntilMs[key] ?: 0L
        val localFileNow = CustomMediaCacheManager.findLocalAudioFile(key)?.first
        // Если локальный файл уже докачался в кэш, не ждём кулдаун — анализируем сразу
        if (System.currentTimeMillis() < cooldownUntil && localFileNow == null) return
        if (!inFlight.add(key)) return

        workerScope.launch {
            var result: TrackAcousticSignature? = null
            try {
                result =
                    withTimeoutOrNull(ANALYSIS_TIMEOUT_MS) {
                        val localFile = localFileNow ?: CustomMediaCacheManager.findLocalAudioFile(key)?.first
                        val sourceSpec =
                            when {
                                localFile != null && localFile.isFile ->
                                    AutoMixPcmDecoder.SourceSpec(urlOrPath = localFile.absolutePath)
                                resource != null && resource.url.isNotBlank() && !resource.isSabr ->
                                    AutoMixPcmDecoder.SourceSpec(
                                        urlOrPath = resource.url,
                                        headers = resource.headers,
                                        mimeType = resource.mimeType,
                                    )
                                else -> null
                            } ?: return@withTimeoutOrNull null

                        val knownDurMs =
                            resource?.durationSeconds?.takeIf { it > 0L }?.times(1000L)
                                ?: song.duration?.takeIf { it > 0L }?.times(1000L)
                                ?: 0L

                        val decoded =
                            AutoMixPcmDecoder.decodeIntroAndOutro(
                                source = sourceSpec,
                                knownDurationMs = knownDurMs,
                                windowMs = 24_000L,
                                tempDir = tempWorkDir,
                            ) ?: return@withTimeoutOrNull null

                        val (durationMs, introPcm, outroPcm) = decoded
                        val introAnalysis =
                            introPcm?.let {
                                AutoMixDspAnalyzer.analyzeWindow(it.pcm, it.sampleRate, it.startMs, isIntro = true)
                            }
                        val outroAnalysis =
                            outroPcm?.let {
                                AutoMixDspAnalyzer.analyzeWindow(it.pcm, it.sampleRate, it.startMs, isIntro = false)
                            }
                        if (introAnalysis == null && outroAnalysis == null) return@withTimeoutOrNull null

                        val rawLrc = runCatching { lyricsLrcProvider?.invoke(song) }.getOrNull()
                        val vocalSpans =
                            rawLrc
                                ?.let { AutoMixDspAnalyzer.parseVocalSpansFromLrc(it, durationMs) }
                                ?.takeIf { it.isNotEmpty() }

                        TrackAcousticSignature(
                            trackKey = key,
                            durationMs = durationMs,
                            intro = introAnalysis,
                            outro = outroAnalysis,
                            vocals = vocalSpans,
                        )
                    }

                if (result != null) {
                    failedUntilMs.remove(key)
                    activeStore.put(result)
                    Log.d(
                        TAG,
                        "Analyzed ${song.title}: bpm=${result.primaryBpm?.let { "%.1f".format(it) }}, key=${result.primaryKey}, vocals=${result.vocals?.size ?: 0}",
                    )
                } else {
                    failedUntilMs[key] = System.currentTimeMillis() + RETRY_COOLDOWN_MS
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Analysis error for ${song.title}: ${e.message}")
                failedUntilMs[key] = System.currentTimeMillis() + RETRY_COOLDOWN_MS
            } finally {
                inFlight.remove(key)
                onCompleted?.invoke(result)
            }
        }
    }

    fun clearCache() {
        failedUntilMs.clear()
        store?.clear()
    }
}
