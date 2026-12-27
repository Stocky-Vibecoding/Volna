@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package com.metrolist.android.custom

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import coil3.compose.AsyncImage as CoilAsyncImage
import com.metrolist.android.playback.LocalPlayerConnection
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.model.ArtistTiny
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.SongLikeState
import com.metrolist.shared.ui.icons.MetrolistIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import org.koin.compose.koinInject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

enum class VolnaStatsPeriod(
    val label: String,
    val receiptLabel: String,
    val windowDays: Int?,
) {
    WEEK("7 дней", "ЗА 7 ДНЕЙ", 7),
    MONTH("30 дней", "ЗА 30 ДНЕЙ", 30),
    ALL("Всё время", "ЗА ВСЁ ВРЕМЯ", null),
}

data class VolnaTopTrackStat(
    val key: String,
    val title: String,
    val artist: String,
    val plays: Int,
    val totalSec: Long,
    val coverUrl: String?,
    val songItem: SongItem,
)

data class VolnaTopArtistStat(
    val key: String,
    val name: String,
    val plays: Int,
    val totalSec: Long,
)

data class VolnaTasteArtistItem(
    val key: String,
    val displayName: String,
    val score: Double,
    val likes: Int,
    val completes: Int,
    val isLowWeight: Boolean,
)

data class VolnaStatsSnapshot(
    val totalPlays: Int = 0,
    val totalDurationSec: Long = 0L,
    val uniqueArtists: Int = 0,
    val streakDays: Int = 0,
    val hourlyCounts: IntArray = IntArray(24),
    val peakHour: Int = 18,
    val peakLabel: String = "Вечерний вайб",
    val topTracks: List<VolnaTopTrackStat> = emptyList(),
    val topArtists: List<VolnaTopArtistStat> = emptyList(),
)

/**
 * Приватная локальная статистика Volna (100% на устройстве, без отправки данных на серверы):
 * учитывает все сервисы (Яндекс, VK, YouTube Music, SoundCloud, Telegram), строит график часов пик,
 * показывает 3-оконный профиль вкуса Wave 2.0 и генерирует анонимный «Чек прослушиваний» (PNG).
 */
@Composable
fun VolnaStatsScreen(
    onNavigateBack: () -> Unit,
    bottomPadding: Dp = 0.dp,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val playerConnection = LocalPlayerConnection.current
    val configStore: CustomConfigStore = koinInject()
    val database: MusicDatabase = koinInject()

    val cfg by configStore.config.collectAsState()
    val scrobbleCount by LocalScrobbleHistory.countFlow.collectAsState()

    var selectedPeriod by remember { mutableStateOf(VolnaStatsPeriod.WEEK) }
    var snapshot by remember { mutableStateOf(VolnaStatsSnapshot()) }
    var historyPaused by remember { mutableStateOf(Settings.shared.pauseListenHistory) }
    var showResetDialog by remember { mutableStateOf(false) }
    var isSharingReceipt by remember { mutableStateOf(false) }
    var refreshNonce by remember { mutableStateOf(0) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    historyPaused = Settings.shared.pauseListenHistory
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(selectedPeriod, scrobbleCount, refreshNonce) {
        snapshot =
            withContext(Dispatchers.IO) {
                computeStatsSnapshot(
                    period = selectedPeriod,
                    database = database,
                )
            }
    }

    val tasteProfile =
        remember(cfg.localArtistStats, cfg.artistReputation, refreshNonce) {
            val now = System.currentTimeMillis()
            cfg.localArtistStats.entries
                .asSequence()
                .mapNotNull { (norm, stat) ->
                    val rep = cfg.artistReputation[norm]
                    if (rep?.isAutoMuted == true) return@mapNotNull null
                    val score = WaveTasteModel.computeArtistScore(stat, rep, now)
                    if (score <= 0.5) return@mapNotNull null
                    VolnaTasteArtistItem(
                        key = norm,
                        displayName = stat.displayName.ifBlank { norm },
                        score = score,
                        likes = stat.likes,
                        completes = stat.completes,
                        isLowWeight = rep?.isLowWeight == true,
                    )
                }.sortedByDescending { it.score }
                .take(8)
                .toList()
        }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "Статистика и вкус",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "100% локально на устройстве",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(MetrolistIcons.AutoMirrored.Filled.ArrowBack, contentDescription = "Назад")
                    }
                },
                actions = {
                    IconButton(
                        enabled = !isSharingReceipt && snapshot.totalPlays > 0,
                        onClick = {
                            isSharingReceipt = true
                            scope.launch {
                                try {
                                    shareStatsReceiptPng(context, selectedPeriod, snapshot)
                                        .onFailure { err ->
                                            Toast.makeText(
                                                context,
                                                err.message ?: "Не удалось создать чек",
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        }
                                } finally {
                                    isSharingReceipt = false
                                }
                            }
                        },
                    ) {
                        Icon(MetrolistIcons.Outlined.Share, contentDescription = "Поделиться чеком")
                    }
                    IconButton(onClick = { showResetDialog = true }) {
                        Icon(MetrolistIcons.Outlined.Delete, contentDescription = "Сбросить статистику")
                    }
                },
                colors =
                    TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding =
                PaddingValues(
                    top = innerPadding.calculateTopPadding() + 8.dp,
                    bottom = 28.dp + bottomPadding,
                    start = 16.dp,
                    end = 16.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Быстрая плашка приватности (Инкогнито / Пауза истории)
            item("privacy_banner") {
                Surface(
                    onClick = {
                        val next = !historyPaused
                        historyPaused = next
                        Settings.shared.pauseListenHistory = next
                        Toast.makeText(
                            context,
                            if (next) "Инкогнито включён: прослушивания не записываются" else "Запись статистики возобновлена",
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                    shape = RoundedCornerShape(18.dp),
                    color =
                        if (historyPaused) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                    border =
                        if (historyPaused) {
                            BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
                        } else {
                            null
                        },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = if (historyPaused) MetrolistIcons.Filled.VisibilityOff else MetrolistIcons.Outlined.Security,
                            contentDescription = null,
                            tint = if (historyPaused) MaterialTheme.colorScheme.primary else Color(0xFF4DD0E1),
                            modifier = Modifier.size(22.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (historyPaused) "Режим инкогнито активен" else "Режим инкогнито (пауза истории)",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text =
                                    if (historyPaused) {
                                        "Прослушивания и вкус не сохраняются • нажми, чтобы выключить"
                                    } else {
                                        "Включи, если даёшь телефон другу или слушаешь фон — история на паузе"
                                    },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // Переключатель периода
            item("period_chips") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    VolnaStatsPeriod.entries.forEach { period ->
                        FilterChip(
                            selected = selectedPeriod == period,
                            onClick = { selectedPeriod = period },
                            label = { Text(period.label) },
                        )
                    }
                }
            }

            // Сводная сетка 2x2
            item("summary_grid") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        StatMetricCard(
                            label = "Время в музыке",
                            value = formatDurationCompact(snapshot.totalDurationSec),
                            accent = Color(0xFF64B5F6),
                            modifier = Modifier.weight(1f),
                        )
                        StatMetricCard(
                            label = "Прослушиваний",
                            value = snapshot.totalPlays.toString(),
                            accent = Color(0xFFB388FF),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        StatMetricCard(
                            label = "Артистов",
                            value = snapshot.uniqueArtists.toString(),
                            accent = Color(0xFF4DD0E1),
                            modifier = Modifier.weight(1f),
                        )
                        StatMetricCard(
                            label = "Серия дней",
                            value = if (snapshot.streakDays > 0) "${snapshot.streakDays} дн." else "—",
                            accent = Color(0xFFFFB74D),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            // График часов пик (0..23)
            if (snapshot.totalPlays > 0) {
                item("hourly_chart") {
                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "Часы активности",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = "${snapshot.peakLabel} • пик ${String.format(Locale.US, "%02d:00", snapshot.peakHour)}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            HourlyActivityChart(
                                counts = snapshot.hourlyCounts,
                                peakHour = snapshot.peakHour,
                                modifier = Modifier.fillMaxWidth().height(92.dp),
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                listOf("00:00", "06:00", "12:00", "18:00", "23:00").forEach { lbl ->
                                    Text(
                                        text = lbl,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }

                // Кнопка поделиться анонимным чеком прослушиваний
                item("share_receipt_cta") {
                    Button(
                        enabled = !isSharingReceipt,
                        onClick = {
                            isSharingReceipt = true
                            scope.launch {
                                try {
                                    shareStatsReceiptPng(context, selectedPeriod, snapshot)
                                        .onFailure { err ->
                                            Toast.makeText(
                                                context,
                                                err.message ?: "Не удалось создать чек",
                                                Toast.LENGTH_SHORT,
                                            ).show()
                                        }
                                } finally {
                                    isSharingReceipt = false
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(MetrolistIcons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (isSharingReceipt) "Рисую чек прослушиваний…" else "Поделиться чеком прослушиваний",
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            } else {
                item("empty_stats") {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "Пока пусто за выбранный период",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "Послушай несколько треков в Яндексе, VK, YouTube или SoundCloud — статистика и график появятся здесь автоматически.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // Топ треков
            if (snapshot.topTracks.isNotEmpty()) {
                item("top_tracks_header") {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Топ треков",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        TextButton(
                            onClick = {
                                val queue = snapshot.topTracks.map { it.songItem }
                                if (queue.isNotEmpty()) {
                                    playerConnection?.playQueue(queue, 0, "Топ (${selectedPeriod.label})")
                                }
                            },
                        ) {
                            Icon(MetrolistIcons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Включить все")
                        }
                    }
                }
                itemsIndexed(
                    items = snapshot.topTracks,
                    key = { _, item -> "track_${item.key}" },
                ) { index, track ->
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .clickable {
                                    val queue = snapshot.topTracks.map { it.songItem }
                                    playerConnection?.playQueue(queue, index, "Топ (${selectedPeriod.label})")
                                },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = "${index + 1}",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.width(22.dp),
                            )
                            CoilAsyncImage(
                                model = track.coverUrl ?: CustomMascotAssets.fallbackCoverUri,
                                contentDescription = track.title,
                                contentScale = ContentScale.Crop,
                                modifier =
                                    Modifier
                                        .size(46.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = track.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${track.artist} • ${track.plays} просл.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(
                                onClick = { VolnaTrackShareHostState.open(track.songItem) },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    imageVector = MetrolistIcons.Outlined.Share,
                                    contentDescription = "Поделиться",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Топ артистов
            if (snapshot.topArtists.isNotEmpty()) {
                item("top_artists_header") {
                    Text(
                        text = "Топ артистов",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                val maxArtistPlays = snapshot.topArtists.maxOfOrNull { it.plays }?.coerceAtLeast(1) ?: 1
                item("top_artists_card") {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            snapshot.topArtists.forEachIndexed { idx, art ->
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "${idx + 1}. ${art.name}",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = "${art.plays} • ${formatDurationCompact(art.totalSec)}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    LinearProgressIndicator(
                                        progress = { (art.plays.toFloat() / maxArtistPlays.toFloat()).coerceIn(0.08f, 1f) },
                                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(999.dp)),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Прозрачный блок «Твой вкус (Wave 2.0)»
            if (tasteProfile.isNotEmpty()) {
                item("taste_header") {
                    Column(
                        modifier = Modifier.padding(top = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "Твой вкус (Wave 2.0)",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Ядро артистов по 3 окнам памяти (7 дн. / 30 дн. / база). Нажми ×, чтобы сбросить вес артиста.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                item("taste_card") {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            val maxScore = tasteProfile.maxOfOrNull { it.score }?.coerceAtLeast(1.0) ?: 1.0
                            tasteProfile.forEach { item ->
                                val pct = ((item.score / maxScore) * 100.0).toInt().coerceIn(8, 100)
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = item.displayName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = "Вес $pct% • лайков: ${item.likes} • дослушано: ${item.completes}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            configStore.resetArtistTasteWeight(item.key)
                                            refreshNonce += 1
                                            Toast.makeText(context, "Вес «${item.displayName}» сброшен", Toast.LENGTH_SHORT).show()
                                        },
                                        modifier = Modifier.size(32.dp),
                                    ) {
                                        Icon(
                                            imageVector = MetrolistIcons.Outlined.Close,
                                            contentDescription = "Сбросить вес",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text("Сбросить статистику?") },
            text = {
                Text(
                    "Очистится локальный журнал прослушиваний и веса артистов в статистике. Твои лайки и плейлисты останутся нетронутыми.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showResetDialog = false
                        LocalScrobbleHistory.clear()
                        configStore.clearLocalTasteStats()
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    val eventIds = database.dao().events().first().map { it.event.id }
                                    eventIds.chunked(500).forEach { chunk ->
                                        database.dao().deleteHistoryIds(chunk)
                                    }
                                }
                            }
                            refreshNonce += 1
                            Toast.makeText(context, "Локальная статистика очищена", Toast.LENGTH_SHORT).show()
                        }
                    },
                ) {
                    Text("Очистить", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text("Отмена")
                }
            },
        )
    }
}

@Composable
private fun StatMetricCard(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun HourlyActivityChart(
    counts: IntArray,
    peakHour: Int,
    modifier: Modifier = Modifier,
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val inactiveColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.25f)
    val maxVal = (counts.maxOrNull() ?: 0).coerceAtLeast(1)

    ComposeCanvas(modifier = modifier) {
        val bars = 24
        val gap = 4.dp.toPx()
        val barWidth = ((size.width - gap * (bars - 1)) / bars).coerceAtLeast(3f)
        for (h in 0 until bars) {
            val v = counts.getOrElse(h) { 0 }
            val frac = if (v > 0) (v.toFloat() / maxVal.toFloat()).coerceIn(0.10f, 1f) else 0.05f
            val barH = size.height * frac
            val left = h * (barWidth + gap)
            val top = size.height - barH
            val color =
                when {
                    h == peakHour && v > 0 -> primaryColor
                    v > 0 -> primaryColor.copy(alpha = 0.52f)
                    else -> inactiveColor
                }
            drawRoundRect(
                color = color,
                topLeft = Offset(left, top),
                size = Size(barWidth, barH),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
            )
        }
    }
}

private suspend fun computeStatsSnapshot(
    period: VolnaStatsPeriod,
    database: MusicDatabase,
): VolnaStatsSnapshot {
    val nowSec = System.currentTimeMillis() / 1_000L
    val cutoffSec = period.windowDays?.let { nowSec - it.toLong() * 86_400L } ?: 0L

    // Берём прослушивания из LocalScrobbleHistory + дополняем событиями из Room (если в LocalScrobble их нет)
    val localScrobbles = LocalScrobbleHistory.exportAll()
    val merged = ArrayList<LocalScrobble>(localScrobbles.size + 64)
    val dedupKeys = HashSet<String>(localScrobbles.size * 2)

    fun pushEntry(entry: LocalScrobble) {
        if (entry.timestampSec <= 0L || entry.timestampSec < cutoffSec) return
        val minuteBucket = entry.timestampSec / 60L
        val key = "${entry.artist.lowercase()}|${entry.title.lowercase()}|$minuteBucket"
        if (dedupKeys.add(key)) {
            merged.add(entry)
        }
    }

    localScrobbles.forEach(::pushEntry)

    val roomSongsByKey = HashMap<String, SongItem>()
    runCatching {
        val dbEvents = database.dao().events().first()
        dbEvents.forEach { ev ->
            val song = ev.song
            val title = song.song.title.trim()
            val artist = song.artists.joinToString(", ") { it.name }.trim()
            if (title.isNotBlank() && artist.isNotBlank()) {
                val trackKey = CustomConfigStore.buildCanonicalTrackKey(artist, title)
                if (trackKey.isNotBlank() && trackKey !in roomSongsByKey) {
                    val item =
                        SongItem(
                            id = song.song.id,
                            title = title,
                            thumbnail = song.song.thumbnailUrl,
                            artists = song.artists.map { ArtistTiny(id = it.id, name = it.name) },
                            album = null,
                            duration = song.song.duration.takeIf { it > 0 }?.toLong(),
                        )
                    roomSongsByKey[trackKey] = item
                }
                val tsSec = ev.event.timestamp.toInstant(TimeZone.UTC).toEpochMilliseconds() / 1_000L
                val durSec = (ev.event.playTime / 1_000L).takeIf { it > 0L } ?: song.song.duration.takeIf { it > 0 }?.toLong()
                pushEntry(
                    LocalScrobble(
                        artist = artist,
                        title = title,
                        album = song.song.albumName,
                        timestampSec = tsSec,
                        durationSec = durSec,
                    ),
                )
            }
        }
    }

    // Карта лайкнутых песен для быстрого получения id/обложек
    val likedByKey = HashMap<String, SongItem>()
    SongLikeState.likedSongs.forEach { s ->
        val art = s.artists.joinToString(", ") { it.name }.trim()
        val k = CustomConfigStore.buildCanonicalTrackKey(art, s.title)
        if (k.isNotBlank()) likedByKey.putIfAbsent(k, s)
    }

    if (merged.isEmpty()) {
        return VolnaStatsSnapshot()
    }

    val hourly = IntArray(24)
    val activeDayKeys = HashSet<String>()
    val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    val cal = Calendar.getInstance()

    data class TrackAcc(
        val key: String,
        val title: String,
        val artist: String,
        var plays: Int = 0,
        var totalSec: Long = 0L,
    )

    data class ArtistAcc(
        val key: String,
        val name: String,
        var plays: Int = 0,
        var totalSec: Long = 0L,
    )

    val tracksMap = HashMap<String, TrackAcc>()
    val artistsMap = HashMap<String, ArtistAcc>()
    var totalDurationSec = 0L

    merged.forEach { sc ->
        val dur = (sc.durationSec ?: 180L).coerceIn(30L, 900L)
        totalDurationSec += dur
        val ms = sc.timestampSec * 1_000L
        cal.timeInMillis = ms
        val hour = cal.get(Calendar.HOUR_OF_DAY).coerceIn(0, 23)
        hourly[hour] += 1
        activeDayKeys.add(dayFmt.format(Date(ms)))

        val tKey = CustomConfigStore.buildCanonicalTrackKey(sc.artist, sc.title).ifBlank { "${sc.artist}|${sc.title}".lowercase() }
        val tAcc = tracksMap.getOrPut(tKey) { TrackAcc(key = tKey, title = sc.title, artist = sc.artist) }
        tAcc.plays += 1
        tAcc.totalSec += dur

        val primaryArtist = CustomConfigStore.splitArtistNames(sc.artist).firstOrNull()?.trim().orEmpty().ifBlank { sc.artist }
        val aKey = CustomConfigStore.buildArtistKey(primaryArtist).ifBlank { primaryArtist.lowercase() }
        val aAcc = artistsMap.getOrPut(aKey) { ArtistAcc(key = aKey, name = primaryArtist) }
        aAcc.plays += 1
        aAcc.totalSec += dur
    }

    // Считаем серию активных дней подряд (от сегодня или вчера назад)
    var streak = 0
    val probeCal = Calendar.getInstance()
    if (dayFmt.format(probeCal.time) !in activeDayKeys) {
        probeCal.add(Calendar.DAY_OF_YEAR, -1)
    }
    while (dayFmt.format(probeCal.time) in activeDayKeys && streak < 365) {
        streak += 1
        probeCal.add(Calendar.DAY_OF_YEAR, -1)
    }

    var peakHour = 18
    var peakVal = -1
    for (h in 0 until 24) {
        if (hourly[h] > peakVal) {
            peakVal = hourly[h]
            peakHour = h
        }
    }
    val peakLabel =
        when (peakHour) {
            in 0..4, 23 -> "Ночная сова"
            in 5..10 -> "Утренний драйв"
            in 11..16 -> "Дневной ритм"
            else -> "Вечерний вайб"
        }

    val topTracks =
        tracksMap.values
            .sortedWith(compareByDescending<TrackAcc> { it.plays }.thenByDescending { it.totalSec })
            .take(15)
            .map { acc ->
                val binding = TrackBindingCache.get(null, acc.artist, acc.title)
                val existingSong = likedByKey[acc.key] ?: roomSongsByKey[acc.key]
                val cover =
                    binding?.hdCoverUrl
                        ?: existingSong?.thumbnail?.takeUnless { CustomMascotAssets.isFallbackCoverUri(it) }
                val resolvedId =
                    existingSong?.id
                        ?: binding?.yandexId?.let { "ym_$it" }
                        ?: binding?.youtubeId
                        ?: binding?.vkAudioKey?.let { "vk_$it" }
                        ?: "stat_${acc.key.hashCode()}"
                val songItem =
                    existingSong?.copy(thumbnail = cover ?: existingSong.thumbnail)
                        ?: SongItem(
                            id = resolvedId,
                            title = acc.title,
                            thumbnail = cover ?: CustomMascotAssets.fallbackCoverUri,
                            artists =
                                CustomConfigStore
                                    .splitArtistNames(acc.artist)
                                    .map { ArtistTiny(id = null, name = it) }
                                    .ifEmpty { listOf(ArtistTiny(id = null, name = acc.artist)) },
                            album = null,
                            duration = (acc.totalSec / acc.plays.coerceAtLeast(1)).takeIf { it > 0L },
                        )
                VolnaTopTrackStat(
                    key = acc.key,
                    title = acc.title,
                    artist = acc.artist,
                    plays = acc.plays,
                    totalSec = acc.totalSec,
                    coverUrl = cover,
                    songItem = songItem,
                )
            }

    val topArtists =
        artistsMap.values
            .sortedWith(compareByDescending<ArtistAcc> { it.plays }.thenByDescending { it.totalSec })
            .take(8)
            .map { VolnaTopArtistStat(key = it.key, name = it.name, plays = it.plays, totalSec = it.totalSec) }

    return VolnaStatsSnapshot(
        totalPlays = merged.size,
        totalDurationSec = totalDurationSec,
        uniqueArtists = artistsMap.size,
        streakDays = streak,
        hourlyCounts = hourly,
        peakHour = peakHour,
        peakLabel = peakLabel,
        topTracks = topTracks,
        topArtists = topArtists,
    )
}

private fun formatDurationCompact(totalSec: Long): String {
    if (totalSec <= 0L) return "0 мин"
    val mins = totalSec / 60L
    val hours = mins / 60L
    val remMins = mins % 60L
    return when {
        hours >= 10 -> "$hours ч"
        hours > 0 -> "$hours ч $remMins м"
        else -> "${mins.coerceAtLeast(1)} мин"
    }
}

/**
 * Рендерит анонимную PNG-карточку «Чек прослушиваний» (без имени/ника и личных данных)
 * и отправляет через системный шаринг.
 */
private suspend fun shareStatsReceiptPng(
    context: Context,
    period: VolnaStatsPeriod,
    stats: VolnaStatsSnapshot,
): Result<Unit> =
    runCatching {
        val appCtx = context.applicationContext
        val bmp = withContext(Dispatchers.Default) { renderReceiptBitmap(period, stats) }
        val uri =
            withContext(Dispatchers.IO) {
                val dir = File(appCtx.cacheDir, "images").apply { mkdirs() }
                val cutoff = System.currentTimeMillis() - 60L * 60L * 1_000L
                dir.listFiles()?.forEach { old ->
                    if (old.isFile && old.name.startsWith("volna_receipt_") && old.lastModified() < cutoff) {
                        runCatching { old.delete() }
                    }
                }
                val file = File(dir, "volna_receipt_${System.currentTimeMillis()}.png")
                try {
                    FileOutputStream(file).use { fos ->
                        check(bmp.compress(Bitmap.CompressFormat.PNG, 96, fos)) { "PNG encode failed" }
                    }
                } finally {
                    bmp.recycle()
                }
                FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.fileprovider", file)
            }
        val intent =
            Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(
                    Intent.EXTRA_TEXT,
                    "Мои музыкальные итоги (${period.label.lowercase()}) в Volna • ${formatDurationCompact(stats.totalDurationSec)}",
                )
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        val chooser =
            Intent.createChooser(intent, "Поделиться чеком прослушиваний").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        withContext(Dispatchers.Main) {
            context.startActivity(chooser)
        }
    }

private fun renderReceiptBitmap(
    period: VolnaStatsPeriod,
    stats: VolnaStatsSnapshot,
): Bitmap {
    val w = 1080
    val h = 1560
    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)

    val bgPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader =
                LinearGradient(
                    0f,
                    0f,
                    w.toFloat(),
                    h.toFloat(),
                    intArrayOf(0xFF0A1024.toInt(), 0xFF10162D.toInt(), 0xFF070A12.toInt()),
                    floatArrayOf(0f, 0.48f, 1f),
                    Shader.TileMode.CLAMP,
                )
        }
    canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

    val cardRect = RectF(64f, 76f, w - 64f, h - 76f)
    canvas.drawRoundRect(cardRect, 52f, 52f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC0D1324.toInt() })
    canvas.drawRoundRect(
        cardRect,
        52f,
        52f,
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x4464B5F6
            style = Paint.Style.STROKE
            strokeWidth = 3f
        },
    )

    val left = 116f
    val right = w - 116f
    var y = 166f

    val titlePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = 58f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
    val subPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF4DD0E1.toInt()
            textSize = 30f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
    val mutedPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xAAAEBBD8.toInt()
            textSize = 26f
        }
    val rowMainPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF2F6FF.toInt()
            textSize = 34f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
    val rowSubPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xB8C5D2EE.toInt()
            textSize = 26f
        }
    val rightNumPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF64B5F6.toInt()
            textSize = 32f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.RIGHT
        }
    val dividerPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x33FFFFFF
            strokeWidth = 2f
        }

    canvas.drawText("VOLNA • ЧЕК ПРОСЛУШИВАНИЙ", left, y, subPaint)
    y += 64f
    canvas.drawText("ИТОГИ ${period.receiptLabel}", left, y, titlePaint)
    y += 44f
    val dateStr = SimpleDateFormat("dd.MM.yyyy", Locale.getDefault()).format(Date())
    canvas.drawText("$dateStr • ${stats.peakLabel} (${String.format(Locale.US, "%02d:00", stats.peakHour)})", left, y, mutedPaint)
    y += 42f
    canvas.drawLine(left, y, right, y, dividerPaint)
    y += 58f

    // 3 главных числа в ряд
    val colW = (right - left) / 3f
    val metrics =
        listOf(
            formatDurationCompact(stats.totalDurationSec) to "В МУЗЫКЕ",
            "${stats.totalPlays}" to "ПРОСЛУШИВАНИЙ",
            (if (stats.streakDays > 0) "${stats.streakDays} дн." else "${stats.uniqueArtists}") to
                (if (stats.streakDays > 0) "СЕРИЯ ДНЕЙ" else "АРТИСТОВ"),
        )
    metrics.forEachIndexed { i, (big, cap) ->
        val cx = left + colW * i
        canvas.drawText(big, cx, y, titlePaint.apply { textSize = 48f })
        canvas.drawText(cap, cx, y + 36f, mutedPaint.apply { textSize = 22f })
    }
    titlePaint.textSize = 58f
    mutedPaint.textSize = 26f
    y += 82f
    canvas.drawLine(left, y, right, y, dividerPaint)
    y += 56f

    // Топ-5 треков
    canvas.drawText("ТОП-5 ТРЕКОВ", left, y, subPaint)
    y += 54f
    stats.topTracks.take(5).forEachIndexed { idx, t ->
        val cleanTitle = if (t.title.length > 30) t.title.take(28).trimEnd() + "…" else t.title
        val cleanArtist = if (t.artist.length > 38) t.artist.take(36).trimEnd() + "…" else t.artist
        canvas.drawText("${idx + 1}. $cleanTitle", left, y, rowMainPaint)
        canvas.drawText("${t.plays}×", right, y, rightNumPaint)
        y += 34f
        canvas.drawText(cleanArtist, left + 36f, y, rowSubPaint)
        y += 48f
    }

    y += 12f
    canvas.drawLine(left, y, right, y, dividerPaint)
    y += 56f

    // Топ-3 артиста
    canvas.drawText("ТОП-3 АРТИСТА", left, y, subPaint)
    y += 52f
    stats.topArtists.take(3).forEachIndexed { idx, a ->
        val cleanName = if (a.name.length > 32) a.name.take(30).trimEnd() + "…" else a.name
        canvas.drawText("${idx + 1}. $cleanName", left, y, rowMainPaint)
        canvas.drawText("${a.plays} просл.", right, y, rightNumPaint)
        y += 52f
    }

    // Подвал
    val footerY = cardRect.bottom - 50f
    canvas.drawLine(left, footerY - 46f, right, footerY - 46f, dividerPaint)
    canvas.drawText("VOLNA • 100% приватная локальная статистика", left, footerY, mutedPaint)

    return out
}
