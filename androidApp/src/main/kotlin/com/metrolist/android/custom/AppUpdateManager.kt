package com.metrolist.android.custom

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import com.metrolist.android.BuildConfig
import com.metrolist.shared.network.sharedOkHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

data class AppUpdateInfo(
    val tagName: String,
    val versionName: String,
    val releaseUrl: String,
    val apkDownloadUrl: String?,
    val apkFileName: String?,
    val apkSizeBytes: Long,
    val releaseNotes: String,
    val publishedAt: String,
    val apkSha256: String? = null,
)

data class AppUpdateDownloadState(
    val progress: Float? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val statusText: String = "",
)

object AppUpdateManager {
    private const val TAG = "AppUpdateManager"
    private const val REPO_LATEST_URL = "https://api.github.com/repos/Stocky-Vibecoding/Volna/releases/latest"
    private const val REPO_TAG_API_PREFIX = "https://api.github.com/repos/Stocky-Vibecoding/Volna/releases/tags/"
    private const val REPO_RELEASES_URL = "https://api.github.com/repos/Stocky-Vibecoding/Volna/releases?per_page=3"
    private const val REPO_WEB_LATEST_URL = "https://github.com/Stocky-Vibecoding/Volna/releases/latest"
    private const val REPO_DOWNLOAD_PREFIX = "https://github.com/Stocky-Vibecoding/Volna/releases/download/"
    const val REPO_RELEASES_PAGE_URL = "https://github.com/Stocky-Vibecoding/Volna/releases"
    private const val AUTO_CHECK_INTERVAL_MS = 45L * 60L * 1_000L
    private const val UPDATE_PREFS_NAME = "volna_app_update_prefs"
    private const val KEY_LAST_PROMPTED_VERSION = "last_prompted_version"
    private const val MAX_DOWNLOAD_ATTEMPTS = 4
    private const val MIN_VALID_APK_BYTES = 1_000_000L
    private const val MAX_VALID_APK_BYTES = 300L * 1024L * 1024L
    private val SAFE_TAG_REGEX = Regex("^[A-Za-z0-9._-]{1,64}$")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val checkHttpClient by lazy {
        sharedOkHttpClient
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val downloadHttpClient by lazy {
        sharedOkHttpClient
            .newBuilder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val _availableUpdate = MutableStateFlow<AppUpdateInfo?>(null)
    val availableUpdate: StateFlow<AppUpdateInfo?> = _availableUpdate.asStateFlow()

    private val _isChecking = MutableStateFlow(false)
    val isChecking: StateFlow<Boolean> = _isChecking.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Float?>(null)
    val downloadProgress: StateFlow<Float?> = _downloadProgress.asStateFlow()

    private val _downloadState = MutableStateFlow<AppUpdateDownloadState?>(null)
    val downloadState: StateFlow<AppUpdateDownloadState?> = _downloadState.asStateFlow()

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
                val latestClean = normalizeVersion(info.versionName)
                val newer =
                    if (latestClean.isNotBlank() && isRemoteNewer(latestClean, currentClean)) {
                        info
                    } else {
                        null
                    }
                _availableUpdate.value = newer
                if (onCompleted != null) {
                    withContext(Dispatchers.Main) {
                        onCompleted.invoke(newer, null)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Update check failed: ${e.message}")
                val err = "Не удалось проверить обновления (${e.message ?: "ошибка сети"})"
                _statusError.value = err
                if (onCompleted != null) {
                    withContext(Dispatchers.Main) {
                        onCompleted.invoke(_availableUpdate.value, err)
                    }
                }
            } finally {
                _isChecking.value = false
            }
        }
    }

    fun shouldAutoPrompt(
        context: Context,
        update: AppUpdateInfo,
    ): Boolean {
        val version = normalizeVersion(update.versionName)
        if (version.isBlank()) return false
        val prefs = context.applicationContext.getSharedPreferences(UPDATE_PREFS_NAME, Context.MODE_PRIVATE)
        val prompted = prefs.getString(KEY_LAST_PROMPTED_VERSION, null).orEmpty()
        return prompted != version
    }

    fun markAutoPrompted(
        context: Context,
        update: AppUpdateInfo,
    ) {
        val version = normalizeVersion(update.versionName)
        if (version.isBlank()) return
        context.applicationContext
            .getSharedPreferences(UPDATE_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_PROMPTED_VERSION, version)
            .apply()
    }

    fun openReleasePage(
        context: Context,
        url: String = _availableUpdate.value?.releaseUrl ?: REPO_RELEASES_PAGE_URL,
    ) {
        val safeUrl = if (isTrustedGitHubRepoUrl(url)) url else REPO_RELEASES_PAGE_URL
        runCatching {
            val intent =
                Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _downloadProgress.value = null
        _downloadState.value = null
    }

    fun isApkReady(
        context: Context,
        update: AppUpdateInfo,
    ): Boolean = isValidApkFile(apkTargetFile(context.applicationContext, update), update.apkSizeBytes, expectedSha256 = null)

    fun downloadAndInstallUpdate(
        context: Context,
        update: AppUpdateInfo,
        onError: (String) -> Unit = {},
    ) {
        val apkUrl = update.apkDownloadUrl
        if (apkUrl.isNullOrBlank() || !isTrustedApkDownloadUrl(apkUrl)) {
            openReleasePage(context, update.releaseUrl)
            return
        }
        if (downloadJob?.isActive == true) return

        val appContext = context.applicationContext
        _statusError.value = null

        val targetFile = apkTargetFile(appContext, update)
        val hasCachedCandidate = isValidApkFile(targetFile, update.apkSizeBytes, expectedSha256 = null)

        _downloadProgress.value = if (hasCachedCandidate) 1f else 0f
        _downloadState.value =
            AppUpdateDownloadState(
                progress = if (hasCachedCandidate) 1f else null,
                downloadedBytes = if (hasCachedCandidate) targetFile.length() else 0L,
                totalBytes = update.apkSizeBytes,
                statusText = if (hasCachedCandidate) "Проверяю подпись и SHA-256…" else "Подключение к GitHub…",
            )

        downloadJob =
            scope.launch {
                try {
                    val apkDir = targetFile.parentFile ?: File(appContext.cacheDir, "shared_apks")
                    apkDir.mkdirs()

                    val cachedVerified =
                        hasCachedCandidate && isValidApkFile(targetFile, update.apkSizeBytes, update.apkSha256)

                    if (!cachedVerified) {
                        if (hasCachedCandidate) {
                            runCatching { targetFile.delete() }
                        }
                        apkDir.listFiles()?.forEach { old ->
                            if (old.name != targetFile.name && old.name != "${targetFile.name}.part") {
                                runCatching { old.delete() }
                            }
                        }

                        downloadFileWithResume(
                            urlStr = apkUrl,
                            targetFile = targetFile,
                            expectedSize = update.apkSizeBytes,
                        )

                        if (!isValidApkFile(targetFile, update.apkSizeBytes, update.apkSha256)) {
                            runCatching { targetFile.delete() }
                            throw IllegalStateException("Скачанный файл не прошёл проверку целостности APK (SHA-256)")
                        }
                    }

                    val sigError = verifyApkSignatureMatchesCurrentApp(appContext, targetFile)
                    if (sigError != null) {
                        runCatching { targetFile.delete() }
                        throw IllegalStateException(sigError)
                    }

                    withContext(Dispatchers.Main) {
                        launchApkInstallerOrRequestPermission(appContext, targetFile, onError)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "APK download/install failed: ${e.message}")
                    val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    val msg =
                        "Не удалось скачать APK ($rawMsg). Попробуй ещё раз, нажми «В браузере» или включи VPN."
                    _statusError.value = msg
                    withContext(Dispatchers.Main) {
                        onError(msg)
                    }
                } finally {
                    _downloadProgress.value = null
                    _downloadState.value = null
                }
            }
    }

    private fun apkTargetFile(
        appContext: Context,
        update: AppUpdateInfo,
    ): File {
        val apkDir = File(appContext.cacheDir, "shared_apks")
        val safeTag = update.tagName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "latest" }
        return File(apkDir, "Volna-$safeTag.apk")
    }

    private fun isTrustedGitHubRepoUrl(url: String): Boolean {
        val uri = runCatching { Uri.parse(url.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US)
        val host = uri.host?.lowercase(Locale.US)
        val path = uri.encodedPath.orEmpty()
        return scheme == "https" &&
            host == "github.com" &&
            (
                path.equals("/Stocky-Vibecoding/Volna", ignoreCase = true) ||
                    path.startsWith("/Stocky-Vibecoding/Volna/", ignoreCase = true)
            )
    }

    private fun isTrustedApkDownloadUrl(url: String): Boolean {
        val uri = runCatching { Uri.parse(url.trim()) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US)
        val host = uri.host?.lowercase(Locale.US)
        val path = uri.encodedPath.orEmpty()
        return scheme == "https" &&
            host == "github.com" &&
            path.startsWith("/Stocky-Vibecoding/Volna/releases/download/", ignoreCase = true)
    }

    private fun isValidApkFile(
        file: File,
        expectedSize: Long,
        expectedSha256: String? = null,
    ): Boolean {
        if (!file.exists() || !file.isFile) return false
        val len = file.length()
        if (len < MIN_VALID_APK_BYTES) return false
        if (expectedSize > MIN_VALID_APK_BYTES && kotlin.math.abs(len - expectedSize) > 65_536L) {
            return false
        }
        val magicOk =
            runCatching {
                val magic = ByteArray(4)
                FileInputStream(file).use { input ->
                    input.read(magic) == 4 &&
                        magic[0] == 0x50.toByte() &&
                        magic[1] == 0x4B.toByte() &&
                        magic[2] == 0x03.toByte() &&
                        magic[3] == 0x04.toByte()
                }
            }.getOrDefault(false)
        if (!magicOk) return false
        if (!expectedSha256.isNullOrBlank()) {
            val actual = computeFileSha256(file) ?: return false
            if (!actual.equals(expectedSha256, ignoreCase = true)) {
                Log.w(TAG, "APK SHA-256 mismatch: expected=$expectedSha256 actual=$actual")
                return false
            }
        }
        return true
    }

    private fun computeFileSha256(file: File): String? =
        runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()

    @RequiresApi(Build.VERSION_CODES.P)
    private object Api28SignatureHelper {
        fun getInstalledSigners(
            pm: PackageManager,
            packageName: String,
        ): Set<String> {
            val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val signers = info.signingInfo?.apkContentsSigners ?: return emptySet()
            return signers.map { sha256Hex(it.toByteArray()) }.toSet()
        }

        fun getArchivePackageAndSigners(
            pm: PackageManager,
            apkPath: String,
        ): Pair<String?, Set<String>>? {
            val info = pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNING_CERTIFICATES) ?: return null
            val signers = info.signingInfo?.apkContentsSigners?.map { sha256Hex(it.toByteArray()) }?.toSet().orEmpty()
            return info.packageName to signers
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun verifyApkSignatureMatchesCurrentApp(
        context: Context,
        apkFile: File,
    ): String? =
        runCatching {
            val pm = context.packageManager
            val installedSigners: Set<String>
            val archivePkg: String?
            val archiveSigners: Set<String>
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                installedSigners = Api28SignatureHelper.getInstalledSigners(pm, context.packageName)
                val pair = Api28SignatureHelper.getArchivePackageAndSigners(pm, apkFile.absolutePath)
                    ?: return@runCatching "Не удалось прочитать пакет APK"
                archivePkg = pair.first
                archiveSigners = pair.second
            } else {
                @Suppress("DEPRECATION")
                val instInfo: PackageInfo = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
                @Suppress("DEPRECATION")
                installedSigners = instInfo.signatures?.map { sha256Hex(it.toByteArray()) }?.toSet().orEmpty()
                @Suppress("DEPRECATION")
                val archInfo: PackageInfo =
                    pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNATURES)
                        ?: return@runCatching "Не удалось прочитать пакет APK"
                archivePkg = archInfo.packageName
                @Suppress("DEPRECATION")
                archiveSigners = archInfo.signatures?.map { sha256Hex(it.toByteArray()) }?.toSet().orEmpty()
            }
            if (archivePkg != context.packageName) {
                return@runCatching "APK принадлежит другому пакету ($archivePkg)"
            }
            if (installedSigners.isEmpty() || archiveSigners.isEmpty()) {
                return@runCatching "Не удалось проверить цифровую подпись APK"
            }
            if (installedSigners.none { it in archiveSigners }) {
                return@runCatching "Подпись обновления отличается от установленной версии. Удали старую Volna и установи APK с GitHub Releases."
            }
            null
        }.getOrElse { err ->
            "Ошибка проверки подписи APK: ${err.message ?: err.javaClass.simpleName}"
        }

    private fun launchApkInstallerOrRequestPermission(
        context: Context,
        apkFile: File,
        onError: (String) -> Unit,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val permMsg = "Разреши установку неизвестных приложений для Volna и нажми «Установить» ещё раз — APK уже скачан."
            _statusError.value = permMsg
            onError(permMsg)
            runCatching {
                val permIntent =
                    Intent(
                        AndroidSettings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(permIntent)
            }
            return
        }
        runCatching {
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
        }.onFailure { err ->
            val msg = "Не удалось открыть установщик: ${err.message ?: err.javaClass.simpleName}"
            _statusError.value = msg
            onError(msg)
        }
    }

    private suspend fun fetchLatestReleaseInfo(): AppUpdateInfo {
        val apiHeaders =
            mapOf(
                "Accept" to "application/vnd.github+json",
                "Cache-Control" to "no-cache",
                "User-Agent" to "Volna-Android/${BuildConfig.VERSION_NAME}",
            )
        var lastError: String? = null

        // 1. Быстрая проверка через 302-редирект веб-страницы /releases/latest:
        // без лимита GitHub API (работает на любом VPN) и без 60-секундного кэша API.
        val webTag =
            try {
                fetchLatestTagViaWebRedirect()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                null
            }

        // 2. Пробуем обогатить changelog и точный размер APK через GitHub REST API (если IP не в rate-limit).
        val apiTargetUrl =
            if (!webTag.isNullOrBlank()) {
                "$REPO_TAG_API_PREFIX${CustomHttp.urlEncode(webTag)}"
            } else {
                REPO_LATEST_URL
            }
        try {
            val apiResp = CustomHttp.get(url = apiTargetUrl, headers = apiHeaders, timeoutMs = 7_000)
            if (apiResp.isSuccess && apiResp.body.isNotBlank()) {
                val obj = runCatching { JSONObject(apiResp.body) }.getOrNull()
                if (obj != null && !obj.optBoolean("draft", false) && !obj.optBoolean("prerelease", false)) {
                    parseReleaseJson(obj)?.let { parsed ->
                        if (webTag.isNullOrBlank() || !isRemoteNewer(normalizeVersion(webTag), normalizeVersion(parsed.versionName))) {
                            return parsed
                        }
                    }
                }
            } else {
                lastError = "GitHub API HTTP ${apiResp.code}"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
        }

        // 3. Если веб-редирект дал тег (а API отдал 403 rate-limit на VPN) — строим прямой релиз по тегу.
        if (!webTag.isNullOrBlank()) {
            val apkName = "Volna-$webTag.apk"
            val apkUrl = "$REPO_DOWNLOAD_PREFIX$webTag/$apkName"
            val releaseUrl = "https://github.com/Stocky-Vibecoding/Volna/releases/tag/$webTag"
            return AppUpdateInfo(
                tagName = webTag,
                versionName = webTag.removePrefix("v").removePrefix("V").trim(),
                releaseUrl = releaseUrl,
                apkDownloadUrl = apkUrl,
                apkFileName = apkName,
                apkSizeBytes = 0L,
                releaseNotes = "Доступна новая сборка Volna $webTag.",
                publishedAt = "",
            )
        }

        // 4. Резервный запрос списка релизов через REST API
        val listResp = CustomHttp.get(url = REPO_RELEASES_URL, headers = apiHeaders, timeoutMs = 8_000)
        if (listResp.isSuccess && listResp.body.isNotBlank()) {
            val arr = runCatching { JSONArray(listResp.body) }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    if (item.optBoolean("draft", false) || item.optBoolean("prerelease", false)) continue
                    parseReleaseJson(item)?.let { return it }
                }
            }
        } else {
            lastError = "GitHub API HTTP ${listResp.code}"
        }

        throw IllegalStateException(lastError ?: "сервер GitHub не ответил")
    }

    private suspend fun fetchLatestTagViaWebRedirect(): String? =
        withContext(Dispatchers.IO) {
            for (method in listOf("HEAD", "GET")) {
                val req =
                    Request
                        .Builder()
                        .url(REPO_WEB_LATEST_URL)
                        .method(method, null)
                        .header("Cache-Control", "no-cache")
                        .header("User-Agent", "Volna-Android/${BuildConfig.VERSION_NAME}")
                        .build()
                checkHttpClient.newCall(req).execute().use { resp ->
                    val code = resp.code
                    if (code in 301..308) {
                        val loc = resp.header("Location").orEmpty().trim()
                        val tag = extractTagFromReleaseLocation(loc)
                        if (!tag.isNullOrBlank()) return@withContext tag
                    }
                    if (code == 405 && method == "HEAD") {
                        return@use
                    }
                    if (code !in 200..399) {
                        throw IllegalStateException("GitHub HTTP $code")
                    }
                }
            }
            null
        }

    private fun extractTagFromReleaseLocation(location: String): String? {
        if (location.isBlank()) return null
        val marker = "/releases/tag/"
        val idx = location.indexOf(marker)
        if (idx < 0) return null
        return location
            .substring(idx + marker.length)
            .substringBefore('?')
            .substringBefore('#')
            .trim('/')
            .takeIf { it.isNotBlank() && !it.contains("..") && SAFE_TAG_REGEX.matches(it) }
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
        var apkSha256: String? = null
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name").trim()
                val dlUrl = asset.optString("browser_download_url").trim()
                if (name.endsWith(".apk", ignoreCase = true) && dlUrl.isNotBlank() && isTrustedApkDownloadUrl(dlUrl)) {
                    apkUrl = dlUrl
                    apkName = name
                    apkSize = asset.optLong("size", 0L)
                    val rawDigest = asset.optString("digest").trim()
                    if (rawDigest.startsWith("sha256:", ignoreCase = true)) {
                        val hex = rawDigest.substringAfter(':').trim().lowercase(Locale.US)
                        if (hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }) {
                            apkSha256 = hex
                        }
                    }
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
            apkSha256 = apkSha256,
        )
    }

    private suspend fun downloadFileWithResume(
        urlStr: String,
        targetFile: File,
        expectedSize: Long,
    ) {
        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.part")
        var lastError: Exception? = null

        for (attempt in 1..MAX_DOWNLOAD_ATTEMPTS) {
            coroutineContext.ensureActive()
            val resumeFrom = tmpFile.takeIf { it.exists() && it.length() > 0L }?.length() ?: 0L

            if (attempt > 1) {
                val resumeMb = String.format(Locale.US, "%.1f МБ", resumeFrom / (1024.0 * 1024.0))
                _downloadState.value =
                    AppUpdateDownloadState(
                        progress =
                            if (expectedSize > 0L && resumeFrom > 0L) {
                                (resumeFrom.toFloat() / expectedSize.toFloat()).coerceIn(0f, 1f)
                            } else {
                                null
                            },
                        downloadedBytes = resumeFrom,
                        totalBytes = expectedSize,
                        statusText =
                            if (resumeFrom > 0L) {
                                "Обрыв сети — докачиваю с $resumeMb (попытка $attempt/$MAX_DOWNLOAD_ATTEMPTS)…"
                            } else {
                                "Повтор подключения ($attempt/$MAX_DOWNLOAD_ATTEMPTS)…"
                            },
                    )
                delay(1_200L * attempt)
            }

            try {
                val reqBuilder =
                    Request
                        .Builder()
                        .url(urlStr)
                        .header("User-Agent", "Volna-Android/${BuildConfig.VERSION_NAME}")
                        .header("Accept", "application/octet-stream, application/vnd.android.package-archive, */*")
                if (resumeFrom > 0L) {
                    reqBuilder.header("Range", "bytes=$resumeFrom-")
                }

                downloadHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.request.url.isHttps) {
                        throw IOException("Небезопасный HTTP-редирект при загрузке APK")
                    }
                    val code = resp.code
                    if (code == 416 && resumeFrom > MIN_VALID_APK_BYTES) {
                        // Файл уже докачан целиком
                        return@use
                    }
                    if (code != 200 && code != 206) {
                        throw IOException("HTTP $code")
                    }
                    val contentType = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
                    if (contentType.contains("text/html")) {
                        throw IOException("получена HTML-страница вместо APK")
                    }
                    val body = resp.body

                    val isPartial = code == 206 && resumeFrom > 0L
                    val bodyLen = body.contentLength()
                    val totalBytes =
                        when {
                            isPartial && bodyLen > 0L -> resumeFrom + bodyLen
                            !isPartial && bodyLen > 0L -> bodyLen
                            expectedSize > 0L -> expectedSize
                            else -> 0L
                        }
                    if (totalBytes > MAX_VALID_APK_BYTES || resumeFrom > MAX_VALID_APK_BYTES) {
                        throw IOException("Размер APK превышает допустимый лимит (${MAX_VALID_APK_BYTES / (1024 * 1024)} МБ)")
                    }

                    var downloaded = if (isPartial) resumeFrom else 0L
                    if (!isPartial && tmpFile.exists()) {
                        tmpFile.delete()
                    }

                    val startMs = System.currentTimeMillis()
                    var lastUiEmitMs = 0L
                    var lastSpeedBytes = downloaded
                    var lastSpeedMs = startMs
                    var smoothedSpeed = 0L

                    body.byteStream().use { input ->
                        FileOutputStream(tmpFile, isPartial).use { output ->
                            val buffer = ByteArray(32 * 1024)
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buffer)
                                if (read <= 0) break
                                downloaded += read
                                if (downloaded > MAX_VALID_APK_BYTES) {
                                    throw IOException("Размер APK превысил допустимый лимит (${MAX_VALID_APK_BYTES / (1024 * 1024)} МБ)")
                                }
                                output.write(buffer, 0, read)

                                val nowMs = System.currentTimeMillis()
                                if (nowMs - lastUiEmitMs >= 180L) {
                                    val dtMs = (nowMs - lastSpeedMs).coerceAtLeast(1L)
                                    if (dtMs >= 600L) {
                                        val instantSpeed = ((downloaded - lastSpeedBytes) * 1_000L) / dtMs
                                        smoothedSpeed =
                                            if (smoothedSpeed == 0L) instantSpeed else (smoothedSpeed * 2 + instantSpeed) / 3
                                        lastSpeedBytes = downloaded
                                        lastSpeedMs = nowMs
                                    }
                                    val frac =
                                        if (totalBytes > 0L) {
                                            (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                                        } else {
                                            null
                                        }
                                    _downloadProgress.value = frac ?: 0f
                                    _downloadState.value =
                                        AppUpdateDownloadState(
                                            progress = frac,
                                            downloadedBytes = downloaded,
                                            totalBytes = totalBytes,
                                            speedBytesPerSec = smoothedSpeed,
                                            statusText = formatDownloadStatus(downloaded, totalBytes, smoothedSpeed),
                                        )
                                    lastUiEmitMs = nowMs
                                }
                            }
                            output.flush()
                        }
                    }

                    if (totalBytes > 0L && downloaded < totalBytes) {
                        throw IOException("соединение оборвалось на ${downloaded / (1024 * 1024)} из ${totalBytes / (1024 * 1024)} МБ")
                    }
                }

                if (targetFile.exists()) targetFile.delete()
                if (!tmpFile.renameTo(targetFile)) {
                    tmpFile.copyTo(targetFile, overwrite = true)
                    tmpFile.delete()
                }
                _downloadProgress.value = 1f
                _downloadState.value =
                    AppUpdateDownloadState(
                        progress = 1f,
                        downloadedBytes = targetFile.length(),
                        totalBytes = targetFile.length(),
                        statusText = "Скачано, запускаю установку…",
                    )
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "APK download attempt $attempt/$MAX_DOWNLOAD_ATTEMPTS failed: ${e.message}")
                if (attempt >= MAX_DOWNLOAD_ATTEMPTS) {
                    throw e
                }
            }
        }
        throw lastError ?: IOException("не удалось скачать файл")
    }

    private fun formatDownloadStatus(
        downloaded: Long,
        total: Long,
        speedBytesPerSec: Long,
    ): String {
        val dlMb = String.format(Locale.US, "%.1f", downloaded / (1024.0 * 1024.0))
        val sizePart =
            if (total > 0L) {
                val totMb = String.format(Locale.US, "%.1f", total / (1024.0 * 1024.0))
                val pct = ((downloaded * 100L) / total).coerceIn(0L, 100L)
                "Скачивание: $dlMb / $totMb МБ ($pct%)"
            } else {
                "Скачивание: $dlMb МБ…"
            }
        val speedPart =
            when {
                speedBytesPerSec >= 1_048_576L ->
                    String.format(Locale.US, " • %.1f МБ/с", speedBytesPerSec / (1024.0 * 1024.0))
                speedBytesPerSec >= 10_240L ->
                    " • ${speedBytesPerSec / 1024L} КБ/с"
                else -> ""
            }
        return sizePart + speedPart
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
