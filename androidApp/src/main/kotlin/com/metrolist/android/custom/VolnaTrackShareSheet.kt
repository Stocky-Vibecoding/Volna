@file:OptIn(ExperimentalMaterial3Api::class)

package com.metrolist.android.custom

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import coil3.compose.AsyncImage as CoilAsyncImage
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.metrolist.android.ui.component.AdaptiveModalBottomSheet
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.network.sharedOkHttpClient
import com.metrolist.shared.ui.components.rememberModalSheetState
import com.metrolist.shared.ui.icons.MetrolistIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Глобальное состояние единой шторки шаринга Volna (работает из плеера, волны, поиска и любых списков).
 */
object VolnaTrackShareHostState {
    private val _activeSong = MutableStateFlow<SongItem?>(null)
    val activeSong: StateFlow<SongItem?> = _activeSong.asStateFlow()

    fun open(song: SongItem) {
        _activeSong.value = song
    }

    fun dismiss() {
        _activeSong.value = null
    }
}

data class ShareServiceLink(
    val id: String,
    val label: String,
    val url: String,
    val isDirect: Boolean,
    val accentHex: Long,
)

/**
 * Приватный менеджер шаринга Volna (без сторонних серверов и без следов аккаунта):
 * 1) Отправка аудиофайла (MP3 с очищенными тегами и вшитой обложкой через ID3v2.3);
 * 2) Карточка трека (PNG в цветах обложки) + чистые мультиссылки в одном сообщении;
 * 3) Копирование чистой ссылки для любого выбранного сервиса.
 */
object VolnaTrackShareManager {
    private const val TAG = "VolnaShare"
    private const val SHARED_AUDIO_DIR = "shared_audio"
    private const val SHARED_IMAGES_DIR = "images"
    private const val CLEANUP_MAX_AGE_MS = 60L * 60L * 1_000L
    private const val MAX_SHARE_AUDIO_BYTES = 45L * 1024L * 1024L

    private val downloadClient by lazy {
        sharedOkHttpClient
            .newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun displayArtist(song: SongItem): String =
        (song.canonicalArtists ?: song.artists)
            .joinToString(", ") { it.name }
            .trim()
            .ifBlank { "Неизвестный исполнитель" }

    fun displayTitle(song: SongItem): String =
        (song.canonicalTitle ?: song.title).trim().ifBlank { "Без названия" }

    fun buildServiceLinks(song: SongItem): List<ShareServiceLink> {
        val artist = displayArtist(song)
        val title = displayTitle(song)
        val query = listOf(artist, title).filter { it.isNotBlank() && it != "Неизвестный исполнитель" }.joinToString(" ").trim()
        val enc = urlEncode(query)
        val binding = TrackBindingCache.get(song.id, artist, title)

        val ymId =
            song.id
                .takeIf { it.startsWith("ym_") && !it.startsWith("ym_alb_") }
                ?.removePrefix("ym_")
                ?.substringBefore(':')
                ?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }
                ?: binding?.yandexId?.substringBefore(':')?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }

        val ytId =
            song.id
                .takeIf { it.length == 11 && it.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' } }
                ?: binding?.youtubeId?.takeIf { it.length == 11 }

        val dzId =
            song.id
                .takeIf { it.startsWith("dz_") }
                ?.removePrefix("dz_")
                ?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }
                ?: binding?.deezerId?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }

        return listOf(
            ShareServiceLink(
                id = "yandex",
                label = "Яндекс.Музыка",
                url = if (ymId != null) "https://music.yandex.ru/track/$ymId" else "https://music.yandex.ru/search?text=$enc",
                isDirect = ymId != null,
                accentHex = 0xFFFFCC00,
            ),
            ShareServiceLink(
                id = "vk",
                label = "ВКонтакте",
                url = "https://vk.com/audio?q=$enc",
                isDirect = false,
                accentHex = 0xFF4C9EFF,
            ),
            ShareServiceLink(
                id = "ytm",
                label = "YouTube Music",
                url = if (ytId != null) "https://music.youtube.com/watch?v=$ytId" else "https://music.youtube.com/search?q=$enc",
                isDirect = ytId != null,
                accentHex = 0xFFFF4E45,
            ),
            ShareServiceLink(
                id = "soundcloud",
                label = "SoundCloud",
                url = "https://soundcloud.com/search/sounds?q=$enc",
                isDirect = false,
                accentHex = 0xFFFF7700,
            ),
            ShareServiceLink(
                id = "spotify",
                label = "Spotify",
                url = "https://open.spotify.com/search/$enc",
                isDirect = false,
                accentHex = 0xFF1ED760,
            ),
            ShareServiceLink(
                id = "deezer",
                label = "Deezer",
                url = if (dzId != null) "https://www.deezer.com/track/$dzId" else "https://www.deezer.com/search/$enc",
                isDirect = dzId != null,
                accentHex = 0xFFA238FF,
            ),
        )
    }

    fun buildMultiLinkText(song: SongItem): String {
        val artist = displayArtist(song)
        val title = displayTitle(song)
        val links = buildServiceLinks(song)
        return buildString {
            append("$artist — $title\n\n")
            append("Открыть в удобном сервисе:\n")
            links.forEach { link ->
                append("• ${link.label}: ${link.url}\n")
            }
        }.trimEnd()
    }

    fun copyToClipboard(
        context: Context,
        label: String,
        text: String,
    ) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("Volna", text))
        Toast.makeText(context, label, Toast.LENGTH_SHORT).show()
    }

    /**
     * Генерирует красивую PNG-карточку трека в цветах обложки и открывает шаринг
     * вместе с подписью со всеми чистыми ссылками (в Telegram/WhatsApp уходит одним постом!).
     */
    suspend fun shareTrackCardWithLinks(
        context: Context,
        song: SongItem,
    ): Result<Unit> =
        runCatching {
            val appCtx = context.applicationContext
            val coverBmp = loadCoverBitmap(appCtx, song)
            val cardBmp = withContext(Dispatchers.Default) { renderTrackShareCard(song, coverBmp) }
            val uri =
                withContext(Dispatchers.IO) {
                    val dir = File(appCtx.cacheDir, SHARED_IMAGES_DIR).apply { mkdirs() }
                    cleanupOldFiles(dir)
                    val outFile = File(dir, "volna_card_${System.currentTimeMillis()}.png")
                    FileOutputStream(outFile).use { fos ->
                        check(cardBmp.compress(Bitmap.CompressFormat.PNG, 96, fos)) { "PNG encode failed" }
                    }
                    cardBmp.recycle()
                    FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.fileprovider", outFile)
                }
            val caption = buildMultiLinkText(song)
            val sendIntent =
                Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_TEXT, caption)
                    putExtra(Intent.EXTRA_SUBJECT, "${displayArtist(song)} — ${displayTitle(song)}")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            val chooser =
                Intent.createChooser(sendIntent, "Поделиться карточкой").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            withContext(Dispatchers.Main) {
                context.startActivity(chooser)
            }
        }

    /**
     * Подготавливает чистый аудиофайл трека (из кэша или докачивает через гибридный резолвер),
     * вычищает лишние скрытые теги, вшивает название/артиста/альбом/обложку в ID3v2.3 (для MP3)
     * и открывает системный шаринг аудиофайла.
     */
    suspend fun shareFullAudioFile(
        context: Context,
        song: SongItem,
        onProgressText: (String) -> Unit = {},
    ): Result<Unit> =
        runCatching {
            val appCtx = context.applicationContext
            val artist = displayArtist(song)
            val title = displayTitle(song)
            val album = song.album?.name?.trim().orEmpty()

            onProgressText("Ищу локальный файл…")
            val (rawFile, detectedMime, isTempRaw) =
                withContext(Dispatchers.IO) {
                    val local = CustomMediaCacheManager.findLocalAudioFile(song.id)
                    if (local != null) {
                        Triple(local.first, local.second, false)
                    } else {
                        withContext(Dispatchers.Main) { onProgressText("Загружаю трек…") }
                        val resource =
                            HybridStreamResolver.resolveDirectForCache(song)
                                ?: error("Не удалось получить прямой аудиофайл для этого трека")
                        val dir = File(appCtx.cacheDir, SHARED_AUDIO_DIR).apply { mkdirs() }
                        val tmpRaw = File(dir, "raw_${System.currentTimeMillis()}.bin")
                        val reqBuilder = Request.Builder().url(resource.url).get()
                        resource.headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                        downloadClient.newCall(reqBuilder.build()).execute().use { resp ->
                            check(resp.isSuccessful) { "Ошибка загрузки трека (HTTP ${resp.code})" }
                            val body = resp.body ?: error("Пустой ответ при загрузке трека")
                            val contentLen = body.contentLength()
                            check(contentLen <= MAX_SHARE_AUDIO_BYTES) { "Файл слишком большой для отправки (>45 МБ)" }
                            FileOutputStream(tmpRaw).use { out ->
                                val buf = ByteArray(32 * 1024)
                                var written = 0L
                                body.byteStream().use { input ->
                                    while (true) {
                                        val n = input.read(buf)
                                        if (n <= 0) break
                                        written += n
                                        check(written <= MAX_SHARE_AUDIO_BYTES) { "Файл слишком большой для отправки (>45 МБ)" }
                                        out.write(buf, 0, n)
                                    }
                                }
                            }
                        }
                        check(tmpRaw.length() > 16_384L) { "Файл трека оказался пустым" }
                        Triple(tmpRaw, resource.mimeType, true)
                    }
                }

            val uriAndMime =
                try {
                    withContext(Dispatchers.Main) { onProgressText("Вшиваю обложку и чистые теги…") }
                    val coverBmp = loadCoverBitmap(appCtx, song)
                    withContext(Dispatchers.IO) {
                        val dir = File(appCtx.cacheDir, SHARED_AUDIO_DIR).apply { mkdirs() }
                        cleanupOldFiles(dir)
                        check(rawFile.length() <= MAX_SHARE_AUDIO_BYTES) { "Файл слишком большой для отправки (>45 МБ)" }
                        val headerProbe = ByteArray(16)
                        val probeLen = rawFile.inputStream().use { it.read(headerProbe) }.coerceAtLeast(0)
                        val isMp3 = isMp3Data(headerProbe.copyOf(probeLen), detectedMime)
                        val safeBaseName = sanitizeFileName("$artist - $title")
                        val (outFile, shareMime) =
                            if (isMp3) {
                                val bytes = rawFile.readBytes()
                                val coverJpeg = coverBmp?.let { encodeCoverJpeg(it) }
                                val stripped = stripExistingId3Tags(bytes)
                                val id3Header = buildCleanId3v23Tag(title = title, artist = artist, album = album, coverJpeg = coverJpeg)
                                val target = File(dir, "$safeBaseName.mp3")
                                FileOutputStream(target).use { fos ->
                                    fos.write(id3Header)
                                    fos.write(stripped)
                                }
                                target to "audio/mpeg"
                            } else {
                                val ext =
                                    when {
                                        detectedMime?.contains("mp4", true) == true ||
                                            detectedMime?.contains("aac", true) == true -> "m4a"
                                        detectedMime?.contains("ogg", true) == true ||
                                            detectedMime?.contains("opus", true) == true -> "ogg"
                                        detectedMime?.contains("flac", true) == true -> "flac"
                                        else -> "m4a"
                                    }
                                val target = File(dir, "$safeBaseName.$ext")
                                rawFile.inputStream().use { input ->
                                    FileOutputStream(target).use { fos ->
                                        input.copyTo(fos)
                                    }
                                }
                                target to (detectedMime?.substringBefore(';')?.takeIf { it.startsWith("audio/") } ?: "audio/*")
                            }
                        val uri = FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.fileprovider", outFile)
                        uri to shareMime
                    }
                } finally {
                    if (isTempRaw) runCatching { rawFile.delete() }
                }

            val sendIntent =
                Intent(Intent.ACTION_SEND).apply {
                    type = uriAndMime.second
                    putExtra(Intent.EXTRA_STREAM, uriAndMime.first)
                    putExtra(Intent.EXTRA_SUBJECT, "$artist — $title")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            val chooser =
                Intent.createChooser(sendIntent, "Отправить трек").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            withContext(Dispatchers.Main) {
                context.startActivity(chooser)
            }
        }

    private suspend fun loadCoverBitmap(
        context: Context,
        song: SongItem,
    ): Bitmap? =
        withContext(Dispatchers.IO) {
            val coverUrl =
                ResolverDiagnostics.hdCoverFor(song.id)
                    ?: TrackBindingCache.getCoverByVideoId(song.id)
                    ?: song.thumbnail?.takeUnless { CustomMascotAssets.isFallbackCoverUri(it) }
            if (!coverUrl.isNullOrBlank()) {
                val res =
                    runCatching {
                        val req =
                            ImageRequest
                                .Builder(context)
                                .data(coverUrl)
                                .size(640)
                                .allowHardware(false)
                                .build()
                        (context.imageLoader.execute(req) as? SuccessResult)?.image?.toBitmap()
                    }.getOrNull()
                if (res != null) return@withContext res
            }
            runCatching {
                BitmapFactory.decodeResource(context.resources, com.metrolist.android.R.drawable.volna_track_cover)
            }.getOrNull()
        }

    private fun renderTrackShareCard(
        song: SongItem,
        coverBitmap: Bitmap?,
    ): Bitmap {
        val w = 1080
        val h = 1350
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        val accentColor = extractAccentColor(coverBitmap)
        val bgTop = blendRgb(accentColor, 0xFF0A0D14.toInt(), 0.56f)
        val bgMid = blendRgb(accentColor, 0xFF080B12.toInt(), 0.78f)
        val bgBottom = 0xFF06080E.toInt()

        val bgPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader =
                    LinearGradient(
                        0f,
                        0f,
                        w.toFloat(),
                        h.toFloat(),
                        intArrayOf(bgTop, bgMid, bgBottom),
                        floatArrayOf(0f, 0.52f, 1f),
                        Shader.TileMode.CLAMP,
                    )
            }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        // Внутренняя стеклянная карточка
        val cardRect = RectF(64f, 84f, w - 64f, h - 84f)
        val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26FFFFFF }
        val cardFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x7A101522 }
        canvas.drawRoundRect(cardRect, 56f, 56f, cardFill)
        cardPaint.style = Paint.Style.STROKE
        cardPaint.strokeWidth = 2.5f
        canvas.drawRoundRect(cardRect, 56f, 56f, cardPaint)

        // Обложка по центру
        val coverSize = 760f
        val coverLeft = (w - coverSize) / 2f
        val coverTop = 160f
        val coverRect = RectF(coverLeft, coverTop, coverLeft + coverSize, coverTop + coverSize)
        if (coverBitmap != null) {
            val saved = canvas.save()
            val clipPath = android.graphics.Path().apply { addRoundRect(coverRect, 44f, 44f, android.graphics.Path.Direction.CW) }
            canvas.clipPath(clipPath)
            val srcSize = minOf(coverBitmap.width, coverBitmap.height)
            val srcX = (coverBitmap.width - srcSize) / 2
            val srcY = (coverBitmap.height - srcSize) / 2
            val srcRect = android.graphics.Rect(srcX, srcY, srcX + srcSize, srcY + srcSize)
            canvas.drawBitmap(coverBitmap, srcRect, coverRect, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            canvas.restoreToCount(saved)
        } else {
            val ph = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1A2234.toInt() }
            canvas.drawRoundRect(coverRect, 44f, 44f, ph)
        }

        // Название трека
        val textLeft = 112f
        val maxTextW = (w - 224).coerceAtLeast(400)
        val titlePaint =
            TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                textSize = 54f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
        val titleText = displayTitle(song)
        val titleLayout = buildStaticLayout(titleText, titlePaint, maxTextW, maxLines = 2)
        canvas.save()
        canvas.translate(textLeft, coverRect.bottom + 54f)
        titleLayout.draw(canvas)
        canvas.restore()

        // Исполнитель
        val artistPaint =
            TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xCCF0F4FF.toInt()
                textSize = 36f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            }
        val artistText = displayArtist(song)
        val artistLayout = buildStaticLayout(artistText, artistPaint, maxTextW, maxLines = 1)
        canvas.save()
        canvas.translate(textLeft, coverRect.bottom + 54f + titleLayout.height + 16f)
        artistLayout.draw(canvas)
        canvas.restore()

        // Нижняя строка брендинга Volna
        val footerY = cardRect.bottom - 52f
        val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = blendRgb(accentColor, 0xFF4FA8FF.toInt(), 0.45f) }
        val pillRect = RectF(textLeft, footerY - 38f, textLeft + 188f, footerY + 14f)
        canvas.drawRoundRect(pillRect, 26f, 26f, pillPaint)
        val brandPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF071022.toInt()
                textSize = 26f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
        canvas.drawText("VOLNA", pillRect.centerX(), pillRect.centerY() + 9f, brandPaint)

        val hintPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0x99DDE6FF.toInt()
                textSize = 24f
                textAlign = Paint.Align.RIGHT
            }
        canvas.drawText("Ссылки на все сервисы ниже", cardRect.right - 48f, footerY - 3f, hintPaint)

        return out
    }

    @Suppress("DEPRECATION")
    private fun buildStaticLayout(
        text: String,
        paint: TextPaint,
        width: Int,
        maxLines: Int,
    ): StaticLayout {
        val trimmed =
            if (text.length > 90) text.take(88).trimEnd() + "…" else text
        return StaticLayout.Builder
            .obtain(trimmed, 0, trimmed.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setMaxLines(maxLines)
            .setEllipsize(android.text.TextUtils.TruncateAt.END)
            .build()
    }

    private fun extractAccentColor(bitmap: Bitmap?): Int {
        if (bitmap == null || bitmap.width <= 0 || bitmap.height <= 0) return 0xFF3E68FF.toInt()
        return runCatching {
            val scaled = Bitmap.createScaledBitmap(bitmap, 16, 16, true)
            var rSum = 0L
            var gSum = 0L
            var bSum = 0L
            var count = 0L
            for (y in 0 until scaled.height) {
                for (x in 0 until scaled.width) {
                    val px = scaled.getPixel(x, y)
                    val r = (px shr 16) and 0xFF
                    val g = (px shr 8) and 0xFF
                    val b = px and 0xFF
                    val maxC = maxOf(r, g, b)
                    val minC = minOf(r, g, b)
                    val weight = if (maxC - minC > 24) 3L else 1L
                    rSum += r * weight
                    gSum += g * weight
                    bSum += b * weight
                    count += weight
                }
            }
            if (scaled !== bitmap) scaled.recycle()
            if (count == 0L) {
                0xFF3E68FF.toInt()
            } else {
                val r = (rSum / count).toInt().coerceIn(28, 230)
                val g = (gSum / count).toInt().coerceIn(28, 230)
                val b = (bSum / count).toInt().coerceIn(36, 240)
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }.getOrDefault(0xFF3E68FF.toInt())
    }

    private fun blendRgb(
        from: Int,
        to: Int,
        ratioTo: Float,
    ): Int {
        val inv = 1f - ratioTo
        val r = (((from shr 16) and 0xFF) * inv + ((to shr 16) and 0xFF) * ratioTo).toInt().coerceIn(0, 255)
        val g = (((from shr 8) and 0xFF) * inv + ((to shr 8) and 0xFF) * ratioTo).toInt().coerceIn(0, 255)
        val b = ((from and 0xFF) * inv + (to and 0xFF) * ratioTo).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun encodeCoverJpeg(bitmap: Bitmap): ByteArray? =
        runCatching {
            val side = minOf(bitmap.width, bitmap.height)
            val cropped =
                if (bitmap.width != bitmap.height && side > 0) {
                    Bitmap.createBitmap(bitmap, (bitmap.width - side) / 2, (bitmap.height - side) / 2, side, side)
                } else {
                    bitmap
                }
            val scaled =
                if (cropped.width > 512) {
                    Bitmap.createScaledBitmap(cropped, 512, 512, true)
                } else {
                    cropped
                }
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 86, baos)
            if (scaled !== cropped) scaled.recycle()
            if (cropped !== bitmap) cropped.recycle()
            baos.toByteArray()
        }.getOrNull()

    private fun isMp3Data(
        bytes: ByteArray,
        mimeType: String?,
    ): Boolean {
        if (bytes.size < 16) return false
        // MP4/M4A ftyp box or Ogg/FLAC/WebM
        if (bytes.size >= 8 && bytes[4] == 'f'.code.toByte() && bytes[5] == 't'.code.toByte() && bytes[6] == 'y'.code.toByte() && bytes[7] == 'p'.code.toByte()) {
            return false
        }
        if (bytes[0] == 'O'.code.toByte() && bytes[1] == 'g'.code.toByte() && bytes[2] == 'g'.code.toByte() && bytes[3] == 'S'.code.toByte()) {
            return false
        }
        if (bytes[0] == 'f'.code.toByte() && bytes[1] == 'L'.code.toByte() && bytes[2] == 'a'.code.toByte() && bytes[3] == 'C'.code.toByte()) {
            return false
        }
        if (bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() && bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte()) {
            return false
        }
        if (bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) return true
        if ((bytes[0].toInt() and 0xFF) == 0xFF && (bytes[1].toInt() and 0xE0) == 0xE0) return true
        return mimeType?.contains("mpeg", ignoreCase = true) == true
    }

    /** Удаляет старые ID3v2-теги в начале и ID3v1 в конце MP3 (чтобы не утекали лишние комментарии и метки). */
    private fun stripExistingId3Tags(bytes: ByteArray): ByteArray {
        var start = 0
        while (start + 10 <= bytes.size &&
            bytes[start] == 'I'.code.toByte() &&
            bytes[start + 1] == 'D'.code.toByte() &&
            bytes[start + 2] == '3'.code.toByte()
        ) {
            val tagSize =
                ((bytes[start + 6].toInt() and 0x7F) shl 21) or
                    ((bytes[start + 7].toInt() and 0x7F) shl 14) or
                    ((bytes[start + 8].toInt() and 0x7F) shl 7) or
                    (bytes[start + 9].toInt() and 0x7F)
            val footerSize = if ((bytes[start + 5].toInt() and 0x10) != 0) 10 else 0
            val next = start + 10 + tagSize + footerSize
            if (next <= start || next > bytes.size) break
            start = next
        }
        var end = bytes.size
        if (end - start > 128 &&
            bytes[end - 128] == 'T'.code.toByte() &&
            bytes[end - 127] == 'A'.code.toByte() &&
            bytes[end - 126] == 'G'.code.toByte()
        ) {
            end -= 128
        }
        return if (start == 0 && end == bytes.size) bytes else bytes.copyOfRange(start, end)
    }

    /** Формирует минималистичный чистый ID3v2.3 заголовок (UTF-16LE + JPEG-обложка). */
    private fun buildCleanId3v23Tag(
        title: String,
        artist: String,
        album: String,
        coverJpeg: ByteArray?,
    ): ByteArray {
        val frames = ByteArrayOutputStream()
        fun writeTextFrame(
            frameId: String,
            value: String,
        ) {
            if (value.isBlank()) return
            val payload = ByteArrayOutputStream()
            payload.write(1) // UTF-16 with BOM
            payload.write(0xFF)
            payload.write(0xFE)
            payload.write(value.toByteArray(Charsets.UTF_16LE))
            val data = payload.toByteArray()
            frames.write(frameId.toByteArray(Charsets.ISO_8859_1))
            writeInt32BE(frames, data.size)
            frames.write(0)
            frames.write(0)
            frames.write(data)
        }

        writeTextFrame("TIT2", title)
        writeTextFrame("TPE1", artist)
        if (album.isNotBlank()) writeTextFrame("TALB", album)

        if (coverJpeg != null && coverJpeg.isNotEmpty()) {
            val payload = ByteArrayOutputStream()
            payload.write(0) // ISO-8859-1 description
            payload.write("image/jpeg".toByteArray(Charsets.ISO_8859_1))
            payload.write(0) // null terminator
            payload.write(3) // Front cover
            payload.write(0) // empty description null terminator
            payload.write(coverJpeg)
            val data = payload.toByteArray()
            frames.write("APIC".toByteArray(Charsets.ISO_8859_1))
            writeInt32BE(frames, data.size)
            frames.write(0)
            frames.write(0)
            frames.write(data)
        }

        val body = frames.toByteArray()
        val header = ByteArrayOutputStream(10 + body.size)
        header.write("ID3".toByteArray(Charsets.ISO_8859_1))
        header.write(3) // ID3v2.3
        header.write(0)
        header.write(0)
        val size = body.size
        header.write((size ushr 21) and 0x7F)
        header.write((size ushr 14) and 0x7F)
        header.write((size ushr 7) and 0x7F)
        header.write(size and 0x7F)
        header.write(body)
        return header.toByteArray()
    }

    private fun writeInt32BE(
        out: ByteArrayOutputStream,
        value: Int,
    ) {
        out.write((value ushr 24) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun sanitizeFileName(raw: String): String =
        raw
            .replace(Regex("""[\\/:*?"<>|]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(80)
            .ifBlank { "Volna_Track" }

    private fun cleanupOldFiles(dir: File) {
        val cutoff = System.currentTimeMillis() - CLEANUP_MAX_AGE_MS
        dir.listFiles()?.forEach { file ->
            if (file.isFile && file.lastModified() < cutoff) {
                runCatching { file.delete() }
            }
        }
    }

    private fun urlEncode(value: String): String =
        runCatching { URLEncoder.encode(value, "UTF-8") }.getOrDefault(value)
}

@Composable
fun VolnaGlobalShareHost() {
    val activeSong by VolnaTrackShareHostState.activeSong.collectAsState()
    val song = activeSong ?: return
    val sheetState =
        rememberModalSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
    AdaptiveModalBottomSheet(
        onDismissRequest = VolnaTrackShareHostState::dismiss,
        sheetState = sheetState,
    ) {
        VolnaTrackShareSheetContent(
            song = song,
            onDismiss = VolnaTrackShareHostState::dismiss,
        )
    }
}

@Composable
private fun VolnaTrackShareSheetContent(
    song: SongItem,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val artist = remember(song) { VolnaTrackShareManager.displayArtist(song) }
    val title = remember(song) { VolnaTrackShareManager.displayTitle(song) }
    val links = remember(song) { VolnaTrackShareManager.buildServiceLinks(song) }
    val coverUrl =
        remember(song) {
            ResolverDiagnostics.hdCoverFor(song.id)
                ?: TrackBindingCache.getCoverByVideoId(song.id)
                ?: song.thumbnail
                ?: CustomMascotAssets.fallbackCoverUri
        }
    val hasCachedAudio = remember(song.id) { CustomMediaCacheManager.hasLocalFileFast(song.id) }

    var isBusy by remember { mutableStateOf(false) }
    var busyMessage by remember { mutableStateOf<String?>(null) }
    var showCopyMenu by remember { mutableStateOf(false) }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Шапка с обложкой и треком
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            CoilAsyncImage(
                model = coverUrl,
                contentDescription = title,
                contentScale = ContentScale.Crop,
                modifier =
                    Modifier
                        .size(58.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = artist,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (isBusy && !busyMessage.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(
                        text = busyMessage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
        }

        // 1. Поделиться всем треком (аудиофайл с обложкой и чистыми тегами)
        ShareActionCard(
            icon = MetrolistIcons.Outlined.MusicNote,
            accent = Color(0xFF4DD0E1),
            title = "Отправить весь трек (MP3)",
            subtitle =
                if (hasCachedAudio) {
                    "Из кэша • чистые теги и обложка — играет прямо в чате"
                } else {
                    "Скачает файл, очистит лишние теги и вошьёт обложку"
                },
            enabled = !isBusy,
            onClick = {
                isBusy = true
                busyMessage = "Готовлю аудиофайл…"
                scope.launch {
                    try {
                        VolnaTrackShareManager
                            .shareFullAudioFile(
                                context = context,
                                song = song,
                                onProgressText = { busyMessage = it },
                            ).onSuccess {
                                onDismiss()
                            }.onFailure { err ->
                                Log.w("VolnaShare", "Audio share failed: ${err.message}")
                                Toast.makeText(
                                    context,
                                    err.message ?: "Не удалось подготовить аудиофайл",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                    } catch (e: CancellationException) {
                        throw e
                    } finally {
                        isBusy = false
                        busyMessage = null
                    }
                }
            },
        )

        // 2. Карточка + мультиссылки в одном сообщении
        ShareActionCard(
            icon = MetrolistIcons.Outlined.Palette,
            accent = Color(0xFFB388FF),
            title = "Карточка и ссылки на сервисы",
            subtitle = "Красивая картинка с обложкой + выбор сервиса в подписи",
            enabled = !isBusy,
            onClick = {
                isBusy = true
                busyMessage = "Рисую карточку трека…"
                scope.launch {
                    try {
                        VolnaTrackShareManager
                            .shareTrackCardWithLinks(context, song)
                            .onSuccess { onDismiss() }
                            .onFailure { err ->
                                Toast.makeText(
                                    context,
                                    err.message ?: "Не удалось создать карточку",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                    } catch (e: CancellationException) {
                        throw e
                    } finally {
                        isBusy = false
                        busyMessage = null
                    }
                }
            },
        )

        // 3. Кнопка с раскрывающимся подменю выбора источника для копирования ссылки
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border =
                if (showCopyMenu) {
                    BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
                } else {
                    null
                },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !isBusy) { showCopyMenu = !showCopyMenu }
                            .padding(horizontal = 14.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Box(
                        modifier =
                            Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF81C784).copy(alpha = 0.16f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = MetrolistIcons.Outlined.Language,
                            contentDescription = null,
                            tint = Color(0xFF81C784),
                            modifier = Modifier.size(21.dp),
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "Скопировать ссылку",
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "Выбери сервис • чистые ссылки без трекеров",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector =
                            if (showCopyMenu) {
                                MetrolistIcons.Outlined.KeyboardArrowUp
                            } else {
                                MetrolistIcons.Outlined.KeyboardArrowDown
                            },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                AnimatedVisibility(
                    visible = showCopyMenu,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                        // Скопировать все ссылки разом
                        Row(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        VolnaTrackShareManager.copyToClipboard(
                                            context = context,
                                            label = "Скопированы ссылки на все сервисы",
                                            text = VolnaTrackShareManager.buildMultiLinkText(song),
                                        )
                                        onDismiss()
                                    }.padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "Все сервисы списком",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = "мультиссылка",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        links.forEach { item ->
                            HorizontalDivider(
                                modifier = Modifier.padding(horizontal = 16.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f),
                            )
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            VolnaTrackShareManager.copyToClipboard(
                                                context = context,
                                                label = "Ссылка ${item.label} скопирована",
                                                text = item.url,
                                            )
                                            onDismiss()
                                        }.padding(horizontal = 16.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Box(
                                        modifier =
                                            Modifier
                                                .size(9.dp)
                                                .clip(RoundedCornerShape(999.dp))
                                                .background(Color(item.accentHex)),
                                    )
                                    Text(
                                        text = item.label,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                }
                                Text(
                                    text = if (item.isDirect) "прямая" else "поиск",
                                    style = MaterialTheme.typography.labelSmall,
                                    color =
                                        if (item.isDirect) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
    }
}

@Composable
private fun ShareActionCard(
    icon: ImageVector,
    accent: Color,
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier =
                    Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(accent.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(21.dp),
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = MetrolistIcons.Outlined.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
