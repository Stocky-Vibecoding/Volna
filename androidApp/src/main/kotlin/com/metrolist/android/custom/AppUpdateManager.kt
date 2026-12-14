package com.metrolist.android.custom

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import com.metrolist.android.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class AppUpdateInfo(
    val tagName: String,
    val versionName: String,
    val releaseUrl: String,
    val apkDownloadUrl: String?,
    val apkFileName: String?,
    val apkSizeBytes: Long,
    val releaseNotes: String,
    val publishedAt: String,
)

object AppUpdateManager {
    private const val TAG = "AppUpdateManager"
    private const val REPO_LATEST_URL = "https://api.github.com/repos/Stocky-Vibecoding/Volna/releases/latest"
    private const val REPO_RELEASES_URL = "https://api.github.com/repos/Stocky-Vibecoding/Volna/releases?per_page=3"
    const val REPO_RELEASES_PAGE_URL = "https://github.com/Stocky-Vibecoding/Volna/releases"
    private const val AUTO_CHECK_INTERVAL_MS = 2L * 60L * 60L * 1_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _availableUpdate = MutableStateFlow<AppUpdateInfo?>(null)
    val availableUpdate: StateFlow<AppUpdateInfo?> = _availableUpdate.asStateFlow()

    private val _isChecking = MutableStateFlow(false)
    val isChecking: StateFlow<Boolean> = _isChecking.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Float?>(null)
    val downloadProgress: StateFlow<Float?> = _downloadProgress.asStateFlow()

    private val _statusError = MutableStateFlow<String?>(null)
    val statusError: StateFlow<String?> = _statusError.asStateFlow()

    @Volatile
    private var lastCheckedMs: Long = 0L

    @Volatile
    private var downloadJob: Job? = null

    fun checkForUpdates(
        force: Boolean = false,
        onCompleted: ((AppUpdateInfo?, String?) -> Unit)? = null,
    ) {
        val now = System.currentTimeMillis()
        if (!force && lastCheckedMs > 0L && (now - lastCheckedMs) < AUTO_CHECK_INTERVAL_MS) {
            onCompleted?.invoke(_availableUpdate.value, null)
            return
        }
        if (_isChecking.value) return

        scope.launch {
            _isChecking.value = true
            _statusError.value = null
            try {
                val info = fetchLatestReleaseInfo()
                lastCheckedMs = System.currentTimeMillis()
                val currentClean = normalizeVersion(BuildConfig.VERSION_NAME)
                val latestClean = info?.let { normalizeVersion(it.versionName) }.orEmpty()
                val newer =
                    if (info != null && latestClean.isNotBlank() && isRemoteNewer(latestClean, currentClean)) {
                        info
                    } else {
                        null
                    }
                _availableUpdate.value = newer
                onCompleted?.invoke(newer, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Update check failed: ${e.message}")
                val err = "Не удалось проверить обновления (${e.message ?: "ошибка сети"})"
                _statusError.value = err
                onCompleted?.invoke(_availableUpdate.value, err)
            } finally {
                _isChecking.value = false
            }
        }
    }

    fun openReleasePage(
        context: Context,
        url: String = _availableUpdate.value?.releaseUrl ?: REPO_RELEASES_PAGE_URL,
    ) {
        runCatching {
            val intent =
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    fun downloadAndInstallUpdate(
        context: Context,
        update: AppUpdateInfo,
        onError: (String) -> Unit = {},
    ) {
        val apkUrl = update.apkDownloadUrl
        if (apkUrl.isNullOrBlank()) {
            openReleasePage(context, update.releaseUrl)
            return
        }
        if (downloadJob?.isActive == true) return

        val appContext = context.applicationContext
        _statusError.value = null
        _downloadProgress.value = 0f

        downloadJob =
            scope.launch {
                try {
                    val apkDir = File(appContext.cacheDir, "shared_apks").apply { mkdirs() }
                    val safeTag = update.tagName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "latest" }
                    val targetFile = File(apkDir, "Volna-$safeTag.apk")

                    apkDir.listFiles()?.forEach { old ->
                        if (old.name != targetFile.name) {
                            runCatching { old.delete() }
                        }
                    }

                    downloadFileWithProgress(apkUrl, targetFile, update.apkSizeBytes) { progress ->
                        _downloadProgress.value = progress
                    }

                    if (!targetFile.exists() || targetFile.length() < 1_000_000L) {
                        throw IllegalStateException("Скачанный APK повреждён или неполный")
                    }

                    withContext(Dispatchers.Main) {
                        launchApkInstaller(appContext, targetFile)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "APK download/install failed: ${e.message}")
                    val msg = "Не удалось скачать APK: ${e.message ?: "ошибка"}"
                    _statusError.value = msg
                    withContext(Dispatchers.Main) {
                        onError(msg)
                    }
                } finally {
                    _downloadProgress.value = null
                }
            }
    }

    private fun launchApkInstaller(
        context: Context,
        apkFile: File,
    ) {
        val uri =
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
        val installIntent =
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        context.startActivity(installIntent)
    }

    private suspend fun fetchLatestReleaseInfo(): AppUpdateInfo? {
        val headers =
            mapOf(
                "Accept" to "application/vnd.github+json",
                "User-Agent" to "Volna-Android/${BuildConfig.VERSION_NAME}",
            )
        val latestResp = CustomHttp.get(url = REPO_LATEST_URL, headers = headers, timeoutMs = 8_000)
        if (latestResp.isSuccess && latestResp.body.isNotBlank()) {
            val obj = runCatching { JSONObject(latestResp.body) }.getOrNull()
            if (obj != null && !obj.optBoolean("draft", false) && !obj.optBoolean("prerelease", false)) {
                return parseReleaseJson(obj)
            }
        }
        val listResp = CustomHttp.get(url = REPO_RELEASES_URL, headers = headers, timeoutMs = 8_000)
        if (!listResp.isSuccess || listResp.body.isBlank()) return null
        val arr = runCatching { JSONArray(listResp.body) }.getOrNull() ?: return null
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (item.optBoolean("draft", false) || item.optBoolean("prerelease", false)) continue
            parseReleaseJson(item)?.let { return it }
        }
        return null
    }

    private fun parseReleaseJson(obj: JSONObject): AppUpdateInfo? {
        val tagName = obj.optString("tag_name").trim()
        if (tagName.isBlank()) return null
        val htmlUrl = obj.optString("html_url").trim().ifBlank { REPO_RELEASES_PAGE_URL }
        val body = obj.optString("body").trim()
        val publishedAt = obj.optString("published_at").trim().take(10)

        var apkUrl: String? = null
        var apkName: String? = null
        var apkSize = 0L
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name").trim()
                val dlUrl = asset.optString("browser_download_url").trim()
                if (name.endsWith(".apk", ignoreCase = true) && dlUrl.isNotBlank()) {
                    apkUrl = dlUrl
                    apkName = name
                    apkSize = asset.optLong("size", 0L)
                    break
                }
            }
        }

        return AppUpdateInfo(
            tagName = tagName,
            versionName = tagName.removePrefix("v").removePrefix("V").trim(),
            releaseUrl = htmlUrl,
            apkDownloadUrl = apkUrl,
            apkFileName = apkName,
            apkSizeBytes = apkSize,
            releaseNotes = body,
            publishedAt = publishedAt,
        )
    }

    private fun downloadFileWithProgress(
        urlStr: String,
        targetFile: File,
        expectedSize: Long,
        onProgress: (Float) -> Unit,
    ) {
        var currentUrl = urlStr
        var redirects = 0
        var conn: HttpURLConnection? = null
        try {
            while (redirects < 6) {
                val nextConn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", "Volna-Android/${BuildConfig.VERSION_NAME}")
                }
                val code = nextConn.responseCode
                if (code in 301..308) {
                    val location = nextConn.getHeaderField("Location").orEmpty().trim()
                    nextConn.disconnect()
                    if (location.isBlank()) throw IllegalStateException("Пустой редирект при скачивании")
                    currentUrl = URL(URL(currentUrl), location).toString()
                    redirects++
                    continue
                }
                conn = nextConn
                break
            }
            val activeConn = conn ?: throw IllegalStateException("Слишком много редиректов")
            if (activeConn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${activeConn.responseCode}")
            }
            val totalBytes = activeConn.contentLengthLong.takeIf { it > 0L } ?: expectedSize
            val tmpFile = File(targetFile.parentFile, "${targetFile.name}.part")
            activeConn.inputStream.use { input ->
                FileOutputStream(tmpFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var downloaded = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (totalBytes > 0L) {
                            onProgress((downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
                        }
                    }
                    output.flush()
                }
            }
            if (targetFile.exists()) targetFile.delete()
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            onProgress(1f)
        } finally {
            conn?.disconnect()
        }
    }

    private fun normalizeVersion(raw: String): String =
        raw
            .trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
            .trim()

    private fun isRemoteNewer(
        remote: String,
        local: String,
    ): Boolean {
        val rParts = remote.split('.').map { it.toIntOrNull() ?: 0 }
        val lParts = local.split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size, 3)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }
}
