/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
)
@file:Suppress("FunctionName", "ktlint:standard:no-wildcard-imports")

package com.metrolist.shared.ui.settings

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.ImageVector
import com.metrolist.shared.generated.resources.*
import com.metrolist.shared.ui.icons.MetrolistIcons
import org.jetbrains.compose.resources.stringResource

@Composable
fun rememberMetrolistSettingsRegistry(
    host: SharedSettingsHost,
    @Suppress("UNUSED_PARAMETER") settingsRevision: Int,
): SettingsUiRegistry {
    val builder = SettingsUiRegistryBuilder()
    builder.registerAppearanceSettings(host)
    builder.registerPlaybackSettings(host)
    builder.registerContentSettings(host)
    builder.registerPrivacySettings(host)

    if (SettingsPageId.VOLNA_SERVICES in host.availablePages) {
        builder.customPage(
            id = SettingsPageId.VOLNA_SERVICES,
            title = "Сервисы и API",
            subtitle = "Яндекс.Музыка, VK, YouTube Music, Gemini и ручные токены",
            icon = MetrolistIcons.Outlined.Language,
            tone = SettingsTone.PURPLE,
            searchTerms =
                listOf(
                    "Яндекс",
                    "VK",
                    "ВК",
                    "YouTube",
                    "Deezer",
                    "Gemini",
                    "Токен",
                    "API",
                    "Аккаунт",
                ),
        )
    }

    if (SettingsPageId.BACKUP_RESTORE in host.availablePages) {
        builder.customPage(
            id = SettingsPageId.BACKUP_RESTORE,
            title = "Лайки и бэкап",
            subtitle = "Синхронизация лайков, импорт, Telegram-синк и локальный .json",
            icon = MetrolistIcons.Outlined.CloudUpload,
            tone = SettingsTone.GREEN,
            searchTerms =
                listOf(
                    "Лайки",
                    "Импорт",
                    "Синхронизация",
                    "Telegram",
                    "Телеграм",
                    "Бэкап",
                    "Избранное",
                    "JSON",
                ),
        )
    }

    if (SettingsPageId.VOLNA_WAVE_AUDIO in host.availablePages) {
        builder.customPage(
            id = SettingsPageId.VOLNA_WAVE_AUDIO,
            title = "Движок Волны и звук",
            subtitle = "Резолвер, антицензура F_ckCensor/VK, кроссфейд, нормализация и маскот",
            icon = MetrolistIcons.Outlined.AutoAwesome,
            tone = SettingsTone.BLUE,
            searchTerms =
                listOf(
                    "Волна",
                    "Резолвер",
                    "Антицензура",
                    "F_ckCensor",
                    "Нормализация",
                    "Кроссфейд",
                    "Маскот",
                    "Авторазворот",
                    "ИИ-плейлист",
                ),
        )
    }

    if (SettingsPageId.VOLNA_TASTE_FILTERS in host.availablePages) {
        builder.customPage(
            id = SettingsPageId.VOLNA_TASTE_FILTERS,
            title = "Память вкуса и базы",
            subtitle = "F_ckCensor, ИИ-блоклист 13k+, лог резолвера, дизлайки и ЧС",
            icon = MetrolistIcons.Outlined.Block,
            tone = SettingsTone.CYAN,
            searchTerms =
                listOf(
                    "Лог",
                    "Резолвер",
                    "Дизлайки",
                    "ЧС",
                    "Источники",
                    "Вкус",
                    "Диагностика",
                    "F_ckCensor",
                    "ИИ",
                ),
        )
    }

    if (SettingsPageId.UPDATES in host.availablePages) {
        builder.customPage(
            id = SettingsPageId.UPDATES,
            title = "Версия и обновления",
            subtitle = host.updateSummary?.takeIf { it.isNotBlank() } ?: "Проверка обновлений Volna и о приложении",
            icon = MetrolistIcons.Outlined.Info,
            tone = SettingsTone.PURPLE,
            searchTerms =
                listOf(
                    "Версия",
                    "Обновления",
                    "Обновить",
                    "О приложении",
                    "Volna",
                    "GitHub",
                    "APK",
                ),
            badge = host.updateBadge,
        )
    }

    @Composable
    fun customPage(
        id: SettingsPageId,
        title: String,
        subtitle: String?,
        icon: ImageVector,
        tone: SettingsTone,
    ) {
        if (id in host.availablePages) {
            val labels =
                when (id) {
                    SettingsPageId.STORAGE -> {
                        listOf(
                            Res.string.downloads,
                            Res.string.download_location,
                            Res.string.clear_all_downloads,
                            Res.string.song_cache,
                            Res.string.max_song_cache_size,
                            Res.string.clear_song_cache,
                            Res.string.image_cache,
                            Res.string.max_image_cache_size,
                            Res.string.clear_image_cache,
                            Res.string.song_cache_location,
                            Res.string.song_cache_directory,
                        )
                    }

                    SettingsPageId.ANDROID_AUTO -> {
                        listOf(
                            Res.string.android_auto_pinned_playlists,
                            Res.string.android_auto_pinned_playlist_mode,
                            Res.string.android_auto_quick_add_playlist,
                        )
                    }

                    SettingsPageId.EQUALIZER -> {
                        listOf(
                            Res.string.metroeq_presets,
                            Res.string.metroeq_profiles,
                            Res.string.equalizer_create_custom,
                            Res.string.import_profile,
                            Res.string.eq_wizard,
                            Res.string.import_from_file,
                        )
                    }

                    else -> {
                        emptyList()
                    }
                }
            val extraTerms =
                if (id == SettingsPageId.STORAGE) {
                    listOf("Кэш 4 ГБ", "Прогреть волну", "AAC", "Защищённые лайки", "Офлайн")
                } else {
                    emptyList()
                }
            builder.customPage(id, title, subtitle, icon, tone, labels.map { stringResource(it) } + extraTerms)
        }
    }

    customPage(
        SettingsPageId.EQUALIZER,
        stringResource(Res.string.metroeq),
        stringResource(Res.string.settings_equalizer_overview),
        MetrolistIcons.Outlined.BarChart,
        SettingsTone.PURPLE,
    )
    customPage(
        SettingsPageId.ANDROID_AUTO,
        stringResource(Res.string.android_auto_title),
        stringResource(Res.string.settings_android_auto_overview),
        MetrolistIcons.Outlined.Settings,
        SettingsTone.ORANGE,
    )
    customPage(
        SettingsPageId.STORAGE,
        "Хранилище и офлайн",
        host.storageSummary,
        MetrolistIcons.Outlined.Storage,
        SettingsTone.GOLD,
    )

    // 4 сбалансированные группы настроек Volna
    val accountsAndData =
        buildList {
            if (SettingsPageId.VOLNA_SERVICES in host.availablePages) add(SettingsPageId.VOLNA_SERVICES)
            if (SettingsPageId.BACKUP_RESTORE in host.availablePages) add(SettingsPageId.BACKUP_RESTORE)
            if (SettingsPageId.STORAGE in host.availablePages) add(SettingsPageId.STORAGE)
        }
    if (accountsAndData.isNotEmpty()) {
        builder.rootGroup("Аккаунты и данные", *accountsAndData.toTypedArray())
    }

    builder.rootGroup(
        "Волна и звук",
        *buildList {
            if (SettingsPageId.VOLNA_WAVE_AUDIO in host.availablePages) add(SettingsPageId.VOLNA_WAVE_AUDIO)
            add(SettingsPageId.PLAYER)
            if (SettingsPageId.ANDROID_AUTO in host.availablePages) add(SettingsPageId.ANDROID_AUTO)
        }.toTypedArray(),
    )

    builder.rootGroup(
        "Интерфейс и фильтры",
        *buildList {
            add(SettingsPageId.APPEARANCE)
            add(SettingsPageId.CONTENT)
            if (SettingsPageId.VOLNA_TASTE_FILTERS in host.availablePages) add(SettingsPageId.VOLNA_TASTE_FILTERS)
            add(SettingsPageId.PRIVACY)
        }.toTypedArray(),
    )

    if (SettingsPageId.UPDATES in host.availablePages) {
        builder.rootGroup("О приложении", SettingsPageId.UPDATES)
    }

    return organizeSettingsRegistry(builder.build())
}
