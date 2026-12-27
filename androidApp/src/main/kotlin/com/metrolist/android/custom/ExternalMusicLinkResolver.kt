package com.metrolist.android.custom

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URLDecoder
import java.util.Locale

/**
 * Распознаёт ссылки Spotify и Apple Music, вставленные в строку поиска Volna,
 * и превращает их в чистый поисковый запрос «Исполнитель Название».
 */
object ExternalMusicLinkResolver {
    private const val SPOTIFY_HOST = "open.spotify.com"
    private const val SPOTIFY_SHORT_HOST = "spotify.link"
    private const val APPLE_MUSIC_HOST = "music.apple.com"
    private const val ITUNES_HOST = "itunes.apple.com"

    private val SPOTIFY_TITLE_SUFFIX = Regex("""\s*[-|–—]\s*(?:song and lyrics by|song by|album by|single by|playlist by)\s+""", RegexOption.IGNORE_CASE)
    private val HTML_TITLE_REGEX = Regex("""<title[^>]*>([^<]{2,220})</title>""", RegexOption.IGNORE_CASE)
    private val OG_TITLE_REGEX = Regex("""property=["']og:title["'][^>]*content=["']([^"']{2,200})["']""", RegexOption.IGNORE_CASE)
    private val OG_DESC_REGEX = Regex("""property=["']og:description["'][^>]*content=["']([^"']{2,260})["']""", RegexOption.IGNORE_CASE)

    fun isSupportedUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true) && !trimmed.startsWith("http://", ignoreCase = true)) {
            return false
        }
        val host = runCatching { Uri.parse(trimmed).host?.lowercase(Locale.US) }.getOrNull().orEmpty()
        return host == SPOTIFY_HOST || host == SPOTIFY_SHORT_HOST || host == APPLE_MUSIC_HOST
    }

    suspend fun resolveSearchQuery(rawUrl: String): String? =
        withContext(Dispatchers.IO) {
            val trimmed = rawUrl.trim()
            val normalized =
                if (trimmed.startsWith("http://", ignoreCase = true)) {
                    "https://" + trimmed.substring(7)
                } else {
                    trimmed
                }
            val uri = runCatching { Uri.parse(normalized) }.getOrNull() ?: return@withContext null
            val host = uri.host?.lowercase(Locale.US).orEmpty()
            try {
                when (host) {
                    SPOTIFY_HOST, SPOTIFY_SHORT_HOST -> resolveSpotify(normalized)
                    APPLE_MUSIC_HOST -> resolveAppleMusic(uri)
                    else -> null
                }?.trim()?.takeIf { it.length >= 2 }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }

    private suspend fun resolveSpotify(url: String): String? {
        // 1. Быстрый официальный oEmbed Spotify (без токена)
        val oembedUrl = "https://$SPOTIFY_HOST/oembed?url=${CustomHttp.urlEncode(url)}"
        val oembedResp = runCatching { CustomHttp.get(oembedUrl, timeoutMs = 4_000) }.getOrNull()
        var oembedTitle: String? = null
        if (oembedResp != null && oembedResp.isSuccess && oembedResp.body.trimStart().startsWith("{")) {
            val obj = runCatching { JSONObject(oembedResp.body) }.getOrNull()
            oembedTitle = obj?.optString("title")?.trim()?.takeIf { it.isNotBlank() }
            val author = obj?.optString("author_name")?.trim()?.takeIf { it.isNotBlank() }
            if (!oembedTitle.isNullOrBlank() && !author.isNullOrBlank()) {
                return "$author $oembedTitle"
            }
        }

        // 2. HTML <title> / og:description Spotify (часто даёт точную пару «Трек — Исполнитель»)
        val pageResp = runCatching { CustomHttp.get(url, timeoutMs = 4_500) }.getOrNull()
        if (pageResp != null && pageResp.isSuccess && pageResp.body.isNotBlank()) {
            val html = pageResp.body
            val rawTitle = HTML_TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)?.let(::decodeHtmlEntities).orEmpty()
            val cleanPageTitle = rawTitle.substringBefore("| Spotify").substringBefore("— Spotify").trim()
            if (cleanPageTitle.isNotBlank()) {
                val parts = SPOTIFY_TITLE_SUFFIX.split(cleanPageTitle, limit = 2)
                if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                    return "${parts[1].trim()} ${parts[0].trim()}"
                }
            }
            val ogTitle = OG_TITLE_REGEX.find(html)?.groupValues?.getOrNull(1)?.let(::decodeHtmlEntities).orEmpty().trim()
            val ogDesc = OG_DESC_REGEX.find(html)?.groupValues?.getOrNull(1)?.let(::decodeHtmlEntities).orEmpty().trim()
            if (ogTitle.isNotBlank() && ogDesc.isNotBlank()) {
                val artistFromDesc = ogDesc.substringBefore("·").substringBefore("•").trim()
                if (artistFromDesc.isNotBlank() && !artistFromDesc.equals("Listen to", ignoreCase = true)) {
                    return "$artistFromDesc $ogTitle"
                }
            }
            if (ogTitle.isNotBlank()) return ogTitle
        }
        return oembedTitle
    }

    private suspend fun resolveAppleMusic(uri: Uri): String? {
        val trackId =
            uri.getQueryParameter("i")?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
        val segments = uri.pathSegments.orEmpty()
        val lastNumeric = segments.lastOrNull()?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
        val lookupId = trackId ?: lastNumeric

        if (!lookupId.isNullOrBlank()) {
            val lookupUrl = "https://$ITUNES_HOST/lookup?id=$lookupId"
            val resp = runCatching { CustomHttp.get(lookupUrl, timeoutMs = 4_000) }.getOrNull()
            if (resp != null && resp.isSuccess && resp.body.trimStart().startsWith("{")) {
                val first =
                    runCatching {
                        JSONObject(resp.body).optJSONArray("results")?.optJSONObject(0)
                    }.getOrNull()
                if (first != null) {
                    val artist = first.optString("artistName").trim()
                    val title =
                        first.optString("trackName").trim().ifBlank {
                            first.optString("collectionName").trim()
                        }
                    val combined = listOf(artist, title).filter { it.isNotBlank() }.joinToString(" ").trim()
                    if (combined.length >= 2) return combined
                }
            }
        }

        // Фолбэк: читаемый slug из URL вида /album/<slug>/<id>
        val slugIndex = segments.indexOfFirst { it == "album" || it == "song" || it == "artist" }
        val rawSlug = if (slugIndex >= 0) segments.getOrNull(slugIndex + 1) else null
        return rawSlug
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            ?.replace('-', ' ')
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.takeIf { it.length >= 2 && !it.all(Char::isDigit) }
    }

    private fun decodeHtmlEntities(raw: String): String =
        raw
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&nbsp;", " ")
            .trim()
}
