/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.metrolist.android.ui.screens

import android.content.res.Configuration
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.metrolist.android.LocalMiniPlayerBottomInset
import com.metrolist.android.LocalStartupPresentation
import com.metrolist.android.custom.AiWaveEngine
import com.metrolist.android.custom.CustomCatalogProvider
import com.metrolist.android.custom.CustomConfigStore
import com.metrolist.android.custom.CustomMascotAssets
import com.metrolist.android.custom.CustomMediaCacheManager
import com.metrolist.android.custom.ExternalCatalogTrack
import com.metrolist.android.custom.LocalCensorshipAdvisor
import com.metrolist.android.custom.SoundCloudProvider
import com.metrolist.android.custom.WaveQualityValidator
import com.metrolist.android.playback.LocalPlayerConnection
import com.metrolist.android.ui.component.AdaptiveModalBottomSheet
import com.metrolist.android.ui.component.tabContentTopPadding
import com.metrolist.android.ui.components.ErrorBox
import com.metrolist.android.ui.components.handleItemClick
import com.metrolist.android.ui.utils.playSong
import com.metrolist.android.viewmodels.HomeViewModel
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.error_occurred
import com.metrolist.shared.generated.resources.home_load_failed
import com.metrolist.shared.generated.resources.home_offline_empty
import com.metrolist.shared.generated.resources.no_playable_items
import com.metrolist.shared.generated.resources.pin_to_speed_dial
import com.metrolist.shared.generated.resources.player_not_ready
import com.metrolist.shared.generated.resources.recognize_music
import com.metrolist.shared.generated.resources.refresh
import com.metrolist.shared.generated.resources.refreshing
import com.metrolist.shared.generated.resources.shuffle
import com.metrolist.shared.generated.resources.try_again
import com.metrolist.shared.generated.resources.unpin_from_speed_dial
import com.metrolist.shared.model.ArtistItem
import com.metrolist.shared.model.BrowseItem
import com.metrolist.shared.model.SearchFilter
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.YTItem
import com.metrolist.shared.model.isAvailableOffline
import com.metrolist.shared.settings.LibraryFilterType
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.state.SongLikeState
import com.metrolist.shared.ui.LocalIsTv
import com.metrolist.shared.ui.components.ChipShelf
import com.metrolist.shared.ui.components.CollectionPreviews
import com.metrolist.shared.ui.components.HomeLoadingPlaceholder
import com.metrolist.shared.ui.components.PopupVisibility
import com.metrolist.shared.ui.components.RefreshIndicator
import com.metrolist.shared.ui.components.images.AsyncImage
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.ui.navigation.LocalRootContentActive
import com.metrolist.shared.ui.screens.CustomHomeShelvesBridge
import com.metrolist.shared.ui.screens.HomeContent
import com.metrolist.shared.ui.screens.HomeShelf
import com.metrolist.shared.ui.screens.HomeShelfHeaderAction
import com.metrolist.shared.ui.screens.HomeShelfStyle
import com.metrolist.shared.ui.screens.homeContentText
import com.metrolist.shared.ui.tv.RequestTvFocus
import com.metrolist.shared.ui.tv.tvFocusHighlight
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

private enum class HomeSourceTab(
    val label: String,
) {
    YANDEX("Яндекс"),
    VK("VK"),
    SOUNDCLOUD("SoundCloud"),
    DEEZER("Deezer"),
    YOUTUBE("YouTube"),
}

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalFoundationApi::class,
    ExperimentalMaterial3ExpressiveApi::class,
)
@Composable
fun HomeScreen(
    onNavigateToAlbum: (String) -> Unit = {},
    onNavigateToArtist: (String) -> Unit = {},
    onNavigateToPlaylist: (String, String?) -> Unit = { _, _ -> },
    onNavigateToPodcast: (String) -> Unit = {},
    onNavigateToRecognition: () -> Unit = {},
    onNavigateToBrowse: (String, String?, String) -> Unit = { _, _, _ -> },
    onNavigateToVideoBrowse: (String, String?, String) -> Unit = onNavigateToBrowse,
    onNavigateToHomeSection: (HomeShelf) -> Unit = {},
    onNavigateToLibrary: (LibraryFilterType?) -> Unit = {},
    floatingActionsBottomInset: State<Dp>,
    scrollToTopEvents: Flow<Long> = emptyFlow(),
    viewModel: HomeViewModel = koinViewModel<HomeViewModel>(),
) {
    val playerNotReadyText = stringResource(Res.string.player_not_ready)
    val noPlayableItemsText = stringResource(Res.string.no_playable_items)
    val shuffleText = stringResource(Res.string.shuffle)

    val rootActive = LocalRootContentActive.current
    val context = LocalContext.current
    val uiState by viewModel.shared.uiState.collectAsStateWithLifecycle()
    val startupPresentation = LocalStartupPresentation.current
    SideEffect { startupPresentation?.homeCacheReady = !uiState.isRestoringCache }
    val playerConnection = LocalPlayerConnection.current
    val currentSong = playerConnection?.currentSong?.collectAsStateWithLifecycle() ?: remember { mutableStateOf(null) }
    val isPlaying = playerConnection?.isPlaying?.collectAsStateWithLifecycle() ?: remember { mutableStateOf(false) }
    val database: MusicDatabase = koinInject()
    val customConfigStore: CustomConfigStore = koinInject()
    val soundCloudProvider: SoundCloudProvider = koinInject()
    val aiWaveEngine: AiWaveEngine = koinInject()
    val scope = rememberCoroutineScope()
    val networkState by PlaybackNetworkStateStore.state.collectAsStateWithLifecycle()
    val cachedSongIds by remember(database) {
        database
            .dao()
            .cachedAudioIds()
            .map { it.toSet() }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = emptySet())
    val customCacheStats by CustomMediaCacheManager.stats.collectAsState()
    val snapshot by CustomCatalogProvider.homeSnapshot.collectAsState()
    val isOffline = !networkState.connected

    var refreshedLegacySnapshot by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(context) {
        CustomCatalogProvider.initDiskCache(context.applicationContext)
        CustomHomeShelvesBridge.requestLoad(force = false)
    }

    // Если на диске лежал пустой/битый снимок без чарта — разово подгружаем свежий (не дублируя уже идущую загрузку)
    LaunchedEffect(snapshot.updatedAtMs, isOffline) {
        if (!isOffline && !refreshedLegacySnapshot && snapshot.updatedAtMs > 0L &&
            snapshot.yandexChart.isEmpty() && !CustomHomeShelvesBridge.isLoading
        ) {
            refreshedLegacySnapshot = true
            CustomHomeShelvesBridge.requestLoad(force = true)
        }
    }

    var selectedSource by rememberSaveable { mutableStateOf(HomeSourceTab.YANDEX) }
    var scSearchExpanded by rememberSaveable { mutableStateOf(false) }
    var scQuery by rememberSaveable { mutableStateOf("") }
    var scSubmittedQuery by rememberSaveable { mutableStateOf("") }
    var scActiveTag by rememberSaveable { mutableStateOf<String?>(null) }
    var scSearchResults by remember { mutableStateOf<List<SongItem>>(emptyList()) }
    var scTopSongs by remember { mutableStateOf<List<SongItem>>(emptyList()) }
    var scTrendingSongs by remember { mutableStateOf<List<SongItem>>(emptyList()) }
    var scRemixSongs by remember { mutableStateOf<List<SongItem>>(emptyList()) }
    var scElectronicSongs by remember { mutableStateOf<List<SongItem>>(emptyList()) }
    var scHipHopSongs by remember { mutableStateOf<List<SongItem>>(emptyList()) }
    var scChillSongs by remember { mutableStateOf<List<SongItem>>(emptyList()) }
    var scLoading by remember { mutableStateOf(false) }
    var scError by remember { mutableStateOf<String?>(null) }
    val scSearchFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val likedIds by SongLikeState.likedSongIdsForDisplay.collectAsState(initial = SongLikeState.likedSongIds)

    LaunchedEffect(scSearchExpanded) {
        if (scSearchExpanded) {
            runCatching { scSearchFocusRequester.requestFocus() }
        }
    }

    fun filterScTracks(list: List<ExternalCatalogTrack>): List<SongItem> {
        val minDur = customConfigStore.current.minWaveTrackDurationSec
        return list
            .filter {
                WaveQualityValidator.isRealCatalogTrack(it, minDurationSec = minDur) &&
                    !customConfigStore.isTrackDisliked(it.artist, it.title) &&
                    !customConfigStore.isArtistSuppressed(it.artist)
            }.map(ExternalCatalogTrack::toSongItem)
            .distinctBy(SongItem::id)
    }

    fun reloadSoundCloudCharts() {
        if (isOffline) return
        scLoading = true
        scError = null
        scope.launch {
            val res = soundCloudProvider.fetchHomeFeed(limit = 20)
            scLoading = false
            res.onSuccess { feed ->
                scTrendingSongs = filterScTracks(feed.trending)
                scTopSongs = filterScTracks(feed.topChart)
                scRemixSongs = filterScTracks(feed.remixes)
                scElectronicSongs = filterScTracks(feed.electronicPhonk)
                scHipHopSongs = filterScTracks(feed.hipHop)
                scChillSongs = filterScTracks(feed.chillNight)
            }.onFailure { err ->
                scError = err.message ?: "Не удалось загрузить SoundCloud"
            }
        }
    }

    val hasAnyScFeed =
        scTopSongs.isNotEmpty() ||
            scTrendingSongs.isNotEmpty() ||
            scRemixSongs.isNotEmpty() ||
            scElectronicSongs.isNotEmpty() ||
            scHipHopSongs.isNotEmpty() ||
            scChillSongs.isNotEmpty()

    LaunchedEffect(selectedSource) {
        if (selectedSource == HomeSourceTab.SOUNDCLOUD && !hasAnyScFeed && !isOffline) {
            reloadSoundCloudCharts()
        }
    }

    fun runSoundCloudSearch(rawQuery: String = scQuery) {
        val clean = rawQuery.trim()
        scSubmittedQuery = clean
        if (clean.isBlank()) {
            scSearchResults = emptyList()
            scError = null
            return
        }
        scLoading = true
        scError = null
        scope.launch {
            val res = soundCloudProvider.searchTracks(query = clean, limit = 25)
            scLoading = false
            res.onSuccess { list ->
                val minDur = customConfigStore.current.minWaveTrackDurationSec
                scSearchResults =
                    list.filter {
                        !WaveQualityValidator.isSkitOrNonTrack(it.title, it.durationSec, minDurationSec = minDur) &&
                            !LocalCensorshipAdvisor.isAiSlopTrack(it.artist, it.title) &&
                            !customConfigStore.isTrackDisliked(it.artist, it.title) &&
                            !customConfigStore.isArtistSuppressed(it.artist)
                    }.map(ExternalCatalogTrack::toSongItem).distinctBy(SongItem::id)
            }.onFailure { err ->
                scError = err.message ?: "Ошибка поиска в SoundCloud"
            }
        }
    }
    var offlineCachedSongs by remember { mutableStateOf<List<SongItem>>(emptyList()) }

    LaunchedEffect(isOffline, customCacheStats.waveCacheCount, customCacheStats.likedDownloadsCount) {
        offlineCachedSongs =
            if (isOffline) {
                withContext(Dispatchers.IO) {
                    CustomMediaCacheManager.getOfflineCachedSongs(limit = 24)
                }
            } else {
                emptyList()
            }
    }

    val offlineCachedSongIds = remember(offlineCachedSongs) { offlineCachedSongs.mapTo(HashSet()) { it.id } }

    val isHomeItemEnabled: (YTItem) -> Boolean =
        remember(isOffline, cachedSongIds, offlineCachedSongIds, customCacheStats) {
            { item ->
                !isOffline ||
                    item.isAvailableOffline(cachedSongIds) ||
                    (item is SongItem && (item.id in offlineCachedSongIds || CustomMediaCacheManager.hasLocalFileFast(item.id)))
            }
        }

    val yandexChartSongs = remember(snapshot.yandexChart) { snapshot.yandexChart.map { it.toSongItem() }.distinctBy { it.id } }
    val yandexNewSongs = remember(snapshot.yandexNewReleases) { snapshot.yandexNewReleases.map { it.toSongItem() }.distinctBy { it.id } }
    val yandexDailySongs = remember(snapshot.yandexDailyTracks) { snapshot.yandexDailyTracks.map { it.toSongItem() }.distinctBy { it.id } }
    val yandexPremiereSongs = remember(snapshot.yandexPremiereTracks) { snapshot.yandexPremiereTracks.map { it.toSongItem() }.distinctBy { it.id } }
    val yandexDejaVuSongs = remember(snapshot.yandexDejaVuTracks) { snapshot.yandexDejaVuTracks.map { it.toSongItem() }.distinctBy { it.id } }
    val yandexArtistItems = remember(snapshot.yandexArtists) { snapshot.yandexArtists.map { it.toArtistItem() }.distinctBy { it.id } }

    val vkRecSongs = remember(snapshot.vkChart) { snapshot.vkChart.map { it.toSongItem() }.distinctBy { it.id } }
    val vkPopSongs = remember(snapshot.vkPopular) { snapshot.vkPopular.map { it.toSongItem() }.distinctBy { it.id } }
    val vkNewSongs = remember(snapshot.vkNewReleases) { snapshot.vkNewReleases.map { it.toSongItem() }.distinctBy { it.id } }
    val vkArtistItems = remember(snapshot.vkArtists) { snapshot.vkArtists.map { it.toArtistItem() }.distinctBy { it.id } }

    val deezerSongs = remember(snapshot.deezerChart) { snapshot.deezerChart.map { it.toSongItem() }.distinctBy { it.id } }
    val deezerNewSongs = remember(snapshot.deezerNewReleases) { snapshot.deezerNewReleases.map { it.toSongItem() }.distinctBy { it.id } }
    val deezerArtistItems = remember(snapshot.deezerArtists) { snapshot.deezerArtists.map { it.toArtistItem() }.distinctBy { it.id } }
    val radarSongs = remember(snapshot.releaseRadar) { snapshot.releaseRadar.map { it.toSongItem() }.distinctBy { it.id } }

    val customSourceShelves: List<HomeShelf>? =
        remember(
            selectedSource,
            yandexChartSongs,
            yandexNewSongs,
            yandexDailySongs,
            yandexPremiereSongs,
            yandexDejaVuSongs,
            yandexArtistItems,
            snapshot.yandexDailyTitle,
            snapshot.yandexPremiereTitle,
            snapshot.yandexDejaVuTitle,
            vkRecSongs,
            vkPopSongs,
            vkNewSongs,
            vkArtistItems,
            deezerSongs,
            deezerNewSongs,
            deezerArtistItems,
            radarSongs,
            offlineCachedSongs,
            scTopSongs,
            scTrendingSongs,
            scRemixSongs,
            scElectronicSongs,
            scHipHopSongs,
            scChillSongs,
            scSearchResults,
        ) {
            when (selectedSource) {
                HomeSourceTab.YOUTUBE -> null

                HomeSourceTab.SOUNDCLOUD ->
                    buildList {
                        if (scSearchResults.isEmpty()) {
                            if (offlineCachedSongs.isNotEmpty()) {
                                add(
                                    HomeShelf(
                                        key = "offline_cached_sc",
                                        title = "Доступно офлайн",
                                        items = offlineCachedSongs,
                                        style = HomeShelfStyle.CAROUSEL,
                                        headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                    ),
                                )
                            }
                            if (scTrendingSongs.isNotEmpty()) {
                                add(
                                    HomeShelf(
                                        key = "sc_trending_carousel",
                                        title = "В тренде • SoundCloud",
                                        items = scTrendingSongs,
                                        style = HomeShelfStyle.CAROUSEL,
                                        headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                    ),
                                )
                            }
                            if (scTopSongs.isNotEmpty()) {
                                add(
                                    HomeShelf(
                                        key = "sc_top_chart_grid",
                                        title = "Топ чарт • SoundCloud",
                                        items = scTopSongs,
                                        style = HomeShelfStyle.SONG_GRID,
                                        headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                        rows = 4,
                                        compactRows = true,
                                    ),
                                )
                            }
                            if (scRemixSongs.isNotEmpty()) {
                                add(
                                    HomeShelf(
                                        key = "sc_remixes_grid",
                                        title = "Ремиксы и эдиты",
                                        items = scRemixSongs,
                                        style = HomeShelfStyle.SONG_GRID,
                                        headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                        rows = 4,
                                        compactRows = true,
                                    ),
                                )
                            }
                            if (scElectronicSongs.isNotEmpty()) {
                                add(
                                    HomeShelf(
                                        key = "sc_electronic_carousel",
                                        title = "Электроника и Phonk",
                                        items = scElectronicSongs,
                                        style = HomeShelfStyle.CAROUSEL,
                                        headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                    ),
                                )
                            }
                            if (scHipHopSongs.isNotEmpty()) {
                                add(
                                    HomeShelf(
                                        key = "sc_hiphop_grid",
                                        title = "Хип-хоп и Рэп",
                                        items = scHipHopSongs,
                                        style = HomeShelfStyle.SONG_GRID,
                                        headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                        rows = 4,
                                        compactRows = true,
                                    ),
                                )
                            }
                            if (scChillSongs.isNotEmpty()) {
                                add(
                                    HomeShelf(
                                        key = "sc_chill_carousel",
                                        title = "Ночной вайб и Lo-Fi",
                                        items = scChillSongs,
                                        style = HomeShelfStyle.CAROUSEL,
                                        headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                    ),
                                )
                            }
                        }
                    }

                HomeSourceTab.YANDEX ->
                    buildList {
                        if (offlineCachedSongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "offline_cached_ym",
                                    title = "Доступно офлайн",
                                    items = offlineCachedSongs,
                                    style = HomeShelfStyle.CAROUSEL,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                ),
                            )
                        }
                        if (yandexDailySongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "ym_daily_grid",
                                    title = snapshot.yandexDailyTitle,
                                    items = yandexDailySongs,
                                    style = HomeShelfStyle.SONG_GRID,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                    rows = 4,
                                    compactRows = true,
                                ),
                            )
                        }
                        if (yandexChartSongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "ym_chart_grid",
                                    title = "Чарт Я.Музыки",
                                    items = yandexChartSongs,
                                    style = HomeShelfStyle.SONG_GRID,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                    rows = 4,
                                    compactRows = true,
                                ),
                            )
                        }
                        if (yandexArtistItems.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "ym_artists_carousel",
                                    title = "Артисты Я.Музыки",
                                    items = yandexArtistItems,
                                    style = HomeShelfStyle.CAROUSEL,
                                ),
                            )
                        }
                        if (yandexNewSongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "ym_new_releases_carousel",
                                    title = "Новые релизы",
                                    items = yandexNewSongs,
                                    style = HomeShelfStyle.CAROUSEL,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                ),
                            )
                        }
                        if (yandexPremiereSongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "ym_premiere_grid",
                                    title = snapshot.yandexPremiereTitle,
                                    items = yandexPremiereSongs,
                                    style = HomeShelfStyle.SONG_GRID,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                    rows = 4,
                                    compactRows = true,
                                ),
                            )
                        }
                        if (yandexDejaVuSongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "ym_dejavu_grid",
                                    title = snapshot.yandexDejaVuTitle,
                                    items = yandexDejaVuSongs,
                                    style = HomeShelfStyle.SONG_GRID,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                    rows = 4,
                                    compactRows = true,
                                ),
                            )
                        }
                        if (radarSongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "ym_radar_carousel",
                                    title = "Радар новинок",
                                    items = radarSongs,
                                    style = HomeShelfStyle.CAROUSEL,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                ),
                            )
                        }
                    }

                HomeSourceTab.VK ->
                    buildList {
                        if (offlineCachedSongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "offline_cached_vk",
                                    title = "Доступно офлайн",
                                    items = offlineCachedSongs,
                                    style = HomeShelfStyle.CAROUSEL,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                ),
                            )
                        }
                        if (vkRecSongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "vk_recs_grid",
                                    title = "Рекомендации VK",
                                    items = vkRecSongs,
                                    style = HomeShelfStyle.SONG_GRID,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                    rows = 4,
                                    compactRows = true,
                                ),
                            )
                        }
                        if (vkPopSongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "vk_popular_grid",
                                    title = "Чарт и популярное VK",
                                    items = vkPopSongs,
                                    style = HomeShelfStyle.SONG_GRID,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                    rows = 4,
                                    compactRows = true,
                                ),
                            )
                        }
                        if (vkArtistItems.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "vk_artists_carousel",
                                    title = "Артисты VK",
                                    items = vkArtistItems,
                                    style = HomeShelfStyle.CAROUSEL,
                                ),
                            )
                        }
                        if (vkNewSongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "vk_new_releases_carousel",
                                    title = "Новинки VK",
                                    items = vkNewSongs,
                                    style = HomeShelfStyle.CAROUSEL,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                ),
                            )
                        }
                        if (radarSongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "vk_radar_carousel",
                                    title = "Радар новинок",
                                    items = radarSongs,
                                    style = HomeShelfStyle.CAROUSEL,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                ),
                            )
                        }
                    }

                HomeSourceTab.DEEZER ->
                    buildList {
                        if (offlineCachedSongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "offline_cached_dz",
                                    title = "Доступно офлайн",
                                    items = offlineCachedSongs,
                                    style = HomeShelfStyle.CAROUSEL,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                ),
                            )
                        }
                        if (deezerSongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "dz_chart_grid",
                                    title = "Мировой чарт • Deezer",
                                    items = deezerSongs,
                                    style = HomeShelfStyle.SONG_GRID,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                    rows = 4,
                                    compactRows = true,
                                ),
                            )
                        }
                        if (deezerArtistItems.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "dz_artists_carousel",
                                    title = "Топ артистов • Deezer",
                                    items = deezerArtistItems,
                                    style = HomeShelfStyle.CAROUSEL,
                                ),
                            )
                        }
                        if (deezerNewSongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "dz_new_releases_carousel",
                                    title = "Новые релизы • Deezer",
                                    items = deezerNewSongs,
                                    style = HomeShelfStyle.CAROUSEL,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                ),
                            )
                        }
                        if (radarSongs.isNotEmpty()) {
                            add(
                                HomeShelf(
                                    key = "dz_radar_carousel",
                                    title = "Радар новинок",
                                    items = radarSongs,
                                    style = HomeShelfStyle.CAROUSEL,
                                    headerAction = HomeShelfHeaderAction.PLAY_ALL,
                                ),
                            )
                        }
                    }
            }
        }

    val listState = rememberLazyListState()
    var lastScrollToTopEvent by rememberSaveable { mutableLongStateOf(-1L) }
    LaunchedEffect(scrollToTopEvents) {
        scrollToTopEvents.collect { event ->
            if (event != lastScrollToTopEvent) {
                lastScrollToTopEvent = event
                listState.scrollToItem(0)
            }
        }
    }

    var selectedMenuItem by remember { mutableStateOf<YTItem?>(null) }
    var showSpeedDialSurpriseMenu by remember { mutableStateOf(false) }
    var isRefreshing by remember { mutableStateOf(false) }
    val showTopRefreshIndicator = isRefreshing || uiState.isRefreshing || CustomHomeShelvesBridge.isLoading
    val isTv = LocalIsTv.current
    var showFloatingActions by remember { mutableStateOf(true) }
    val fabNestedScrollConnection =
        remember {
            object : NestedScrollConnection {
                override fun onPreScroll(
                    available: Offset,
                    source: NestedScrollSource,
                ): Offset {
                    if (source == NestedScrollSource.UserInput) {
                        when {
                            available.y < -1f -> showFloatingActions = false
                            available.y > 1f -> showFloatingActions = true
                        }
                    }
                    return Offset.Zero
                }
            }
        }

    val selectedChip = uiState.selectedChip
    val miniPlayerInset = LocalMiniPlayerBottomInset.current
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val enablePullToRefresh = !isTv
    val topPadding = tabContentTopPadding()

    val initialTvFocusRequester = remember { FocusRequester() }
    RequestTvFocus(initialTvFocusRequester, enabled = rootActive && !showTopRefreshIndicator)

    fun shuffleHomeContent() {
        if (playerConnection == null) {
            Toast.makeText(context, playerNotReadyText, Toast.LENGTH_SHORT).show()
            return
        }
        val songs =
            if (selectedSource == HomeSourceTab.YOUTUBE) {
                uiState.loadedHomeSongs().filter(isHomeItemEnabled)
            } else {
                customSourceShelves
                    .orEmpty()
                    .flatMap { it.items }
                    .filterIsInstance<SongItem>()
                    .distinctBy { it.id }
                    .filter(isHomeItemEnabled)
            }
        if (songs.isEmpty()) {
            Toast.makeText(context, noPlayableItemsText, Toast.LENGTH_SHORT).show()
            return
        }
        playerConnection.shuffleQueue(
            songs,
            queueTitle = shuffleText,
        )
    }

    val homeContent: @Composable () -> Unit = {
        val sharedText = homeContentText()
        val onHomeItemClick: (YTItem) -> Unit = { item ->
            if (item is ArtistItem && item.id.startsWith("ext_artist_")) {
                scope.launch {
                    val resolved =
                        try {
                            withContext(Dispatchers.IO) {
                                GlobalYouTubeRepository.instance
                                    .searchFiltered(
                                        query = item.title,
                                        filter = SearchFilter.ARTIST,
                                        allowOfflineFallback = false,
                                    ).items
                                    .filterIsInstance<ArtistItem>()
                                    .firstOrNull { it.id.isNotBlank() }
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            null
                        }
                    if (resolved != null) {
                        val preview =
                            if (resolved.thumbnail.isNullOrBlank() && !item.thumbnail.isNullOrBlank()) {
                                resolved.copy(thumbnail = item.thumbnail)
                            } else {
                                resolved
                            }
                        CollectionPreviews.record(preview)
                        onNavigateToArtist(resolved.id)
                    } else {
                        val artistSongs =
                            customSourceShelves
                                .orEmpty()
                                .flatMap { it.items }
                                .filterIsInstance<SongItem>()
                                .filter { song ->
                                    song.artists.any { it.name.equals(item.title, ignoreCase = true) }
                                }.distinctBy { it.id }
                        if (artistSongs.isNotEmpty()) {
                            playerConnection?.playQueue(artistSongs, queueTitle = item.title)
                        } else {
                            Toast.makeText(context, "Не удалось открыть артиста ${item.title}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } else {
                handleItemClick(
                    item,
                    onNavigateToAlbum,
                    onNavigateToArtist,
                    onNavigateToPlaylist,
                    onNavigateToPodcast,
                    playerConnection,
                    scope,
                    onNavigateToBrowse,
                    startVideo = false,
                )
            }
        }
        HomeContent(
            uiState = uiState,
            shelfCache = viewModel.shared.shelfCache,
            shelves = customSourceShelves,
            onLoadMore = if (selectedSource == HomeSourceTab.YOUTUBE) viewModel.shared::loadMoreSections else null,
            text = sharedText,
            onVideoItemClick = { item ->
                when (item) {
                    is SongItem -> playSong(item, playerConnection, scope)
                    is BrowseItem -> onNavigateToVideoBrowse(item.id, item.params, item.title)
                    else -> Unit
                }
            },
            onItemClick = onHomeItemClick,
            onSpeedDialItemClick = { item ->
                if (item is SongItem) {
                    playerConnection?.startRadio(item)
                } else {
                    onHomeItemClick(item)
                }
            },
            onItemLongClick = { selectedMenuItem = it },
            onShuffleSongs = { songs -> playerConnection?.shuffleQueue(songs, queueTitle = sharedText.shuffle) },
            onPlaySongs = { songs -> playerConnection?.playQueue(songs, queueTitle = selectedSource.label) },
            onLibraryClick = onNavigateToLibrary,
            onLocalShelfClick = onNavigateToHomeSection,
            onArtistClick = { artistId -> onNavigateToArtist(artistId) },
            onPlayAlbum = { album ->
                playerConnection?.playAlbum(album.id, album.title)
            },
            isItemEnabled = isHomeItemEnabled,
            onShowSurpriseMenu = { showSpeedDialSurpriseMenu = true },
            currentSongId = remember(currentSong) { derivedStateOf { currentSong.value?.id } },
            isPlaying = isPlaying,
            isLandscape = isLandscape,
            speedDialSurpriseAtEndOfFirstPage = true,
            listState = listState,
            contentPadding =
                PaddingValues(
                    top = topPadding,
                    bottom = miniPlayerInset + 16.dp,
                ),
            modifier =
                Modifier
                    .fillMaxSize()
                    .onGloballyPositioned {
                        startupPresentation?.homeLaidOut = true
                    }.focusGroup()
                    .focusRestorer(),
            header = {
                if (isTv) {
                    item(key = "tv_refresh") {
                        Button(
                            onClick = {
                                if (selectedSource == HomeSourceTab.YOUTUBE) {
                                    isRefreshing = true
                                    viewModel.shared.refresh { isRefreshing = false }
                                } else {
                                    CustomHomeShelvesBridge.requestLoad(force = true)
                                }
                            },
                            enabled = rootActive && !showTopRefreshIndicator,
                            modifier =
                                Modifier
                                    .padding(horizontal = 16.dp, vertical = 8.dp)
                                    .focusRequester(initialTvFocusRequester)
                                    .tvFocusHighlight(),
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Text(stringResource(if (showTopRefreshIndicator) Res.string.refreshing else Res.string.refresh))
                        }
                    }
                }

                item(key = "home_source_tabs") {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(HomeSourceTab.entries) { tab ->
                            FilterChip(
                                selected = selectedSource == tab,
                                onClick = {
                                    selectedSource = tab
                                    if (tab != HomeSourceTab.SOUNDCLOUD) {
                                        scSearchExpanded = false
                                    }
                                },
                                label = { Text(tab.label) },
                            )
                        }
                    }
                }

                if (selectedSource == HomeSourceTab.YOUTUBE) {
                    when {
                        uiState.showLoadingPlaceholder -> {
                            item(key = "home_loading") {
                                HomeLoadingPlaceholder(isLandscape = isLandscape)
                            }
                        }

                        isOffline && uiState.hasNoHomeContent() -> {
                            item(key = "home_offline") {
                                Text(stringResource(Res.string.home_offline_empty), modifier = Modifier.padding(24.dp))
                            }
                        }

                        !isOffline && !uiState.error.isNullOrBlank() -> {
                            item {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                ) {
                                    Text(stringResource(Res.string.error_occurred))
                                    ErrorBox(stringResource(Res.string.home_load_failed))
                                    TextButton(onClick = { viewModel.shared.refresh {} }, shapes = ButtonDefaults.shapes()) {
                                        Text(stringResource(Res.string.try_again))
                                    }
                                }
                            }
                        }

                        else -> {
                            item {
                                ChipShelf(
                                    options = uiState.chips,
                                    selectedOption = selectedChip,
                                    onSelectionChange = viewModel.shared::toggleChip,
                                    label = { it.title },
                                    modifier = Modifier.padding(top = 1.dp),
                                )
                            }
                        }
                    }
                } else if (selectedSource == HomeSourceTab.SOUNDCLOUD) {
                    item(key = "sc_quick_actions") {
                        val quickTags =
                            remember {
                                listOf(
                                    "Ремиксы" to "remix edit",
                                    "Фонк" to "phonk drift",
                                    "Электроника" to "electronic house",
                                    "Хип-хоп" to "hip hop rap",
                                    "Lo-Fi" to "lofi chill",
                                )
                            }
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            item(key = "sc_chip_search") {
                                FilterChip(
                                    selected = scSearchExpanded || (scSubmittedQuery.isNotBlank() && scActiveTag == null),
                                    onClick = {
                                        if (scSearchExpanded && scQuery.isBlank() && scSubmittedQuery.isBlank()) {
                                            scSearchExpanded = false
                                            keyboardController?.hide()
                                        } else {
                                            scSearchExpanded = !scSearchExpanded
                                            if (!scSearchExpanded) keyboardController?.hide()
                                        }
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = MetrolistIcons.Outlined.Search,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    },
                                    label = { Text("Поиск") },
                                )
                            }
                            items(quickTags, key = { it.first }) { (tagLabel, tagQuery) ->
                                val isTagSelected = scActiveTag == tagLabel
                                FilterChip(
                                    selected = isTagSelected,
                                    onClick = {
                                        if (isTagSelected) {
                                            scActiveTag = null
                                            scQuery = ""
                                            scSubmittedQuery = ""
                                            scSearchResults = emptyList()
                                            scError = null
                                        } else {
                                            scActiveTag = tagLabel
                                            scSearchExpanded = false
                                            scQuery = tagQuery
                                            keyboardController?.hide()
                                            runSoundCloudSearch(tagQuery)
                                        }
                                    },
                                    label = { Text(tagLabel) },
                                )
                            }
                        }
                    }
                    if (scSearchExpanded || scLoading || !scError.isNullOrBlank()) {
                        item(key = "sc_search_bar") {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                AnimatedVisibility(visible = scSearchExpanded) {
                                    Surface(
                                        shape = RoundedCornerShape(999.dp),
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        modifier = Modifier.fillMaxWidth().height(44.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxSize().padding(start = 14.dp, end = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Icon(
                                                imageVector = MetrolistIcons.Outlined.Search,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Box(
                                                modifier = Modifier.weight(1f),
                                                contentAlignment = Alignment.CenterStart,
                                            ) {
                                                if (scQuery.isEmpty()) {
                                                    Text(
                                                        text = "Поиск в SoundCloud…",
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                                BasicTextField(
                                                    value = scQuery,
                                                    onValueChange = { scQuery = it },
                                                    singleLine = true,
                                                    textStyle =
                                                        MaterialTheme.typography.bodyMedium.copy(
                                                            color = MaterialTheme.colorScheme.onSurface,
                                                        ),
                                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                                    keyboardActions =
                                                        KeyboardActions(
                                                            onSearch = {
                                                                scActiveTag = null
                                                                keyboardController?.hide()
                                                                runSoundCloudSearch()
                                                            },
                                                        ),
                                                    modifier =
                                                        Modifier
                                                            .fillMaxWidth()
                                                            .focusRequester(scSearchFocusRequester),
                                                )
                                            }
                                            IconButton(
                                                onClick = {
                                                    if (scQuery.isNotBlank()) {
                                                        scActiveTag = null
                                                        scQuery = ""
                                                        scSubmittedQuery = ""
                                                        scSearchResults = emptyList()
                                                        scError = null
                                                    } else {
                                                        scSearchExpanded = false
                                                        keyboardController?.hide()
                                                    }
                                                },
                                                modifier = Modifier.size(32.dp),
                                            ) {
                                                Icon(
                                                    imageVector = MetrolistIcons.Outlined.Close,
                                                    contentDescription = "Закрыть",
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                        }
                                    }
                                }
                                if (scLoading) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        modifier = Modifier.padding(vertical = 2.dp),
                                    ) {
                                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                                        Text(
                                            text = if (scSubmittedQuery.isNotBlank()) "Ищу в SoundCloud…" else "Загружаю SoundCloud…",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                if (!scError.isNullOrBlank()) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Text(
                                            text = scError.orEmpty(),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TextButton(
                                            onClick = {
                                                if (scSubmittedQuery.isNotBlank()) {
                                                    runSoundCloudSearch(scQuery)
                                                } else {
                                                    reloadSoundCloudCharts()
                                                }
                                            },
                                        ) {
                                            Text(stringResource(Res.string.try_again))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (scSearchResults.isNotEmpty()) {
                        item(key = "sc_search_header") {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "«$scSubmittedQuery» (${scSearchResults.size})",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(
                                        onClick = {
                                            playerConnection?.playQueue(scSearchResults, queueTitle = "SoundCloud")
                                        },
                                    ) {
                                        Text("Слушать все")
                                    }
                                    IconButton(
                                        onClick = {
                                            scActiveTag = null
                                            scQuery = ""
                                            scSubmittedQuery = ""
                                            scSearchResults = emptyList()
                                            scSearchExpanded = false
                                            scError = null
                                        },
                                        modifier = Modifier.size(32.dp),
                                    ) {
                                        Icon(
                                            imageVector = MetrolistIcons.Outlined.Close,
                                            contentDescription = "Сбросить поиск",
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            }
                        }
                        items(scSearchResults.size, key = { idx -> "sc_res_${scSearchResults[idx].id}" }) { idx ->
                            val song = scSearchResults[idx]
                            val artistLabel = song.artists.joinToString(", ") { it.name }.trim()
                            val isLikedNow = remember(song.id, likedIds) { SongLikeState.isSongLiked(song) }
                            val coverUrl = song.thumbnail?.takeIf { it.isNotBlank() } ?: CustomMascotAssets.fallbackCoverUri
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 3.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable {
                                            playerConnection?.playQueue(
                                                scSearchResults,
                                                startIndex = idx,
                                                queueTitle = "SoundCloud",
                                            )
                                        },
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    AsyncImage(
                                        url = coverUrl,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.size(46.dp).clip(RoundedCornerShape(10.dp)),
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = song.title,
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (artistLabel.isNotBlank()) {
                                            Text(
                                                text = artistLabel,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    IconButton(
                                        onClick = {
                                            val matchBefore = SongLikeState.findMatchingLikedSong(song)
                                            val isNowLiked = SongLikeState.toggleLike(song)
                                            val target = matchBefore ?: song
                                            val targetArtist = target.artists.joinToString(", ") { it.name }.trim().ifBlank { artistLabel }
                                            if (isNowLiked) {
                                                customConfigStore.likeTrack(
                                                    artist = targetArtist,
                                                    title = target.title,
                                                    songId = target.id,
                                                    thumbnail = target.thumbnail?.takeUnless { CustomMascotAssets.isFallbackCoverUri(it) },
                                                )
                                                aiWaveEngine.recordLike(target)
                                                if (customConfigStore.current.cacheWaveAndDownloadLikes) {
                                                    CustomMediaCacheManager.downloadLikedTrack(target, null)
                                                }
                                                Toast.makeText(context, "Добавлено в лайки Volna", Toast.LENGTH_SHORT).show()
                                            } else {
                                                customConfigStore.removeLikedTrackBackup(target.id, targetArtist, target.title)
                                                CustomMediaCacheManager.removeLikedDownload(target.id)
                                            }
                                        },
                                    ) {
                                        Icon(
                                            imageVector = if (isLikedNow) MetrolistIcons.Filled.Favorite else MetrolistIcons.Outlined.FavoriteBorder,
                                            contentDescription = "Лайк",
                                            tint = if (isLikedNow) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    } else if (!scLoading && scSubmittedQuery.isNotBlank() && scError.isNullOrBlank()) {
                        item(key = "sc_empty_search") {
                            Text(
                                text = "По запросу «$scSubmittedQuery» ничего не найдено",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                            )
                        }
                    }
                } else {
                    if (customSourceShelves.isNullOrEmpty()) {
                        item(key = "custom_source_empty") {
                            if (CustomHomeShelvesBridge.isLoading) {
                                HomeLoadingPlaceholder(isLandscape = isLandscape)
                            } else {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 20.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text =
                                            when {
                                                isOffline -> "Нет сети — чарт обновится при подключении"
                                                selectedSource == HomeSourceTab.VK ->
                                                    "Войди в ВК в Настройках → Источники и ИИ-движок, чтобы видеть рекомендации и чарт VK"
                                                else -> "Чарт пока не загружен"
                                            },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (!isOffline) {
                                        TextButton(
                                            onClick = { CustomHomeShelvesBridge.requestLoad(force = true) },
                                            shapes = ButtonDefaults.shapes(),
                                        ) {
                                            Text(stringResource(Res.string.try_again))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
        )
    }

    Box(
        modifier = Modifier.fillMaxSize().nestedScroll(fabNestedScrollConnection),
    ) {
        if (enablePullToRefresh) {
            val pullToRefreshState = rememberPullToRefreshState()
            PullToRefreshBox(
                isRefreshing = showTopRefreshIndicator,
                onRefresh = {
                    if (selectedSource == HomeSourceTab.YOUTUBE) {
                        isRefreshing = true
                        viewModel.shared.refresh { isRefreshing = false }
                    } else if (selectedSource == HomeSourceTab.SOUNDCLOUD) {
                        if (scSubmittedQuery.isNotBlank()) {
                            runSoundCloudSearch(scQuery)
                        } else {
                            reloadSoundCloudCharts()
                        }
                    } else {
                        CustomHomeShelvesBridge.requestLoad(force = true)
                    }
                },
                state = pullToRefreshState,
                indicator = {
                    RefreshIndicator(
                        state = pullToRefreshState,
                        isRefreshing = showTopRefreshIndicator,
                        modifier =
                            Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = topPadding),
                    )
                },
                modifier = Modifier.fillMaxSize(),
            ) {
                homeContent()
            }
        } else {
            homeContent()
        }

        if (!isTv) {
            AnimatedVisibility(
                visible = (LocalIsTv.current || showFloatingActions),
                enter = fadeIn() + slideInVertically { it / 2 },
                exit = fadeOut() + slideOutVertically { it / 2 },
                modifier =
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(
                            bottom = floatingActionsBottomInset.value,
                        ),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    SmallFloatingActionButton(
                        onClick = onNavigateToRecognition,
                        shape = RoundedCornerShape(8.dp),
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ) {
                        Icon(
                            imageVector = MetrolistIcons.Outlined.AudioCapture,
                            contentDescription = stringResource(Res.string.recognize_music),
                        )
                    }
                    FloatingActionButton(
                        onClick = ::shuffleHomeContent,
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(
                            imageVector = MetrolistIcons.Rounded.Shuffle,
                            contentDescription = stringResource(Res.string.shuffle),
                        )
                    }
                }
            }
        }
    }

    HomeItemMenu(
        selectedItem = selectedMenuItem,
        onDismiss = { selectedMenuItem = null },
        onNavigateToAlbum = onNavigateToAlbum,
        onNavigateToArtist = onNavigateToArtist,
        onNavigateToPodcast = onNavigateToPodcast,
        onSongMetadataUpdated = viewModel.shared::updateSongMetadata,
        active = rootActive,
    )

    PopupVisibility(visible = rootActive && showSpeedDialSurpriseMenu) {
        HomeSpeedDialSurpriseMenu(
            isPinned = uiState.speedDialSurprisePinned,
            onDismiss = { showSpeedDialSurpriseMenu = false },
            onSetPinned = viewModel.shared::setSpeedDialSurprisePinned,
        )
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun HomeSpeedDialSurpriseMenu(
    isPinned: Boolean,
    onDismiss: () -> Unit,
    onSetPinned: (Boolean) -> Unit,
) {
    AdaptiveModalBottomSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text(
                text = stringResource(Res.string.shuffle),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
            ListItem(
                leadingContent = {
                    Icon(
                        if (isPinned) MetrolistIcons.Outlined.KeepOff else MetrolistIcons.Filled.PushPin,
                        contentDescription = null,
                    )
                },
                modifier =
                    Modifier.clickable {
                        onSetPinned(!isPinned)
                        onDismiss()
                    },
            ) {
                Text(stringResource(if (isPinned) Res.string.unpin_from_speed_dial else Res.string.pin_to_speed_dial))
            }
        }
    }
}
