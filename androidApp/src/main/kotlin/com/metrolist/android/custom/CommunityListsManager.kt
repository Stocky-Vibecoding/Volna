package com.metrolist.android.custom

import android.content.Context
import android.util.Log
import com.metrolist.shared.settings.AiSlopBlocklist
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class CommunityListsStats(
    val fkCensorTracksCount: Int = 0,
    val fkCensorAudioCount: Int = 0,
    val fkCensorLyricsCount: Int = 0,
    val aiSlopArtistsCount: Int = 0,
    val sloplessYandexArtistsCount: Int = 0,
    val lastUpdatedMs: Long = 0L,
    val isRefreshing: Boolean = false,
)

/**
 * Менеджер открытых community-баз Volna:
 * 1) `fcensor-data/FkCensorData` (`list_v2.json`): точный индекс зацензуренных/удалённых треков Яндекс.Музыки,
 *    ссылки на оригинальные аудиофайлы в `FkCensorData_01..23` и нецензурные синхронизированные тексты `.lrc`.
 * 2) `CennoxX/spotify-ai-blocker` (`SpotifyAiArtists.csv`): ~13 300+ подтверждённых ИИ-артистов.
 *
 * Обе базы кэшируются на диск, скачиваются в фоне через `cdn.jsdelivr.net` (фолбэк на `raw.githubusercontent.com`)
 * и не блокируют старт приложения или воспроизведение при отсутствии VPN.
 */
object CommunityListsManager {
    private const val TAG = "CommunityLists"
    private const val PREFS_NAME = "volna_community_lists_prefs"
    private const val KEY_LAST_FK_MS = "last_fk_sync_ms"
    private const val KEY_LAST_AI_MS = "last_ai_sync_ms"
    private const val KEY_LAST_SLOPLESS_MS = "last_slopless_sync_ms"
    private const val KEY_FK_ETAG = "fk_etag"
    private const val KEY_AI_ETAG = "ai_etag"
    private const val KEY_SLOPLESS_ETAG = "slopless_etag"

    private const val FK_CACHE_FILE = "community_fkcensor_v2.json"
    private const val AI_CACHE_FILE = "community_ai_artists.csv"
    private const val SLOPLESS_CACHE_FILE = "community_slopless_ym.json"

    private const val FK_TTL_MS = 12L * 60L * 60L * 1_000L
    private const val AI_TTL_MS = 24L * 60L * 60L * 1_000L

    private fun httpsUrl(
        host: String,
        path: String,
    ): String = "https://$host/$path"

    private val FK_LIST_URLS =
        listOf(
            httpsUrl("s3.spb.sprinthost.ru", "s3-1030490/list_v2.json"),
            httpsUrl("cdn.jsdelivr.net", "gh/fcensor-data/FkCensorData@main/list_v2.json"),
            httpsUrl("raw.githubusercontent.com", "fcensor-data/FkCensorData/main/list_v2.json"),
        )

    private val AI_SLOP_CSV_URLS =
        listOf(
            httpsUrl("cdn.jsdelivr.net", "gh/CennoxX/spotify-ai-blocker@main/SpotifyAiArtists.csv"),
            httpsUrl("raw.githubusercontent.com", "CennoxX/spotify-ai-blocker/main/SpotifyAiArtists.csv"),
        )

    private val SLOPLESS_YM_URLS =
        listOf(
            httpsUrl("cdn.jsdelivr.net", "gh/alexeyfv/slopless@main/data/yandex_music.json"),
            httpsUrl("raw.githubusercontent.com", "alexeyfv/slopless/main/data/yandex_music.json"),
        )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshMutex = Mutex()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var censoredYandexIds: Set<String> = emptySet()

    @Volatile
    private var censoredTrackKeys: Set<String> = emptySet()

    @Volatile
    private var audioUrlByYandexId: Map<String, String> = emptyMap()

    @Volatile
    private var yandexIdByTrackKey: Map<String, String> = emptyMap()

    @Volatile
    private var lyricsUrlByYandexId: Map<String, String> = emptyMap()

    @Volatile
    private var communityAiArtists: Set<String> = emptySet()

    @Volatile
    private var sloplessYandexArtistIds: Set<String> = emptySet()

    private val fetchedLyricsCache = ConcurrentHashMap<String, String>()

    private val _stats = MutableStateFlow(CommunityListsStats())
    val stats: StateFlow<CommunityListsStats> = _stats.asStateFlow()

    fun init(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        scope.launch {
            loadFromDisk(ctx)
            refreshIfStale(force = false)
        }
    }

    fun refreshAsync(
        force: Boolean = false,
        onComplete: ((CommunityListsStats) -> Unit)? = null,
    ) {
        scope.launch {
            val result = refreshIfStale(force = force)
            if (onComplete != null) {
                withContext(Dispatchers.Main) {
                    onComplete(result)
                }
            }
        }
    }

    suspend fun refreshIfStale(force: Boolean = false): CommunityListsStats =
        refreshMutex.withLock {
            val ctx = appContext ?: return@withLock _stats.value
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val lastFk = prefs.getLong(KEY_LAST_FK_MS, 0L)
            val lastAi = prefs.getLong(KEY_LAST_AI_MS, 0L)
            val lastSlopless = prefs.getLong(KEY_LAST_SLOPLESS_MS, 0L)

            val needFk = force || censoredYandexIds.isEmpty() || (now - lastFk) >= FK_TTL_MS
            val needAi = force || communityAiArtists.isEmpty() || (now - lastAi) >= AI_TTL_MS
            val needSlopless = force || sloplessYandexArtistIds.isEmpty() || (now - lastSlopless) >= AI_TTL_MS
            if (!needFk && !needAi && !needSlopless) return@withLock _stats.value

            _stats.value = _stats.value.copy(isRefreshing = true)
            try {
                if (needFk) {
                    val savedEtag = if (censoredYandexIds.isNotEmpty()) prefs.getString(KEY_FK_ETAG, null) else null
                    val res = downloadWithMirrorsEtag(FK_LIST_URLS, timeoutMs = 10_000, ifNoneMatch = savedEtag)
                    when {
                        res?.notModified == true -> {
                            prefs.edit().putLong(KEY_LAST_FK_MS, System.currentTimeMillis()).apply()
                        }
                        res != null && res.body.trimStart().startsWith("{") -> {
                            if (parseAndApplyFkCensorJson(res.body)) {
                                writeAtomic(File(ctx.filesDir, FK_CACHE_FILE), res.body)
                                prefs.edit()
                                    .putLong(KEY_LAST_FK_MS, System.currentTimeMillis())
                                    .apply { if (!res.etag.isNullOrBlank()) putString(KEY_FK_ETAG, res.etag) }
                                    .apply()
                            }
                        }
                    }
                }
                if (needAi) {
                    val savedEtag = if (communityAiArtists.isNotEmpty()) prefs.getString(KEY_AI_ETAG, null) else null
                    val res = downloadWithMirrorsEtag(AI_SLOP_CSV_URLS, timeoutMs = 10_000, ifNoneMatch = savedEtag)
                    when {
                        res?.notModified == true -> {
                            prefs.edit().putLong(KEY_LAST_AI_MS, System.currentTimeMillis()).apply()
                        }
                        res != null && res.body.length > 1_000 -> {
                            if (parseAndApplyAiSlopCsv(res.body)) {
                                writeAtomic(File(ctx.filesDir, AI_CACHE_FILE), res.body)
                                prefs.edit()
                                    .putLong(KEY_LAST_AI_MS, System.currentTimeMillis())
                                    .apply { if (!res.etag.isNullOrBlank()) putString(KEY_AI_ETAG, res.etag) }
                                    .apply()
                            }
                        }
                    }
                }
                if (needSlopless) {
                    val savedEtag = if (sloplessYandexArtistIds.isNotEmpty()) prefs.getString(KEY_SLOPLESS_ETAG, null) else null
                    val res = downloadWithMirrorsEtag(SLOPLESS_YM_URLS, timeoutMs = 10_000, ifNoneMatch = savedEtag)
                    when {
                        res?.notModified == true -> {
                            prefs.edit().putLong(KEY_LAST_SLOPLESS_MS, System.currentTimeMillis()).apply()
                        }
                        res != null && res.body.trimStart().startsWith("{") -> {
                            if (parseAndApplySloplessJson(res.body)) {
                                writeAtomic(File(ctx.filesDir, SLOPLESS_CACHE_FILE), res.body)
                                prefs.edit()
                                    .putLong(KEY_LAST_SLOPLESS_MS, System.currentTimeMillis())
                                    .apply { if (!res.etag.isNullOrBlank()) putString(KEY_SLOPLESS_ETAG, res.etag) }
                                    .apply()
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                Log.w(TAG, "Community lists refresh failed: ${err.message}")
            } finally {
                updateStatsFlow(prefs, isRefreshing = false)
            }
            _stats.value
        }

    fun isTrackCensored(
        yandexId: String?,
        artist: String = "",
        title: String = "",
    ): Boolean {
        val cleanId = normalizeYandexId(yandexId)
        if (cleanId != null && cleanId in censoredYandexIds) return true
        val key = CustomConfigStore.buildCanonicalTrackKey(artist, title)
        if (key.isNotBlank() && key in censoredTrackKeys) return true
        return false
    }

    fun isCommunityAiArtist(artistName: String?): Boolean {
        val clean = artistName?.trim()?.lowercase().orEmpty()
        if (clean.length < 2) return false
        return clean in communityAiArtists
    }

    /** Проверяет ID артиста Яндекс.Музыки по открытой базе русских ИИ-артистов (`alexeyfv/slopless`). */
    fun isYandexArtistAiSlop(artistId: String?): Boolean {
        val clean = artistId?.trim()?.removePrefix("ym_art_")?.trim().orEmpty()
        if (clean.isEmpty() || !clean.all(Char::isDigit)) return false
        return clean in sloplessYandexArtistIds
    }

    /**
     * Возвращает список прямых URL (сначала jsDelivr CDN, затем raw.githubusercontent.com)
     * на оригинальный нецензурированный аудиофайл из хранилищ `FkCensorData_01..23`.
     */
    fun getDirectAudioUrls(
        yandexId: String?,
        artist: String = "",
        title: String = "",
    ): List<String> {
        val resolvedId = resolveKnownYandexId(yandexId, artist, title) ?: return emptyList()
        val rawPath = audioUrlByYandexId[resolvedId] ?: return emptyList()
        return buildMirrorUrls(rawPath)
    }

    /**
     * Загружает нецензурированный синхронизированный текст `.lrc` из `FkCensorData` (если есть для трека).
     */
    suspend fun fetchUncensoredLyrics(
        yandexId: String?,
        artist: String = "",
        title: String = "",
    ): String? =
        withContext(Dispatchers.IO) {
            val resolvedId = resolveKnownYandexId(yandexId, artist, title) ?: return@withContext null
            fetchedLyricsCache[resolvedId]?.let { return@withContext it }
            val rawPath = lyricsUrlByYandexId[resolvedId] ?: return@withContext null
            val urls = buildMirrorUrls(rawPath)
            val text = downloadWithMirrors(urls, timeoutMs = 6_000)?.trim()
            if (!text.isNullOrBlank() && text.length >= 12) {
                if (fetchedLyricsCache.size > 150) fetchedLyricsCache.clear()
                fetchedLyricsCache[resolvedId] = text
                text
            } else {
                null
            }
        }

    private fun resolveKnownYandexId(
        yandexId: String?,
        artist: String,
        title: String,
    ): String? {
        val direct = normalizeYandexId(yandexId)
        if (direct != null && (direct in audioUrlByYandexId || direct in lyricsUrlByYandexId || direct in censoredYandexIds)) {
            return direct
        }
        val key = CustomConfigStore.buildCanonicalTrackKey(artist, title)
        if (key.isNotBlank()) {
            yandexIdByTrackKey[key]?.let { return it }
        }
        return direct
    }

    private fun normalizeYandexId(raw: String?): String? {
        val clean =
            raw
                ?.trim()
                ?.removePrefix("ym_")
                ?.substringBefore(':')
                ?.trim()
                .orEmpty()
        return clean.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    private fun loadFromDisk(ctx: Context) {
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        runCatching {
            val fkFile = File(ctx.filesDir, FK_CACHE_FILE)
            if (fkFile.isFile && fkFile.length() > 64L) {
                parseAndApplyFkCensorJson(fkFile.readText(Charsets.UTF_8))
            }
        }.onFailure { Log.w(TAG, "Failed to read cached FkCensorData: ${it.message}") }

        runCatching {
            val aiFile = File(ctx.filesDir, AI_CACHE_FILE)
            if (aiFile.isFile && aiFile.length() > 64L) {
                parseAndApplyAiSlopCsv(aiFile.readText(Charsets.UTF_8))
            }
        }.onFailure { Log.w(TAG, "Failed to read cached AI artist CSV: ${it.message}") }

        runCatching {
            val sloplessFile = File(ctx.filesDir, SLOPLESS_CACHE_FILE)
            if (sloplessFile.isFile && sloplessFile.length() > 64L) {
                parseAndApplySloplessJson(sloplessFile.readText(Charsets.UTF_8))
            }
        }.onFailure { Log.w(TAG, "Failed to read cached Slopless Yandex AI JSON: ${it.message}") }

        updateStatsFlow(prefs, isRefreshing = false)
    }

    private fun parseAndApplyFkCensorJson(rawJson: String): Boolean =
        runCatching {
            val root = JSONObject(rawJson)
            val sources = root.optJSONArray("sources") ?: return false

            val ids = HashSet<String>(4096)
            val keys = HashSet<String>(2048)
            val idByKey = HashMap<String, String>(2048)
            val audioMap = HashMap<String, String>(4096)
            val lyricsMap = HashMap<String, String>(2048)

            for (sIdx in 0 until sources.length()) {
                val src = sources.optJSONObject(sIdx) ?: continue

                // 1) tracksStorages — все ID зацензуренных треков и шаблоны их оригиналов
                val storages = src.optJSONArray("tracksStorages")
                if (storages != null) {
                    for (i in 0 until storages.length()) {
                        val st = storages.optJSONObject(i) ?: continue
                        val template = st.optString("urlTemplate").trim()

                        val trackIdsArr = st.optJSONArray("trackIds")
                        if (trackIdsArr != null && template.isNotBlank()) {
                            for (j in 0 until trackIdsArr.length()) {
                                val rawElem = trackIdsArr.opt(j) ?: continue
                                val tid =
                                    when (rawElem) {
                                        is JSONObject -> rawElem.optString("id").trim()
                                        else -> rawElem.toString().trim()
                                    }
                                val cleanTid = normalizeYandexId(tid) ?: continue
                                ids.add(cleanTid)
                                val resolvedUrl =
                                    if (template.contains("%%")) {
                                        template.replace("%%", cleanTid)
                                    } else {
                                        "$template$cleanTid"
                                    }
                                audioMap.putIfAbsent(cleanTid, resolvedUrl)
                            }
                        }

                        val tracksObj = st.optJSONObject("tracks")
                        if (tracksObj != null) {
                            val tKeys = tracksObj.keys()
                            while (tKeys.hasNext()) {
                                val rawKey = tKeys.next()
                                val cleanTid = normalizeYandexId(rawKey) ?: continue
                                ids.add(cleanTid)
                                val v = tracksObj.opt(rawKey)
                                val rawTarget =
                                    when (v) {
                                        is JSONObject -> v.optString("url").trim()
                                        else -> v?.toString()?.trim().orEmpty()
                                    }
                                if (rawTarget.isNotBlank()) {
                                    val resolvedUrl =
                                        if (template.isNotBlank() && !rawTarget.startsWith("http://") && !rawTarget.startsWith("https://")) {
                                            if (template.contains("%%")) template.replace("%%", rawTarget) else "$template$rawTarget"
                                        } else {
                                            rawTarget
                                        }
                                    audioMap.putIfAbsent(cleanTid, resolvedUrl)
                                }
                            }
                        }
                    }
                }

                // 2) tracks — метаданные (артист/название для кросс-матчинга) и нецензурные .lrc
                val tracksObj = src.optJSONObject("tracks")
                if (tracksObj != null) {
                    val tKeys = tracksObj.keys()
                    while (tKeys.hasNext()) {
                        val rawKey = tKeys.next()
                        val cleanTid = normalizeYandexId(rawKey) ?: continue
                        val tObj = tracksObj.optJSONObject(rawKey) ?: continue
                        ids.add(cleanTid)

                        val title = tObj.optString("title").trim()
                        val artistsArr = tObj.optJSONArray("artists")
                        val artistNames =
                            buildList {
                                if (artistsArr != null) {
                                    for (aIdx in 0 until artistsArr.length()) {
                                        val aElem = artistsArr.opt(aIdx)
                                        val name =
                                            when (aElem) {
                                                is JSONObject -> aElem.optString("name").trim()
                                                is String -> aElem.trim()
                                                else -> ""
                                            }
                                        if (name.isNotBlank()) add(name)
                                    }
                                }
                            }
                        if (title.isNotBlank() && artistNames.isNotEmpty()) {
                            val joinedArtist = artistNames.joinToString(", ")
                            val fullKey = CustomConfigStore.buildCanonicalTrackKey(joinedArtist, title)
                            if (fullKey.isNotBlank()) {
                                keys.add(fullKey)
                                idByKey.putIfAbsent(fullKey, cleanTid)
                            }
                            val primaryKey = CustomConfigStore.buildCanonicalTrackKey(artistNames.first(), title)
                            if (primaryKey.isNotBlank()) {
                                keys.add(primaryKey)
                                idByKey.putIfAbsent(primaryKey, cleanTid)
                            }
                        }

                        val spoof = tObj.optJSONObject("__fckCensor")
                        val lyricsPath = spoof?.optString("lyrics")?.trim().orEmpty()
                        if (lyricsPath.isNotBlank()) {
                            lyricsMap[cleanTid] = lyricsPath
                        }
                    }
                }
            }

            if (ids.isEmpty()) return false
            censoredYandexIds = ids
            censoredTrackKeys = keys
            yandexIdByTrackKey = idByKey
            audioUrlByYandexId = audioMap
            lyricsUrlByYandexId = lyricsMap
            Log.d(TAG, "Loaded FkCensorData: ids=${ids.size}, audio=${audioMap.size}, lyrics=${lyricsMap.size}")
            true
        }.getOrElse { err ->
            Log.w(TAG, "Parse FkCensorData failed: ${err.message}")
            false
        }

    private fun parseAndApplyAiSlopCsv(csvText: String): Boolean =
        runCatching {
            val names = HashSet<String>(16_384)
            csvText.lineSequence().forEachIndexed { index, rawLine ->
                if (index == 0 && rawLine.startsWith("artist", ignoreCase = true)) return@forEachIndexed
                val line = rawLine.trim()
                if (line.isEmpty()) return@forEachIndexed
                val artistName =
                    if (line.startsWith("\"")) {
                        val closing = line.indexOf("\",", startIndex = 1)
                        if (closing > 1) {
                            line.substring(1, closing).replace("\"\"", "\"")
                        } else {
                            line.trim('"')
                        }
                    } else {
                        val comma = line.lastIndexOf(',')
                        if (comma > 0) line.substring(0, comma) else line
                    }.trim().lowercase()
                if (artistName.length >= 2) {
                    names.add(artistName)
                }
            }
            if (names.size < 100) return false
            communityAiArtists = names
            AiSlopBlocklist.updateCommunityArtists(names)
            Log.d(TAG, "Loaded AI slop artists CSV: count=${names.size}")
            true
        }.getOrElse { err ->
            Log.w(TAG, "Parse AI slop CSV failed: ${err.message}")
            false
        }

    private fun parseAndApplySloplessJson(rawJson: String): Boolean =
        runCatching {
            val root = JSONObject(rawJson)
            val arr = root.optJSONArray("artists") ?: return false
            val ids = HashSet<String>(arr.length().coerceAtLeast(1024))
            for (i in 0 until arr.length()) {
                val id = arr.optString(i).trim()
                if (id.isNotEmpty() && id.all(Char::isDigit)) {
                    ids.add(id)
                }
            }
            if (ids.size < 100) return false
            sloplessYandexArtistIds = ids
            Log.d(TAG, "Loaded Slopless Yandex AI artists: count=${ids.size}")
            true
        }.getOrElse { err ->
            Log.w(TAG, "Parse Slopless Yandex AI JSON failed: ${err.message}")
            false
        }

    private data class MirrorFetchResult(
        val body: String,
        val etag: String? = null,
        val notModified: Boolean = false,
    )

    private suspend fun downloadWithMirrorsEtag(
        urls: List<String>,
        timeoutMs: Int,
        ifNoneMatch: String? = null,
    ): MirrorFetchResult? {
        val headers =
            buildMap {
                put("Accept", "*/*")
                if (!ifNoneMatch.isNullOrBlank()) put("If-None-Match", ifNoneMatch)
            }
        for (url in urls) {
            val resp =
                try {
                    CustomHttp.get(
                        url = url,
                        headers = headers,
                        timeoutMs = timeoutMs,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            if (resp != null && resp.code == 304) {
                return MirrorFetchResult(body = "", etag = ifNoneMatch, notModified = true)
            }
            if (resp != null && resp.isSuccess && resp.body.isNotBlank()) {
                return MirrorFetchResult(body = resp.body, etag = resp.etag, notModified = false)
            }
        }
        return null
    }

    private fun buildMirrorUrls(rawPath: String): List<String> {
        val clean = rawPath.trim()
        if (clean.isBlank()) return emptyList()
        val fullRaw =
            when {
                clean.startsWith("https://") || clean.startsWith("http://") -> clean
                else -> "https://$clean"
            }
        val jsDelivr = convertRawGitHubToJsDelivr(fullRaw)
        return listOfNotNull(jsDelivr, fullRaw).distinct()
    }

    private fun convertRawGitHubToJsDelivr(url: String): String? {
        // https://raw.githubusercontent.com/{owner}/{repo}/refs/heads/{branch}/{path}
        // or https://raw.githubusercontent.com/{owner}/{repo}/{branch}/{path}
        val prefix = "https://raw.githubusercontent.com/"
        if (!url.startsWith(prefix)) return null
        val rest = url.removePrefix(prefix)
        val withoutQuery = rest.substringBefore('?')
        val parts = withoutQuery.split('/').filter { it.isNotEmpty() }
        if (parts.size < 4) return null
        val owner = parts[0]
        val repo = parts[1]
        val (branch, fileParts) =
            if (parts.size >= 6 && parts[2] == "refs" && parts[3] == "heads") {
                parts[4] to parts.drop(5)
            } else {
                parts[2] to parts.drop(3)
            }
        if (fileParts.isEmpty()) return null
        return "https://cdn.jsdelivr.net/gh/$owner/$repo@$branch/${fileParts.joinToString("/")}"
    }

    private suspend fun downloadWithMirrors(
        urls: List<String>,
        timeoutMs: Int,
    ): String? {
        for (url in urls) {
            val resp =
                try {
                    CustomHttp.get(
                        url = url,
                        headers = mapOf("Accept" to "*/*"),
                        timeoutMs = timeoutMs,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            if (resp != null && resp.isSuccess && resp.body.isNotBlank()) {
                return resp.body
            }
        }
        return null
    }

    private fun writeAtomic(
        target: File,
        text: String,
    ) {
        runCatching {
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }

    private fun updateStatsFlow(
        prefs: android.content.SharedPreferences,
        isRefreshing: Boolean,
    ) {
        val lastMs =
            maxOf(
                prefs.getLong(KEY_LAST_FK_MS, 0L),
                prefs.getLong(KEY_LAST_AI_MS, 0L),
                prefs.getLong(KEY_LAST_SLOPLESS_MS, 0L),
            )
        _stats.value =
            CommunityListsStats(
                fkCensorTracksCount = censoredYandexIds.size,
                fkCensorAudioCount = audioUrlByYandexId.size,
                fkCensorLyricsCount = lyricsUrlByYandexId.size,
                aiSlopArtistsCount = communityAiArtists.size + sloplessYandexArtistIds.size,
                sloplessYandexArtistsCount = sloplessYandexArtistIds.size,
                lastUpdatedMs = lastMs,
                isRefreshing = isRefreshing,
            )
    }
}
