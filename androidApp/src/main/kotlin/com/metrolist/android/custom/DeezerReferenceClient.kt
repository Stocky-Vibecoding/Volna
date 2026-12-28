package com.metrolist.android.custom

import android.util.Log
import com.metrolist.shared.network.sharedOkHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class HttpResult(
    val code: Int,
    val body: String,
    val retryAfterSeconds: Long? = null,
    val etag: String? = null,
) {
    val isSuccess: Boolean
        get() = code in 200..299
}

object CustomHttp {
    private const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val FORM_MEDIA_TYPE = "application/x-www-form-urlencoded; charset=utf-8".toMediaType()
    private const val FOREIGN_HOST_COOLDOWN_MS = 3L * 60L * 1_000L
    private const val FOREIGN_FAIL_THRESHOLD = 2

    private val hostFailStreak = ConcurrentHashMap<String, Int>()
    private val hostCooldownUntilMs = ConcurrentHashMap<String, Long>()

    private fun isRussianDirectHost(host: String): Boolean {
        val h = host.lowercase()
        return h.endsWith(".yandex.net") ||
            h.endsWith(".yandex.ru") ||
            h.endsWith(".vk.com") ||
            h.endsWith(".vk.ru") ||
            h.endsWith(".userapi.com") ||
            h.endsWith(".vkuseraudio.net") ||
            h.endsWith(".vkuser.net") ||
            h.endsWith(".mycdn.me") ||
            h.endsWith(".sprinthost.ru") ||
            h == "yandex.ru" ||
            h == "vk.com"
    }

    private fun extractHost(url: String): String =
        runCatching { java.net.URI(url).host.orEmpty().lowercase() }.getOrDefault("")

    fun isHostInCooldown(urlOrHost: String): Boolean {
        val host = if (urlOrHost.contains("://")) extractHost(urlOrHost) else urlOrHost.lowercase()
        if (host.isBlank() || isRussianDirectHost(host)) return false
        val until = hostCooldownUntilMs[host] ?: return false
        val now = System.currentTimeMillis()
        if (now >= until) {
            hostCooldownUntilMs.remove(host)
            hostFailStreak.remove(host)
            return false
        }
        return true
    }

    fun isForeignNetworkDegraded(): Boolean {
        val now = System.currentTimeMillis()
        var degradedCount = 0
        val it = hostCooldownUntilMs.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now >= e.value) {
                it.remove()
                hostFailStreak.remove(e.key)
            } else {
                degradedCount++
            }
        }
        return degradedCount > 0
    }

    fun resetHostCooldowns() {
        hostFailStreak.clear()
        hostCooldownUntilMs.clear()
    }

    private fun recordHostSuccess(host: String) {
        if (host.isBlank() || isRussianDirectHost(host)) return
        hostFailStreak.remove(host)
        hostCooldownUntilMs.remove(host)
    }

    private fun recordHostTransportFailure(host: String) {
        if (host.isBlank() || isRussianDirectHost(host)) return
        val next = (hostFailStreak[host] ?: 0) + 1
        hostFailStreak[host] = next
        if (next >= FOREIGN_FAIL_THRESHOLD) {
            hostCooldownUntilMs[host] = System.currentTimeMillis() + FOREIGN_HOST_COOLDOWN_MS
            Log.w("CustomHttp", "Foreign host $host placed in 3m cooldown after $next transport errors")
        }
    }

    private fun clientFor(timeoutMs: Int): OkHttpClient {
        val ms = timeoutMs.toLong().coerceAtLeast(1_000L)
        return sharedOkHttpClient
            .newBuilder()
            .connectTimeout(ms, TimeUnit.MILLISECONDS)
            .readTimeout(ms, TimeUnit.MILLISECONDS)
            .writeTimeout(ms, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private fun Request.Builder.applyHeaders(headers: Map<String, String>): Request.Builder {
        if (headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
            header("User-Agent", DEFAULT_USER_AGENT)
        }
        headers.forEach { (k, v) -> header(k, v) }
        return this
    }

    private fun executeRequest(
        request: Request,
        timeoutMs: Int,
        respectCooldown: Boolean = true,
    ): HttpResult {
        val host = request.url.host.lowercase()
        if (respectCooldown && isHostInCooldown(host)) {
            return HttpResult(code = 599, body = "")
        }
        return try {
            clientFor(timeoutMs).newCall(request).execute().use { response ->
                recordHostSuccess(host)
                val text = if (response.code == 304) "" else readBodyCapped(response.body, DEFAULT_MAX_BODY_BYTES)
                val retryAfter = response.header("Retry-After")?.trim()?.toLongOrNull()
                val etag = response.header("ETag")?.trim()?.takeIf { it.isNotBlank() }
                HttpResult(code = response.code, body = text, retryAfterSeconds = retryAfter, etag = etag)
            }
        } catch (e: java.io.IOException) {
            recordHostTransportFailure(host)
            throw e
        }
    }

    private const val DEFAULT_MAX_BODY_BYTES = 12 * 1024 * 1024

    private fun readBodyCapped(
        body: okhttp3.ResponseBody?,
        maxBytes: Int,
    ): String {
        if (body == null) return ""
        val contentLen = body.contentLength()
        if (contentLen > maxBytes.toLong()) {
            throw java.io.IOException("Ответ сервера слишком большой (${contentLen / (1024 * 1024)} МБ)")
        }
        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        val out = java.io.ByteArrayOutputStream()
        body.byteStream().use { input ->
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) {
                    throw java.io.IOException("Ответ сервера превысил лимит (${maxBytes / (1024 * 1024)} МБ)")
                }
                out.write(buf, 0, n)
            }
        }
        return out.toString(charset.name())
    }

    suspend fun headOk(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 4_500,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val host = extractHost(url)
            if (isHostInCooldown(host)) return@withContext false
            try {
                val request =
                    Request
                        .Builder()
                        .url(url)
                        .head()
                        .applyHeaders(headers)
                        .build()
                clientFor(timeoutMs).newCall(request).execute().use { resp ->
                    recordHostSuccess(host)
                    resp.isSuccessful
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: java.io.IOException) {
                recordHostTransportFailure(host)
                false
            } catch (_: Exception) {
                false
            }
        }

    suspend fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 8_000,
    ): HttpResult =
        withContext(Dispatchers.IO) {
            val request =
                Request
                    .Builder()
                    .url(url)
                    .get()
                    .applyHeaders(headers)
                    .build()
            executeRequest(request, timeoutMs)
        }

    suspend fun postJson(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 25_000,
    ): HttpResult =
        withContext(Dispatchers.IO) {
            val request =
                Request
                    .Builder()
                    .url(url)
                    .post(jsonBody.toRequestBody(JSON_MEDIA_TYPE))
                    .applyHeaders(headers)
                    .build()
            executeRequest(request, timeoutMs)
        }

    suspend fun postForm(
        url: String,
        formBody: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 12_000,
    ): HttpResult =
        withContext(Dispatchers.IO) {
            val request =
                Request
                    .Builder()
                    .url(url)
                    .post(formBody.toRequestBody(FORM_MEDIA_TYPE))
                    .applyHeaders(headers)
                    .build()
            executeRequest(request, timeoutMs)
        }

    fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

    fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

data class TrackReference(
    val title: String,
    val artist: String,
    val durationSec: Long?,
    val isExplicit: Boolean,
    val fromDeezer: Boolean,
    val coverXlUrl: String? = null,
    val deezerId: String? = null,
    val releaseYear: Int? = null,
    val releaseDateMs: Long? = null,
    val rank: Long? = null,
    val bpm: Double? = null,
)

private data class DeezerCandidate(
    val id: String,
    val title: String,
    val artist: String,
    val duration: Long,
    val explicit: Boolean,
    val coverXl: String?,
    val releaseYear: Int? = null,
    val releaseDateMs: Long? = null,
    val rank: Long? = null,
)

class DeezerReferenceClient {
    private val cache = ConcurrentHashMap<String, TrackReference>()
    private val releaseDateCache = ConcurrentHashMap<String, Long>()
    private val artistIdCache = ConcurrentHashMap<String, String>()
    private val relatedArtistsCache = ConcurrentHashMap<String, List<String>>()
    private val artistTopTracksCache = ConcurrentHashMap<String, List<AiTrackSuggestion>>()
    private val artistRadioCache = ConcurrentHashMap<String, List<ExternalCatalogTrack>>()
    private val trackBpmCache = ConcurrentHashMap<String, Double>()

    /** Похожие артисты через бесплатный Deezer API (/artist/{id}/related) — замена Last.fm graph. */
    suspend fun fetchRelatedArtists(
        artistName: String,
        limit: Int = 6,
    ): List<String> =
        withContext(Dispatchers.IO) {
            val clean = TrackMatcher.cleanSearchTerm(artistName).trim()
            if (clean.length < 2) return@withContext emptyList()
            val cacheKey = clean.lowercase()
            relatedArtistsCache[cacheKey]?.let { return@withContext it.take(limit) }

            val artistId = lookupArtistId(clean) ?: return@withContext emptyList()
            val fetched: List<String> =
                try {
                    val safeLimit = limit.coerceIn(1, 15)
                    val resp = CustomHttp.get("${apiBaseUrl()}/artist/$artistId/related?limit=$safeLimit", timeoutMs = 4_000)
                    if (!resp.isSuccess) {
                        emptyList()
                    } else {
                        val data = JSONObject(resp.body).optJSONArray("data")
                        if (data == null) {
                            emptyList()
                        } else {
                            buildList {
                                for (i in 0 until data.length()) {
                                    val name = data.optJSONObject(i)?.optString("name")?.trim().orEmpty()
                                    if (name.length >= 2 && !name.equals(clean, ignoreCase = true)) {
                                        add(name)
                                    }
                                }
                            }.distinctBy { it.lowercase() }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            if (fetched.isNotEmpty()) {
                if (relatedArtistsCache.size > 400) relatedArtistsCache.clear()
                relatedArtistsCache[cacheKey] = fetched
            }
            fetched.take(limit)
        }

    /** Топ-треки артиста через бесплатный Deezer API (/artist/{id}/top) — для фолбэк-волны без Last.fm. */
    suspend fun fetchArtistTopTracks(
        artistName: String,
        limit: Int = 6,
    ): List<AiTrackSuggestion> =
        withContext(Dispatchers.IO) {
            val clean = TrackMatcher.cleanSearchTerm(artistName).trim()
            if (clean.length < 2) return@withContext emptyList()
            val cacheKey = clean.lowercase()
            artistTopTracksCache[cacheKey]?.let { return@withContext it.take(limit) }

            val artistId = lookupArtistId(clean) ?: return@withContext emptyList()
            val fetched: List<AiTrackSuggestion> =
                try {
                    val safeLimit = limit.coerceIn(1, 15)
                    val resp = CustomHttp.get("${apiBaseUrl()}/artist/$artistId/top?limit=$safeLimit", timeoutMs = 4_000)
                    if (!resp.isSuccess) {
                        emptyList()
                    } else {
                        val data = JSONObject(resp.body).optJSONArray("data")
                        if (data == null) {
                            emptyList()
                        } else {
                            buildList {
                                for (i in 0 until data.length()) {
                                    val item = data.optJSONObject(i) ?: continue
                                    val title = item.optString("title").trim()
                                    val art = item.optJSONObject("artist")?.optString("name")?.trim().orEmpty().ifBlank { clean }
                                    if (title.isNotBlank() && art.isNotBlank()) {
                                        add(AiTrackSuggestion(artist = art, title = title))
                                    }
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            if (fetched.isNotEmpty()) {
                if (artistTopTracksCache.size > 400) artistTopTracksCache.clear()
                artistTopTracksCache[cacheKey] = fetched
            }
            fetched.take(limit)
        }

    /** Персональное радио артиста из Deezer (`/artist/{id}/radio`) для Wave 2.0. */
    suspend fun fetchArtistRadio(
        artistName: String,
        limit: Int = 15,
    ): List<ExternalCatalogTrack> =
        withContext(Dispatchers.IO) {
            if (CustomHttp.isHostInCooldown(apiBaseUrl())) return@withContext emptyList()
            val clean = TrackMatcher.cleanSearchTerm(artistName).trim()
            if (clean.length < 2) return@withContext emptyList()
            val cacheKey = clean.lowercase()
            artistRadioCache[cacheKey]?.let { return@withContext it.take(limit) }

            val artistId = lookupArtistId(clean) ?: return@withContext emptyList()
            val fetched: List<ExternalCatalogTrack> =
                try {
                    val safeLimit = limit.coerceIn(1, 25)
                    val resp = CustomHttp.get("${apiBaseUrl()}/artist/$artistId/radio?limit=$safeLimit", timeoutMs = 4_000)
                    if (!resp.isSuccess) {
                        emptyList()
                    } else {
                        val data = JSONObject(resp.body).optJSONArray("data")
                        if (data == null) {
                            emptyList()
                        } else {
                            buildList {
                                for (i in 0 until data.length()) {
                                    val item = data.optJSONObject(i) ?: continue
                                    val id = item.optString("id").trim()
                                    val title = item.optString("title").trim()
                                    val art = item.optJSONObject("artist")?.optString("name")?.trim().orEmpty()
                                    if (id.isBlank() || title.isBlank() || art.isBlank()) continue
                                    val albumObj = item.optJSONObject("album")
                                    val cover =
                                        albumObj?.optString("cover_xl")?.takeIf { it.isNotBlank() }
                                            ?: albumObj?.optString("cover_big")?.takeIf { it.isNotBlank() }
                                    val dur = item.optLong("duration", 0L).takeIf { it > 0L }
                                    add(
                                        ExternalCatalogTrack(
                                            source = "deezer",
                                            externalId = "dz_$id",
                                            artist = art,
                                            title = title,
                                            durationSec = dur,
                                            coverUrl = cover,
                                            isExplicit = item.optBoolean("explicit_lyrics", false),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            if (fetched.isNotEmpty()) {
                if (artistRadioCache.size > 300) artistRadioCache.clear()
                artistRadioCache[cacheKey] = fetched
            }
            fetched.take(limit)
        }

    /** Темп трека (BPM) из Deezer (`/track/{id}`) для плавной кривой энергии в очереди. */
    suspend fun fetchTrackBpm(deezerId: String): Double? =
        withContext(Dispatchers.IO) {
            val cleanId = deezerId.trim().removePrefix("dz_")
            if (cleanId.isBlank() || !cleanId.all(Char::isDigit)) return@withContext null
            trackBpmCache[cleanId]?.let { return@withContext it.takeIf { v -> v > 40.0 } }
            if (CustomHttp.isHostInCooldown(apiBaseUrl())) return@withContext null

            val bpm =
                try {
                    val resp = CustomHttp.get("${apiBaseUrl()}/track/$cleanId", timeoutMs = 2_500)
                    if (!resp.isSuccess) null else JSONObject(resp.body).optDouble("bpm", 0.0).takeIf { it > 40.0 && it < 240.0 }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            if (trackBpmCache.size > 800) trackBpmCache.clear()
            trackBpmCache[cleanId] = bpm ?: -1.0
            bpm
        }

    /** Быстрый подбор BPM по «артист + название» (с кэшем и пропуском при деградации зарубежной сети). */
    suspend fun lookupBpmForTrack(
        artist: String,
        title: String,
        fallbackDurationSec: Long? = null,
    ): Double? {
        val cleanArtist = TrackMatcher.cleanSearchTerm(artist)
        val cleanTitle = TrackMatcher.cleanSearchTerm(title)
        if (cleanTitle.isBlank()) return null
        val key = "bpm::${cleanArtist.lowercase()}::${cleanTitle.lowercase()}"
        trackBpmCache[key]?.let { return it.takeIf { v -> v > 40.0 } }
        if (CustomHttp.isForeignNetworkDegraded()) return null
        val ref = lookup(cleanArtist, cleanTitle, fallbackDurationSec, fallbackExplicit = false)
        val dzId = ref.deezerId ?: return null
        val bpm = fetchTrackBpm(dzId)
        if (trackBpmCache.size > 800) trackBpmCache.clear()
        trackBpmCache[key] = bpm ?: -1.0
        return bpm
    }

    private suspend fun lookupArtistId(cleanArtist: String): String? {
        val cacheKey = cleanArtist.lowercase()
        artistIdCache[cacheKey]?.let { return it }
        return try {
            val url = "${apiBaseUrl()}/search/artist?q=${CustomHttp.urlEncode(cleanArtist)}&limit=5"
            val resp = CustomHttp.get(url, timeoutMs = 3_500)
            if (!resp.isSuccess) return null
            val data = JSONObject(resp.body).optJSONArray("data") ?: return null
            val targetNorm = TrackMatcher.normalize(cleanArtist)
            var bestId: String? = null
            var bestScore = -1
            for (i in 0 until data.length()) {
                val obj = data.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val name = obj.optString("name").trim()
                if (id.isBlank() || name.isBlank()) continue
                val norm = TrackMatcher.normalize(name)
                val fans = obj.optLong("nb_fan", 0L)
                val score =
                    when {
                        norm == targetNorm -> 1000 + (fans.coerceAtMost(1_000_000L) / 10_000L).toInt()
                        norm.contains(targetNorm) || targetNorm.contains(norm) -> 500 + (fans.coerceAtMost(1_000_000L) / 10_000L).toInt()
                        i == 0 -> 100
                        else -> 0
                    }
                if (score > bestScore) {
                    bestScore = score
                    bestId = id
                }
            }
            if (!bestId.isNullOrBlank()) {
                if (artistIdCache.size > 500) artistIdCache.clear()
                artistIdCache[cacheKey] = bestId
            }
            bestId
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun lookup(
        artist: String,
        title: String,
        fallbackDurationSec: Long?,
        fallbackExplicit: Boolean,
    ): TrackReference {
        val cleanArtist = TrackMatcher.cleanSearchTerm(artist)
        val cleanTitle = TrackMatcher.cleanSearchTerm(title)
        val cacheKey = "${cleanArtist.lowercase()}::${cleanTitle.lowercase()}"
        cache[cacheKey]?.let { return it }

        val fallback =
            TrackReference(
                title = cleanTitle,
                artist = cleanArtist,
                durationSec = fallbackDurationSec?.takeIf { it > 0L },
                isExplicit = fallbackExplicit,
                fromDeezer = false,
                coverXlUrl = null,
                deezerId = null,
            )

        if (cleanTitle.isBlank()) return fallback

        val fetched = searchBestCandidate(cleanArtist, cleanTitle, fallbackDurationSec)

        if (fetched != null) {
            val resolved =
                TrackReference(
                    title = fetched.title.ifBlank { cleanTitle },
                    artist = fetched.artist.ifBlank { cleanArtist },
                    durationSec = fetched.duration.takeIf { it > 0L } ?: fallback.durationSec,
                    isExplicit = fetched.explicit || fallbackExplicit,
                    fromDeezer = true,
                    coverXlUrl = fetched.coverXl,
                    deezerId = fetched.id.takeIf { it.isNotBlank() },
                    releaseYear = fetched.releaseYear,
                    releaseDateMs = fetched.releaseDateMs,
                    rank = fetched.rank,
                )
            if (cache.size > 600) cache.clear()
            cache[cacheKey] = resolved
            return resolved
        }

        // Не кэшируем сетевые промахи, чтобы при появлении сети трек смог получить эталон и HD-обложку
        return fallback
    }

    /** Строгий поиск карточки в Deezer для каскада волны — без случайного фоллбэка. */
    suspend fun searchCatalogTrack(
        artist: String,
        title: String,
        targetDurationSec: Long? = null,
    ): ExternalCatalogTrack? {
        val cleanArtist = TrackMatcher.cleanSearchTerm(artist)
        val cleanTitle = TrackMatcher.cleanSearchTerm(title)
        if (cleanTitle.isBlank()) return null

        val best = searchBestCandidate(cleanArtist, cleanTitle, targetDurationSec) ?: return null
        if (best.id.isBlank()) return null

        val cacheKey = "${cleanArtist.lowercase()}::${cleanTitle.lowercase()}"
        if (cache.size > 600) cache.clear()
        cache[cacheKey] =
            TrackReference(
                title = best.title.ifBlank { cleanTitle },
                artist = best.artist.ifBlank { cleanArtist },
                durationSec = best.duration.takeIf { it > 0L },
                isExplicit = best.explicit,
                fromDeezer = true,
                coverXlUrl = best.coverXl,
                deezerId = best.id,
                releaseYear = best.releaseYear,
                releaseDateMs = best.releaseDateMs,
            )

        return ExternalCatalogTrack(
            source = "deezer",
            externalId = "dz_${best.id}",
            artist = best.artist.ifBlank { cleanArtist },
            title = best.title.ifBlank { cleanTitle },
            durationSec = best.duration.takeIf { it > 0L },
            coverUrl = best.coverXl,
            isExplicit = best.explicit,
            releaseYear = best.releaseYear,
            releaseDateMs = best.releaseDateMs,
        )
    }

    /** Точная дата релиза трека или альбома Deezer (кэшируется в памяти, вызывается только для проверки свежести). */
    suspend fun fetchTrackReleaseDateMs(deezerExternalId: String): Long? =
        withContext(Dispatchers.IO) {
            val clean = deezerExternalId.removePrefix("dz_").trim()
            if (clean.isBlank()) return@withContext null
            releaseDateCache[clean]?.let { cached ->
                return@withContext cached.takeIf { it > 0L }
            }
            val url =
                if (clean.startsWith("alb_")) {
                    "${apiBaseUrl()}/album/${clean.removePrefix("alb_")}"
                } else {
                    "${apiBaseUrl()}/track/$clean"
                }
            val parsedMs =
                try {
                    val resp = CustomHttp.get(url, timeoutMs = 2_500)
                    if (!resp.isSuccess) {
                        null
                    } else {
                        val root = JSONObject(resp.body)
                        val rawDate =
                            root
                                .optString("release_date")
                                .trim()
                                .ifBlank { root.optJSONObject("album")?.optString("release_date")?.trim().orEmpty() }
                        parseIsoReleaseDate(rawDate).second
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            if (releaseDateCache.size > 1_000) releaseDateCache.clear()
            releaseDateCache[clean] = parsedMs ?: -1L
            parsedMs
        }

    /** Чарт Deezer для единого блока «Чарты» на Главной. */
    suspend fun fetchChart(limit: Int = 25): List<ExternalCatalogTrack> =
        withContext(Dispatchers.IO) {
            try {
                val safeLimit = limit.coerceIn(1, 50)
                val url = "${apiBaseUrl()}/chart/0/tracks?limit=$safeLimit"
                val response = CustomHttp.get(url, timeoutMs = 8_000)
                if (!response.isSuccess) return@withContext emptyList()
                val data = JSONObject(response.body).optJSONArray("data") ?: return@withContext emptyList()
                buildList {
                    for (i in 0 until data.length()) {
                        val item = data.optJSONObject(i) ?: continue
                        val id = item.optString("id").trim()
                        val title = item.optString("title").trim()
                        val artist = item.optJSONObject("artist")?.optString("name").orEmpty().trim()
                        if (id.isBlank() || title.isBlank()) continue
                        val albumObj = item.optJSONObject("album")
                        val cover =
                            albumObj?.optString("cover_xl")?.takeIf { it.isNotBlank() }
                                ?: albumObj?.optString("cover_big")?.takeIf { it.isNotBlank() }
                        val rawDate =
                            item
                                .optString("release_date")
                                .trim()
                                .ifBlank { albumObj?.optString("release_date")?.trim().orEmpty() }
                        val (relYear, relMs) = parseIsoReleaseDate(rawDate)
                        add(
                            ExternalCatalogTrack(
                                source = "deezer",
                                externalId = "dz_$id",
                                artist = artist,
                                title = title,
                                durationSec = item.optLong("duration", 0L).takeIf { it > 0L },
                                coverUrl = cover,
                                isExplicit = item.optBoolean("explicit_lyrics", false),
                                releaseYear = relYear,
                                releaseDateMs = relMs,
                            ),
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }

    /** Популярные артисты мирового чарта Deezer для карусели артистов на Главной. */
    suspend fun fetchChartArtists(limit: Int = 18): List<ExternalCatalogArtist> =
        withContext(Dispatchers.IO) {
            try {
                val safeLimit = limit.coerceIn(1, 30)
                val url = "${apiBaseUrl()}/chart/0/artists?limit=$safeLimit"
                val response = CustomHttp.get(url, timeoutMs = 6_000)
                if (!response.isSuccess) return@withContext emptyList()
                val data = JSONObject(response.body).optJSONArray("data") ?: return@withContext emptyList()
                buildList {
                    for (i in 0 until data.length()) {
                        val item = data.optJSONObject(i) ?: continue
                        val id = item.optString("id").trim()
                        val name = item.optString("name").trim()
                        if (id.isBlank() || name.isBlank()) continue
                        val pic =
                            item.optString("picture_xl").takeIf { it.isNotBlank() }
                                ?: item.optString("picture_big").takeIf { it.isNotBlank() }
                                ?: item.optString("picture_medium").takeIf { it.isNotBlank() }
                        add(
                            ExternalCatalogArtist(
                                source = "deezer",
                                externalId = "dz_art_$id",
                                name = name,
                                imageUrl = pic,
                            ),
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }

    /** Свежие релизы из альбомного чарта Deezer (развёрнутые в реальные треки с датой релиза). */
    suspend fun fetchNewReleaseTracks(limit: Int = 20): List<ExternalCatalogTrack> =
        withContext(Dispatchers.IO) {
            try {
                val url = "${apiBaseUrl()}/chart/0/albums?limit=18"
                val response = CustomHttp.get(url, timeoutMs = 6_000)
                if (!response.isSuccess) return@withContext emptyList()
                val data = JSONObject(response.body).optJSONArray("data") ?: return@withContext emptyList()

                val albumRefs =
                    buildList {
                        for (i in 0 until minOf(data.length(), 16)) {
                            val alb = data.optJSONObject(i) ?: continue
                            val albId = alb.optString("id").trim()
                            val albTitle = alb.optString("title").trim()
                            if (albId.isBlank() || WaveQualityValidator.isReissueOrCompilationAlbum(albTitle, alb.optString("record_type"))) {
                                continue
                            }
                            val albArtist = alb.optJSONObject("artist")?.optString("name")?.trim().orEmpty()
                            val cover =
                                alb.optString("cover_xl").takeIf { it.isNotBlank() }
                                    ?: alb.optString("cover_big").takeIf { it.isNotBlank() }
                            add(Triple(albId, albArtist, cover))
                        }
                    }

                val cutoffMs = System.currentTimeMillis() - 366L * 24L * 3600L * 1_000L
                val out = mutableListOf<ExternalCatalogTrack>()
                val seen = HashSet<String>()

                for (chunk in albumRefs.chunked(4)) {
                    if (out.size >= limit) break
                    val batchTracks =
                        coroutineScope {
                            chunk.map { (albId, albArtist, fallbackCover) ->
                                async(Dispatchers.IO) {
                                    try {
                                        val albResp = CustomHttp.get("${apiBaseUrl()}/album/$albId", timeoutMs = 3_500)
                                        if (!albResp.isSuccess) return@async emptyList<ExternalCatalogTrack>()
                                        val albRoot = JSONObject(albResp.body)
                                        val fullTitle = albRoot.optString("title").trim()
                                        if (WaveQualityValidator.isReissueOrCompilationAlbum(fullTitle, albRoot.optString("record_type"))) {
                                            return@async emptyList()
                                        }
                                        val (relYear, relMs) = parseIsoReleaseDate(albRoot.optString("release_date"))
                                        if (relMs != null && relMs < cutoffMs) {
                                            return@async emptyList()
                                        }
                                        val cover =
                                            albRoot.optString("cover_xl").takeIf { it.isNotBlank() }
                                                ?: albRoot.optString("cover_big").takeIf { it.isNotBlank() }
                                                ?: fallbackCover
                                        val tracksArr = albRoot.optJSONObject("tracks")?.optJSONArray("data") ?: return@async emptyList()
                                        val picked = mutableListOf<ExternalCatalogTrack>()
                                        for (j in 0 until tracksArr.length()) {
                                            if (picked.size >= 2) break
                                            val tr = tracksArr.optJSONObject(j) ?: continue
                                            val trId = tr.optString("id").trim()
                                            val trTitle = tr.optString("title").trim()
                                            val dur = tr.optLong("duration", 0L)
                                            if (trId.isBlank() || trTitle.isBlank() || dur < 60L) continue
                                            val trArtist = tr.optJSONObject("artist")?.optString("name")?.trim().orEmpty().ifBlank { albArtist }
                                            val track =
                                                ExternalCatalogTrack(
                                                    source = "deezer",
                                                    externalId = "dz_$trId",
                                                    artist = trArtist,
                                                    title = trTitle,
                                                    durationSec = dur,
                                                    coverUrl = cover,
                                                    isExplicit = tr.optBoolean("explicit_lyrics", albRoot.optBoolean("explicit_lyrics", false)),
                                                    releaseYear = relYear,
                                                    releaseDateMs = relMs,
                                                )
                                            if (WaveQualityValidator.isRealCatalogTrack(track)) {
                                                picked.add(track)
                                            }
                                        }
                                        picked
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        emptyList()
                                    }
                                }
                            }.awaitAll().flatten()
                        }
                    for (tr in batchTracks) {
                        if (out.size >= limit) break
                        if (seen.add(tr.externalId)) {
                            out.add(tr)
                        }
                    }
                }
                out
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }

    /** Свежие релизы конкретного артиста для «Радара новинок» и свежей квоты волны. */
    suspend fun fetchArtistRecentReleases(
        artistName: String,
        maxAgeDays: Int = 60,
        limit: Int = 2,
    ): List<ExternalCatalogTrack> =
        withContext(Dispatchers.IO) {
            val cleanArtist = TrackMatcher.cleanSearchTerm(artistName)
            if (cleanArtist.length < 2) return@withContext emptyList()
            try {
                val artistResp =
                    CustomHttp.get(
                        url = "${apiBaseUrl()}/search/artist?q=${CustomHttp.urlEncode(cleanArtist)}&limit=3",
                        timeoutMs = 5_000,
                    )
                if (!artistResp.isSuccess) return@withContext emptyList()
                val artistData = JSONObject(artistResp.body).optJSONArray("data") ?: return@withContext emptyList()
                val normTarget = TrackMatcher.normalize(cleanArtist)
                var artistId: String? = null
                var resolvedName = cleanArtist
                for (i in 0 until artistData.length()) {
                    val obj = artistData.optJSONObject(i) ?: continue
                    val name = obj.optString("name").trim()
                    val normCand = TrackMatcher.normalize(name)
                    if (normCand == normTarget ||
                        (normTarget.length >= 4 && (normCand.contains(normTarget) || normTarget.contains(normCand)))
                    ) {
                        artistId = obj.optString("id").trim().takeIf { it.isNotBlank() }
                        resolvedName = name.ifBlank { cleanArtist }
                        break
                    }
                }
                val id = artistId ?: return@withContext emptyList()

                val albumsResp =
                    CustomHttp.get(
                        url = "${apiBaseUrl()}/artist/$id/albums?limit=12",
                        timeoutMs = 5_000,
                    )
                if (!albumsResp.isSuccess) return@withContext emptyList()
                val albums = JSONObject(albumsResp.body).optJSONArray("data") ?: return@withContext emptyList()

                val cutoffMs = System.currentTimeMillis() - maxAgeDays.toLong() * 24L * 3600L * 1_000L

                val recentAlbums = mutableListOf<Triple<Long, Int?, JSONObject>>()
                for (i in 0 until albums.length()) {
                    val alb = albums.optJSONObject(i) ?: continue
                    val albId = alb.optString("id").trim()
                    val title = alb.optString("title").trim()
                    val releaseStr = alb.optString("release_date").trim()
                    if (albId.isBlank() || title.isBlank() || releaseStr.length < 10) continue
                    val recordType = alb.optString("record_type").trim()
                    if (WaveQualityValidator.isReissueOrCompilationAlbum(title, recordType)) continue
                    val (relYear, releaseMs) = parseIsoReleaseDate(releaseStr)
                    if (releaseMs == null || releaseMs < cutoffMs) continue
                    recentAlbums.add(Triple(releaseMs, relYear, alb))
                }

                val expandedTracks = mutableListOf<ExternalCatalogTrack>()
                for ((releaseMs, relYear, alb) in recentAlbums.sortedByDescending { it.first }.take(limit.coerceAtLeast(2))) {
                    if (expandedTracks.size >= limit) break
                    val albId = alb.optString("id").trim()
                    val cover =
                        alb.optString("cover_xl").takeIf { it.isNotBlank() }
                            ?: alb.optString("cover_big").takeIf { it.isNotBlank() }
                    val tracksResp =
                        try {
                            CustomHttp.get(
                                url = "${apiBaseUrl()}/album/$albId/tracks?limit=8",
                                timeoutMs = 4_000,
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    val trackArr =
                        if (tracksResp?.isSuccess == true) {
                            JSONObject(tracksResp.body).optJSONArray("data")
                        } else {
                            null
                        } ?: continue
                    var addedFromAlbum = 0
                    for (j in 0 until trackArr.length()) {
                        if (expandedTracks.size >= limit || addedFromAlbum >= 2) break
                        val tr = trackArr.optJSONObject(j) ?: continue
                        val trId = tr.optString("id").trim()
                        val trTitle = tr.optString("title").trim()
                        val dur = tr.optLong("duration", 0L)
                        if (trId.isBlank() || trTitle.isBlank() || dur < 60L) continue
                        if (WaveQualityValidator.isSkitOrNonTrack(trTitle, dur)) continue
                        val trArtist = tr.optJSONObject("artist")?.optString("name")?.trim().orEmpty().ifBlank { resolvedName }
                        val candidate =
                            ExternalCatalogTrack(
                                source = "deezer",
                                externalId = "dz_$trId",
                                artist = trArtist,
                                title = trTitle,
                                durationSec = dur,
                                coverUrl = cover,
                                isExplicit = tr.optBoolean("explicit_lyrics", alb.optBoolean("explicit_lyrics", false)),
                                releaseYear = relYear,
                                releaseDateMs = releaseMs,
                            )
                        if (WaveQualityValidator.isRealCatalogTrack(candidate)) {
                            expandedTracks.add(candidate)
                            addedFromAlbum += 1
                        }
                    }
                }
                expandedTracks.take(limit)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
        }

    private suspend fun searchBestCandidate(
        cleanArtist: String,
        cleanTitle: String,
        targetDurationSec: Long?,
    ): DeezerCandidate? =
        try {
            val query = listOf(cleanArtist, cleanTitle).filter { it.isNotBlank() }.joinToString(" ")
            val url = "${apiBaseUrl()}/search/track?q=${CustomHttp.urlEncode(query)}&limit=8"
            val response = CustomHttp.get(url, timeoutMs = 3_500)
            if (!response.isSuccess) {
                null
            } else {
                val data = JSONObject(response.body).optJSONArray("data")
                if (data == null) {
                    null
                } else {
                    val candidates =
                        buildList {
                            for (i in 0 until data.length()) {
                                val item = data.optJSONObject(i) ?: continue
                                val albumObj = item.optJSONObject("album")
                                val cover =
                                    albumObj?.optString("cover_xl")?.takeIf { it.isNotBlank() }
                                        ?: albumObj?.optString("cover_big")?.takeIf { it.isNotBlank() }
                                val rawDate =
                                    item
                                        .optString("release_date")
                                        .trim()
                                        .ifBlank { albumObj?.optString("release_date")?.trim().orEmpty() }
                                val (relYear, relMs) = parseIsoReleaseDate(rawDate)
                                add(
                                    DeezerCandidate(
                                        id = item.optString("id").trim(),
                                        title = item.optString("title").trim(),
                                        artist = item.optJSONObject("artist")?.optString("name").orEmpty().trim(),
                                        duration = item.optLong("duration", 0L),
                                        explicit = item.optBoolean("explicit_lyrics", false),
                                        coverXl = cover,
                                        releaseYear = relYear,
                                        releaseDateMs = relMs,
                                        rank = item.optLong("rank", -1L).takeIf { it > 0L },
                                    ),
                                )
                            }
                        }
                    pickBestDeezerMatch(candidates, cleanArtist, cleanTitle, targetDurationSec)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            Log.d(TAG, "Deezer lookup skipped for $cleanArtist - $cleanTitle: ${error.message}")
            null
        }

    private fun pickBestDeezerMatch(
        candidates: List<DeezerCandidate>,
        targetArtist: String,
        targetTitle: String,
        fallbackDurationSec: Long?,
    ): DeezerCandidate? =
        candidates
            .filter { candidate ->
                candidate.duration > 35L &&
                    !TrackMatcher.hasForbiddenStopWord(
                        requestedTitle = targetTitle,
                        candidateTitle = candidate.title,
                    )
            }.mapNotNull { candidate ->
                val score =
                    TrackMatcher.matchScore(
                        targetArtist = targetArtist,
                        targetTitle = targetTitle,
                        targetDurationSec = fallbackDurationSec,
                        candidateArtist = candidate.artist,
                        candidateTitle = candidate.title,
                        candidateDurationSec = candidate.duration.takeIf { it > 0L },
                    )
                if (score >= 62) candidate to score else null
            }.maxByOrNull { (candidate, score) ->
                score + if (candidate.explicit) 6 else 0
            }?.first

    private fun parseIsoReleaseDate(raw: String?): Pair<Int?, Long?> {
        val clean = raw?.trim().orEmpty()
        if (clean.length < 4) return null to null
        val year = clean.take(4).toIntOrNull()?.takeIf { it in 1900..2100 }
        val ms =
            if (clean.length >= 10) {
                runCatching {
                    SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(clean.take(10))?.time
                }.getOrNull()
            } else {
                null
            }
        return year to ms
    }

    companion object {
        private const val TAG = "DeezerRef"

        private fun apiBaseUrl(): String {
            val host = listOf("api", "deezer", "com").joinToString(".")
            return "https://" + host
        }
    }
}

object TrackMatcher {
    private val stopSubstrings =
        listOf(
            "censored",
            "radio edit",
            "sped up",
            "speed up",
            "slowed",
            "reverb",
            "nightcore",
            "karaoke",
            "instrumental",
            "acoustic",
            "акустика",
            "mashup",
            "мешап",
            "tiktok",
            "bass boosted",
        )

    private val stopWordRegexes =
        listOf(
            "clean",
            "8d",
            "minus",
            "минус",
            "cover",
            "кавер",
            "remix",
            "ремикс",
            "live",
        ).map { word ->
            word to Regex("(?<![a-zа-яё0-9])${Regex.escape(word)}(?![a-zа-яё0-9])")
        }

    private val noiseKeywords =
        listOf(
            "official",
            "video",
            "audio",
            "lyrics",
            "lyric",
            "visualizer",
            "hd",
            "4k",
            "hq",
            "mv",
            "prod.",
            "feat.",
            "ft.",
            "explicit",
            "remaster",
            "remastered",
            "deluxe",
            "bonus",
            "album version",
            "single version",
            "original mix",
        )
    private val bracketRegex = Regex("""\s*[\[(]([^)\]]*)[\])]""")
    private val featRegex = Regex("""\s+(?:feat\.|ft\.|featuring)\s+.*$""", RegexOption.IGNORE_CASE)
    private val nonWordRegex = Regex("""[^\p{L}\p{N}\s]""")
    private val multiSpaceRegex = Regex("""\s+""")

    fun cleanSearchTerm(raw: String): String {
        val withoutNoiseBrackets =
            bracketRegex.replace(raw) { match ->
                val inner = match.groupValues.getOrElse(1) { "" }.lowercase()
                if (noiseKeywords.any { inner.contains(it) }) " " else match.value
            }
        return withoutNoiseBrackets
            .replace(featRegex, "")
            .replace(multiSpaceRegex, " ")
            .trim()
    }

    fun normalize(raw: String): String =
        cleanSearchTerm(raw)
            .lowercase()
            .replace('ё', 'е')
            .replace(nonWordRegex, " ")
            .replace(multiSpaceRegex, " ")
            .trim()

    fun hasForbiddenStopWord(
        requestedTitle: String,
        candidateTitle: String,
    ): Boolean {
        val reqLower = requestedTitle.lowercase()
        val candLower = candidateTitle.lowercase()
        if (stopSubstrings.any { word -> candLower.contains(word) && !reqLower.contains(word) }) {
            return true
        }
        return stopWordRegexes.any { (_, regex) ->
            regex.containsMatchIn(candLower) && !regex.containsMatchIn(reqLower)
        }
    }

    fun isDurationAcceptable(
        targetDurationSec: Long?,
        candidateDurationSec: Long?,
        toleranceSec: Long = 5L,
    ): Boolean {
        if (targetDurationSec == null || targetDurationSec <= 0L) return true
        if (candidateDurationSec == null || candidateDurationSec <= 0L) return false
        return abs(targetDurationSec - candidateDurationSec) <= toleranceSec
    }

    fun matchScore(
        targetArtist: String,
        targetTitle: String,
        targetDurationSec: Long?,
        candidateArtist: String,
        candidateTitle: String,
        candidateDurationSec: Long?,
    ): Int {
        val tTitle = normalize(targetTitle)
        val cTitle = normalize(candidateTitle)
        if (tTitle.isBlank() || cTitle.isBlank()) return 0

        val titleScore = tokenOverlapScore(tTitle, cTitle)
        if (titleScore < 45) return 0

        val tArtist = normalize(targetArtist)
        val cArtist = normalize(candidateArtist)
        val artistScore =
            if (tArtist.isBlank()) {
                30
            } else {
                val direct = tokenOverlapScore(tArtist, cArtist)
                val inTitle = if (tArtist.length >= 4 && cTitle.contains(tArtist)) 50 else 0
                maxOf(direct, inTitle)
            }
        if (tArtist.isNotBlank() && artistScore < 30) return 0

        val durationBonus =
            when {
                targetDurationSec == null || targetDurationSec <= 0L || candidateDurationSec == null || candidateDurationSec <= 0L -> 0
                abs(targetDurationSec - candidateDurationSec) <= 2L -> 25
                abs(targetDurationSec - candidateDurationSec) <= 5L -> 15
                abs(targetDurationSec - candidateDurationSec) <= 9L -> 0
                else -> -45
            }

        return ((titleScore * 0.55) + (artistScore * 0.45)).toInt() + durationBonus
    }

    private fun tokenOverlapScore(
        a: String,
        b: String,
    ): Int {
        if (a == b) return 100
        val minLen = minOf(a.length, b.length)
        if (minLen >= 4 && (a.contains(b) || b.contains(a))) return 85
        val rawA = a.split(' ').filter { it.isNotBlank() }
        val rawB = b.split(' ').filter { it.isNotBlank() }
        val tokensA = rawA.filter { it.length > 1 }.ifEmpty { rawA }.toSet()
        val tokensB = rawB.filter { it.length > 1 }.ifEmpty { rawB }.toSet()
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0
        if (tokensA.size == 1 && tokensA.single() in tokensB) return 85
        if (tokensB.size == 1 && tokensB.single() in tokensA) return 85
        val intersection = tokensA.intersect(tokensB).size
        val union = tokensA.union(tokensB).size
        return (intersection * 100) / union
    }
}
