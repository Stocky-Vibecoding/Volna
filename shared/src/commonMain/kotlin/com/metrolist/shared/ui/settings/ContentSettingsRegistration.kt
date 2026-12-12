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
import com.metrolist.shared.generated.resources.*
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.ui.icons.MetrolistIcons
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun SettingsUiRegistryBuilder.registerContentSettings(host: SharedSettingsHost) {
    val settings = Settings.shared
    page(
        id = SettingsPageId.CONTENT,
        title = stringResource(Res.string.settings_content_title),
        subtitle = "Язык интерфейса и автоплейлисты библиотеки",
        icon = MetrolistIcons.Outlined.Language,
        tone = SettingsTone.ROSE,
    ) {
        val appLanguageChoices = host.hostChoices[SettingsHostChoice.APP_LANGUAGE].orEmpty()
        if (appLanguageChoices.isNotEmpty()) {
            group("localization", stringResource(Res.string.settings_localization)) {
                choice(
                    id = "appLanguage",
                    title = stringResource(Res.string.app_language),
                    valueLabel = appLanguageChoices.firstOrNull { it.id == settings.appLanguage }?.label ?: settings.appLanguage,
                    choices = appLanguageChoices,
                    selectedChoiceId = settings.appLanguage,
                ) { host.onHostChoiceSelected(SettingsHostChoice.APP_LANGUAGE, it) }
            }
        }
        group(
            "autoPlaylists",
            stringResource(Res.string.appearance_auto_playlists),
            footer = stringResource(Res.string.settings_auto_playlist_summary),
        ) {
            switch(
                "showLiked",
                stringResource(Res.string.appearance_show_liked_playlist),
                checked = settings.showLikedPlaylist,
            ) {
                settings.showLikedPlaylist = it
            }
            switch(
                "showTop",
                stringResource(Res.string.appearance_show_top_playlist),
                checked = settings.showTopPlaylist,
            ) {
                settings.showTopPlaylist = it
            }
            switch(
                "showCached",
                stringResource(Res.string.appearance_show_cached_playlist),
                checked = settings.showCachedPlaylist,
            ) {
                settings.showCachedPlaylist = it
            }
        }
    }
}
