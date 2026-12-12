package com.metrolist.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import coil3.compose.AsyncImage
import com.metrolist.android.BuildConfig
import com.metrolist.android.custom.CustomConfigStore
import com.metrolist.android.custom.LocalScrobbleHistory
import com.metrolist.android.custom.TelegramSyncManager
import com.metrolist.shared.state.SongLikeState
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.ui.tv.RequestTvFocus
import com.metrolist.shared.ui.tv.tvFocusHighlight
import org.koin.compose.koinInject
import java.io.File

@Composable
fun AccountMenu(
    onClose: () -> Unit,
    onNavigateToHistory: () -> Unit,
    onNavigateToStatistics: () -> Unit,
    onNavigateToDownloads: () -> Unit,
    onNavigateToSettings: () -> Unit,
) {
    val configStore: CustomConfigStore = koinInject()
    val cfg by configStore.config.collectAsState()
    val tgProfile by TelegramSyncManager.profile.collectAsState()
    val likedIds by SongLikeState.likedSongIdsForDisplay.collectAsState(initial = SongLikeState.likedSongIds)
    val scrobblesCount by LocalScrobbleHistory.countFlow.collectAsState()
    val initialFocusRequester = remember { FocusRequester() }
    RequestTvFocus(initialFocusRequester)

    val likesCount = maxOf(cfg.likedTracksBackup.size, likedIds.size)
    val isTgLinked = tgProfile != null || cfg.telegramUserId != 0L
    val displayName =
        tgProfile?.displayName?.takeIf { it.isNotBlank() }
            ?: cfg.telegramDisplayName.takeIf { it.isNotBlank() }
            ?: cfg.localAccountName.ifBlank { "Локальный профиль" }
    val username =
        (tgProfile?.username?.takeIf { it.isNotBlank() } ?: cfg.telegramUsername)
            .takeIf { it.isNotBlank() }
            ?.let { "@$it" }
    val avatarFile =
        remember(tgProfile?.avatarPath, cfg.telegramAvatarPath) {
            val path = tgProfile?.avatarPath?.takeIf { it.isNotBlank() } ?: cfg.telegramAvatarPath
            path.takeIf { it.isNotBlank() }?.let(::File)?.takeIf(File::exists)
        }
    val tgStatus =
        when {
            !isTgLinked -> "Локальный профиль • войди в Telegram для синка"
            !cfg.telegramBackupEnabled -> "Telegram подключён • синк выключен"
            cfg.telegramAutoBackupEnabled -> "Избранное Telegram • раз в ${cfg.telegramBackupIntervalDays} дн."
            else -> "Избранное Telegram • вручную"
        }

    Dialog(onDismissRequest = onClose) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth().widthIn(max = 360.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(20.dp))
                            .focusRequester(initialFocusRequester)
                            .tvFocusHighlight(RoundedCornerShape(20.dp))
                            .clickable {
                                onClose()
                                onNavigateToSettings()
                            },
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                modifier =
                                    Modifier
                                        .size(48.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (avatarFile != null) {
                                    AsyncImage(
                                        model = avatarFile,
                                        contentDescription = displayName,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                } else {
                                    Icon(
                                        imageVector = MetrolistIcons.Outlined.Person,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(26.dp),
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (username != null) "$displayName ($username)" else displayName,
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "Лайков: $likesCount • Скробблов: $scrobblesCount",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = tgStatus,
                                    style = MaterialTheme.typography.labelSmall,
                                    color =
                                        if (isTgLinked && cfg.telegramBackupEnabled) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ServiceStatusChip("Я.Музыка", cfg.yandexToken.isNotBlank(), Modifier.weight(1f))
                            ServiceStatusChip("VK", cfg.vkToken.isNotBlank(), Modifier.weight(1f))
                            ServiceStatusChip("Gemini", cfg.geminiApiKey.isNotBlank(), Modifier.weight(1f))
                        }
                    }
                }

                AccountMenuActionRow(
                    icon = MetrolistIcons.Outlined.MusicHistory,
                    title = "История",
                    onClick = {
                        onClose()
                        onNavigateToHistory()
                    },
                )

                AccountMenuActionRow(
                    icon = MetrolistIcons.Outlined.SsidChart,
                    title = "Статистика",
                    onClick = {
                        onClose()
                        onNavigateToStatistics()
                    },
                )

                AccountMenuActionRow(
                    icon = MetrolistIcons.Outlined.Download,
                    title = "Загрузки",
                    onClick = {
                        onClose()
                        onNavigateToDownloads()
                    },
                )

                AccountMenuActionRow(
                    icon = MetrolistIcons.Outlined.Settings,
                    title = "Настройки",
                    onClick = {
                        onClose()
                        onNavigateToSettings()
                    },
                )

                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "Volna ${BuildConfig.VERSION_NAME}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
        }
    }
}

@Composable
private fun ServiceStatusChip(
    label: String,
    connected: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color =
            if (connected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHighest
            },
        modifier = modifier,
    ) {
        Text(
            text = if (connected) "● $label" else "○ $label",
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (connected) FontWeight.SemiBold else FontWeight.Normal,
            color =
                if (connected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun AccountMenuActionRow(
    icon: ImageVector,
    title: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth().tvFocusHighlight(RoundedCornerShape(18.dp)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp),
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
