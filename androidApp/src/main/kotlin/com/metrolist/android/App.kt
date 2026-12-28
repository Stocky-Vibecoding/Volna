/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.webkit.WebView
import androidx.compose.runtime.snapshots.Snapshot
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import coil3.ImageLoader
import coil3.SingletonImageLoader
import com.metrolist.android.custom.CommunityListsManager
import com.metrolist.android.custom.CustomAuthWebViewHelper
import com.metrolist.android.custom.CustomAutoBackupManager
import com.metrolist.android.custom.CustomCatalogProvider
import com.metrolist.android.custom.CustomConfigStore
import com.metrolist.android.custom.CustomMediaCacheManager
import com.metrolist.android.custom.ExternalCatalogTrack
import com.metrolist.android.custom.GeminiUsageTracker
import com.metrolist.android.custom.LocalCensorshipAdvisor
import com.metrolist.android.custom.TelegramSyncManager
import com.metrolist.android.custom.TrackBindingCache
import com.metrolist.android.custom.YandexMusicProvider
import com.metrolist.shared.api.lyrics.ExternalLyricsBridge
import com.metrolist.shared.model.LyricsWithProvider
import com.metrolist.android.di.appModule
import com.metrolist.android.locale.AppLocale
import com.metrolist.android.onboarding.OnboardingManager
import com.metrolist.android.playback.AudioCacheManager
import com.metrolist.android.playback.DownloadService
import com.metrolist.android.playback.MusicService
import com.metrolist.android.playback.SongDownloadManager
import com.metrolist.android.quicksettings.MusicRecognizerTileService
import com.metrolist.android.recognition.MusicRecognitionService
import com.metrolist.android.ui.GlobalPlaybackNetworkMonitor
import com.metrolist.android.utils.CrashHandler
import com.metrolist.android.utils.IconUtils
import com.metrolist.android.utils.SentryManager
import com.metrolist.android.utils.createAppImageLoader
import com.metrolist.android.utils.isAndroidTv
import com.metrolist.android.widget.MusicWidgetReceiver
import com.metrolist.android.widget.PlaylistWidgetReceiver
import com.metrolist.android.widget.RecognizerWidgetReceiver
import com.metrolist.android.widget.RecognizerWidgets
import com.metrolist.android.widget.TurntableWidgetReceiver
import com.metrolist.shared.api.playlistSongs
import com.metrolist.shared.auth.AuthManager
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.db.checkAndroidDatabaseVersion
import com.metrolist.shared.equalizer.EqualizerProfiles
import com.metrolist.shared.settings.BlockedContent
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.GlobalYouTube
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.state.SongLikeState
import com.metrolist.shared.state.SongMetadataState
import com.metrolist.shared.state.coreModule
import com.metrolist.shared.utils.isCrashReportingAvailable
import com.metrolist.shared.youtube.di.sharedModule
import com.metrolist.shared.youtube.playback.AndroidContextProvider
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttp
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.setResourceReaderAndroidContext
import org.koin.android.ext.android.get
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import timber.log.Timber
import java.io.File

class App :
    Application(),
    SingletonImageLoader.Factory {
    internal val startup = AppStartup()
    internal lateinit var recovery: StartupRecovery
        private set
    internal var infrastructureReady = false
        private set
    internal var restoringBackup = false
        private set

    val playbackNetworkMonitor by lazy { GlobalPlaybackNetworkMonitor(this) }

    lateinit var onboardingManager: OnboardingManager
        private set

    companion object {
        private const val TAG = "App"
        lateinit var instance: App
            private set

        private var startupUpdateCheckClaimed = false

        @Synchronized
        fun claimStartupUpdateCheck(): Boolean {
            if (startupUpdateCheckClaimed) return false
            startupUpdateCheckClaimed = true
            return true
        }
    }

    override fun attachBaseContext(base: Context) {
        val process = currentProcessName()
        if (process != "${base.packageName}:crash") CrashHandler.install(base)
        if (process == "${base.packageName}:crash") {
            super.attachBaseContext(base)
            return
        }
        if (currentProcessName() == "${base.packageName}:potoken") {
            super.attachBaseContext(base)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) WebView.setDataDirectorySuffix("potoken")
        } else if (process == base.packageName) {
            recovery =
                StartupRecovery(CrashHandler.store(base).pendingReportId()) {
                    infrastructureReady = false
                    CrashHandler.record(base, it)
                }
            var context = base
            recovery.run { context = AppLocale.wrap(base) }
            super.attachBaseContext(context)
        } else {
            super.attachBaseContext(AppLocale.wrap(base))
        }
    }

    @OptIn(ExperimentalResourceApi::class)
    override fun onCreate() {
        super.onCreate()
        instance = this
        AndroidContextProvider.applicationContext = applicationContext
        val processName = currentProcessName()
        if (processName == packageName) {
            Settings.shared.hasCanvasToggle = true
            recovery.run { initializeMainProcess() }
            return
        }
        setResourceReaderAndroidContext(applicationContext)
        if (processName == "$packageName:potoken" || processName == "$packageName:crash") {
            OkHttp.initialize(this)
        }
        if (processName == "$packageName:potoken" && BuildConfig.DEBUG) Timber.plant(Timber.DebugTree())
    }

    @OptIn(ExperimentalResourceApi::class)
    private fun initializeMainProcess() {
        setResourceReaderAndroidContext(applicationContext)
        val appStart = SystemClock.elapsedRealtime()
        restoringBackup = false
        CoroutineScope(Dispatchers.Main.immediate).launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                startup.initialize(
                    restore = {},
                    start = {
                        initializeApp(appStart)
                        infrastructureReady = true
                        withContext(Dispatchers.IO) {
                            Snapshot.withMutableSnapshot { SongLikeState.initialize() }
                            AuthManager().restorePersistedSession()
                        }
                        if (onboardingManager.isComplete) startDatabaseDependentServices()
                    },
                )
            } catch (error: Throwable) {
                recovery.capture(error)
            }
        }
    }

    private fun initializeApp(appStart: Long) {
        checkAndroidDatabaseVersion(this)
        playbackNetworkMonitor.start()
        AppLocale.sync(this)
        onboardingManager = OnboardingManager(this)
        setPlaybackServicesEnabled(onboardingManager.isComplete)
        EqualizerProfiles.ensureDefaultProfile()

        if (onboardingManager.isComplete) SentryManager.initialize(this)

        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }

        val koinStart = SystemClock.elapsedRealtime()
        startKoin {
            androidContext(this@App)
            modules(coreModule, sharedModule, appModule)
        }
        Timber.tag(TAG).d("Koin init complete elapsed=%dms", SystemClock.elapsedRealtime() - koinStart)

        CustomMediaCacheManager.init(applicationContext)
        CustomCatalogProvider.initDiskCache(applicationContext)
        CustomAuthWebViewHelper.registerContext(applicationContext)
        GeminiUsageTracker.init(applicationContext)
        CommunityListsManager.init(applicationContext)
        com.metrolist.android.custom.automix.AutoMixAnalyzerService.init(applicationContext)
        ExternalLyricsBridge.primaryFetcher = { title, artist, _, videoId ->
            val binding = TrackBindingCache.get(videoId.orEmpty(), artist, title)
            val ymId =
                videoId?.takeIf { it.startsWith("ym_") && !it.startsWith("ym_alb_") }?.removePrefix("ym_")
                    ?: binding?.yandexId
            val fkLyrics = CommunityListsManager.fetchUncensoredLyrics(ymId, artist, title)
            if (!fkLyrics.isNullOrBlank()) {
                LyricsWithProvider(fkLyrics, "F_ckCensor")
            } else if (LocalCensorshipAdvisor.isRussianTrack(artist, title) || !ymId.isNullOrBlank()) {
                get<YandexMusicProvider>()
                    .fetchLyrics(trackId = ymId, artist = artist, title = title)
                    ?.let { LyricsWithProvider(it, "Яндекс.Музыка") }
            } else {
                null
            }
        }
        ExternalLyricsBridge.fallbackFetcher = { title, artist, _, videoId ->
            val binding = TrackBindingCache.get(videoId.orEmpty(), artist, title)
            val ymId =
                videoId?.takeIf { it.startsWith("ym_") && !it.startsWith("ym_alb_") }?.removePrefix("ym_")
                    ?: binding?.yandexId
            get<YandexMusicProvider>()
                .fetchLyrics(trackId = ymId, artist = artist, title = title)
                ?.let { LyricsWithProvider(it, "Яндекс.Музыка") }
        }
        CustomCatalogProvider.externalYouTubeLikesFetcher = {
            if (Settings.shared.innerTubeCookie.isBlank()) {
                emptyList()
            } else {
                val songs =
                    GlobalYouTubeRepository.instance
                        .getPlaylist(
                            playlistId = "LM",
                            applyContentFilters = false,
                            allowOfflineFallback = true,
                        ).playlistSongs()
                songs.map { song ->
                    ExternalCatalogTrack(
                        source = "youtube",
                        externalId = song.id,
                        artist = song.artists.joinToString(", ") { it.name }.trim(),
                        title = song.title,
                        durationSec = song.duration,
                        coverUrl = song.thumbnail,
                        isExplicit = song.isExplicit,
                    )
                }
            }
        }

        get<CoroutineScope>().launch {
            IconUtils.syncWithPreference(this@App)
        }

        val nm = NotificationManagerCompat.from(this)
        nm.createNotificationChannel(
            NotificationChannelCompat
                .Builder(SongDownloadManager.CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(getString(R.string.downloads))
                .build(),
        )
        nm.createNotificationChannel(
            NotificationChannelCompat
                .Builder(SongDownloadManager.COMPLETION_CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                .setName(getString(R.string.completed_downloads))
                .build(),
        )

        Timber.tag(TAG).d("App onCreate complete elapsed=%dms", SystemClock.elapsedRealtime() - appStart)
    }

    fun completeOnboarding(sendCrashReports: Boolean) {
        if (isCrashReportingAvailable()) Settings.shared.sentryEnabled = sendCrashReports
        onboardingManager.complete()
        setPlaybackServicesEnabled(true)
        SentryManager.initialize(this)
        startDatabaseDependentServices()
    }

    private fun setPlaybackServicesEnabled(enabled: Boolean) {
        val state =
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        listOf(MusicService::class.java, DownloadService::class.java).forEach { service ->
            packageManager.setComponentEnabledSetting(
                ComponentName(this, service),
                state,
                PackageManager.DONT_KILL_APP,
            )
        }
    }

    private fun startDatabaseDependentServices() {
        get<CoroutineScope>().launch(Dispatchers.IO) {
            SongLikeState.recoverDatabaseLikes(get<MusicDatabase>())
            TelegramSyncManager.initOnStartup(applicationContext, get<CustomConfigStore>())
            CustomAutoBackupManager.runIfDue(
                appContext = applicationContext,
                configStore = get<CustomConfigStore>(),
                extraLikedIds = SongLikeState.likedSongIds,
            )
        }
        get<CoroutineScope>().launch {
            MusicRecognitionService.status.collect {
                try {
                    TileService.requestListeningState(this@App, ComponentName(this@App, MusicRecognizerTileService::class.java))
                } catch (_: IllegalArgumentException) {
                    // Secondary profiles such as MIUI's Dual Apps (user 999) cannot host Quick Settings tiles.
                }
            }
        }
        get<CoroutineScope>().launch {
            MusicRecognitionService.status.collectLatest {
                RecognizerWidgets.update(this@App)
            }
        }
        SongMetadataState.bind(get<MusicDatabase>(), get<CoroutineScope>())
        get<SongDownloadManager>().observeTrackedPlaylists(get<CoroutineScope>())
        get<CoroutineScope>().launch {
            PlaybackNetworkStateStore.state
                .map { it.connected }
                .distinctUntilChanged()
                .collectLatest { connected ->
                    if (connected) get<AudioCacheManager>().repairDownloadedArtwork()
                }
        }
        get<CoroutineScope>().launch {
            val settings = Settings.shared
            val location = Json.encodeToString(listOf(settings.audioCacheLocation, settings.downloadLocation, settings.customDownloadPath))
            val now = System.currentTimeMillis()
            if (get<AudioCacheManager>().needsLegacyAudioImport() ||
                startupMaintenanceDue(settings.androidLastStorageAudit, now, STORAGE_AUDIT_INTERVAL_MS) ||
                settings.androidStorageAuditLocation != location
            ) {
                runStartupStorageAudit(
                    audit = { get<AudioCacheManager>().reconcileStorage() },
                    onSuccess = {
                        settings.androidStorageAuditLocation = location
                        settings.androidLastStorageAudit = now
                    },
                    onFailure = { Timber.tag(TAG).w(it, "Startup storage audit failed; retrying on next startup") },
                )
            }
        }
        get<CoroutineScope>().launch {
            val now = System.currentTimeMillis()
            if (PlaybackNetworkStateStore.current.connected &&
                startupMaintenanceDue(Settings.shared.androidLastTrackedPlaylistSync, now, TRACKED_PLAYLIST_SYNC_INTERVAL_MS)
            ) {
                if (get<SongDownloadManager>().syncTrackedPlaylists()) Settings.shared.androidLastTrackedPlaylistSync = now
            }
        }
        get<CoroutineScope>().launch {
            SongLikeState.newLikes.collect { song ->
                if (Settings.shared.autoDownloadOnLike) get<SongDownloadManager>().download(song)
            }
        }
        get<CoroutineScope>().launch(Dispatchers.IO) {
            if (get<SongDownloadManager>().hasRunnableDownloads()) DownloadService.start(this@App)
        }
    }

    override fun newImageLoader(context: Context): ImageLoader = createAppImageLoader(context)
}

private fun currentProcessName(): String =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        Application.getProcessName()
    } else {
        File("/proc/self/cmdline").readText().substringBefore('\u0000')
    }
