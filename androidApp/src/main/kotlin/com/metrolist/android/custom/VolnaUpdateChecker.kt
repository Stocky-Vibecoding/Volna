package com.metrolist.android.custom

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.widget.Toast
import com.metrolist.android.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class VolnaReleaseInfo(
    val tagName: String,
    val version: String,
    val title: String,
    val notes: String,
    val htmlUrl: String,
    val apkDownloadUrl: String?,
    val apkFileName: String?,
    val apkSizeMb: Double?,
)

object VolnaUpdateChecker {
    private const val PREFS_NAME = "volna_update_checker_prefs"
    private const val KEY_LAST_CHECK_MS = "last_check_ms"
    private const val KEY_CACHED_TAG = "cached_tag"
    private const val KEY_CACHED_TITLE = "cached_title"
    private const val KEY_CACHED_NOTES = "cached_notes"
    private const val KEY_CACHED_HTML_URL = "cached_html_url"
    private const val KEY_CACHED_APK_URL = "cached_apk_url"
    private const val KEY_CACHED_APK_NAME = "cached_apk_name"
    private const val KEY_CACHED_APK_SIZE = "cached_apk_size_bytes"

    private const val AUTO_CHECK_INTERVAL_MS = 4L * 60 * 60 * 1_000L
    private const val REPO_LATEST_RELEASE_URL = "https://api.github.com/repos/Stocky-Vibecoding/Volna/releases/latest"
    private const val REPO_RELEASES_LIST_URL = "https://api.github.com/repos/Stocky-Vibecoding/Volna/releases?per_page=1"
    const val REPO_RELEASES_PAGE_URL = "https://github.com/Stocky-Vibecoding/Volna/releases/latest"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _availableUpdate = MutableStateFlow<VolnaReleaseInfo?>(null)
    val availableUpdate: StateFlow<VolnaReleaseInfo?> = _availableUpdate.asStateFlow()

    private val _isChecking = MutableStateFlow(false)
    val isChecking: StateFlow<Boolean> = _isChecking.asStateFlow()

    fun checkInBackground(context: Context) {
        val appCtx = context.applicationContext
        restoreCachedIfNewer(appCtx)
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastCheck = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
        if (System.currentTimeMillis() - lastCheck < AUTO_CHECK_INTERVAL_MS) return
        scope.launch {
            checkNow(appCtx, force = false)
        }
    }

    suspend fun checkNow(
        context: Context,
        force: Boolean = true,
    ): Result<VolnaReleaseInfo?> =
        withContext(Dispatchers.IO) {
            val appCtx = context.applicationContext
            if (_isChecking.value && !force) {
                return@withContext Result.success(_availableUpdate.value)
            }
            _isChecking.value = true
            try {
                val headers =
                    mapOf(
                        "Accept" to "application/vnd.github+json",
                        "User-Agent" to "Volna-Android/${BuildConfig.VERSION_NAME}",
                    )
                var resp = CustomHttp.get(REPO_LATEST_RELEASE_URL, headers = headers, timeoutMs = 6_500)
                var releaseObj: JSONObject? =
                    if (resp.isSuccess) {
                        runCatching { JSONObject(resp.body) }.getOrNull()
                    } else {
                        null
                    }
                if (releaseObj == null) {
                    resp = CustomHttp.get(REPO_RELEASES_LIST_URL, headers = headers, timeoutMs = 6_500)
                    if (resp.isSuccess) {
                        val arr = runCatching { JSONArray(resp.body) }.getOrNull()
                        releaseObj = arr?.optJSONObject(0)
                    }
                }
                if (releaseObj == null) {
                    return@withContext Result.failure(
                        IllegalStateException("Не удалось проверить релизы (HTTP ${resp.code})"),
                    )
                }

                val info = parseReleaseObject(releaseObj)
                val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit().putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis()).apply()

                if (info != null && isRemoteNewer(remoteVersion = info.version, localVersion = BuildConfig.VERSION_NAME)) {
                    saveCachedRelease(appCtx, info)
                    _availableUpdate.value = info
                    Result.success(info)
                } else {
                    clearCachedRelease(appCtx)
                    _availableUpdate.value = null
                    Result.success(null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                _isChecking.value = false
            }
        }

    fun downloadOrOpenApk(
        context: Context,
        release: VolnaReleaseInfo,
    ) {
        val apkUrl = release.apkDownloadUrl?.takeIf { it.isNotBlank() }
        if (apkUrl == null) {
            openReleasePage(context, release.htmlUrl)
            return
        }
        val fileName =
            release.apkFileName?.takeIf { it.endsWith(".apk", ignoreCase = true) }
                ?: "Volna-${release.tagName}.apk"
        val started =
            runCatching {
                val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                val request =
                    DownloadManager.Request(Uri.parse(apkUrl))
                        .setTitle("Volna ${release.tagName}")
                        .setDescription("Загрузка обновления APK")
                        .setMimeType("application/vnd.android.package-archive")
                        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                        .setAllowedOverMetered(true)
                        .setAllowedOverRoaming(true)
                dm.enqueue(request)
                true
            }.getOrDefault(false)

        if (started) {
            Toast.makeText(
                context,
                "Загрузка $fileName начата — открой файл в уведомлениях после завершения",
                Toast.LENGTH_LONG,
            ).show()
        } else {
            openReleasePage(context, apkUrl)
        }
    }

    fun openReleasePage(
        context: Context,
        url: String = REPO_RELEASES_PAGE_URL,
    ) {
        val target = url.ifBlank { REPO_RELEASES_PAGE_URL }
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure {
            Toast.makeText(context, "Не удалось открыть браузер", Toast.LENGTH_SHORT).show()
        }
    }

    private fun restoreCachedIfNewer(context: Context) {
        if (_availableUpdate.value != null) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val tag = prefs.getString(KEY_CACHED_TAG, null)?.trim().orEmpty()
        if (tag.isBlank()) return
        val version = normalizeVersion(tag)
        if (!isRemoteNewer(remoteVersion = version, localVersion = BuildConfig.VERSION_NAME)) {
            clearCachedRelease(context)
            return
        }
        val sizeBytes = prefs.getLong(KEY_CACHED_APK_SIZE, -1L)
        _availableUpdate.value =
            VolnaReleaseInfo(
                tagName = tag,
                version = version,
                title = prefs.getString(KEY_CACHED_TITLE, tag).orEmpty().ifBlank { tag },
                notes = prefs.getString(KEY_CACHED_NOTES, "").orEmpty(),
                htmlUrl = prefs.getString(KEY_CACHED_HTML_URL, REPO_RELEASES_PAGE_URL).orEmpty().ifBlank { REPO_RELEASES_PAGE_URL },
                apkDownloadUrl = prefs.getString(KEY_CACHED_APK_URL, null)?.takeIf { it.isNotBlank() },
                apkFileName = prefs.getString(KEY_CACHED_APK_NAME, null)?.takeIf { it.isNotBlank() },
                apkSizeMb = sizeBytes.takeIf { it > 0L }?.let { it / (1024.0 * 1024.0) },
            )
    }

    private fun saveCachedRelease(
        context: Context,
        info: VolnaReleaseInfo,
    ) {
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CACHED_TAG, info.tagName)
            .putString(KEY_CACHED_TITLE, info.title)
            .putString(KEY_CACHED_NOTES, info.notes)
            .putString(KEY_CACHED_HTML_URL, info.htmlUrl)
            .putString(KEY_CACHED_APK_URL, info.apkDownloadUrl.orEmpty())
            .putString(KEY_CACHED_APK_NAME, info.apkFileName.orEmpty())
            .putLong(KEY_CACHED_APK_SIZE, info.apkSizeMb?.let { (it * 1024.0 * 1024.0).toLong() } ?: -1L)
            .apply()
    }

    private fun clearCachedRelease(context: Context) {
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_CACHED_TAG)
            .remove(KEY_CACHED_TITLE)
            .remove(KEY_CACHED_NOTES)
            .remove(KEY_CACHED_HTML_URL)
            .remove(KEY_CACHED_APK_URL)
            .remove(KEY_CACHED_APK_NAME)
            .remove(KEY_CACHED_APK_SIZE)
            .apply()
    }

    private fun parseReleaseObject(obj: JSONObject): VolnaReleaseInfo? {
        if (obj.optBoolean("draft", false)) return null
        val tagName = obj.optString("tag_name").trim()
        if (tagName.isBlank()) return null
        val version = normalizeVersion(tagName)
        if (version.isBlank()) return null
        val title = obj.optString("name").trim().ifBlank { tagName }
        val notes = obj.optString("body").trim()
        val htmlUrl = obj.optString("html_url").trim().ifBlank { REPO_RELEASES_PAGE_URL }

        var apkUrl: String? = null
        var apkName: String? = null
        var apkSizeBytes = -1L
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name").trim()
                val dl = asset.optString("browser_download_url").trim()
                if (name.endsWith(".apk", ignoreCase = true) && dl.isNotBlank()) {
                    apkUrl = dl
                    apkName = name
                    apkSizeBytes = asset.optLong("size", -1L)
                    break
                }
            }
        }

        return VolnaReleaseInfo(
            tagName = tagName,
            version = version,
            title = title,
            notes = notes,
            htmlUrl = htmlUrl,
            apkDownloadUrl = apkUrl,
            apkFileName = apkName,
            apkSizeMb = apkSizeBytes.takeIf { it > 0L }?.let { it / (1024.0 * 1024.0) },
        )
    }

    private fun normalizeVersion(raw: String): String =
        raw
            .trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
            .trim()

    fun isRemoteNewer(
        remoteVersion: String,
        localVersion: String,
    ): Boolean {
        val remoteParts = normalizeVersion(remoteVersion).split('.').mapNotNull { it.toIntOrNull() }
        val localParts = normalizeVersion(localVersion).split('.').mapNotNull { it.toIntOrNull() }
        if (remoteParts.isEmpty() || localParts.isEmpty()) return false
        val maxLen = maxOf(remoteParts.size, localParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val l = localParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }
}
