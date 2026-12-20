package com.metrolist.android.custom

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

private data class SoundCloudTranscoding(
    val url: String,
    val protocol: String,
    val mimeType: String,
    val trackAuthorization: String? = null,
)

data class SoundCloudHomeFeed(
    val trending: List<ExternalCatalogTrack> = emptyList(),
    val topChart: List<ExternalCatalogTrack> = emptyList(),
    val remixes: List<ExternalCatalogTrack> = emptyList(),
    val electronicPhonk: List<ExternalCatalogTrack> = emptyList(),
    val hipHop: List<ExternalCatalogTrack> = emptyList(),
    val chillNight: List<ExternalCatalogTrack> = emptyList(),
) {
    val isEmpty: Boolean
        get() =
            trending.isEmpty() &&
                topChart.isEmpty() &&
                remixes.isEmpty() &&
                electronicPhonk.isEmpty() &&
                hipHop.isEmpty() &&
                chillNight.isEmpty()
}

/**
 * Автономный клиент SoundCloud (API v2) без необходимости входа:
 * - Автоматически извлекает свежий `client_id` из веб-бандлов soundcloud.com и кэширует его;
 * - Ищет треки и загружает чарты / тренды;
 * - Резолвит прямые MP3 (progressive) и HLS потоки для воспроизведения и кэширования в Volna.
 */
class SoundCloudProvider(
    context: Context,
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val clientIdMutex = Mutex()
    private val transcodingCache = ConcurrentHashMap<String, Pair<List<SoundCloudTranscoding>, String?>>()

    @Volatile
    private var cachedClientId: String? = prefs.getString(KEY_CLIENT_ID, null)?.takeIf { it.length >= 16 }

    @Volatile
    private var cachedClientIdAtMs: Long = prefs.getLong(KEY_CLIENT_ID_TS, 0L)

    suspend fun searchTracks(
        query: String,
        limit: Int = 25,
    ): Result<List<ExternalCatalogTrack>> =
        withContext(Dispatchers.IO) {
            val clean = query.trim()
            if (clean.isBlank()) return@withContext Result.success(emptyList())
            runWithClientId { clientId ->
                val url =
                    "$API_V2/search/tracks?q=${CustomHttp.urlEncode(clean)}&limit=${limit.coerceIn(5, 40)}&offset=0&client_id=$clientId"
                val resp = CustomHttp.get(url = url, headers = WEB_HEADERS, timeoutMs = 9_000)
                if (resp.code == 401 || resp.code == 403) throw ClientIdExpiredException()
                if (!resp.isSuccess) error("SoundCloud: HTTP ${resp.code}")
                val collection = JSONObject(resp.body).optJSONArray("collection")
                parseTrackArray(collection, wrappedInTrack = false)
            }
        }

    suspend fun fetchHomeFeed(
        limit: Int = 20,
    ): Result<SoundCloudHomeFeed> =
        withContext(Dispatchers.IO) {
            runWithClientId { clientId ->
                coroutineScope {
                    val trendingTask =
                        async(Dispatchers.IO) {
                            val primary = fetchChartKind(kind = "trending", genre = "all-music", limit = limit, clientId = clientId)
                            if (primary.size >= 6) primary else searchInternal("trending hits", limit = limit, clientId = clientId)
                        }
                    val topTask =
                        async(Dispatchers.IO) {
                            val primary = fetchChartKind(kind = "top", genre = "all-music", limit = limit, clientId = clientId)
                            if (primary.size >= 6) {
                                primary
                            } else {
                                val pop = fetchChartKind(kind = "trending", genre = "pop", limit = limit, clientId = clientId)
                                if (pop.size >= 6) pop else searchInternal("top hits 2026", limit = limit, clientId = clientId)
                            }
                        }
                    val remixesTask =
                        async(Dispatchers.IO) {
                            searchInternal("remix edit", limit = limit, clientId = clientId)
                        }
                    val electronicTask =
                        async(Dispatchers.IO) {
                            val primary = fetchChartKind(kind = "trending", genre = "electronic", limit = limit, clientId = clientId)
                            if (primary.size >= 6) primary else searchInternal("phonk house electronic", limit = limit, clientId = clientId)
                        }
                    val hipHopTask =
                        async(Dispatchers.IO) {
                            val primary = fetchChartKind(kind = "trending", genre = "hiphoprap", limit = limit, clientId = clientId)
                            if (primary.size >= 6) primary else searchInternal("hip hop rap", limit = limit, clientId = clientId)
                        }
                    val chillTask =
                        async(Dispatchers.IO) {
                            searchInternal("lofi chill night vibe", limit = limit, clientId = clientId)
                        }

                    val seen = HashSet<String>()
                    fun dedup(list: List<ExternalCatalogTrack>): List<ExternalCatalogTrack> =
                        list.filter { seen.add(it.externalId) }

                    val trending = dedup(trendingTask.await())
                    val topChart = dedup(topTask.await())
                    val remixes = dedup(remixesTask.await())
                    val electronic = dedup(electronicTask.await())
                    val hipHop = dedup(hipHopTask.await())
                    val chill = dedup(chillTask.await())

                    SoundCloudHomeFeed(
                        trending = trending,
                        topChart = topChart,
                        remixes = remixes,
                        electronicPhonk = electronic,
                        hipHop = hipHop,
                        chillNight = chill,
                    )
                }
            }
        }

    suspend fun fetchCharts(
        limit: Int = 24,
    ): Result<Pair<List<ExternalCatalogTrack>, List<ExternalCatalogTrack>>> =
        fetchHomeFeed(limit = limit).map { feed -> feed.topChart to feed.trending }

    /**
     * Ищет и резолвит лучший поток в SoundCloud по паре «артист + название» (без входа).
     * Используется как гостевой/аварийный фолбэк в HybridStreamResolver.
     */
    suspend fun resolveTrackByQuery(
        artist: String,
        title: String,
        targetDurationSec: Long? = null,
        preferProgressive: Boolean = true,
    ): ResolvedCustomStream? =
        withContext(Dispatchers.IO) {
            val cleanArtist = TrackMatcher.cleanSearchTerm(artist).trim()
            val cleanTitle = TrackMatcher.cleanSearchTerm(title).trim()
            val query = listOf(cleanArtist, cleanTitle).filter { it.isNotBlank() }.joinToString(" ").trim()
            if (query.length < 2) return@withContext null

            val candidates = searchTracks(query = query, limit = 10).getOrNull().orEmpty()
            if (candidates.isEmpty()) return@withContext null

            val ranked =
                candidates
                    .filter { cand ->
                        !TrackMatcher.hasForbiddenStopWord(title, cand.title) &&
                            (cand.durationSec == null || cand.durationSec >= 45L)
                    }.mapNotNull { cand ->
                        val score =
                            TrackMatcher.matchScore(
                                targetArtist = artist,
                                targetTitle = title,
                                targetDurationSec = targetDurationSec,
                                candidateArtist = cand.artist,
                                candidateTitle = cand.title,
                                candidateDurationSec = cand.durationSec,
                            )
                        if (score >= 46) cand to score else null
                    }.sortedByDescending { it.second }

            for ((cand, _) in ranked.take(2)) {
                val resolved = resolveStream(scTrackId = cand.externalId, preferProgressive = preferProgressive)
                if (resolved != null) return@withContext resolved
            }
            null
        }

    suspend fun resolveStream(
        scTrackId: String,
        preferProgressive: Boolean = true,
    ): ResolvedCustomStream? =
        withContext(Dispatchers.IO) {
            val numericId = scTrackId.removePrefix("sc_").trim()
            if (numericId.isBlank() || !numericId.all(Char::isDigit)) return@withContext null

            val result =
                runWithClientId { clientId ->
                    var entry = transcodingCache[numericId]
                    var durationSec: Long? = null
                    if (entry == null) {
                        val trackResp =
                            CustomHttp.get(
                                url = "$API_V2/tracks/$numericId?client_id=$clientId",
                                headers = WEB_HEADERS,
                                timeoutMs = 8_000,
                            )
                        if (trackResp.code == 401 || trackResp.code == 403) throw ClientIdExpiredException()
                        if (!trackResp.isSuccess) return@runWithClientId null
                        val trackObj = JSONObject(trackResp.body)
                        durationSec = trackObj.optLong("duration", -1L).takeIf { it > 0L }?.div(1000L)
                        val parsedList = extractTranscodings(trackObj)
                        val cover = upgradeArtwork(trackObj.optString("artwork_url"))
                        if (parsedList.isNotEmpty()) {
                            entry = parsedList to cover
                            if (transcodingCache.size > 400) transcodingCache.clear()
                            transcodingCache[numericId] = entry
                        }
                    }
                    val transcodings = entry?.first.orEmpty()
                    if (transcodings.isEmpty()) return@runWithClientId null

                    val ordered =
                        if (preferProgressive) {
                            transcodings.sortedWith(
                                compareBy<SoundCloudTranscoding>(
                                    { if (it.protocol == "progressive") 0 else 1 },
                                    { if (it.mimeType.contains("mpeg", ignoreCase = true)) 0 else 1 },
                                ),
                            )
                        } else {
                            transcodings
                        }

                    for (tc in ordered) {
                        val sep = if (tc.url.contains('?')) "&" else "?"
                        val authParam =
                            tc.trackAuthorization
                                ?.takeIf { it.isNotBlank() }
                                ?.let { "&track_authorization=${CustomHttp.urlEncode(it)}" }
                                .orEmpty()
                        val mediaResp =
                            CustomHttp.get(
                                url = "${tc.url}${sep}client_id=$clientId$authParam",
                                headers = WEB_HEADERS,
                                timeoutMs = 8_000,
                            )
                        if (mediaResp.code == 401 || mediaResp.code == 403) throw ClientIdExpiredException()
                        if (!mediaResp.isSuccess) continue
                        val streamUrl = JSONObject(mediaResp.body).optString("url").trim()
                        if (streamUrl.isBlank()) continue
                        val isHls = tc.protocol == "hls" || streamUrl.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
                        val mime =
                            when {
                                isHls -> "application/x-mpegURL"
                                tc.mimeType.contains("ogg", ignoreCase = true) -> "audio/ogg"
                                tc.mimeType.contains("mp4", ignoreCase = true) -> "audio/mp4"
                                else -> "audio/mpeg"
                            }
                        return@runWithClientId ResolvedCustomStream(
                            url = streamUrl,
                            headers = WEB_HEADERS,
                            mimeType = mime,
                            bitrate = if (isHls) null else 128_000,
                            durationSec = durationSec,
                            clientName = "soundcloud",
                            isHls = isHls,
                            sourceTrackId = numericId,
                            coverUrl = entry?.second,
                        )
                    }
                    null
                }
            result.getOrNull()
        }

    private suspend fun fetchChartKind(
        kind: String,
        genre: String = "all-music",
        limit: Int,
        clientId: String,
    ): List<ExternalCatalogTrack> {
        val url =
            "$API_V2/charts?kind=$kind&genre=soundcloud%3Agenres%3A$genre&high_tier_only=false&limit=${limit.coerceIn(5, 40)}&client_id=$clientId"
        val resp = CustomHttp.get(url = url, headers = WEB_HEADERS, timeoutMs = 9_000)
        if (resp.code == 401 || resp.code == 403) throw ClientIdExpiredException()
        if (!resp.isSuccess) return emptyList()
        val collection = JSONObject(resp.body).optJSONArray("collection")
        return parseTrackArray(collection, wrappedInTrack = true)
    }

    private suspend fun searchInternal(
        query: String,
        limit: Int,
        clientId: String,
    ): List<ExternalCatalogTrack> {
        val url =
            "$API_V2/search/tracks?q=${CustomHttp.urlEncode(query)}&limit=${limit.coerceIn(5, 30)}&offset=0&client_id=$clientId"
        val resp = CustomHttp.get(url = url, headers = WEB_HEADERS, timeoutMs = 8_000)
        if (resp.code == 401 || resp.code == 403) throw ClientIdExpiredException()
        if (!resp.isSuccess) return emptyList()
        val collection = JSONObject(resp.body).optJSONArray("collection")
        return parseTrackArray(collection, wrappedInTrack = false)
    }

    private fun parseTrackArray(
        arr: JSONArray?,
        wrappedInTrack: Boolean,
    ): List<ExternalCatalogTrack> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val raw = arr.optJSONObject(i) ?: continue
                val obj = if (wrappedInTrack) raw.optJSONObject("track") ?: continue else raw
                if (!obj.optBoolean("streamable", true)) continue
                val id = obj.optLong("id", 0L)
                if (id <= 0L) continue
                val rawTitle = obj.optString("title").trim()
                if (rawTitle.isBlank()) continue
                val uploader = obj.optJSONObject("user")?.optString("username").orEmpty().trim()
                val (artist, title) = splitArtistAndTitle(rawTitle = rawTitle, uploader = uploader)
                val durationSec = obj.optLong("duration", -1L).takeIf { it > 0L }?.div(1000L)
                val cover =
                    upgradeArtwork(obj.optString("artwork_url"))
                        ?: upgradeArtwork(obj.optJSONObject("user")?.optString("avatar_url").orEmpty())
                val transcodings = extractTranscodings(obj)
                if (transcodings.isEmpty()) continue
                val idStr = id.toString()
                if (transcodingCache.size > 400) transcodingCache.clear()
                transcodingCache[idStr] = transcodings to cover
                add(
                    ExternalCatalogTrack(
                        source = "soundcloud",
                        externalId = "sc_$idStr",
                        artist = artist.ifBlank { uploader.ifBlank { "SoundCloud" } },
                        title = title.ifBlank { rawTitle },
                        durationSec = durationSec,
                        coverUrl = cover,
                        isExplicit = false,
                    ),
                )
            }
        }
    }

    private fun extractTranscodings(trackObj: JSONObject): List<SoundCloudTranscoding> {
        val media = trackObj.optJSONObject("media") ?: return emptyList()
        val arr = media.optJSONArray("transcodings") ?: return emptyList()
        val trackAuth = trackObj.optString("track_authorization").trim().takeIf { it.isNotBlank() }
        return buildList {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (item.optBoolean("snipped", false)) continue
                val url = item.optString("url").trim()
                if (url.isBlank()) continue
                val format = item.optJSONObject("format")
                val protocol = format?.optString("protocol").orEmpty().trim().lowercase()
                val mimeType = format?.optString("mime_type").orEmpty().trim().lowercase()
                if (protocol == "progressive" || protocol == "hls") {
                    add(
                        SoundCloudTranscoding(
                            url = url,
                            protocol = protocol,
                            mimeType = mimeType,
                            trackAuthorization = trackAuth,
                        ),
                    )
                }
            }
        }
    }

    private fun splitArtistAndTitle(
        rawTitle: String,
        uploader: String,
    ): Pair<String, String> {
        val separators = listOf(" - ", " — ", " – ")
        for (sep in separators) {
            val idx = rawTitle.indexOf(sep)
            if (idx in 2..(rawTitle.length - sep.length - 2)) {
                val left = rawTitle.substring(0, idx).trim()
                val right = rawTitle.substring(idx + sep.length).trim()
                if (left.length in 2..48 && right.isNotBlank()) {
                    return left to right
                }
            }
        }
        return uploader to rawTitle
    }

    private fun upgradeArtwork(rawUrl: String?): String? {
        val clean = rawUrl?.trim().orEmpty()
        if (clean.isBlank() || clean.equals("null", ignoreCase = true)) return null
        return clean
            .replace("-large.", "-t500x500.")
            .replace("-t200x200.", "-t500x500.")
            .replace("-badge.", "-t500x500.")
    }

    private suspend fun <T> runWithClientId(block: suspend (String) -> T): Result<T> =
        try {
            val cid = getOrFetchClientId(forceRefresh = false)
                ?: return Result.failure(IllegalStateException("Не удалось подключиться к SoundCloud (проверь сеть/VPN)"))
            try {
                Result.success(block(cid))
            } catch (_: ClientIdExpiredException) {
                val refreshed = getOrFetchClientId(forceRefresh = true)
                    ?: return Result.failure(IllegalStateException("Не удалось обновить ключ SoundCloud"))
                Result.success(block(refreshed))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "SoundCloud request failed: ${e.message}")
            Result.failure(e)
        }

    private suspend fun getOrFetchClientId(forceRefresh: Boolean): String? {
        val now = System.currentTimeMillis()
        if (!forceRefresh && !cachedClientId.isNullOrBlank() && (now - cachedClientIdAtMs) < CLIENT_ID_TTL_MS) {
            return cachedClientId
        }
        return clientIdMutex.withLock {
            val recheckNow = System.currentTimeMillis()
            if (!forceRefresh && !cachedClientId.isNullOrBlank() && (recheckNow - cachedClientIdAtMs) < CLIENT_ID_TTL_MS) {
                return@withLock cachedClientId
            }
            val discovered = discoverClientIdFromWeb()
            if (!discovered.isNullOrBlank()) {
                cachedClientId = discovered
                cachedClientIdAtMs = System.currentTimeMillis()
                prefs.edit()
                    .putString(KEY_CLIENT_ID, discovered)
                    .putLong(KEY_CLIENT_ID_TS, cachedClientIdAtMs)
                    .apply()
            }
            discovered ?: cachedClientId
        }
    }

    private suspend fun discoverClientIdFromWeb(): String? {
        val htmlResp = CustomHttp.get(url = "https://soundcloud.com", headers = WEB_HEADERS, timeoutMs = 9_000)
        if (!htmlResp.isSuccess || htmlResp.body.isBlank()) return null
        val scriptUrls =
            SCRIPT_URL_REGEX
                .findAll(htmlResp.body)
                .map { it.value }
                .distinct()
                .toList()
        if (scriptUrls.isEmpty()) return null

        // В SoundCloud client_id почти всегда лежит в последних 2–5 JS-бандлах
        val candidateUrls = scriptUrls.takeLast(7).reversed()
        for (scriptUrl in candidateUrls) {
            val jsResp = runCatching { CustomHttp.get(url = scriptUrl, headers = WEB_HEADERS, timeoutMs = 8_000) }.getOrNull()
            if (jsResp == null || !jsResp.isSuccess || jsResp.body.isBlank()) continue
            val match = CLIENT_ID_REGEX.find(jsResp.body) ?: CLIENT_ID_QUERY_REGEX.find(jsResp.body)
            val id = match?.groupValues?.getOrNull(1)?.trim()
            if (!id.isNullOrBlank() && id.length in 20..40) {
                Log.d(TAG, "Discovered SoundCloud client_id (${id.take(6)}…)")
                return id
            }
        }
        return null
    }

    private class ClientIdExpiredException : Exception()

    companion object {
        private const val TAG = "SoundCloudProvider"
        private const val API_V2 = "https://api-v2.soundcloud.com"
        private const val PREFS_NAME = "volna_soundcloud_prefs"
        private const val KEY_CLIENT_ID = "sc_client_id"
        private const val KEY_CLIENT_ID_TS = "sc_client_id_ts"
        private const val CLIENT_ID_TTL_MS = 12L * 60L * 60L * 1_000L

        private val SCRIPT_URL_REGEX = Regex("""https://a-v2\.sndcdn\.com/assets/[^"']+\.js""")
        private val CLIENT_ID_REGEX = Regex("""client_id\s*:\s*"([a-zA-Z0-9]{20,40})"""")
        private val CLIENT_ID_QUERY_REGEX = Regex("""client_id=([a-zA-Z0-9]{20,40})""")

        private val WEB_HEADERS =
            mapOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36",
                "Accept" to "application/json, text/plain, */*",
                "Origin" to "https://soundcloud.com",
                "Referer" to "https://soundcloud.com/",
            )
    }
}
