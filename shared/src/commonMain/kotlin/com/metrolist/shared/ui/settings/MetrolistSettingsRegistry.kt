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
            title = "Сервисы и бэкап",
            subtitle = "Яндекс.Музыка, VK, Gemini, Telegram-синк, .json и обновления",
            icon = MetrolistIcons.Outlined.CloudUpload,
            tone = SettingsTone.PURPLE,
            searchTerms =
                listOf(
                    "Яндекс",
                    "VK",
                    "ВК",
                    "YouTube",
                    "Deezer",
                    "Telegram",
                    "Телеграм",
                    "Gemini",
                    "Бэкап",
                    "Импорт",
                    "Токен",
                    "Синхронизация",
                    "Обновления",
                ),
        )
    }

    if (SettingsPageId.VOLNA_WAVE_AUDIO in host.availablePages) {
        builder.customPage(
            id = SettingsPageId.VOLNA_WAVE_AUDIO,
            title = "Движок Волны и звук",
            subtitle = "Гибридный резолвер, антицензура F_ckCensor/VK, кроссфейд, нормализация и маскот",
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
            title = "Память вкуса и диагностика",
            subtitle = "Базы F_ckCensor и ИИ-блоклист, лог резолвера, дизлайки и ЧС",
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

    // 5 цельных разделов Volna
    if (SettingsPageId.VOLNA_SERVICES in host.availablePages) {
        builder.rootGroup(
            "Сервисы и бэкап",
            SettingsPageId.VOLNA_SERVICES,
        )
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
        "Внешний вид",
        SettingsPageId.APPEARANCE,
        SettingsPageId.CONTENT,
    )
    if (SettingsPageId.STORAGE in host.availablePages) {
        builder.rootGroup(
            "Хранилище и офлайн",
            SettingsPageId.STORAGE,
        )
    }
    builder.rootGroup(
        "Приватность и фильтры",
        *buildList {
            if (SettingsPageId.VOLNA_TASTE_FILTERS in host.availablePages) add(SettingsPageId.VOLNA_TASTE_FILTERS)
            add(SettingsPageId.PRIVACY)
        }.toTypedArray(),
    )
    return organizeSettingsRegistry(builder.build())
}
