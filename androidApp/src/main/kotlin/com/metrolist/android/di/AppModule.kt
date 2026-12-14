/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.di

import coil3.ImageLoader
import coil3.imageLoader
import com.metrolist.android.custom.AiWaveEngine
import com.metrolist.android.custom.CustomConfigStore
import com.metrolist.android.custom.DeezerReferenceClient
import com.metrolist.android.custom.GeminiClient
import com.metrolist.android.custom.HybridStreamResolver
import com.metrolist.android.custom.SoundCloudProvider
import com.metrolist.android.custom.VkMusicProvider
import com.metrolist.android.custom.YandexMusicProvider
import com.metrolist.android.playback.AudioCacheManager
import com.metrolist.android.playback.PlayerConnection
import com.metrolist.android.playback.SongDownloadManager
import com.metrolist.android.widget.MetrolistWidgetManager
import com.metrolist.android.widget.PlaylistWidgetManager
import com.metrolist.innertubex.InnerTube
import com.metrolist.innertubex.cipher.RemotePlayerConfigStore
import com.metrolist.innertubex.cipher.YouTubeCipherService
import com.metrolist.innertubex.extraction.InnerTubeExtractor
import com.metrolist.innertubex.extraction.TokenProvider
import com.metrolist.innertubex.extraction.YtConfigParserImpl
import com.metrolist.innertubex.extraction.strategy.ContentAwareFallbackStrategy
import com.metrolist.shared.api.YouTubeRepository
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.db.daos.DatabaseDao
import com.metrolist.shared.db.entities.toSongItem
import com.metrolist.shared.db.getDatabaseBuilder
import com.metrolist.shared.youtube.logging.MetrolistInnerTubeLogger
import com.metrolist.shared.youtube.playback.DefaultStreamResolver
import com.metrolist.shared.youtube.playback.LocalAudioSource
import com.metrolist.shared.youtube.playback.StreamResolver
import com.metrolist.shared.youtube.strategy.ClientHealthTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.koin.android.ext.koin.androidContext
import org.koin.dsl.module

val appModule =
    module {
        single<CoroutineScope> {
            CoroutineScope(SupervisorJob() + Dispatchers.Default)
        }

        single<MusicDatabase> {
            getDatabaseBuilder(androidContext()).build()
        }

        single<DatabaseDao> {
            get<MusicDatabase>().dao()
        }

        single<AudioCacheManager> {
            AudioCacheManager(
                context = androidContext(),
                database = get(),
            )
        }

        single<LocalAudioSource> {
            LocalAudioSource { id, song ->
                val storedSong = song ?: get<MusicDatabase>().dao().getSongById(id)?.toSongItem()
                storedSong
                    ?.takeUnless { HybridStreamResolver.shouldBypassAudioCache(it) }
                    ?.let { get<AudioCacheManager>().getCachedPlaybackResource(it) }
            }
        }

        single<SongDownloadManager> {
            SongDownloadManager(
                context = androidContext(),
                audioCacheManager = get(),
                database = get(),
            )
        }

        single<ImageLoader> {
            androidContext().imageLoader
        }

        single<PlayerConnection> {
            PlayerConnection(
                context = androidContext(),
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            )
        }

        single<PlaylistWidgetManager> {
            PlaylistWidgetManager(
                context = androidContext(),
                database = get(),
                applicationScope = get(),
                imageLoader = get(),
            )
        }

        single<MetrolistWidgetManager> {
            MetrolistWidgetManager(
                context = androidContext(),
                playlistWidgetManager = get(),
                imageLoader = get(),
            )
        }

        single(createdAtStart = true) {
            CustomConfigStore(androidContext())
        }

        single { DeezerReferenceClient() }

        single { YandexMusicProvider(get()) }

        single { VkMusicProvider(get()) }

        single { SoundCloudProvider(androidContext()) }

        single { GeminiClient(get()) }

        // Инициализируем при старте, чтобы фоновый запуск (Bluetooth / Android Auto / виджет) всегда видел волну
        single(createdAtStart = true) { AiWaveEngine(get(), get(), get(), get(), get()) }

        single<StreamResolver> {
            val baseResolver =
                DefaultStreamResolver(
                    extractor = get(),
                    innerTube = get(),
                    tokenProvider = getOrNull(),
                    clientHealthTracker = get(),
                    playerConfigRefresh = { get<YouTubeCipherService>().refreshAfterStreamRejection() },
                    localAudioSource = getOrNull<LocalAudioSource>(),
                )
            HybridStreamResolver(
                delegate = baseResolver,
                configStore = get(),
                deezerClient = get(),
                yandexProvider = get(),
                vkProvider = get(),
                soundCloudProvider = get(),
            )
        }

        includes(viewModelsModule)
    }
