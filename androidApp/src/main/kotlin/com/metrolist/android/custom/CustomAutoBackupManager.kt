package com.metrolist.android.custom

import android.content.Context
import android.util.Log
import com.metrolist.shared.state.SongLikeState
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AutoBackupInfo(
    val fileName: String,
    val timestampMs: Long,
    val sizeBytes: Long,
)

/**
 * Тихий автобэкап полного `.json`-профиля (лайки, порядок, вкус, локальные скробблы, источники, ЧС, цензура):
 * - на устройство раз в 5 дней (ротация 3 файлов);
 * - в «Избранное» Telegram (TDLib) с настраиваемым циклом (1 / 3 / 5 / 7 / 14 дней).
 * Оба режима можно полностью отключить в настройках.
 */
object CustomAutoBackupManager {
    private const val TAG = "CustomAutoBackup"
    private const val DIR_NAME = "autobackups"
    private const val FILE_PREFIX = "volna_auto_"
    private const val LEGACY_FILE_PREFIX = "metrolist_auto_"
    private const val FILE_SUFFIX = ".json"
    private const val PREFS_NAME = "stocky_autobackup_prefs"
    private const val KEY_LAST_BACKUP_MS = "last_backup_ms"
    private const val LOCAL_BACKUP_INTERVAL_MS = 5L * 24L * 60L * 60L * 1_000L
    private const val DAY_MS = 24L * 60L * 60L * 1_000L
    private const val MAX_ROTATED_FILES = 3

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun runIfDue(
        appContext: Context,
        configStore: CustomConfigStore,
        extraLikedIds: Set<String> = emptySet(),
    ) {
        val ctx = appContext.applicationContext
        ioScope.launch {
            val cfg = configStore.current
            val hasMeaningfulData =
                cfg.yandexToken.isNotBlank() ||
                    cfg.vkToken.isNotBlank() ||
                    cfg.geminiApiKey.isNotBlank() ||
                    cfg.likedTracksBackup.isNotEmpty() ||
                    cfg.localArtistStats.isNotEmpty() ||
                    LocalScrobbleHistory.count() > 0 ||
                    SongLikeState.likedSongs.isNotEmpty() ||
                    extraLikedIds.isNotEmpty()
            if (!hasMeaningfulData) return@launch

            val now = System.currentTimeMillis()
            if (cfg.autoBackupEnabled) {
                val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val last = prefs.getLong(KEY_LAST_BACKUP_MS, 0L)
                if (now - last >= LOCAL_BACKUP_INTERVAL_MS || listBackups(ctx).isEmpty()) {
                    createBackupNow(ctx, configStore, extraLikedIds)
                }
            }

            val intervalMs = cfg.telegramBackupIntervalDays.coerceIn(1, 30).toLong() * DAY_MS
            val telegramDue =
                cfg.telegramBackupEnabled &&
                    cfg.telegramAutoBackupEnabled &&
                    cfg.telegramUserId != 0L &&
                    PlaybackNetworkStateStore.current.connected &&
                    now - cfg.lastTelegramBackupMs >= intervalMs
            if (telegramDue) {
                if (!TelegramSyncManager.isAuthorized) {
                    withTimeoutOrNull(12_000L) {
                        TelegramSyncManager.authState.first {
                            it is TelegramAuthUiState.Authorized ||
                                it is TelegramAuthUiState.WaitPhone ||
                                it is TelegramAuthUiState.Error
                        }
                    }
                }
                if (TelegramSyncManager.isAuthorized) {
                    pushToTelegramNow(
                        appContext = ctx,
                        configStore = configStore,
                        extraLikedIds = extraLikedIds,
                    )
                }
            }
        }
    }

    suspend fun pushToTelegramNow(
        appContext: Context,
        configStore: CustomConfigStore,
        extraLikedIds: Set<String> = emptySet(),
    ): Result<TelegramBackupUploadResult> {
        val cfg = configStore.current
        if (!cfg.telegramBackupEnabled) {
            return Result.failure(IllegalStateException("Копирование в Telegram отключено"))
        }
        val payload =
            configStore.exportToJson(
                extraLikedIds = extraLikedIds,
                includeSecrets = cfg.telegramBackupIncludeTokens,
            )
        val likesCount = maxOf(SongLikeState.likedSongs.size, cfg.likedTracksBackup.size, extraLikedIds.size)
        val scrobblesCount = LocalScrobbleHistory.count()
        return TelegramSyncManager
            .uploadBackupToSavedMessages(
                context = appContext,
                configStore = configStore,
                jsonPayload = payload,
                likesCount = likesCount,
                scrobblesCount = scrobblesCount,
                includesTokens = cfg.telegramBackupIncludeTokens,
            ).onSuccess { res ->
                configStore.update { it.copy(lastTelegramBackupMs = System.currentTimeMillis()) }
                Log.d(TAG, "Telegram Saved Messages backup uploaded: ${res.fileName} (${res.sizeBytes} bytes)")
            }.onFailure { err ->
                Log.w(TAG, "Telegram Saved Messages backup failed: ${err.message}")
            }
    }

    fun createBackupNow(
        appContext: Context,
        configStore: CustomConfigStore,
        extraLikedIds: Set<String> = emptySet(),
    ): AutoBackupInfo? {
        val ctx = appContext.applicationContext
        return runCatching {
            val dir = File(ctx.filesDir, DIR_NAME).apply { mkdirs() }
            val now = System.currentTimeMillis()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))
            val target = File(dir, "$FILE_PREFIX$stamp$FILE_SUFFIX")
            val tmp = File(dir, "$FILE_PREFIX$stamp.tmp")
            val payload = configStore.exportToJson(extraLikedIds = extraLikedIds, includeSecrets = false)
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_BACKUP_MS, now)
                .apply()
            rotateBackups(dir)
            Log.d(TAG, "Auto-backup created: ${target.name} (${target.length()} bytes)")
            AutoBackupInfo(
                fileName = target.name,
                timestampMs = now,
                sizeBytes = target.length(),
            )
        }.onFailure { err ->
            Log.w(TAG, "Auto-backup failed: ${err.message}")
        }.getOrNull()
    }

    fun listBackups(appContext: Context): List<AutoBackupInfo> {
        val dir = File(appContext.applicationContext.filesDir, DIR_NAME)
        if (!dir.exists()) return emptyList()
        return dir
            .listFiles()
            ?.filter { isAutoBackupFile(it) && it.length() > 16L }
            ?.sortedByDescending { it.lastModified() }
            ?.map {
                AutoBackupInfo(
                    fileName = it.name,
                    timestampMs = it.lastModified(),
                    sizeBytes = it.length(),
                )
            }.orEmpty()
    }

    fun readLatestBackup(appContext: Context): String? {
        val dir = File(appContext.applicationContext.filesDir, DIR_NAME)
        val latest =
            dir
                .listFiles()
                ?.filter { isAutoBackupFile(it) && it.length() > 16L }
                ?.maxByOrNull { it.lastModified() }
                ?: return null
        return runCatching { latest.readText(Charsets.UTF_8) }.getOrNull()
    }

    private fun isAutoBackupFile(file: File): Boolean =
        file.isFile &&
            (file.name.startsWith(FILE_PREFIX) || file.name.startsWith(LEGACY_FILE_PREFIX)) &&
            file.name.endsWith(FILE_SUFFIX)

    private fun rotateBackups(dir: File) {
        val files =
            dir
                .listFiles()
                ?.filter(::isAutoBackupFile)
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
        files.drop(MAX_ROTATED_FILES).forEach { it.delete() }
    }
}
