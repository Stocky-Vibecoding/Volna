@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)

package com.metrolist.android.custom

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.net.Uri
import android.os.Build
import android.view.TextureView
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.metrolist.android.ui.component.AdaptiveModalBottomSheet
import com.metrolist.android.ui.component.Material3SettingsGroup
import com.metrolist.android.ui.component.Material3SettingsItem
import com.metrolist.shared.ui.components.ExpressiveSwitch
import com.metrolist.shared.ui.components.rememberModalSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import coil3.compose.AsyncImage as CoilAsyncImage
import com.metrolist.android.playback.PlayerConnection
import com.metrolist.android.playback.SmartLoudnessController
import com.metrolist.shared.auth.hasSupportedYouTubeAuthCookie
import com.metrolist.shared.model.ArtistTiny
import com.metrolist.shared.model.SearchFilter
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.settings.ThemeMode
import com.metrolist.shared.settings.ThemePaletteStyle
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.state.SongLikeState
import com.metrolist.shared.ui.theme.parseThemeSeedColor
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import com.metrolist.shared.ui.components.images.AsyncImage
import com.metrolist.shared.ui.icons.MetrolistIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

internal object WaveRoadWarmupRunner {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _progress = MutableStateFlow(WaveWarmupProgress(done = 0, total = 0, isRunning = false))
    val progress: StateFlow<WaveWarmupProgress> = _progress.asStateFlow()

    @Volatile
    private var job: Job? = null

    fun start(
        engine: AiWaveEngine,
        targetCount: Int = 28,
        onFinished: (Result<Int>) -> Unit = {},
    ) {
        if (job?.isActive == true) return
        job =
            scope.launch {
                try {
                    val res =
                        engine.warmWaveForRoad(targetCount = targetCount) { p ->
                            _progress.value = p
                        }
                    withContext(Dispatchers.Main) { onFinished(res) }
                } catch (e: CancellationException) {
                    _progress.value = WaveWarmupProgress(done = 0, total = 0, isRunning = false)
                    throw e
                } catch (e: Exception) {
                    _progress.value = WaveWarmupProgress(done = 0, total = 0, isRunning = false)
                    withContext(Dispatchers.Main) { onFinished(Result.failure(e)) }
                } finally {
                    job = null
                }
            }
    }

    fun cancel() {
        job?.cancel()
        job = null
        _progress.value = WaveWarmupProgress(done = 0, total = 0, isRunning = false)
    }
}

private const val VK_WEB_LOGIN_URL = "https://m.vk.ru/login"
private const val YANDEX_OAUTH_URL =
    "https://oauth.yandex.ru/authorize?response_type=token&client_id=23cabbbdc6cd418abb4b39c32c41195d"
private const val GEMINI_AI_STUDIO_URL = "https://aistudio.google.com/apikey"

private val GEMINI_API_KEY_REGEX = Regex("""AIza[0-9A-Za-z_-]{35}""")

private fun extractGeminiApiKey(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    return GEMINI_API_KEY_REGEX.find(raw)?.value
}

private const val FALLBACK_MOBILE_CHROME_UA =
    "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

private const val MASCOT_BLACK_KEY_AGSL = """
uniform shader content;
uniform float2 iResolution;

float maxRgb(float2 p) {
    half4 s = content.eval(p);
    return float(max(s.r, max(s.g, s.b)));
}

half4 main(float2 fragCoord) {
    half4 c = content.eval(fragCoord);
    float m = float(max(c.r, max(c.g, c.b)));
    float2 uv = fragCoord / max(iResolution, float2(1.0));

    float nL = maxRgb(fragCoord + float2(-4.0, 0.0));
    float nR = maxRgb(fragCoord + float2( 4.0, 0.0));
    float nU = maxRgb(fragCoord + float2( 0.0,-4.0));
    float nD = maxRgb(fragCoord + float2( 0.0, 4.0));

    bool surroundedHoriz = (nL > 0.075 && nR > 0.075);
    bool surroundedVert  = (nU > 0.075 && nD > 0.075);

    float alpha = 1.0;
    if (!surroundedHoriz && !surroundedVert) {
        alpha = smoothstep(0.022, 0.056, m);
    }

    float bottomFade = smoothstep(1.0, 0.90, uv.y);
    float sideFade = smoothstep(0.0, 0.05, uv.x) * smoothstep(1.0, 0.95, uv.x);
    alpha *= bottomFade * sideFade;

    return half4(c.rgb * half(alpha), half(alpha));
}
"""

private enum class OAuthProvider(
    val title: String,
    val authUrl: String,
) {
    VK("Вход во ВКонтакте", VK_WEB_LOGIN_URL),
    YANDEX("Вход в Яндекс.Музыку", YANDEX_OAUTH_URL),
}

private fun cleanChromeUserAgent(context: Context): String =
    runCatching { WebSettings.getDefaultUserAgent(context) }
        .getOrDefault("")
        .replace("; wv", "")
        .replace("Version/4.0 ", "")
        .trim()
        .ifBlank { FALLBACK_MOBILE_CHROME_UA }

private fun extractIntentFallbackUrl(intentUri: String): String? {
    val marker = "S.browser_fallback_url="
    val idx = intentUri.indexOf(marker)
    if (idx < 0) return null
    val encoded = intentUri.substring(idx + marker.length).substringBefore(';').trim()
    if (encoded.isBlank()) return null
    return runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrNull()?.takeIf {
        it.startsWith("https://", ignoreCase = true)
    }
}

private fun isHostAllowed(
    host: String?,
    allowedSuffixes: List<String>,
): Boolean {
    val clean = host?.trim()?.lowercase(java.util.Locale.US)?.trimEnd('.') ?: return false
    if (clean.isBlank()) return false
    return allowedSuffixes.any { suffix -> clean == suffix || clean.endsWith(".$suffix") }
}

private fun isAllowedOAuthUrl(
    provider: OAuthProvider,
    rawUrl: String?,
): Boolean {
    if (rawUrl.isNullOrBlank()) return false
    val uri = runCatching { android.net.Uri.parse(rawUrl.trim()) }.getOrNull() ?: return false
    if (!uri.scheme.equals("https", ignoreCase = true)) return false
    val allowed =
        when (provider) {
            OAuthProvider.YANDEX -> listOf("yandex.ru", "yandex.com", "yandex.by", "yandex.kz", "yandex.net", "ya.ru", "yastatic.net")
            OAuthProvider.VK -> listOf("vk.com", "vk.ru", "vk.me", "vk.id", "userapi.com", "vk-cdn.net", "mail.ru")
        }
    return isHostAllowed(uri.host, allowed)
}

private fun isAllowedGeminiStudioUrl(rawUrl: String?): Boolean {
    if (rawUrl.isNullOrBlank()) return false
    val uri = runCatching { android.net.Uri.parse(rawUrl.trim()) }.getOrNull() ?: return false
    if (!uri.scheme.equals("https", ignoreCase = true)) return false
    return isHostAllowed(
        uri.host,
        listOf(
            "aistudio.google.com",
            "accounts.google.com",
            "google.com",
            "googleapis.com",
            "gstatic.com",
            "googleusercontent.com",
            "accounts.youtube.com",
            "withgoogle.com",
        ),
    )
}

object CustomAuthWebViewHelper {
    @Volatile
    private var appContext: Context? = null

    fun registerContext(context: Context) {
        appContext = context.applicationContext
        if (VkMusicProvider.onTokenExpiredRefreshHook == null) {
            VkMusicProvider.onTokenExpiredRefreshHook = { silentRefreshVkToken() }
        }
    }

    fun extractAccessToken(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val marker = "access_token="
        val idx = url.indexOf(marker)
        if (idx < 0) return null
        val token = url.substring(idx + marker.length).substringBefore('&').substringBefore('#').trim()
        return token.takeIf { it.length >= 20 }
    }

    fun extractOrCleanToken(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isBlank()) return null
        if (VkWebSession.isCookieSession(trimmed)) {
            return trimmed.takeIf { VkWebSession.hasSessionCookie(VkWebSession.extractCookieHeader(it)) }
        }
        extractAccessToken(trimmed)?.let { return it }
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return null
        }
        val cleaned = trimmed.removePrefix("OAuth ").removePrefix("Bearer ").trim()
        return cleaned.takeIf { it.length >= 20 && !it.contains(' ') }
    }

    fun extractOAuthError(url: String?): String? {
        if (url.isNullOrBlank() || !url.contains("error=")) return null
        val desc =
            url.substringAfter("error_description=", "")
                .substringBefore('&')
                .substringBefore('#')
                .takeIf { it.isNotBlank() }
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
        val code =
            url.substringAfter("error=", "")
                .substringBefore('&')
                .substringBefore('#')
                .takeIf { it.isNotBlank() }
        return listOfNotNull(code, desc).joinToString(": ").takeIf { it.isNotBlank() }
    }

    suspend fun silentRefreshVkToken(): String? {
        val liveCookies = VkWebSession.collectCookiesFromWebView()
        if (!VkWebSession.hasSessionCookie(liveCookies)) return null
        val tokenData = VkWebSession.exchangeCookieForWebToken(liveCookies) ?: return null
        if (tokenData.accessToken.isBlank()) return null
        return VkWebSession.COOKIE_PREFIX + liveCookies
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun ServiceOAuthWebViewDialog(
    provider: OAuthProvider,
    onTokenCaptured: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val targetUrl = provider.authUrl
    var loadProgress by remember { mutableIntStateOf(10) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var statusHint by remember { mutableStateOf<String?>(null) }
    var isVerifyingVk by remember { mutableStateOf(false) }
    var delivered by remember { mutableStateOf(false) }
    var lastCheckedCookieHash by remember { mutableIntStateOf(0) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    fun tryCaptureVkCookies(manual: Boolean) {
        if (delivered || isVerifyingVk) return
        runCatching { CookieManager.getInstance().flush() }
        val cookies = VkWebSession.collectCookiesFromWebView()
        if (!VkWebSession.hasSessionCookie(cookies)) {
            if (manual) {
                errorMessage = "Сначала войди в аккаунт ВК на странице ниже"
            }
            return
        }
        val hash = cookies.hashCode()
        if (!manual && hash == lastCheckedCookieHash) return
        lastCheckedCookieHash = hash
        isVerifyingVk = true
        errorMessage = null
        statusHint = "Получаю веб-токен ВК…"
        scope.launch {
            val tokenData = VkWebSession.exchangeCookieForWebToken(cookies)
            isVerifyingVk = false
            if (tokenData != null && !delivered) {
                delivered = true
                webViewRef?.stopLoading()
                onTokenCaptured(VkWebSession.COOKIE_PREFIX + cookies)
            } else {
                statusHint = null
                if (manual) {
                    errorMessage = "Не удалось получить web_token — убедись, что вход выполнен (и VPN выключен)"
                }
            }
        }
    }

    LaunchedEffect(provider) {
        if (provider != OAuthProvider.VK) return@LaunchedEffect
        while (!delivered) {
            delay(2_500L)
            if (!delivered && !isVerifyingVk) {
                tryCaptureVkCookies(manual = false)
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize().padding(top = 24.dp),
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = provider.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text =
                                errorMessage
                                    ?: statusHint
                                    ?: if (provider == OAuthProvider.VK) {
                                        "Войди во ВКонтакте — авторизация подхватится автоматически"
                                    } else {
                                        "Войди в аккаунт — токен подхватится автоматически"
                                    },
                            style = MaterialTheme.typography.bodySmall,
                            color =
                                if (errorMessage != null) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(onClick = onDismiss) {
                        Text("Закрыть")
                    }
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (provider == OAuthProvider.VK) {
                        Button(
                            enabled = !isVerifyingVk,
                            onClick = { tryCaptureVkCookies(manual = true) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Text(if (isVerifyingVk) "Проверяю…" else "Завершить вход")
                        }
                        OutlinedButton(
                            enabled = !isVerifyingVk,
                            onClick = {
                                errorMessage = null
                                statusHint = "Открываю страницу входа ВК…"
                                webViewRef?.loadUrl(VK_WEB_LOGIN_URL)
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Text("Форма входа")
                        }
                        OutlinedButton(
                            enabled = !isVerifyingVk,
                            onClick = {
                                errorMessage = null
                                statusHint = "Очистил куки — войди заново"
                                lastCheckedCookieHash = 0
                                VkWebSession.clearWebViewVkCookies()
                                webViewRef?.clearCache(true)
                                webViewRef?.clearHistory()
                                webViewRef?.loadUrl(VK_WEB_LOGIN_URL)
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Text("Сменить аккаунт")
                        }
                    } else {
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl))
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                    Toast.makeText(
                                        context,
                                        "После входа скопируй ссылку и нажми «Вставить токен»",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }.onFailure {
                                    Toast.makeText(context, "Не удалось открыть браузер", Toast.LENGTH_SHORT).show()
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Text("В браузере")
                        }
                        OutlinedButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                                val extracted = CustomAuthWebViewHelper.extractOrCleanToken(clip)
                                if (extracted != null && !delivered) {
                                    delivered = true
                                    onTokenCaptured(extracted)
                                } else {
                                    Toast.makeText(
                                        context,
                                        "В буфере нет токена (скопируй URL с access_token=)",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Text("Вставить токен")
                        }
                    }
                }

                if (loadProgress in 1..99 || isVerifyingVk) {
                    LinearProgressIndicator(
                        progress = { if (isVerifyingVk) 0.85f else loadProgress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    HorizontalDivider()
                }

                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams =
                                ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                )
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                databaseEnabled = true
                                allowFileAccess = false
                                allowContentAccess = false
                                javaScriptCanOpenWindowsAutomatically = true
                                setSupportMultipleWindows(true)
                                loadWithOverviewMode = true
                                useWideViewPort = true
                                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                userAgentString =
                                    if (provider == OAuthProvider.VK) {
                                        VkWebSession.WEB_CHROME_UA
                                    } else {
                                        cleanChromeUserAgent(ctx)
                                    }
                            }
                            webChromeClient =
                                object : WebChromeClient() {
                                    override fun onProgressChanged(
                                        view: WebView?,
                                        newProgress: Int,
                                    ) {
                                        loadProgress = newProgress
                                    }

                                    override fun onCreateWindow(
                                        view: WebView?,
                                        isDialog: Boolean,
                                        isUserGesture: Boolean,
                                        resultMsg: android.os.Message?,
                                    ): Boolean {
                                        val parentView = view ?: return false
                                        val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                                        var popupDestroyed = false
                                        val popup =
                                            WebView(parentView.context).apply {
                                                settings.apply {
                                                    allowFileAccess = false
                                                    allowContentAccess = false
                                                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                                }
                                                webViewClient =
                                                    object : WebViewClient() {
                                                        override fun shouldOverrideUrlLoading(
                                                            popupView: WebView?,
                                                            req: WebResourceRequest?,
                                                        ): Boolean {
                                                            val rawUrl = req?.url?.toString().orEmpty()
                                                            val popupScheme = req?.url?.scheme?.lowercase().orEmpty()
                                                            when {
                                                                popupScheme == "https" && isAllowedOAuthUrl(provider, rawUrl) -> {
                                                                    parentView.loadUrl(rawUrl)
                                                                }
                                                                popupScheme == "intent" -> {
                                                                    val fb = extractIntentFallbackUrl(rawUrl)
                                                                    if (fb != null && isAllowedOAuthUrl(provider, fb)) {
                                                                        parentView.loadUrl(fb)
                                                                    } else if (provider == OAuthProvider.VK) {
                                                                        parentView.loadUrl(VK_WEB_LOGIN_URL)
                                                                    }
                                                                }
                                                                provider == OAuthProvider.VK -> {
                                                                    parentView.loadUrl(VK_WEB_LOGIN_URL)
                                                                }
                                                            }
                                                            if (!popupDestroyed) {
                                                                popupDestroyed = true
                                                                runCatching {
                                                                    popupView?.stopLoading()
                                                                    popupView?.destroy()
                                                                }
                                                            }
                                                            return true
                                                        }
                                                    }
                                            }
                                        popup.postDelayed(
                                            {
                                                if (!popupDestroyed) {
                                                    popupDestroyed = true
                                                    runCatching {
                                                        popup.stopLoading()
                                                        popup.destroy()
                                                    }
                                                }
                                            },
                                            5_000L,
                                        )
                                        transport.webView = popup
                                        resultMsg.sendToTarget()
                                        return true
                                    }
                                }
                            webViewClient =
                                object : WebViewClient() {
                                    private fun checkYandexUrl(
                                        view: WebView?,
                                        url: String?,
                                    ): Boolean {
                                        if (url.isNullOrBlank()) return false
                                        val token = CustomAuthWebViewHelper.extractAccessToken(url)
                                        if (token != null && !delivered) {
                                            delivered = true
                                            view?.stopLoading()
                                            CookieManager.getInstance().flush()
                                            onTokenCaptured(token)
                                            return true
                                        }
                                        val oauthErr = CustomAuthWebViewHelper.extractOAuthError(url)
                                        if (oauthErr != null) {
                                            errorMessage = "Ошибка OAuth: $oauthErr (попробуй «В браузере»)"
                                        }
                                        return false
                                    }

                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): Boolean {
                                        val u = request?.url?.toString() ?: return false
                                        if (provider == OAuthProvider.YANDEX && checkYandexUrl(view, u)) return true
                                        val scheme = request.url?.scheme?.lowercase().orEmpty()
                                        if (scheme == "intent") {
                                            val fallback = extractIntentFallbackUrl(u)
                                            if (fallback != null && isAllowedOAuthUrl(provider, fallback)) {
                                                view?.loadUrl(fallback)
                                            } else if (provider == OAuthProvider.VK) {
                                                view?.loadUrl(VK_WEB_LOGIN_URL)
                                            }
                                            return true
                                        }
                                        if (scheme != "https") {
                                            if (provider == OAuthProvider.VK &&
                                                (scheme == "vk" || scheme == "vkauth" || scheme == "vkid" || scheme == "vkontakte")
                                            ) {
                                                view?.loadUrl(VK_WEB_LOGIN_URL)
                                            }
                                            return true
                                        }
                                        return !isAllowedOAuthUrl(provider, u)
                                    }

                                    override fun doUpdateVisitedHistory(
                                        view: WebView?,
                                        url: String?,
                                        isReload: Boolean,
                                    ) {
                                        super.doUpdateVisitedHistory(view, url, isReload)
                                        if (provider == OAuthProvider.VK) {
                                            val lower = url.orEmpty().lowercase()
                                            if (lower.contains("vk.ru") || lower.contains("vk.com")) {
                                                tryCaptureVkCookies(manual = false)
                                            }
                                        }
                                    }

                                    override fun onPageFinished(
                                        view: WebView?,
                                        url: String?,
                                    ) {
                                        loadProgress = 100
                                        if (provider == OAuthProvider.VK) {
                                            val lower = url.orEmpty().lowercase()
                                            if (lower.contains("vk.ru") || lower.contains("vk.com")) {
                                                tryCaptureVkCookies(manual = false)
                                            }
                                        } else {
                                            checkYandexUrl(view, url)
                                        }
                                    }

                                    override fun onReceivedError(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                        error: WebResourceError?,
                                    ) {
                                        if (request?.isForMainFrame == true) {
                                            loadProgress = 100
                                            errorMessage =
                                                if (provider == OAuthProvider.VK) {
                                                    "Не грузится (${error?.description ?: "ошибка сети"}) — проверь сеть/VPN"
                                                } else {
                                                    "Не грузится (${error?.description ?: "ошибка сети"}) — попробуй «В браузере»"
                                                }
                                        }
                                    }
                                }
                            webViewRef = this
                            loadUrl(targetUrl)
                        }
                    },
                    onRelease = { webView ->
                        if (webViewRef === webView) webViewRef = null
                        runCatching {
                            webView.stopLoading()
                            webView.loadUrl("about:blank")
                            webView.removeAllViews()
                            webView.destroy()
                        }
                    },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            }
        }
    }
}

private fun pickFallbackMascotPhrase(
    mood: WaveMood,
    lastPhrase: String?,
): String {
    val pool =
        when (mood) {
            WaveMood.DRIVE ->
                listOf(
                    "О, вот это уже пошёл нормальный темп!",
                    "Добавляй громкости, этот трек тащит.",
                    "Погнали — ритм прям то что надо.",
                    "Вот под такой вайб не заскучаешь.",
                    "Хороший разгон, держим волну!",
                )

            WaveMood.FUN ->
                listOf(
                    "Лёгкий и бодрый вайб — отлично поднимает настроение!",
                    "Вот это уже по-настоящему солнечный трек.",
                    "Позитив пошёл, держим этот настрой!",
                    "Улыбка сама появляется, классная подача.",
                    "Бодро и легко — прямо в точку!",
                )

            WaveMood.NIGHT ->
                listOf(
                    "Ночной вайб — мой любимый режим.",
                    "Идеально под фонари и пустую дорогу.",
                    "Атмосфера на максимуме, слушаем дальше.",
                    "Тёмный, глубокий звук — прямо в точку.",
                    "Тишина вокруг, и только этот бит в наушниках.",
                )

            WaveMood.HARD_BASS ->
                listOf(
                    "Осторожнее, саб сейчас всё вокруг потрясёт!",
                    "Вот это жир — бас прямо в грудь.",
                    "808 отрабатывает на все сто.",
                    "Наушники держатся? Качает знатно!",
                    "Плотнейший звук, не переключай.",
                )

            WaveMood.CHILL ->
                listOf(
                    "Расслабляемся и ловим спокойный поток.",
                    "Мягко заходит, никуда не спешим.",
                    "Уютный трек — можно просто выдохнуть.",
                    "Лёгкий вайб, идеальный фон.",
                    "Плавно идём дальше по волне.",
                )

            WaveMood.SAD ->
                listOf(
                    "Чувствуется настроение… побуду рядом.",
                    "Сильный трек, прямо за душу берёт.",
                    "Иногда именно такая музыка и нужна.",
                    "Тихо слушаем, без лишних слов.",
                    "Глубокая подача, цепляет.",
                )

            WaveMood.ANY ->
                listOf(
                    "О, этот трек хорошо зашёл!",
                    "Ловлю ритм — дальше будет не хуже.",
                    "Кайфовое звучание, оставляем в потоке.",
                    "Вот за такое я и люблю твою волну.",
                    "Настроена на твой вкус — слушаем!",
                    "Прямо в настроение попало.",
                    "Классный переход, держим этот вайб.",
                )
        }
    val candidates = pool.filterNot { it == lastPhrase }
    return (candidates.ifEmpty { pool }).random()
}

@Composable
fun WaveHomeScreen(
    configStore: CustomConfigStore,
    aiWaveEngine: AiWaveEngine,
    geminiClient: GeminiClient,
    @Suppress("UNUSED_PARAMETER") yandexProvider: YandexMusicProvider,
    @Suppress("UNUSED_PARAMETER") vkProvider: VkMusicProvider,
    playerConnection: PlayerConnection?,
    bottomInset: Dp,
    onExpandPlayer: () -> Unit,
    isScreenActive: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cfg by configStore.config.collectAsState()
    val isGenerating by aiWaveEngine.isGeneratingWave.collectAsState()
    val waveStatus by aiWaveEngine.statusText.collectAsState()
    val diagnosticsRevision by ResolverDiagnostics.revision.collectAsState()
    val yandexPlusStatus by configStore.yandexPlusStatus.collectAsState()
    val availableUpdate by AppUpdateManager.availableUpdate.collectAsState()
    val updateDownloadProgress by AppUpdateManager.downloadProgress.collectAsState()
    val updateDownloadState by AppUpdateManager.downloadState.collectAsState()
    val updateStatusError by AppUpdateManager.statusError.collectAsState()

    DisposableEffect(context) {
        CustomAuthWebViewHelper.registerContext(context)
        SmartLoudnessController.init(context)
        onDispose { }
    }

    val phraseBank = remember(context, geminiClient) { MascotPhraseBank(context.applicationContext, geminiClient) }

    val currentSong by playerConnection?.currentSong?.collectAsState(initial = null) ?: remember { mutableStateOf(null) }
    val isPlaying by playerConnection?.isPlaying?.collectAsState(initial = false) ?: remember { mutableStateOf(false) }
    val playbackResource by playerConnection?.currentPlaybackResource?.collectAsState(initial = null) ?: remember { mutableStateOf(null) }
    val queueTitle by playerConnection?.queueTitle?.collectAsState(initial = null) ?: remember { mutableStateOf(null) }

    val isPlayingWave = queueTitle == "Моя волна"
    val isOutsideWave = currentSong != null && !isPlayingWave

    val likedIds by SongLikeState.likedSongIdsForDisplay.collectAsState(initial = SongLikeState.likedSongIds)
    val isCurrentLiked =
        remember(currentSong?.id, likedIds) {
            currentSong?.let { SongLikeState.isSongLiked(it) } == true
        }

    var mascotPhrase by remember { mutableStateOf<String?>(null) }
    var eventBubbleText by remember { mutableStateOf<String?>(null) }
    var lastPhraseSongId by remember { mutableStateOf<String?>(null) }
    var waveGenJob by remember { mutableStateOf<Job?>(null) }
    var phraseRefreshJob by remember { mutableStateOf<Job?>(null) }
    var transientBubbleJob by remember { mutableStateOf<Job?>(null) }
    var showWaveSettingsSheet by remember { mutableStateOf(false) }
    var showSourcePickerSheet by remember { mutableStateOf(false) }
    var showUpdateSheet by remember { mutableStateOf(false) }
    var pivotPulseTrigger by remember { mutableIntStateOf(0) }
    val haptic = LocalHapticFeedback.current

    val latestMascotEvent by MascotEventPhrases.latestEvent.collectAsState()
    val warmupProgress by WaveRoadWarmupRunner.progress.collectAsState()

    val rawVideoActive = isScreenActive && !showWaveSettingsSheet && !showSourcePickerSheet && !showUpdateSheet
    var isMascotVideoActive by remember { mutableStateOf(rawVideoActive) }
    LaunchedEffect(rawVideoActive) {
        if (!rawVideoActive) {
            isMascotVideoActive = false
        } else {
            delay(260L)
            isMascotVideoActive = true
        }
    }

    fun currentMascotMoodLabel(): String =
        listOfNotNull(
            cfg.waveMood.takeIf { it != WaveMood.ANY }?.label,
            cfg.waveEra.takeIf { it != WaveEra.ANY }?.label,
        ).joinToString(", ").ifBlank { cfg.waveMood.label }

    LaunchedEffect(latestMascotEvent?.id) {
        val ev = latestMascotEvent ?: return@LaunchedEffect
        eventBubbleText = ev.text
        delay(6_500L)
        if (eventBubbleText == ev.text) {
            eventBubbleText = null
        }
        MascotEventPhrases.consume(ev.id)
    }

    LaunchedEffect(currentSong?.id, isPlaying) {
        val song = currentSong
        if (song == null) {
            mascotPhrase = null
            lastPhraseSongId = null
            return@LaunchedEffect
        }
        // Спящий маскот (на паузе) не тратит квоту Gemini
        if (!isPlaying) {
            return@LaunchedEffect
        }
        if (song.id == lastPhraseSongId && !mascotPhrase.isNullOrBlank()) {
            return@LaunchedEffect
        }
        val previousPhrase = mascotPhrase
        lastPhraseSongId = song.id
        mascotPhrase = null
        delay(650L)
        if (currentSong?.id != song.id || !isPlaying) return@LaunchedEffect

        val artist = song.artists.joinToString(", ") { it.name }.trim()
        val bankPhrase =
            try {
                phraseBank.nextPhraseForTrack(
                    artist = artist,
                    title = song.title,
                    moodKey = cfg.waveMood.name,
                    moodLabel = currentMascotMoodLabel(),
                    hasGeminiKey = cfg.geminiApiKey.isNotBlank(),
                    forceFresh = false,
                )?.trim()?.takeIf { it.isNotBlank() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }

        if (currentSong?.id == song.id) {
            mascotPhrase = bankPhrase ?: pickFallbackMascotPhrase(cfg.waveMood, previousPhrase)
        }
    }

    fun refreshMascotPhraseOnTap() {
        val song = currentSong ?: return
        if (isGenerating || !waveStatus.isNullOrBlank() || !isPlaying) return
        val previousPhrase = mascotPhrase
        val artist = song.artists.joinToString(", ") { it.name }.trim()
        phraseRefreshJob?.cancel()
        phraseRefreshJob =
            scope.launch {
                val fresh =
                    try {
                        phraseBank.nextPhraseForTrack(
                            artist = artist,
                            title = song.title,
                            moodKey = cfg.waveMood.name,
                            moodLabel = currentMascotMoodLabel(),
                            hasGeminiKey = cfg.geminiApiKey.isNotBlank(),
                            forceFresh = true,
                        )?.trim()?.takeIf { it.isNotBlank() && it != previousPhrase }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                if (currentSong?.id == song.id) {
                    eventBubbleText = null
                    mascotPhrase = fresh ?: pickFallbackMascotPhrase(cfg.waveMood, previousPhrase)
                }
            }
    }

    fun showTransientBubble(
        text: String,
        durationMs: Long = 3_800L,
    ) {
        transientBubbleJob?.cancel()
        eventBubbleText = text
        transientBubbleJob =
            scope.launch {
                delay(durationMs)
                if (eventBubbleText == text) {
                    eventBubbleText = null
                }
            }
    }

    fun regenerateWave(showAppliedFeedback: Boolean = false) {
        val conn = playerConnection ?: return
        transientBubbleJob?.cancel()
        eventBubbleText = null
        val startSongId = currentSong?.id
        val startQueueTitle = conn.queueTitle.value
        val excludeCurrent = setOfNotNull(startSongId)
        val keepCurrentPlaying =
            currentSong != null && (isPlaying || conn.isPlaying.value || conn.playbackState.value.name == "BUFFERING")
        MascotEventPhrases.emitLateNightIfApplicable()

        if (!PlaybackNetworkStateStore.current.connected) {
            waveGenJob?.cancel()
            val offlineSongs = aiWaveEngine.buildOfflineWaveSongs(excludeIds = excludeCurrent, limit = 24)
            if (offlineSongs.isEmpty()) {
                Toast.makeText(context, "Нет интернета — локальный кэш волны пуст", Toast.LENGTH_SHORT).show()
                return
            }
            if (keepCurrentPlaying) {
                conn.replaceUpcomingWaveQueue(offlineSongs, promoteWaveTitle = true)
                conn.markWaveOfflineFallback(true)
            } else {
                conn.playQueue(
                    songs = offlineSongs,
                    queueTitle = "Моя волна",
                    finite = false,
                    forceStartPlaying = true,
                )
                conn.markWaveOfflineFallback(true)
            }
            MascotEventPhrases.emit(MascotEventType.OFFLINE_WAVE_FALLBACK)
            return
        }

        // Если трек уже играет — не обрываем его: даём спокойно доиграть, а следующий трек сразу будет с новой волны.
        // Если плеер на паузе/пустой — подкидываем 1–2 подходящих трека мгновенно (только для нашей ИИ-волны).
        val instantSeed =
            if (cfg.effectiveWaveSource == WaveSource.GEMINI) {
                aiWaveEngine.buildFilterMatchedStarter(excludeIds = excludeCurrent, limit = 2)
            } else {
                emptyList()
            }
        val hasInstantSeed = instantSeed.isNotEmpty()
        if (keepCurrentPlaying) {
            if (hasInstantSeed) {
                conn.replaceUpcomingWaveQueue(instantSeed, promoteWaveTitle = true)
            }
        } else if (hasInstantSeed) {
            conn.playQueue(
                songs = instantSeed,
                queueTitle = "Моя волна",
                finite = false,
                forceStartPlaying = true,
            )
        }
        val effectiveExclude =
            if (keepCurrentPlaying) {
                excludeCurrent
            } else {
                excludeCurrent + instantSeed.mapTo(HashSet()) { it.id }
            }
        val effectiveExcludeKeys =
            buildSet {
                currentSong?.let { s ->
                    val art = s.artists.joinToString(", ") { it.name }.trim()
                    CustomConfigStore.buildCanonicalTrackKey(art, s.title).takeIf(String::isNotBlank)?.let(::add)
                }
                if (!keepCurrentPlaying) {
                    instantSeed.forEach { s ->
                        val art = s.artists.joinToString(", ") { it.name }.trim()
                        CustomConfigStore.buildCanonicalTrackKey(art, s.title).takeIf(String::isNotBlank)?.let(::add)
                    }
                }
            }
        val currentQueueLabels =
            listOfNotNull(
                currentSong?.let { s ->
                    val art = s.artists.joinToString(", ") { it.name }.trim()
                    if (art.isNotBlank()) "$art — ${s.title}" else s.title
                },
            )

        fun canApplyWaveToPlayer(): Boolean {
            val activeTitle = conn.queueTitle.value
            val activeSongId = conn.currentSong.value?.id
            val stillOnStartTrack = activeTitle == startQueueTitle && activeSongId == startSongId
            val alreadyInWave = activeTitle?.startsWith("Моя волна") == true
            return stillOnStartTrack || alreadyInWave
        }

        waveGenJob?.cancel()
        waveGenJob =
            scope.launch {
                var earlyStarted = hasInstantSeed || keepCurrentPlaying
                aiWaveEngine
                    .generateWaveSongs(
                        backgroundLabel = false,
                        excludeIds = effectiveExclude,
                        excludeTrackKeys = effectiveExcludeKeys,
                        recentQueueLabels = currentQueueLabels,
                        onEarlyBatchReady = { early ->
                            if (keepCurrentPlaying) {
                                if (canApplyWaveToPlayer()) {
                                    conn.replaceUpcomingWaveQueue(early, promoteWaveTitle = true)
                                }
                            } else if (hasInstantSeed) {
                                if (conn.queueTitle.value?.startsWith("Моя волна") == true) {
                                    conn.replaceUpcomingWaveQueue(early)
                                }
                            } else if (canApplyWaveToPlayer()) {
                                earlyStarted = true
                                conn.playQueue(
                                    songs = early,
                                    queueTitle = "Моя волна",
                                    finite = false,
                                    forceStartPlaying = true,
                                )
                            }
                        },
                    ).onSuccess { fresh ->
                        val isOfflineNow = !PlaybackNetworkStateStore.current.connected
                        if (keepCurrentPlaying) {
                            if (canApplyWaveToPlayer()) {
                                conn.replaceUpcomingWaveQueue(fresh, promoteWaveTitle = true)
                                if (isOfflineNow) conn.markWaveOfflineFallback(true)
                                if (showAppliedFeedback) {
                                    showTransientBubble("Волна обновлена — со следующего трека")
                                }
                            }
                        } else if (earlyStarted) {
                            if (conn.queueTitle.value?.startsWith("Моя волна") == true) {
                                conn.replaceUpcomingWaveQueue(fresh)
                                if (isOfflineNow) conn.markWaveOfflineFallback(true)
                                if (showAppliedFeedback) {
                                    showTransientBubble("Волна обновлена", durationMs = 2_600L)
                                }
                            }
                        } else if (canApplyWaveToPlayer()) {
                            conn.playQueue(
                                songs = fresh,
                                queueTitle = "Моя волна",
                                finite = false,
                                forceStartPlaying = true,
                            )
                            if (isOfflineNow) conn.markWaveOfflineFallback(true)
                            if (showAppliedFeedback) {
                                showTransientBubble("Волна обновлена", durationMs = 2_600L)
                            }
                        }
                    }.onFailure { err ->
                        if (!earlyStarted && canApplyWaveToPlayer()) {
                            val offlineFallback = aiWaveEngine.buildOfflineWaveSongs(excludeIds = excludeCurrent, limit = 20)
                            if (offlineFallback.isNotEmpty()) {
                                conn.playQueue(
                                    songs = offlineFallback,
                                    queueTitle = "Моя волна",
                                    finite = false,
                                    forceStartPlaying = true,
                                )
                                conn.markWaveOfflineFallback(true)
                                MascotEventPhrases.emit(MascotEventType.OFFLINE_WAVE_FALLBACK)
                            } else {
                                Toast.makeText(context, err.message ?: "Не удалось обновить волну", Toast.LENGTH_SHORT).show()
                            }
                        } else if (showAppliedFeedback) {
                            Toast.makeText(context, err.message ?: "Не удалось обновить волну", Toast.LENGTH_SHORT).show()
                        }
                    }
            }
    }

    fun pivotWaveManually() {
        val conn = playerConnection ?: return
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        pivotPulseTrigger += 1
        MascotEventPhrases.emit(MascotEventType.MANUAL_PIVOT)

        val startSongId = currentSong?.id
        val startQueueTitle = conn.queueTitle.value
        val excludeCurrent = setOfNotNull(startSongId)
        val keepCurrentPlaying =
            currentSong != null && (isPlaying || conn.isPlaying.value || conn.playbackState.value.name == "BUFFERING")

        if (!PlaybackNetworkStateStore.current.connected) {
            waveGenJob?.cancel()
            val offlineSongs = aiWaveEngine.buildOfflineWaveSongs(excludeIds = excludeCurrent, limit = 24)
            if (offlineSongs.isEmpty()) {
                Toast.makeText(context, "Нет интернета — локальный кэш волны пуст", Toast.LENGTH_SHORT).show()
                return
            }
            if (keepCurrentPlaying) {
                conn.replaceUpcomingWaveQueue(offlineSongs, promoteWaveTitle = true)
            } else {
                conn.playQueue(
                    songs = offlineSongs,
                    queueTitle = "Моя волна",
                    finite = false,
                    forceStartPlaying = true,
                )
            }
            conn.markWaveOfflineFallback(true)
            MascotEventPhrases.emit(MascotEventType.OFFLINE_WAVE_FALLBACK)
            return
        }

        fun canApplyWaveToPlayer(): Boolean {
            val activeTitle = conn.queueTitle.value
            val activeSongId = conn.currentSong.value?.id
            val stillOnStartTrack = activeTitle == startQueueTitle && activeSongId == startSongId
            val alreadyInWave = activeTitle?.startsWith("Моя волна") == true
            return stillOnStartTrack || alreadyInWave
        }

        // Если трек уже играет — не обрываем его по середине: он спокойно доигрывает до конца,
        // а следующий трек сразу пойдёт уже из нового жанрового среза волны.
        waveGenJob?.cancel()
        waveGenJob =
            scope.launch {
                var earlyStarted = keepCurrentPlaying
                val pivotExcludeKeys =
                    setOfNotNull(
                        currentSong?.let { s ->
                            val art = s.artists.joinToString(", ") { it.name }.trim()
                            CustomConfigStore.buildCanonicalTrackKey(art, s.title).takeIf(String::isNotBlank)
                        },
                    )
                val pivotLabels =
                    listOfNotNull(
                        currentSong?.let { s ->
                            val art = s.artists.joinToString(", ") { it.name }.trim()
                            if (art.isNotBlank()) "$art — ${s.title}" else s.title
                        },
                    )
                aiWaveEngine
                    .generateWaveSongs(
                        backgroundLabel = false,
                        pivotVibe = true,
                        isManualPivot = true,
                        excludeIds = excludeCurrent,
                        excludeTrackKeys = pivotExcludeKeys,
                        recentQueueLabels = pivotLabels,
                        onEarlyBatchReady = { early ->
                            if (keepCurrentPlaying) {
                                if (canApplyWaveToPlayer()) {
                                    conn.replaceUpcomingWaveQueue(early, promoteWaveTitle = true)
                                    aiWaveEngine.activeVibeLabel.value?.takeIf { it.isNotBlank() }?.let { vibe ->
                                        showTransientBubble("Далее: $vibe", durationMs = 4_800L)
                                    }
                                }
                            } else if (canApplyWaveToPlayer()) {
                                earlyStarted = true
                                conn.playQueue(
                                    songs = early,
                                    queueTitle = "Моя волна",
                                    finite = false,
                                    forceStartPlaying = true,
                                )
                                aiWaveEngine.activeVibeLabel.value?.takeIf { it.isNotBlank() }?.let { vibe ->
                                    showTransientBubble("Волна: $vibe", durationMs = 4_800L)
                                }
                            }
                        },
                    ).onSuccess { fresh ->
                        val isOfflineNow = !PlaybackNetworkStateStore.current.connected
                        val vibe = aiWaveEngine.activeVibeLabel.value?.takeIf { it.isNotBlank() }
                        if (keepCurrentPlaying) {
                            if (canApplyWaveToPlayer()) {
                                conn.replaceUpcomingWaveQueue(fresh, promoteWaveTitle = true)
                                if (isOfflineNow) conn.markWaveOfflineFallback(true)
                                if (vibe != null) {
                                    showTransientBubble("Далее: $vibe", durationMs = 4_800L)
                                }
                            }
                        } else if (earlyStarted) {
                            if (conn.queueTitle.value?.startsWith("Моя волна") == true) {
                                conn.replaceUpcomingWaveQueue(fresh)
                                if (isOfflineNow) conn.markWaveOfflineFallback(true)
                            }
                        } else if (canApplyWaveToPlayer()) {
                            conn.playQueue(
                                songs = fresh,
                                queueTitle = "Моя волна",
                                finite = false,
                                forceStartPlaying = true,
                            )
                            if (isOfflineNow) conn.markWaveOfflineFallback(true)
                            if (vibe != null) {
                                showTransientBubble("Волна: $vibe", durationMs = 4_800L)
                            }
                        }
                    }.onFailure { err ->
                        if (!earlyStarted && canApplyWaveToPlayer()) {
                            val offlineFallback = aiWaveEngine.buildOfflineWaveSongs(excludeIds = excludeCurrent, limit = 20)
                            if (!PlaybackNetworkStateStore.current.connected && offlineFallback.isNotEmpty()) {
                                conn.playQueue(
                                    songs = offlineFallback,
                                    queueTitle = "Моя волна",
                                    finite = false,
                                    forceStartPlaying = true,
                                )
                                conn.markWaveOfflineFallback(true)
                                MascotEventPhrases.emit(MascotEventType.OFFLINE_WAVE_FALLBACK)
                            } else {
                                Toast.makeText(context, err.message ?: "Не удалось развернуть волну", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
            }
    }

    fun resumeOrStartWave() {
        val conn = playerConnection ?: return
        waveGenJob?.cancel()
        MascotEventPhrases.emitLateNightIfApplicable()
        if (conn.restoreSavedWaveSession()) {
            return
        }
        val excludeCurrent = setOfNotNull(currentSong?.id)
        if (!PlaybackNetworkStateStore.current.connected) {
            val offlineSongs = aiWaveEngine.buildOfflineWaveSongs(excludeIds = excludeCurrent, limit = 24)
            if (offlineSongs.isNotEmpty()) {
                conn.playQueue(
                    songs = offlineSongs,
                    queueTitle = "Моя волна",
                    finite = false,
                    forceStartPlaying = true,
                )
                conn.markWaveOfflineFallback(true)
                MascotEventPhrases.emit(MascotEventType.OFFLINE_WAVE_FALLBACK)
            } else {
                Toast.makeText(context, "Нет интернета — сначала кэшируй или прогрей волну", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val starter = aiWaveEngine.buildInstantStarterDetailed(excludeIds = excludeCurrent, limit = 40)
        if (starter.songs.isEmpty() || (cfg.effectiveWaveSource != WaveSource.GEMINI && !starter.isFromSavedWave)) {
            regenerateWave()
            return
        }

        // Если это реальная сохранённая волна и в ней ещё достаточно непроигранных треков — продолжаем её
        if (starter.isFromSavedWave) {
            val unplayed =
                starter.songs.filterNot { song ->
                    val artist = song.artists.joinToString(", ") { it.name }.trim()
                    configStore.isTrackInRecentCooldown(artist, song.title)
                }
            if (unplayed.size >= 4) {
                conn.playQueue(
                    songs = unplayed,
                    queueTitle = "Моя волна",
                    finite = false,
                    forceStartPlaying = true,
                )
                return
            }
        }

        // Стартуем мгновенно (с приоритетом треков вне 12ч антиповтора), а хвост сразу тихо заменяем свежей ИИ-волной
        val unplayedStarter =
            starter.songs.filterNot { song ->
                val artist = song.artists.joinToString(", ") { it.name }.trim()
                configStore.isTrackInRecentCooldown(artist, song.title)
            }
        val quickStarter = unplayedStarter.ifEmpty { starter.songs }.take(12)
        conn.playQueue(
            songs = quickStarter,
            queueTitle = "Моя волна",
            finite = false,
            forceStartPlaying = true,
        )
        val firstStarter = quickStarter.firstOrNull()
        val excludeForFresh = excludeCurrent + setOfNotNull(firstStarter?.id)
        val excludeKeysForFresh =
            setOfNotNull(
                firstStarter?.let { s ->
                    val art = s.artists.joinToString(", ") { it.name }.trim()
                    CustomConfigStore.buildCanonicalTrackKey(art, s.title).takeIf(String::isNotBlank)
                },
            )
        val freshLabels =
            listOfNotNull(
                firstStarter?.let { s ->
                    val art = s.artists.joinToString(", ") { it.name }.trim()
                    if (art.isNotBlank()) "$art — ${s.title}" else s.title
                },
            )
        waveGenJob?.cancel()
        waveGenJob =
            scope.launch {
                aiWaveEngine
                    .generateWaveSongs(
                        backgroundLabel = true,
                        excludeIds = excludeForFresh,
                        excludeTrackKeys = excludeKeysForFresh,
                        recentQueueLabels = freshLabels,
                        onEarlyBatchReady = { early ->
                            if (conn.queueTitle.value == "Моя волна") {
                                conn.replaceUpcomingWaveQueue(early)
                            }
                        },
                    ).onSuccess { fresh ->
                        if (conn.queueTitle.value == "Моя волна") {
                            conn.replaceUpcomingWaveQueue(fresh)
                        }
                    }
            }
    }

    fun startOrToggleWave() {
        if (currentSong != null && playerConnection != null) {
            if (!isPlaying) MascotEventPhrases.emitLateNightIfApplicable()
            playerConnection.togglePlayPause()
            return
        }
        resumeOrStartWave()
    }

    val activeBubbleText =
        when {
            !eventBubbleText.isNullOrBlank() && latestMascotEvent?.type == MascotEventType.MANUAL_PIVOT -> eventBubbleText
            !waveStatus.isNullOrBlank() -> waveStatus
            isGenerating -> "Подбираю волну…"
            !eventBubbleText.isNullOrBlank() -> eventBubbleText
            isPlaying && !mascotPhrase.isNullOrBlank() -> mascotPhrase
            else -> null
        }

    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val qualityBadge =
        remember(diagnosticsRevision, currentSong?.id, playbackResource?.clientName, playbackResource?.bitrate, playbackResource?.mimeType) {
            ResolverDiagnostics.qualityLabelFor(
                videoId = currentSong?.id,
                clientName = playbackResource?.clientName,
                bitrate = playbackResource?.bitrate,
                mimeType = playbackResource?.mimeType,
            )
        }

    val activeContextLabel =
        remember(queueTitle, currentSong?.title) {
            queueTitle?.takeIf { it.isNotBlank() } ?: currentSong?.title.orEmpty()
        }

    BoxWithConstraints(
        modifier =
            modifier
                .fillMaxSize()
                .padding(top = statusBarTop + 8.dp, bottom = bottomInset + 12.dp, start = 16.dp, end = 16.dp),
    ) {
        val isWideLayout = maxWidth >= 600.dp

        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Моя волна",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                androidx.compose.animation.AnimatedVisibility(
                    visible = !qualityBadge.isNullOrBlank(),
                    enter = fadeIn(tween(180)),
                    exit = fadeOut(tween(140)),
                ) {
                    NativeSourceBadge(
                        label = qualityBadge.orEmpty(),
                        onClick = { if (currentSong != null) showSourcePickerSheet = true },
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
                androidx.compose.animation.AnimatedVisibility(
                    visible = availableUpdate != null,
                    enter = fadeIn(tween(220)),
                    exit = fadeOut(tween(160)),
                ) {
                    val upd = availableUpdate
                    if (upd != null) {
                        Surface(
                            onClick = { showUpdateSheet = true },
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = MetrolistIcons.Outlined.Download,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = if (updateDownloadProgress != null) "Загрузка…" else "v${upd.versionName}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }

            AnimatedVisibility(
                visible = isOutsideWave && activeContextLabel.isNotBlank(),
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    ActiveExternalContextPill(
                        label = activeContextLabel,
                        onOpenContext = onExpandPlayer,
                        onResetToWave = ::resumeOrStartWave,
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            val filterControlsBlock: @Composable () -> Unit = {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (isOutsideWave) {
                        ReturnToWavePillButton(
                            enabled = true,
                            onClick = ::resumeOrStartWave,
                        )
                    }
                    WaveFilterPillButton(
                        label = cfg.waveFilterSummary(),
                        onClick = { showWaveSettingsSheet = true },
                    )
                }
            }

            val playerBlock: @Composable () -> Unit = {
                WaveBottomStatusAndPlayer(
                    currentSong = currentSong,
                    isLiked = isCurrentLiked,
                    onToggleLike = { song ->
                        val matchBefore = SongLikeState.findMatchingLikedSong(song)
                        val isNowLiked = SongLikeState.toggleLike(song)
                        val target = matchBefore ?: song
                        val artist = target.artists.joinToString(", ") { it.name }.trim()
                        if (isNowLiked) {
                            configStore.likeTrack(
                                artist = artist,
                                title = target.title,
                                songId = target.id,
                                thumbnail = target.thumbnail?.takeUnless { CustomMascotAssets.isFallbackCoverUri(it) },
                            )
                            aiWaveEngine.recordLike(target)
                            if (cfg.cacheWaveAndDownloadLikes) {
                                CustomMediaCacheManager.downloadLikedTrack(target, playbackResource)
                            }
                        } else {
                            configStore.removeLikedTrackBackup(songId = target.id, artist = artist, title = target.title)
                            CustomMediaCacheManager.removeLikedDownload(target.id)
                        }
                    },
                    onDislikeClick = { song ->
                        aiWaveEngine.recordDislike(song)
                        Toast.makeText(context, "Трек скрыт из волны навсегда", Toast.LENGTH_SHORT).show()
                        playerConnection?.skipToNext()
                    },
                    onBanArtistClick = { song ->
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        aiWaveEngine.recordBanArtist(song)
                        val artistLabel = song.artists.joinToString(", ") { it.name }.trim().ifBlank { song.title }
                        Toast.makeText(context, "Артист «$artistLabel» заблокирован во всех волнах", Toast.LENGTH_SHORT).show()
                        playerConnection?.skipToNext()
                    },
                    onPreviousClick = {
                        playerConnection?.skipToPrevious()
                    },
                    onNextClick = {
                        playerConnection?.skipToNext()
                    },
                    onOpenFullPlayer = onExpandPlayer,
                )
            }

            if (isWideLayout) {
                Row(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.Center,
                    ) {
                        AnimatedWaveMascotStage(
                            isPlaying = isPlaying,
                            isGenerating = isGenerating,
                            showMascot = cfg.mascotEnabled,
                            isStageVisible = isMascotVideoActive,
                            speechBubbleText = activeBubbleText,
                            onSpeechBubbleClick = ::refreshMascotPhraseOnTap,
                            stageSize = 280.dp,
                            pivotPulseTrigger = pivotPulseTrigger,
                            onClick = ::startOrToggleWave,
                            onDoubleClick = ::pivotWaveManually,
                        )
                    }

                    Column(
                        modifier = Modifier.weight(1.1f),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        filterControlsBlock()
                        playerBlock()
                    }
                }
            } else {
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    AnimatedWaveMascotStage(
                        isPlaying = isPlaying,
                        isGenerating = isGenerating,
                        showMascot = cfg.mascotEnabled,
                        isStageVisible = isMascotVideoActive,
                        speechBubbleText = activeBubbleText,
                        onSpeechBubbleClick = ::refreshMascotPhraseOnTap,
                        stageSize = 290.dp,
                        pivotPulseTrigger = pivotPulseTrigger,
                        onClick = ::startOrToggleWave,
                        onDoubleClick = ::pivotWaveManually,
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    filterControlsBlock()

                    playerBlock()
                }
            }
        }
    }

    if (showWaveSettingsSheet) {
        val sheetState =
            rememberModalSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
        AdaptiveModalBottomSheet(
            onDismissRequest = { showWaveSettingsSheet = false },
            sheetState = sheetState,
        ) {
            WaveFilterSheetContent(
                config = cfg,
                yandexPlusStatus = yandexPlusStatus,
                isGenerating = isGenerating,
                warmupProgress = warmupProgress,
                onUpdate = { transform -> configStore.update(transform) },
                onApplyOrRefresh = {
                    showWaveSettingsSheet = false
                    regenerateWave(showAppliedFeedback = true)
                },
                onPivotWave = {
                    showWaveSettingsSheet = false
                    pivotWaveManually()
                },
                onStartWarmup = {
                    WaveRoadWarmupRunner.start(aiWaveEngine, targetCount = 28) { res ->
                        res.onSuccess { count ->
                            Toast.makeText(context, "Прогрето в кэш: $count треков", Toast.LENGTH_SHORT).show()
                        }.onFailure { err ->
                            Toast.makeText(context, err.message ?: "Не удалось прогреть волну", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onCancelWarmup = { WaveRoadWarmupRunner.cancel() },
            )
        }
    }

    val pickerSong = currentSong
    if (showSourcePickerSheet && pickerSong != null) {
        val song = pickerSong
        val artist = song.artists.joinToString(", ") { it.name }.trim()
        val currentOverride = configStore.getTrackSourceOverride(song.id, artist, song.title)
        val sheetState =
            rememberModalSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
        AdaptiveModalBottomSheet(
            onDismissRequest = { showSourcePickerSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Источник для этого трека",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = if (artist.isNotBlank()) "$artist — ${song.title}" else song.title,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TrackSourcePreference.entries.forEach { pref ->
                        FilterChip(
                            selected = currentOverride == pref,
                            onClick = {
                                val toastText =
                                    HybridStreamResolver.selectTrackSourceFromMenu(
                                        song = song,
                                        prefName = pref.name,
                                        activeClientName = playbackResource?.clientName,
                                    )
                                showSourcePickerSheet = false
                                playerConnection?.reloadCurrentSongForSourceSwitch()
                                Toast.makeText(context, toastText, Toast.LENGTH_SHORT).show()
                            },
                            label = { Text(pref.label) },
                        )
                    }
                }
                Text(
                    text = "Повторный тап по VK навсегда исключает кривой/питчеванный файл и ищет чистую версию.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    val updateInfo = availableUpdate
    if (showUpdateSheet && updateInfo != null) {
        val upd = updateInfo
        val sheetState =
            rememberModalSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
        AdaptiveModalBottomSheet(
            onDismissRequest = { showUpdateSheet = false },
            sheetState = sheetState,
        ) {
            AppUpdateSheetContent(
                update = upd,
                downloadProgress = updateDownloadProgress,
                downloadState = updateDownloadState,
                statusError = updateStatusError,
                isApkReady = AppUpdateManager.isApkReady(context, upd),
                onDownloadAndInstall = {
                    AppUpdateManager.downloadAndInstallUpdate(context, upd) { err ->
                        Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                    }
                },
                onCancelDownload = { AppUpdateManager.cancelDownload() },
                onDownloadInBrowser = {
                    showUpdateSheet = false
                    AppUpdateManager.openReleasePage(context, upd.apkDownloadUrl ?: upd.releaseUrl)
                },
                onOpenGitHub = {
                    showUpdateSheet = false
                    AppUpdateManager.openReleasePage(context, upd.releaseUrl)
                },
            )
        }
    }
}

@Composable
fun VolnaGlobalUpdateHost() {
    val context = LocalContext.current
    val availableUpdate by AppUpdateManager.availableUpdate.collectAsState()
    val downloadProgress by AppUpdateManager.downloadProgress.collectAsState()
    val downloadState by AppUpdateManager.downloadState.collectAsState()
    val statusError by AppUpdateManager.statusError.collectAsState()
    var showAutoSheet by remember { mutableStateOf(false) }

    LaunchedEffect(availableUpdate?.versionName) {
        val upd = availableUpdate
        if (upd != null && AppUpdateManager.shouldAutoPrompt(context, upd)) {
            AppUpdateManager.markAutoPrompted(context, upd)
            showAutoSheet = true
        }
    }

    val upd = availableUpdate
    if (showAutoSheet && upd != null) {
        val sheetState =
            rememberModalSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
        AdaptiveModalBottomSheet(
            onDismissRequest = { showAutoSheet = false },
            sheetState = sheetState,
        ) {
            AppUpdateSheetContent(
                update = upd,
                downloadProgress = downloadProgress,
                downloadState = downloadState,
                statusError = statusError,
                isApkReady = AppUpdateManager.isApkReady(context, upd),
                onDownloadAndInstall = {
                    AppUpdateManager.downloadAndInstallUpdate(context, upd) { err ->
                        Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                    }
                },
                onCancelDownload = { AppUpdateManager.cancelDownload() },
                onDownloadInBrowser = {
                    showAutoSheet = false
                    AppUpdateManager.openReleasePage(context, upd.apkDownloadUrl ?: upd.releaseUrl)
                },
                onOpenGitHub = {
                    showAutoSheet = false
                    AppUpdateManager.openReleasePage(context, upd.releaseUrl)
                },
            )
        }
    }
}

@Composable
internal fun AppUpdateSheetContent(
    update: AppUpdateInfo,
    downloadProgress: Float?,
    downloadState: AppUpdateDownloadState? = null,
    statusError: String? = null,
    isApkReady: Boolean = false,
    onDownloadAndInstall: () -> Unit,
    onCancelDownload: () -> Unit = {},
    onDownloadInBrowser: () -> Unit = {},
    onOpenGitHub: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Доступно обновление Volna v${update.versionName}",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )
        val sizeMb =
            update.apkSizeBytes
                .takeIf { it > 0L }
                ?.let { String.format(Locale.US, " • %.1f МБ", it / (1024.0 * 1024.0)) }
                .orEmpty()
        Text(
            text = "Установлена v${com.metrolist.android.BuildConfig.VERSION_NAME} → новая v${update.versionName}$sizeMb",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
        )
        if (update.releaseNotes.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = update.releaseNotes.take(700),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }
        if (downloadProgress != null || downloadState != null) {
            val activeFrac = downloadState?.progress ?: downloadProgress?.takeIf { it > 0f }
            val labelText =
                downloadState?.statusText?.takeIf { it.isNotBlank() }
                    ?: if (activeFrac != null) {
                        "Скачивание APK: ${(activeFrac * 100).toInt()}%"
                    } else {
                        "Подключение к GitHub…"
                    }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (activeFrac != null) {
                    LinearProgressIndicator(
                        progress = { activeFrac.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Text(
                    text = labelText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (!statusError.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = statusError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!update.apkDownloadUrl.isNullOrBlank()) {
                Button(
                    enabled = downloadProgress == null && downloadState == null,
                    onClick = onDownloadAndInstall,
                ) {
                    Text(
                        when {
                            downloadProgress != null || downloadState != null -> "Скачиваю…"
                            isApkReady -> "Установить APK"
                            else -> "Скачать и установить"
                        },
                    )
                }
                if (downloadProgress != null || downloadState != null) {
                    OutlinedButton(onClick = onCancelDownload) {
                        Text("Отмена")
                    }
                } else {
                    FilledTonalButton(onClick = onDownloadInBrowser) {
                        Text("В браузере")
                    }
                }
            }
            OutlinedButton(onClick = onOpenGitHub) {
                Text("Релиз на GitHub")
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
    }
}

@Composable
private fun MascotSpeechBubble(
    text: String,
    isLoading: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bubbleColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f)
    val borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.42f)

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier,
    ) {
        Surface(
            onClick = onClick,
            shape = RoundedCornerShape(18.dp),
            color = bubbleColor,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(1.dp, borderColor),
            tonalElevation = 4.dp,
            shadowElevation = 6.dp,
            modifier = Modifier.widthIn(min = 120.dp, max = 300.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                if (isLoading) {
                    CircularProgressIndicator(
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(14.dp),
                    )
                }
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Canvas(modifier = Modifier.size(width = 16.dp, height = 8.dp)) {
            val fillPath =
                Path().apply {
                    moveTo(0f, 0f)
                    lineTo(size.width, 0f)
                    lineTo(size.width / 2f, size.height)
                    close()
                }
            drawPath(path = fillPath, color = bubbleColor)
            val strokePx = 1.dp.toPx()
            drawLine(
                color = borderColor,
                start = Offset(0f, 0f),
                end = Offset(size.width / 2f, size.height),
                strokeWidth = strokePx,
            )
            drawLine(
                color = borderColor,
                start = Offset(size.width, 0f),
                end = Offset(size.width / 2f, size.height),
                strokeWidth = strokePx,
            )
        }
    }
}

@Composable
private fun ActiveExternalContextPill(
    label: String,
    onOpenContext: () -> Unit,
    onResetToWave: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
    ) {
        Row(
            modifier = Modifier.padding(start = 4.dp, end = 6.dp, top = 4.dp, bottom = 4.dp).widthIn(max = 320.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier =
                    Modifier
                        .weight(1f, fill = false)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(onClick = onOpenContext)
                        .padding(horizontal = 10.dp, vertical = 4.dp),
            )
            Surface(
                onClick = onResetToWave,
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.size(26.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    val crossColor = MaterialTheme.colorScheme.onPrimary
                    Canvas(modifier = Modifier.size(10.dp)) {
                        val strokePx = 1.8.dp.toPx()
                        drawLine(
                            color = crossColor,
                            start = Offset(0f, 0f),
                            end = Offset(size.width, size.height),
                            strokeWidth = strokePx,
                            cap = StrokeCap.Round,
                        )
                        drawLine(
                            color = crossColor,
                            start = Offset(size.width, 0f),
                            end = Offset(0f, size.height),
                            strokeWidth = strokePx,
                            cap = StrokeCap.Round,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ReturnToWavePillButton(
    enabled: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = MetrolistIcons.Outlined.AutoAwesome,
                contentDescription = null,
                modifier = Modifier.size(17.dp),
            )
            Text(
                text = "Вернуться к волне",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private object MascotAgslShaderHelper {
    fun apply(
        tv: TextureView,
        width: Int,
        height: Int,
    ) {
        runCatching {
            val shader = RuntimeShader(MASCOT_BLACK_KEY_AGSL)
            shader.setFloatUniform("iResolution", width.toFloat(), height.toFloat())
            tv.setRenderEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"))
        }
    }
}

@Composable
private fun LiveMascotVideoLayer(
    isPlaying: Boolean,
    isStageVisible: Boolean,
    bassEnergyProvider: () -> Float,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentBassProvider by rememberUpdatedState(bassEnergyProvider)

    val sleepRes = CustomMascotAssets.sleepVideoResId
    val wakeRes = CustomMascotAssets.wakeVideoResId
    val awakeRes = CustomMascotAssets.awakeVideoResId
    val fallAsleepRes = CustomMascotAssets.fallAsleepVideoResId

    fun rawUri(resId: Int): Uri = Uri.parse("android.resource://${context.packageName}/$resId")

    val exoPlayer =
        remember(context) {
            ExoPlayer.Builder(context).build().apply {
                volume = 0f
                trackSelectionParameters =
                    trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                        .build()
                playWhenReady = isStageVisible
            }
        }

    var isLifecycleStarted by remember { mutableStateOf(true) }
    var wasPlaying by remember { mutableStateOf<Boolean?>(null) }
    var isInTransition by remember { mutableStateOf(false) }
    var videoWidth by remember { mutableIntStateOf(16) }
    var videoHeight by remember { mutableIntStateOf(9) }
    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }
    var lastShaderSize by remember { mutableStateOf(0 to 0) }
    var lastTransformKey by remember { mutableStateOf("") }

    val shouldRenderVideo = isStageVisible && isLifecycleStarted

    fun applyCenterCropTransform(
        tv: TextureView,
        vw: Int,
        vh: Int,
    ) {
        val viewW = tv.width
        val viewH = tv.height
        if (viewW <= 0 || viewH <= 0 || vw <= 0 || vh <= 0) return
        val key = "$viewW:$viewH:$vw:$vh"
        if (lastTransformKey == key) return
        lastTransformKey = key
        val viewAspect = viewW.toFloat() / viewH.toFloat()
        val videoAspect = vw.toFloat() / vh.toFloat()
        val scaleX: Float
        val scaleY: Float
        if (videoAspect > viewAspect) {
            scaleX = videoAspect / viewAspect
            scaleY = 1f
        } else {
            scaleX = 1f
            scaleY = viewAspect / videoAspect
        }
        val matrix = Matrix()
        matrix.setScale(scaleX, scaleY, viewW / 2f, viewH / 2f)
        tv.setTransform(matrix)
    }

    fun applyKeyShader(tv: TextureView) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val w = tv.width
        val h = tv.height
        if (w <= 0 || h <= 0) return
        val sizePair = w to h
        if (lastShaderSize == sizePair) return
        lastShaderSize = sizePair
        MascotAgslShaderHelper.apply(tv, w, h)
    }

    DisposableEffect(exoPlayer) {
        val listener =
            object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        videoWidth = videoSize.width
                        videoHeight = videoSize.height
                        textureViewRef?.let { applyCenterCropTransform(it, videoSize.width, videoSize.height) }
                    }
                }

                override fun onMediaItemTransition(
                    mediaItem: MediaItem?,
                    reason: Int,
                ) {
                    if (isInTransition && exoPlayer.currentMediaItemIndex > 0) {
                        isInTransition = false
                        exoPlayer.repeatMode = Player.REPEAT_MODE_ONE
                    }
                }
            }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            textureViewRef?.let { exoPlayer.clearVideoTextureView(it) }
            exoPlayer.release()
        }
    }

    DisposableEffect(lifecycleOwner, exoPlayer) {
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> isLifecycleStarted = true
                    Lifecycle.Event.ON_STOP -> isLifecycleStarted = false
                    else -> Unit
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(shouldRenderVideo) {
        if (shouldRenderVideo && exoPlayer.playbackState == Player.STATE_IDLE && exoPlayer.mediaItemCount > 0) {
            exoPlayer.prepare()
        }
        exoPlayer.playWhenReady = shouldRenderVideo
    }

    LaunchedEffect(isPlaying, sleepRes, wakeRes, awakeRes, fallAsleepRes) {
        val previous = wasPlaying
        wasPlaying = isPlaying

        if (isPlaying) {
            val loopTarget = awakeRes.takeIf { it != 0 } ?: wakeRes.takeIf { it != 0 } ?: sleepRes
            if (previous == false && wakeRes != 0 && awakeRes != 0) {
                isInTransition = true
                exoPlayer.setPlaybackSpeed(1f)
                exoPlayer.repeatMode = Player.REPEAT_MODE_OFF
                exoPlayer.setMediaItems(
                    listOf(
                        MediaItem.fromUri(rawUri(wakeRes)),
                        MediaItem.fromUri(rawUri(awakeRes)),
                    ),
                    true,
                )
            } else if (loopTarget != 0) {
                isInTransition = false
                exoPlayer.repeatMode = Player.REPEAT_MODE_ONE
                exoPlayer.setMediaItem(MediaItem.fromUri(rawUri(loopTarget)))
            }
            exoPlayer.prepare()
            exoPlayer.playWhenReady = shouldRenderVideo
        } else {
            val sleepTarget = sleepRes.takeIf { it != 0 } ?: awakeRes
            exoPlayer.setPlaybackSpeed(1f)
            if (previous == true && fallAsleepRes != 0 && sleepRes != 0) {
                isInTransition = true
                exoPlayer.repeatMode = Player.REPEAT_MODE_OFF
                exoPlayer.setMediaItems(
                    listOf(
                        MediaItem.fromUri(rawUri(fallAsleepRes)),
                        MediaItem.fromUri(rawUri(sleepRes)),
                    ),
                    true,
                )
                exoPlayer.prepare()
                exoPlayer.playWhenReady = shouldRenderVideo
            } else if (sleepTarget != 0) {
                isInTransition = false
                exoPlayer.repeatMode = Player.REPEAT_MODE_ONE
                exoPlayer.setMediaItem(MediaItem.fromUri(rawUri(sleepTarget)))
                exoPlayer.prepare()
                exoPlayer.playWhenReady = shouldRenderVideo
            }
        }
    }

    LaunchedEffect(shouldRenderVideo, isPlaying, isInTransition) {
        if (!shouldRenderVideo || !isPlaying || isInTransition) {
            exoPlayer.setPlaybackSpeed(1f)
            return@LaunchedEffect
        }
        var lastAppliedSpeed = 1f
        while (isActive) {
            val energy = currentBassProvider().coerceIn(0f, 1f)
            val targetSpeed = (0.90f + energy * 0.30f).coerceIn(0.88f, 1.22f)
            if (abs(targetSpeed - lastAppliedSpeed) >= 0.04f) {
                exoPlayer.setPlaybackSpeed(targetSpeed)
                lastAppliedSpeed = targetSpeed
            }
            delay(220L)
        }
    }

    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                isOpaque = false
                textureViewRef = this
                exoPlayer.setVideoTextureView(this)
                addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                    applyCenterCropTransform(this, videoWidth, videoHeight)
                    applyKeyShader(this)
                }
            }
        },
        update = { tv ->
            if (textureViewRef !== tv) {
                textureViewRef = tv
                exoPlayer.setVideoTextureView(tv)
            }
            applyCenterCropTransform(tv, videoWidth, videoHeight)
            applyKeyShader(tv)
        },
        onRelease = { tv ->
            if (textureViewRef === tv) {
                exoPlayer.clearVideoTextureView(tv)
                textureViewRef = null
            }
        },
        modifier = modifier.clipToBounds(),
    )
}

@Composable
private fun AnimatedWaveMascotStage(
    isPlaying: Boolean,
    isGenerating: Boolean,
    showMascot: Boolean,
    isStageVisible: Boolean,
    speechBubbleText: String?,
    onSpeechBubbleClick: () -> Unit,
    stageSize: Dp,
    pivotPulseTrigger: Int = 0,
    onClick: () -> Unit,
    onDoubleClick: () -> Unit = {},
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val tertiaryColor = MaterialTheme.colorScheme.tertiary
    val containerColor = MaterialTheme.colorScheme.primaryContainer
    val onContainerColor = MaterialTheme.colorScheme.onPrimaryContainer

    val bassEnergy = remember { mutableFloatStateOf(0f) }
    val beatKick = remember { mutableFloatStateOf(0f) }
    val eqBars = remember { FloatArray(28) }
    val eqTick = remember { mutableLongStateOf(0L) }
    val kickCounter = remember { mutableIntStateOf(0) }
    val pivotSpin = remember { Animatable(0f) }
    val pivotPop = remember { Animatable(1f) }

    LaunchedEffect(pivotPulseTrigger) {
        if (pivotPulseTrigger > 0) {
            launch {
                pivotPop.snapTo(1f)
                pivotPop.animateTo(1.12f, tween(130, easing = FastOutSlowInEasing))
                pivotPop.animateTo(1f, tween(240, easing = FastOutSlowInEasing))
            }
            pivotSpin.snapTo(0f)
            pivotSpin.animateTo(14f, tween(120, easing = FastOutSlowInEasing))
            pivotSpin.animateTo(-10f, tween(140, easing = FastOutSlowInEasing))
            pivotSpin.animateTo(0f, tween(180, easing = FastOutSlowInEasing))
        }
    }

    LaunchedEffect(isPlaying, isStageVisible) {
        if (!isPlaying || !isStageVisible) {
            while (isActive && isStageVisible) {
                bassEnergy.floatValue = (bassEnergy.floatValue * 0.85f).coerceAtLeast(0f)
                beatKick.floatValue = (beatKick.floatValue * 0.80f).coerceAtLeast(0f)
                var maxBar = 0f
                for (i in eqBars.indices) {
                    eqBars[i] = (eqBars[i] * 0.82f).coerceAtLeast(0f)
                    if (eqBars[i] > maxBar) maxBar = eqBars[i]
                }
                eqTick.longValue += 1L
                if (bassEnergy.floatValue < 0.01f && beatKick.floatValue < 0.01f && maxBar < 0.01f) break
                delay(33L)
            }
            return@LaunchedEffect
        }
        com.metrolist.shared.equalizer.AudioSpectrumMeter.addConsumer()
        var avgBass = 0.14f
        var lastKickAt = 0L
        try {
            while (isActive) {
                val levels = com.metrolist.shared.equalizer.AudioSpectrumMeter.levels()
                val rawBass =
                    (
                        (levels.getOrElse(0) { 0f } * 0.45f) +
                            (levels.getOrElse(1) { 0f } * 0.35f) +
                            (levels.getOrElse(2) { 0f } * 0.20f)
                    ).coerceIn(0f, 1f)
                bassEnergy.floatValue =
                    if (rawBass > bassEnergy.floatValue) rawBass else (bassEnergy.floatValue * 0.76f + rawBass * 0.24f)

                val delta = (rawBass - avgBass).coerceAtLeast(0f)
                avgBass = avgBass * 0.88f + rawBass * 0.12f
                val kickNow = (delta * 3.4f).coerceIn(0f, 1f)
                val nowMs = System.currentTimeMillis()
                if (kickNow > 0.35f && nowMs - lastKickAt > 260L) {
                    kickCounter.intValue += 1
                    lastKickAt = nowMs
                }
                beatKick.floatValue = if (kickNow > beatKick.floatValue) kickNow else (beatKick.floatValue * 0.74f)

                val srcSize = levels.size.coerceAtLeast(1)
                for (i in eqBars.indices) {
                    val sampleIdx = (i * srcSize / eqBars.size).coerceIn(0, srcSize - 1)
                    val target = levels.getOrElse(sampleIdx) { rawBass }.coerceIn(0f, 1f)
                    eqBars[i] = if (target > eqBars[i]) target else (eqBars[i] * 0.72f + target * 0.28f)
                }
                eqTick.longValue += 1L
                delay(33L)
            }
        } finally {
            com.metrolist.shared.equalizer.AudioSpectrumMeter.removeConsumer()
        }
    }

    val infiniteTransition = rememberInfiniteTransition(label = "mascotMotion")
    val breathPhase =
        infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = 3000, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
            label = "breathPhase",
        )
    val headSwayPhase =
        infiniteTransition.animateFloat(
            initialValue = -1f,
            targetValue = 1f,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = 880, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse,
                ),
            label = "headSwayPhase",
        )
    val zzzPhase =
        infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec =
                infiniteRepeatable(
                    animation = tween(durationMillis = 2600, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart,
                ),
            label = "zzzPhase",
        )

    val useVideoMascot = showMascot && CustomMascotAssets.hasVideoMascot
    val hasDedicatedSprites = CustomMascotAssets.hasDedicatedSprites
    val mascotResId =
        if (!showMascot || useVideoMascot) {
            0
        } else if (!isPlaying) {
            CustomMascotAssets.sleepResId.takeIf { it != 0 } ?: CustomMascotAssets.drawableResId
        } else {
            val vibe = CustomMascotAssets.vibeResId
            if (vibe != 0 && beatKick.floatValue > 0.45f) {
                vibe
            } else {
                CustomMascotAssets.awakeResId.takeIf { it != 0 } ?: CustomMascotAssets.drawableResId
            }
        }

    val hasAnyMascot = useVideoMascot || mascotResId != 0
    val tapInteraction = remember { MutableInteractionSource() }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            contentAlignment = Alignment.BottomCenter,
            modifier = Modifier.height(64.dp),
        ) {
            androidx.compose.animation.AnimatedVisibility(
                visible = !speechBubbleText.isNullOrBlank(),
                enter = fadeIn(tween(260)) + scaleIn(initialScale = 0.9f, animationSpec = tween(260)),
                exit = fadeOut(tween(180)) + scaleOut(targetScale = 0.94f, animationSpec = tween(180)),
            ) {
                MascotSpeechBubble(
                    text = speechBubbleText.orEmpty(),
                    isLoading = isGenerating,
                    onClick = onSpeechBubbleClick,
                )
            }
        }

        Box(
            contentAlignment = Alignment.Center,
            modifier =
                Modifier
                    .size(width = stageSize * 1.08f, height = stageSize * 0.96f)
                    .combinedClickable(
                        interactionSource = tapInteraction,
                        indication = null,
                        onClick = onClick,
                        onDoubleClick = onDoubleClick,
                    )
                    .graphicsLayer {
                        val pop = pivotPop.value
                        scaleX = pop
                        scaleY = pop
                        rotationZ = pivotSpin.value
                    },
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val _tick = eqTick.longValue
                val center = Offset(size.width / 2f, size.height / 2f)
                val maxR = size.minDimension / 2f
                val pulse = bassEnergy.floatValue.coerceIn(0f, 1f)
                val kick = beatKick.floatValue.coerceIn(0f, 1f)
                val breath = breathPhase.value
                val energy = if (isPlaying) pulse else breath * 0.25f

                val outerR = maxR * (0.86f + energy * 0.14f + kick * 0.05f)
                drawCircle(
                    brush =
                        Brush.radialGradient(
                            colors =
                                listOf(
                                    primaryColor.copy(alpha = (0.30f + energy * 0.28f + kick * 0.12f).coerceIn(0f, 0.70f)),
                                    tertiaryColor.copy(alpha = (0.14f + energy * 0.14f).coerceIn(0f, 0.38f)),
                                    Color.Transparent,
                                ),
                            center = center,
                            radius = outerR,
                        ),
                    radius = outerR,
                    center = center,
                )

                val barCount = eqBars.size
                val innerRingR = maxR * (0.62f + kick * 0.03f)
                val maxBarLen = maxR * 0.24f
                val barStroke = 3.dp.toPx()
                for (i in 0 until barCount) {
                    val angle = (i.toFloat() / barCount) * (2.0 * PI) - PI / 2.0
                    val barAmp =
                        if (isPlaying) {
                            (eqBars[i] * 0.85f + pulse * 0.22f).coerceIn(0.06f, 1f)
                        } else {
                            0.08f + 0.06f * sin(breath * PI + i * 0.5).toFloat().coerceAtLeast(0f)
                        }
                    val startR = innerRingR
                    val endR = innerRingR + maxBarLen * barAmp
                    val cosA = cos(angle).toFloat()
                    val sinA = sin(angle).toFloat()
                    val barColor =
                        if (i % 2 == 0) {
                            primaryColor.copy(alpha = (0.28f + barAmp * 0.55f).coerceIn(0.2f, 0.85f))
                        } else {
                            tertiaryColor.copy(alpha = (0.22f + barAmp * 0.48f).coerceIn(0.18f, 0.75f))
                        }
                    drawLine(
                        color = barColor,
                        start = Offset(center.x + cosA * startR, center.y + sinA * startR),
                        end = Offset(center.x + cosA * endR, center.y + sinA * endR),
                        strokeWidth = barStroke,
                        cap = StrokeCap.Round,
                    )
                }

                val starAngles = floatArrayOf(0.4f, 1.35f, 2.25f, 3.55f, 4.45f, 5.45f)
                val starRadii = floatArrayOf(0.84f, 0.90f, 0.82f, 0.88f, 0.83f, 0.91f)
                for (idx in starAngles.indices) {
                    val a = starAngles[idx] + breath * 0.08f
                    val r = maxR * starRadii[idx]
                    val sx = center.x + cos(a) * r
                    val sy = center.y + sin(a) * r
                    val twinkle = (0.25f + 0.55f * ((sin(breath * PI * 2.0 + idx).toFloat() + 1f) * 0.5f))
                    drawCircle(
                        color = if (idx % 2 == 0) primaryColor.copy(alpha = twinkle) else tertiaryColor.copy(alpha = twinkle),
                        radius = (1.6.dp + (idx % 2).dp).toPx() * (1f + kick * 0.4f),
                        center = Offset(sx, sy),
                    )
                }
            }

            if (useVideoMascot) {
                val supportsBlackKeyShader = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                val surfaceBlendColor = MaterialTheme.colorScheme.surface
                Box(
                    contentAlignment = Alignment.BottomCenter,
                    modifier =
                        Modifier
                            .then(
                                if (supportsBlackKeyShader) {
                                    Modifier.size(width = stageSize * 0.98f, height = stageSize * 0.84f)
                                } else {
                                    Modifier
                                        .size(stageSize * 0.78f)
                                        .clip(CircleShape)
                                },
                            ).graphicsLayer {
                                val pulse = bassEnergy.floatValue.coerceIn(0f, 1f)
                                val kick = beatKick.floatValue.coerceIn(0f, 1f)
                                if (isPlaying && isStageVisible) {
                                    translationY = (kick * 7.dp.toPx()) + (pulse * 1.5.dp.toPx())
                                    scaleX = 1f + kick * 0.025f
                                    scaleY = 1f - kick * 0.022f
                                } else {
                                    translationY = 0f
                                    scaleX = 1f
                                    scaleY = 1f
                                }
                            },
                ) {
                    LiveMascotVideoLayer(
                        isPlaying = isPlaying,
                        isStageVisible = isStageVisible,
                        bassEnergyProvider = { bassEnergy.floatValue },
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (!supportsBlackKeyShader) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val radius = size.minDimension / 2f
                            drawRect(
                                brush =
                                    Brush.radialGradient(
                                        0.0f to Color.Transparent,
                                        0.64f to Color.Transparent,
                                        0.86f to surfaceBlendColor.copy(alpha = 0.65f),
                                        1.0f to surfaceBlendColor,
                                        center = Offset(size.width / 2f, size.height / 2f),
                                        radius = radius,
                                    ),
                            )
                        }
                    }
                }
            } else if (mascotResId != 0) {
                val mascotSize = stageSize * 0.78f
                val spriteModifier =
                    if (hasDedicatedSprites) {
                        Modifier.fillMaxSize()
                    } else {
                        Modifier
                            .fillMaxSize()
                            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                            .drawWithContent {
                                drawContent()
                                drawRect(
                                    brush =
                                        Brush.radialGradient(
                                            0.0f to Color.Black,
                                            0.58f to Color.Black,
                                            0.84f to Color.Black.copy(alpha = 0.5f),
                                            1.0f to Color.Transparent,
                                            center = Offset(size.width / 2f, size.height / 2f),
                                            radius = size.minDimension / 2f,
                                        ),
                                    blendMode = BlendMode.DstIn,
                                )
                            }
                    }

                Box(
                    contentAlignment = Alignment.Center,
                    modifier =
                        Modifier
                            .size(mascotSize)
                            .graphicsLayer {
                                val pulse = bassEnergy.floatValue.coerceIn(0f, 1f)
                                val kick = beatKick.floatValue.coerceIn(0f, 1f)
                                val sway = headSwayPhase.value
                                val breath = breathPhase.value

                                if (isPlaying) {
                                    val beatDir = if (kickCounter.intValue % 2 == 0) 1f else -1f
                                    rotationZ = sway * (2.6f + pulse * 3.8f) + beatDir * kick * 2.2f
                                    translationY = (kick * 9.dp.toPx()) + (pulse * 2.dp.toPx())
                                    scaleX = 1f + kick * 0.045f + pulse * 0.02f
                                    scaleY = 1f - kick * 0.035f + pulse * 0.025f
                                    alpha = 1f
                                } else {
                                    rotationZ = -2.2f + breath * 1.4f
                                    translationY = 4.dp.toPx() - breath * 3.dp.toPx()
                                    scaleX = 1f + breath * 0.015f
                                    scaleY = 1f + breath * 0.028f
                                    alpha = 0.84f
                                }
                            },
                ) {
                    Image(
                        painter = painterResource(id = mascotResId),
                        contentDescription = if (isPlaying) "Пауза" else "Разбудить и включить волну",
                        contentScale = if (hasDedicatedSprites) ContentScale.Fit else ContentScale.Crop,
                        modifier = spriteModifier,
                    )
                }
            } else {
                Surface(
                    shape = CircleShape,
                    color = containerColor.copy(alpha = 0.92f),
                    contentColor = onContainerColor,
                    tonalElevation = 6.dp,
                    shadowElevation = 10.dp,
                    border = BorderStroke(1.5.dp, primaryColor.copy(alpha = 0.45f)),
                    modifier =
                        Modifier
                            .size(116.dp)
                            .graphicsLayer {
                                val pulse = bassEnergy.floatValue.coerceIn(0f, 1f)
                                val kick = beatKick.floatValue.coerceIn(0f, 1f)
                                val s = if (isPlaying) 1f + pulse * 0.06f + kick * 0.045f else 1f + breathPhase.value * 0.02f
                                scaleX = s
                                scaleY = s
                            },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (isPlaying) MetrolistIcons.Filled.Pause else MetrolistIcons.Filled.PlayArrow,
                            contentDescription = if (isPlaying) "Пауза" else "Запустить волну",
                            modifier = Modifier.size(46.dp),
                        )
                    }
                }
            }

            if (hasAnyMascot && !isPlaying) {
                val zLetters = listOf("z" to 0.0f, "Z" to 0.33f, "z" to 0.66f)
                zLetters.forEachIndexed { idx, (letter, offsetPhase) ->
                    Text(
                        text = letter,
                        fontSize = (14 + idx * 3).sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryColor,
                        modifier =
                            Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 34.dp, end = 34.dp)
                                .graphicsLayer {
                                    val p = (zzzPhase.value + offsetPhase) % 1f
                                    translationY = -p * 42.dp.toPx()
                                    translationX = sin(p * PI * 2.0).toFloat() * 7.dp.toPx() + idx * 4.dp.toPx()
                                    alpha =
                                        when {
                                            p < 0.2f -> p / 0.2f
                                            p > 0.75f -> (1f - p) / 0.25f
                                            else -> 1f
                                        }.coerceIn(0f, 0.9f)
                                    val s = 0.8f + p * 0.35f
                                    scaleX = s
                                    scaleY = s
                                },
                    )
                }
            }
        }

        val wakeHintAlpha by animateFloatAsState(
            targetValue = if (!isPlaying && !isGenerating && hasAnyMascot) 1f else 0f,
            animationSpec = tween(durationMillis = 200),
            label = "wakeHintAlpha",
        )
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.height(22.dp),
        ) {
            Text(
                text = "Нажми, чтобы разбудить",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                modifier = Modifier.graphicsLayer { alpha = wakeHintAlpha },
            )
        }
    }
}

@Composable
private fun WaveFilterPillButton(
    label: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.78f),
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = MetrolistIcons.Outlined.Tune,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DislikeBanIcon(
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(19.dp)) {
        val strokePx = 1.8.dp.toPx()
        val r = size.minDimension / 2f - strokePx
        drawCircle(
            color = tint,
            radius = r,
            style = Stroke(width = strokePx),
        )
        val inset = r * 0.68f
        val cx = size.width / 2f
        val cy = size.height / 2f
        drawLine(
            color = tint,
            start = Offset(cx - inset, cy - inset),
            end = Offset(cx + inset, cy + inset),
            strokeWidth = strokePx,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
private fun WaveBottomStatusAndPlayer(
    currentSong: SongItem?,
    isLiked: Boolean,
    onToggleLike: (SongItem) -> Unit,
    onDislikeClick: (SongItem) -> Unit,
    onBanArtistClick: (SongItem) -> Unit,
    onPreviousClick: () -> Unit,
    onNextClick: () -> Unit,
    onOpenFullPlayer: () -> Unit,
) {
    AnimatedVisibility(
        visible = currentSong != null,
        enter = fadeIn(),
        exit = fadeOut(),
    ) {
        val song = currentSong ?: return@AnimatedVisibility
        val artistLine = song.artists.joinToString(", ") { it.name }.trim()
        val hdCover = ResolverDiagnostics.hdCoverFor(song.id) ?: song.thumbnail ?: CustomMascotAssets.fallbackCoverUri

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(modifier = Modifier.height(14.dp))
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth().widthIn(max = 460.dp).height(64.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxSize().padding(start = 10.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AsyncImage(
                        url = hdCover,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier =
                            Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .clickable(onClick = onOpenFullPlayer),
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(
                        modifier = Modifier.weight(1f).clickable(onClick = onOpenFullPlayer),
                    ) {
                        Text(
                            text = song.title,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (artistLine.isNotBlank()) {
                            Text(
                                text = artistLine,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier =
                            Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .combinedClickable(
                                    onClick = { onDislikeClick(song) },
                                    onLongClick = { onBanArtistClick(song) },
                                ),
                    ) {
                        DislikeBanIcon(tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { onToggleLike(song) }, modifier = Modifier.size(38.dp)) {
                        Icon(
                            imageVector = if (isLiked) MetrolistIcons.Filled.Favorite else MetrolistIcons.Outlined.FavoriteBorder,
                            contentDescription = "Лайк",
                            tint = if (isLiked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onPreviousClick, modifier = Modifier.size(38.dp)) {
                        Icon(
                            imageVector = MetrolistIcons.Filled.SkipNext,
                            contentDescription = "Предыдущий",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.graphicsLayer { scaleX = -1f },
                        )
                    }
                    IconButton(onClick = onNextClick, modifier = Modifier.size(38.dp)) {
                        Icon(
                            imageVector = MetrolistIcons.Filled.SkipNext,
                            contentDescription = "Следующий",
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NativeSourceBadge(
    label: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun WaveFilterSheetContent(
    config: CustomAppConfig,
    yandexPlusStatus: YandexPlusStatus = YandexPlusStatus.UNKNOWN,
    isGenerating: Boolean,
    warmupProgress: WaveWarmupProgress,
    onUpdate: ((CustomAppConfig) -> CustomAppConfig) -> Unit,
    onApplyOrRefresh: () -> Unit,
    onPivotWave: () -> Unit,
    onStartWarmup: () -> Unit,
    onCancelWarmup: () -> Unit,
) {
    fun waveStateSnapshot(c: CustomAppConfig): List<Any> =
        when (c.effectiveWaveSource) {
            WaveSource.GEMINI ->
                listOf(c.effectiveWaveSource, c.waveCharacter, c.waveEra, c.waveLanguage, c.waveMood)
            WaveSource.YANDEX ->
                listOf(c.effectiveWaveSource, c.waveCharacter, WaveEra.ANY, c.waveLanguage, c.waveMood.toYandexMood())
            WaveSource.VK, WaveSource.YOUTUBE ->
                listOf(c.effectiveWaveSource, WaveCharacter.DEFAULT, WaveEra.ANY, WaveLanguage.ANY, WaveMood.ANY)
        }

    val activeSource = config.effectiveWaveSource
    val visibleSources =
        remember(config.geminiApiKey) {
            WaveSource.entries.filter { it != WaveSource.GEMINI || config.geminiApiKey.isNotBlank() }
        }
    val initialSnapshot = remember { waveStateSnapshot(config) }
    val hasChanges = waveStateSnapshot(config) != initialSnapshot
    val hasActiveFilters =
        when (activeSource) {
            WaveSource.GEMINI ->
                config.waveCharacter != WaveCharacter.DEFAULT ||
                    config.waveEra != WaveEra.ANY ||
                    config.waveLanguage != WaveLanguage.ANY ||
                    config.waveMood != WaveMood.ANY
            WaveSource.YANDEX ->
                config.waveCharacter != WaveCharacter.DEFAULT ||
                    config.waveLanguage != WaveLanguage.ANY ||
                    config.waveMood.toYandexMood() != WaveMood.ANY
            WaveSource.VK, WaveSource.YOUTUBE -> false
        }

    val sourceHint =
        when (activeSource) {
            WaveSource.GEMINI -> null
            WaveSource.YANDEX ->
                when {
                    config.yandexToken.isBlank() ->
                        "Без аккаунта Яндекса — волна строится по каталогу и графу Яндекса от твоих лайков, звук идёт через VK/YouTube/SoundCloud"
                    yandexPlusStatus == YandexPlusStatus.NO_PLUS ->
                        "Аккаунт Яндекса без Плюса — рекомендации Яндекса + твои лайки, звук идёт через VK/YouTube"
                    else ->
                        "Нативная волна Яндекса (сессионный ротор + твои локальные лайки) без цензуры F_ckCensor и ИИ-треков"
                }
            WaveSource.VK -> "Рекомендации ВКонтакте по твоим свежим лайкам — без ИИ-треков и лишних подмешиваний"
            WaveSource.YOUTUBE -> "Радио YouTube Music по твоим свежим лайкам — при потере VPN автоматически подхватывает Яндекс/VK"
        }

    val eraHint =
        when (config.waveEra) {
            WaveEra.ANY ->
                if (config.waveLanguage == WaveLanguage.ANY) {
                    "50/50 РУ и зарубежка • ~25% свежих (до 2 лет) • ~25% новых для тебя"
                } else {
                    "~25% свежих релизов (до 2 лет) • ~25% новых для тебя"
                }
            WaveEra.FRESH -> "Релизы не старше 1 года с кросс-проверкой даты выхода"
            WaveEra.MODERN -> "Релизы последних 5 лет с отсевом старых хитов"
            WaveEra.Y2000S -> "Классика 2000–2009 годов с проверкой даты выхода"
            WaveEra.Y90S -> "Золотые 1990–1999 годы с проверкой даты выхода"
            WaveEra.RETRO -> "Ретро до 2000 года с проверкой даты выхода"
        }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = "Настройка волны",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
        )

        FilterGroupTitle("Источник волны")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            visibleSources.forEach { source ->
                FilterChip(
                    selected = activeSource == source,
                    onClick = {
                        onUpdate { prev ->
                            val sourceChanged = prev.effectiveWaveSource != source
                            prev.copy(
                                waveSource = source,
                                waveMood = if (source == WaveSource.YANDEX) prev.waveMood.toYandexMood() else prev.waveMood,
                                lastWaveTracks = if (sourceChanged) emptyList() else prev.lastWaveTracks,
                            )
                        }
                    },
                    label = { Text(source.label, maxLines = 1) },
                )
            }
        }
        if (!sourceHint.isNullOrBlank()) {
            Text(
                text = sourceHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (activeSource == WaveSource.GEMINI || activeSource == WaveSource.YANDEX) {
            FilterGroupTitle("Характер")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                WaveCharacter.entries.forEach { item ->
                    FilterChip(
                        selected = config.waveCharacter == item,
                        onClick = { onUpdate { it.copy(waveCharacter = item) } },
                        label = { Text(item.label, maxLines = 1) },
                    )
                }
            }
        }

        if (activeSource == WaveSource.GEMINI) {
            FilterGroupTitle("Эпоха")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                WaveEra.entries.forEach { item ->
                    FilterChip(
                        selected = config.waveEra == item,
                        onClick = { onUpdate { it.copy(waveEra = item) } },
                        label = { Text(item.label, maxLines = 1) },
                    )
                }
            }
            if (!eraHint.isNullOrBlank()) {
                Text(
                    text = eraHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (activeSource == WaveSource.GEMINI || activeSource == WaveSource.YANDEX) {
            FilterGroupTitle("Язык")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                WaveLanguage.entries.forEach { item ->
                    FilterChip(
                        selected = config.waveLanguage == item,
                        onClick = { onUpdate { it.copy(waveLanguage = item) } },
                        label = { Text(item.label, maxLines = 1) },
                    )
                }
            }

            FilterGroupTitle("Настроение")
            val isYandexWave = activeSource == WaveSource.YANDEX
            val moodItems = if (isYandexWave) WaveMood.YANDEX_MOODS else WaveMood.entries
            val activeMood = if (isYandexWave) config.waveMood.toYandexMood() else config.waveMood
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                moodItems.forEach { item ->
                    FilterChip(
                        selected = activeMood == item,
                        onClick = { onUpdate { it.copy(waveMood = item) } },
                        label = { Text(if (isYandexWave) item.yandexLabel() else item.label, maxLines = 1) },
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = "DJ-автомикс (сведение в бит)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Подгон BPM, бас-свап EQ, пропуск тихого вступления и цепочка по темпу",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            ExpressiveSwitch(
                checked = config.autoMixEnabled,
                onCheckedChange = { enabled -> onUpdate { it.copy(autoMixEnabled = enabled) } },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (hasActiveFilters) {
                OutlinedButton(
                    onClick = {
                        onUpdate {
                            it.copy(
                                waveCharacter = WaveCharacter.DEFAULT,
                                waveEra = WaveEra.ANY,
                                waveLanguage = WaveLanguage.ANY,
                                waveMood = WaveMood.ANY,
                            )
                        }
                    },
                    modifier = Modifier.height(48.dp),
                ) {
                    Text("Сбросить")
                }
            }
            Button(
                enabled = !isGenerating,
                onClick = onApplyOrRefresh,
                modifier = Modifier.weight(1f).height(48.dp),
            ) {
                Text(
                    text = if (hasChanges) "Применить" else "Обновить волну",
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        if (!config.waveAutoPivotEnabled) {
            if (!config.mascotEnabled) {
                OutlinedButton(
                    enabled = !isGenerating,
                    onClick = onPivotWave,
                    modifier = Modifier.fillMaxWidth().height(42.dp),
                ) {
                    Icon(MetrolistIcons.Rounded.Shuffle, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Развернуть волну")
                }
            } else {
                Text(
                    text = "Авторазворот выключен • двойной тап по маскоту разворачивает волну",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        HorizontalDivider()

        if (warmupProgress.isRunning) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Прогрев в дорогу: ${warmupProgress.done}/${warmupProgress.total}",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    TextButton(onClick = onCancelWarmup) {
                        Text("Отмена")
                    }
                }
                val fraction =
                    if (warmupProgress.total > 0) {
                        (warmupProgress.done.toFloat() / warmupProgress.total.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (warmupProgress.currentTitle.isNotBlank()) {
                    Text(
                        text = warmupProgress.currentTitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else {
            OutlinedButton(
                enabled = !isGenerating,
                onClick = onStartWarmup,
                modifier = Modifier.fillMaxWidth().height(46.dp),
            ) {
                Icon(MetrolistIcons.Outlined.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Прогреть волну в дорогу (28 треков)")
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun FilterGroupTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun customSwitchItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    description: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
): Material3SettingsItem =
    Material3SettingsItem(
        icon = icon,
        title = { Text(title) },
        description = description?.let { text -> { Text(text) } },
        trailingContent = {
            ExpressiveSwitch(
                checked = checked,
                onCheckedChange = null,
                modifier = Modifier.clearAndSetSemantics { },
            )
        },
        checked = checked,
        onClick = { onCheckedChange(!checked) },
    )

private data class VolnaThemePreset(
    val id: String,
    val title: String,
    val subtitle: String,
    val themeMode: ThemeMode,
    val paletteStyle: ThemePaletteStyle,
    val seedColor: Color,
    val previewSurface: Color,
    val previewAccent: Color,
)

private fun volnaThemePresets(): List<VolnaThemePreset> =
    listOf(
        VolnaThemePreset(
            id = "amoled_mono",
            title = "Чёрный AMOLED",
            subtitle = "Монохром #000",
            themeMode = ThemeMode.PURE_BLACK,
            paletteStyle = ThemePaletteStyle.MONOCHROME,
            seedColor = Color(0xFFE2E8F0),
            previewSurface = Color(0xFF000000),
            previewAccent = Color(0xFFF1F5F9),
        ),
        VolnaThemePreset(
            id = "amoled_volna",
            title = "AMOLED Неон",
            subtitle = "Чёрный + циан",
            themeMode = ThemeMode.PURE_BLACK,
            paletteStyle = ThemePaletteStyle.VIBRANT,
            seedColor = Color(0xFF38BDF8),
            previewSurface = Color(0xFF000000),
            previewAccent = Color(0xFF38BDF8),
        ),
        VolnaThemePreset(
            id = "amoled_purple",
            title = "AMOLED Фиолет",
            subtitle = "Чёрный + неон",
            themeMode = ThemeMode.PURE_BLACK,
            paletteStyle = ThemePaletteStyle.VIBRANT,
            seedColor = Color(0xFFA855F7),
            previewSurface = Color(0xFF000000),
            previewAccent = Color(0xFFC084FC),
        ),
        VolnaThemePreset(
            id = "volna_neon",
            title = "Волна (неон)",
            subtitle = "Тёмная синяя",
            themeMode = ThemeMode.DARK,
            paletteStyle = ThemePaletteStyle.VIBRANT,
            seedColor = Color(0xFF38BDF8),
            previewSurface = Color(0xFF10182B),
            previewAccent = Color(0xFF2EE6D6),
        ),
        VolnaThemePreset(
            id = "purple_night",
            title = "Фиолет",
            subtitle = "Тёмная мягкая",
            themeMode = ThemeMode.DARK,
            paletteStyle = ThemePaletteStyle.TONAL_SPOT,
            seedColor = Color(0xFF8B5CF6),
            previewSurface = Color(0xFF19142B),
            previewAccent = Color(0xFFB388FF),
        ),
        VolnaThemePreset(
            id = "crimson",
            title = "Алый",
            subtitle = "Контрастная",
            themeMode = ThemeMode.DARK,
            paletteStyle = ThemePaletteStyle.VIBRANT,
            seedColor = Color(0xFFEF4444),
            previewSurface = Color(0xFF211216),
            previewAccent = Color(0xFFF87171),
        ),
        VolnaThemePreset(
            id = "emerald",
            title = "Изумруд",
            subtitle = "Спокойная",
            themeMode = ThemeMode.DARK,
            paletteStyle = ThemePaletteStyle.TONAL_SPOT,
            seedColor = Color(0xFF10B981),
            previewSurface = Color(0xFF0E1F1A),
            previewAccent = Color(0xFF34D399),
        ),
        VolnaThemePreset(
            id = "amber",
            title = "Янтарь",
            subtitle = "Тёплая тёмная",
            themeMode = ThemeMode.DARK,
            paletteStyle = ThemePaletteStyle.TONAL_SPOT,
            seedColor = Color(0xFFF59E0B),
            previewSurface = Color(0xFF21190E),
            previewAccent = Color(0xFFFBBF24),
        ),
    )

@Composable
private fun FallbackCoverPreviewImage(
    style: FallbackCoverStyle,
    customBitmap: ImageBitmap?,
    modifier: Modifier = Modifier,
) {
    if (style == FallbackCoverStyle.CUSTOM && customBitmap != null) {
        Image(
            bitmap = customBitmap,
            contentDescription = style.label,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    } else {
        Image(
            painter = painterResource(CustomMascotAssets.drawableResFor(style)),
            contentDescription = style.label,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    }
}

@Composable
private fun ValuePillBadge(text: String) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
    }
}

enum class CustomSettingsSection {
    ALL,
    SERVICES_AND_API,
    BACKUP_AND_SYNC,
    SERVICES_AND_BACKUP,
    WAVE_AND_AUDIO,
    TASTE_AND_FILTERS,
}

/**
 * Отдельная страница настроек «Версия и обновления» (в самом низу главного экрана Настроек).
 */
@Composable
fun VolnaUpdatesAndAboutSettingsContent(
    bottomPadding: Dp = 0.dp,
) {
    val context = LocalContext.current
    val availableUpdate by AppUpdateManager.availableUpdate.collectAsState()
    val isCheckingUpdates by AppUpdateManager.isChecking.collectAsState()
    val downloadProgress by AppUpdateManager.downloadProgress.collectAsState()
    val downloadState by AppUpdateManager.downloadState.collectAsState()
    val statusError by AppUpdateManager.statusError.collectAsState()
    var showUpdateSheet by remember { mutableStateOf(false) }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(top = 8.dp, bottom = 24.dp + bottomPadding),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Карточка бренда Volna и текущей версии
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Image(
                    painter = painterResource(com.metrolist.android.R.drawable.volna_track_cover),
                    contentDescription = "Volna",
                    contentScale = ContentScale.Crop,
                    modifier =
                        Modifier
                            .size(64.dp)
                            .clip(RoundedCornerShape(18.dp)),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Volna",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                        )
                        ValuePillBadge("v${com.metrolist.android.BuildConfig.VERSION_NAME}")
                    }
                    Text(
                        text = "Автономный музыкальный плеер • Android 7.0 – 17",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Обновления
        Material3SettingsGroup(
            title = "Обновления",
            items =
                buildList {
                    val upd = availableUpdate
                    add(
                        Material3SettingsItem(
                            icon = if (upd != null) MetrolistIcons.Outlined.Download else MetrolistIcons.Outlined.Info,
                            title = {
                                Text(
                                    if (upd != null) {
                                        "Доступна Volna v${upd.versionName}"
                                    } else {
                                        "Проверить обновления"
                                    },
                                )
                            },
                            description = {
                                Text(
                                    when {
                                        downloadState != null -> downloadState?.statusText.orEmpty().ifBlank { "Загрузка обновления…" }
                                        upd != null -> "Нажми, чтобы скачать и установить поверх текущей версии"
                                        isCheckingUpdates -> "Проверяю новые релизы на GitHub…"
                                        !statusError.isNullOrBlank() -> statusError.orEmpty()
                                        else -> "Установлена актуальная версия • автопроверка включена"
                                    },
                                )
                            },
                            trailingContent = {
                                ValuePillBadge(
                                    when {
                                        downloadProgress != null -> "Загрузка…"
                                        upd != null -> "Установить"
                                        isCheckingUpdates -> "Поиск…"
                                        else -> "Проверить"
                                    },
                                )
                            },
                            enabled = !isCheckingUpdates,
                            onClick = {
                                if (upd != null) {
                                    showUpdateSheet = true
                                } else {
                                    AppUpdateManager.checkForUpdates(force = true) { found, err ->
                                        when {
                                            found != null -> {
                                                Toast.makeText(context, "Найдено обновление v${found.versionName}", Toast.LENGTH_SHORT).show()
                                                showUpdateSheet = true
                                            }
                                            !err.isNullOrBlank() -> {
                                                Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                                            }
                                            else -> {
                                                Toast.makeText(
                                                    context,
                                                    "Установлена актуальная версия v${com.metrolist.android.BuildConfig.VERSION_NAME}",
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            }
                                        }
                                    }
                                }
                            },
                        ),
                    )
                    add(
                        Material3SettingsItem(
                            icon = MetrolistIcons.Outlined.Language,
                            title = { Text("Список релизов на GitHub") },
                            description = { Text("История изменений и прямая загрузка APK") },
                            trailingContent = { ValuePillBadge("Открыть") },
                            onClick = {
                                AppUpdateManager.openReleasePage(context, AppUpdateManager.REPO_RELEASES_PAGE_URL)
                            },
                        ),
                    )
                },
        )

        // О проекте и благодарности
        Material3SettingsGroup(
            title = "О приложении",
            items =
                listOf(
                    Material3SettingsItem(
                        icon = MetrolistIcons.Outlined.AutoAwesome,
                        title = { Text("Открытый код и базы") },
                        description = { Text("Основано на Metrolist (GPL-3.0) • антицензура F_ckCensor • ИИ-блоклист spotify-ai-blocker") },
                        onClick = {
                            AppUpdateManager.openReleasePage(context, "https://github.com/Stocky-Vibecoding/Volna")
                        },
                    ),
                ),
        )
    }

    val upd = availableUpdate
    if (showUpdateSheet && upd != null) {
        val sheetState =
            rememberModalSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
        AdaptiveModalBottomSheet(
            onDismissRequest = { showUpdateSheet = false },
            sheetState = sheetState,
        ) {
            AppUpdateSheetContent(
                update = upd,
                downloadProgress = downloadProgress,
                downloadState = downloadState,
                statusError = statusError,
                isApkReady = AppUpdateManager.isApkReady(context, upd),
                onDownloadAndInstall = {
                    AppUpdateManager.downloadAndInstallUpdate(context, upd) { err ->
                        Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                    }
                },
                onCancelDownload = { AppUpdateManager.cancelDownload() },
                onDownloadInBrowser = {
                    showUpdateSheet = false
                    AppUpdateManager.openReleasePage(context, upd.apkDownloadUrl ?: upd.releaseUrl)
                },
                onOpenGitHub = {
                    showUpdateSheet = false
                    AppUpdateManager.openReleasePage(context, upd.releaseUrl)
                },
            )
        }
    }
}

@Composable
fun CustomEngineSettingsContent(
    configStore: CustomConfigStore,
    yandexProvider: YandexMusicProvider,
    vkProvider: VkMusicProvider,
    geminiClient: GeminiClient,
    @Suppress("UNUSED_PARAMETER") onOpenClassicHome: () -> Unit = {},
    @Suppress("UNUSED_PARAMETER") onRefreshWave: (() -> Unit)? = null,
    isYouTubeLoggedIn: Boolean = false,
    onOpenYouTubeLogin: (() -> Unit)? = null,
    bottomPadding: Dp = 0.dp,
    showTitleHeader: Boolean = true,
    section: CustomSettingsSection = CustomSettingsSection.ALL,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val cfg by configStore.config.collectAsState()
    val activeModel by geminiClient.activeModel.collectAsState()
    val geminiUsage by GeminiUsageTracker.usage.collectAsState()
    val resolverLogs by ResolverDiagnostics.logs.collectAsState()
    val smartLoudnessEnabled by SmartLoudnessController.enabled.collectAsState()
    val likedIds by SongLikeState.likedSongIdsForDisplay.collectAsState(initial = SongLikeState.likedSongIds)
    val scrobblesCount by LocalScrobbleHistory.countFlow.collectAsState()
    val tgAuthState by TelegramSyncManager.authState.collectAsState()
    val tgProfile by TelegramSyncManager.profile.collectAsState()
    val availableUpdate by AppUpdateManager.availableUpdate.collectAsState()
    val isCheckingUpdates by AppUpdateManager.isChecking.collectAsState()
    val updateDownloadProgress by AppUpdateManager.downloadProgress.collectAsState()
    val updateDownloadState by AppUpdateManager.downloadState.collectAsState()
    val updateStatusError by AppUpdateManager.statusError.collectAsState()
    val communityStats by CommunityListsManager.stats.collectAsState()
    val catalogProvider = remember(configStore) { CustomCatalogProvider(configStore) }

    var autoBackups by remember { mutableStateOf<List<AutoBackupInfo>>(emptyList()) }

    LaunchedEffect(Unit) {
        autoBackups = withContext(Dispatchers.IO) { CustomAutoBackupManager.listBackups(context) }
    }

    DisposableEffect(context) {
        CustomAuthWebViewHelper.registerContext(context)
        SmartLoudnessController.init(context)
        onDispose { }
    }

    var yandexInput by remember(cfg.yandexToken) { mutableStateOf(cfg.yandexToken) }
    var vkInput by remember(cfg.vkToken) { mutableStateOf(cfg.vkToken) }
    var geminiKeyInput by remember(cfg.geminiApiKey) { mutableStateOf(cfg.geminiApiKey) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var yandexCheckNote by remember { mutableStateOf<String?>(null) }
    var vkCheckNote by remember { mutableStateOf<String?>(null) }
    var geminiCheckNote by remember { mutableStateOf<String?>(null) }
    var isCheckingApis by remember { mutableStateOf(false) }

    LaunchedEffect(statusMessage) {
        val msg = statusMessage?.trim()
        if (!msg.isNullOrBlank()) {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            statusMessage = null
        }
    }

    var showGeminiSheet by remember { mutableStateOf(false) }
    var showGeminiWebWizard by remember { mutableStateOf(false) }
    var waitingGeminiClipboard by remember { mutableStateOf(false) }
    var showManualTokensDialog by remember { mutableStateOf(false) }
    var showImportSheet by remember { mutableStateOf(false) }
    var showLogsSheet by remember { mutableStateOf(false) }
    var showCleanupSheet by remember { mutableStateOf(false) }
    var showTelegramBackupSheet by remember { mutableStateOf(false) }
    var showTelegramTracksSheet by remember { mutableStateOf(false) }
    var showLocalBackupSheet by remember { mutableStateOf(false) }
    var showLikeSyncSheet by remember { mutableStateOf(false) }
    var showSettingsUpdateSheet by remember { mutableStateOf(false) }
    var activeOAuthProvider by remember { mutableStateOf<OAuthProvider?>(null) }

    var importSyncLimit by remember { mutableIntStateOf(100) }
    var importProgressText by remember { mutableStateOf<String?>(null) }
    var importJob by remember { mutableStateOf<Job?>(null) }
    val isImporting = importJob != null

    fun persistInputs() {
        val cleanYandex = CustomAuthWebViewHelper.extractOrCleanToken(yandexInput) ?: yandexInput.trim()
        val cleanVk = CustomAuthWebViewHelper.extractOrCleanToken(vkInput) ?: vkInput.trim()
        val cleanGemini = extractGeminiApiKey(geminiKeyInput) ?: geminiKeyInput.trim()
        yandexInput = cleanYandex
        vkInput = cleanVk
        geminiKeyInput = cleanGemini
        configStore.update {
            it.copy(
                yandexToken = cleanYandex,
                vkToken = cleanVk,
                geminiApiKey = cleanGemini,
            )
        }
    }

    fun applyCapturedGeminiKey(
        rawValue: String,
        sourceLabel: String,
    ) {
        val clean = extractGeminiApiKey(rawValue) ?: rawValue.trim()
        if (clean.isBlank()) return
        waitingGeminiClipboard = false
        geminiKeyInput = clean
        configStore.update { it.copy(geminiApiKey = clean) }
        geminiCheckNote = "Проверяю ключ…"
        statusMessage = "Ключ Gemini подхвачен ($sourceLabel), проверяю…"
        scope.launch {
            geminiClient.testConnection(clean).fold(
                onSuccess = { info ->
                    geminiCheckNote = "OK • $info"
                    statusMessage = "Gemini подключён ($info)"
                },
                onFailure = { err ->
                    val errMsg = err.message ?: "ключ не ответил"
                    geminiCheckNote = "Ошибка: $errMsg"
                    statusMessage = "Ключ сохранён, но тест: $errMsg"
                },
            )
        }
    }

    DisposableEffect(lifecycleOwner, showGeminiSheet, waitingGeminiClipboard) {
        if (!showGeminiSheet && !waitingGeminiClipboard) return@DisposableEffect onDispose { }
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val clipText = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                    val found = extractGeminiApiKey(clipText)
                    if (found != null && found != geminiKeyInput.trim()) {
                        applyCapturedGeminiKey(found, "буфер обмена")
                    }
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun launchLibraryImport(
        startLabel: String,
        action: suspend (Int, (LibraryImportProgress) -> Unit) -> Result<LibraryImportSummary>,
    ) {
        persistInputs()
        importProgressText = startLabel
        importJob?.cancel()
        importJob =
            scope.launch {
                try {
                    action(importSyncLimit) { prog ->
                        importProgressText = prog.message
                    }.onSuccess { res ->
                        importProgressText =
                            "Готово (${res.sourceLabel}): загружено ${res.totalFetched}, в памяти ${res.savedForWave}, добавлено в Библиотеку ${res.addedToLibrary}"
                    }.onFailure { err ->
                        importProgressText = "Ошибка импорта: ${err.message}"
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } finally {
                    importJob = null
                }
            }
    }

    val exportFileLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            persistInputs()
            val likedSnapshot = SongLikeState.likedSongIds
            statusMessage = "Сохраняю бэкап…"
            scope.launch {
                val saved =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val payload = configStore.exportToJson(extraLikedIds = likedSnapshot)
                            context.contentResolver.openOutputStream(uri)?.use { out ->
                                out.write(payload.toByteArray(Charsets.UTF_8))
                            } ?: error("Не удалось открыть файл для записи")
                        }
                    }
                statusMessage =
                    saved.fold(
                        onSuccess = { "Бэкап сохранён в файл (лайков: ${likedSnapshot.size})" },
                        onFailure = { err -> "Ошибка сохранения файла: ${err.message}" },
                    )
            }
        }

    suspend fun restoreBackupPayload(
        raw: String,
        sourceLabel: String,
    ): Boolean {
        val result = configStore.importFromJson(raw)
        val imported =
            result.getOrElse { err ->
                statusMessage = "Ошибка бэкапа ($sourceLabel): ${err.message}"
                return false
            }
        yandexInput = imported.yandexToken
        vkInput = imported.vkToken
        geminiKeyInput = imported.geminiApiKey

        val allBackupEntries = imported.likedTracksBackup.take(5000)
        if (allBackupEntries.isEmpty()) {
            statusMessage = "Бэкап загружен ($sourceLabel)"
        } else {
            statusMessage = "Бэкап загружен ($sourceLabel), восстанавливаю лайки (${allBackupEntries.size})…"
            val restoredSongs =
                withContext(Dispatchers.IO) {
                    val existingById = SongLikeState.likedSongs.associateBy(SongItem::id)
                    val ordered = ArrayList<SongItem>(allBackupEntries.size)
                    val bareIdEntries = mutableListOf<Pair<Int, LikedTrackBackup>>()

                    // 1. Мгновенное локальное восстановление всех треков с названием (без зависимости от сети и VPN)
                    for (entry in allBackupEntries) {
                        val existing = entry.id.takeIf { it.isNotBlank() }?.let { existingById[it] }
                        if (existing != null) {
                            ordered.add(existing)
                            continue
                        }
                        if (entry.title.isNotBlank()) {
                            val stableId =
                                entry.id.takeIf { it.isNotBlank() }
                                    ?: "imp_${CustomConfigStore.buildCanonicalTrackKey(entry.artist, entry.title).hashCode()}"
                            val parsedArtists =
                                CustomConfigStore
                                    .splitArtistNames(entry.artist)
                                    .map { ArtistTiny(id = null, name = it) }
                                    .ifEmpty {
                                        entry.artist.trim().takeIf { it.isNotBlank() }?.let { listOf(ArtistTiny(id = null, name = it)) }
                                            ?: emptyList()
                                    }
                            val thumb =
                                entry.thumbnail?.takeIf { it.isNotBlank() && !CustomMascotAssets.isFallbackCoverUri(it) }
                                    ?: TrackBindingCache.get(stableId, entry.artist, entry.title)?.hdCoverUrl
                                    ?: CustomMascotAssets.fallbackCoverUri
                            ordered.add(
                                SongItem(
                                    id = stableId,
                                    title = entry.title,
                                    thumbnail = thumb,
                                    artists = parsedArtists,
                                    album = null,
                                    duration = entry.durationSec,
                                ),
                            )
                        } else if (entry.id.length == 11 && entry.id.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
                            // Старые бэкапы, где сохранились только голые YouTube ID без title
                            bareIdEntries.add(ordered.size to entry)
                        }
                    }

                    // 2. Если это старый бэкап только с голыми YTM ID — пробуем подтянуть метаданные по ID
                    if (bareIdEntries.isNotEmpty()) {
                        val resolvedBare = mutableListOf<SongItem>()
                        for (batch in bareIdEntries.take(80).chunked(5)) {
                            val chunk =
                                coroutineScope {
                                    batch.map { (_, entry) ->
                                        async(Dispatchers.IO) {
                                            withTimeoutOrNull(3_500L) {
                                                runCatching {
                                                    val info = GlobalYouTubeRepository.instance.getSongPlayerInformation(entry.id)
                                                    if (info != null && !info.title.isNullOrBlank()) {
                                                        SongItem(
                                                            id = entry.id,
                                                            title = info.title.orEmpty(),
                                                            thumbnail = info.thumbnail ?: CustomMascotAssets.fallbackCoverUri,
                                                            artists =
                                                                info.artist?.takeIf { it.isNotBlank() }?.let {
                                                                    listOf(ArtistTiny(id = null, name = it))
                                                                }.orEmpty(),
                                                            album = null,
                                                            duration = info.durationSeconds,
                                                        )
                                                    } else {
                                                        null
                                                    }
                                                }.getOrNull()
                                            }
                                        }
                                    }.awaitAll()
                                }
                            chunk.filterNotNull().forEach { resolvedBare.add(it) }
                        }
                        ordered.addAll(resolvedBare)
                    }
                    ordered.distinctBy(SongItem::id)
                }
            val restoredCount =
                if (restoredSongs.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        SongLikeState.applyImportedLikesInOrder(restoredSongs)
                    }.also {
                        withContext(Dispatchers.IO) {
                            runCatching { Settings.shared.flush() }
                        }
                    }
                } else {
                    0
                }
            statusMessage = "Бэкап загружен ($sourceLabel), восстановлено лайков: $restoredCount (всего в порядке: ${restoredSongs.size})"
        }
        return true
    }

    val importFileLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            scope.launch {
                val readResult =
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val maxImportBytes = 16 * 1024 * 1024
                            val bytes =
                                context.contentResolver.openInputStream(uri)?.use { input ->
                                    val out = java.io.ByteArrayOutputStream()
                                    val buf = ByteArray(16 * 1024)
                                    var total = 0
                                    while (true) {
                                        val n = input.read(buf)
                                        if (n <= 0) break
                                        total += n
                                        require(total <= maxImportBytes) { "Файл бэкапа слишком большой (>16 МБ)" }
                                        out.write(buf, 0, n)
                                    }
                                    out.toByteArray()
                                } ?: error("Не удалось прочитать файл")
                            TelegramSyncManager.decodeBackupBytes(bytes)
                        }
                    }
                val raw =
                    readResult.getOrElse { err ->
                        statusMessage = "Ошибка чтения файла: ${err.message}"
                        return@launch
                    }
                restoreBackupPayload(raw, "файл")
            }
        }

    val vkStatusLabel =
        vkCheckNote ?: when {
            vkInput.isBlank() -> "Не подключён"
            VkWebSession.isCookieSession(vkInput) -> "Подключён"
            else -> "Старый токен — нажми для обновления"
        }
    val yandexStatusLabel =
        yandexCheckNote ?: if (yandexInput.isNotBlank()) "Подключён" else "Не подключён"
    val geminiRequestsToday = geminiUsage.sumOf { it.requestsToday }
    val geminiStatusLabel =
        geminiCheckNote ?: if (geminiKeyInput.isBlank()) {
            "Ключ не указан"
        } else {
            val modelShort =
                (activeModel ?: cfg.geminiModelMode)
                    .removePrefix("gemini-")
                    .removePrefix("gemma-")
            "$modelShort • $geminiRequestsToday запр. сегодня"
        }
    val mutedCount = cfg.artistReputation.values.count { it.isAutoMuted }
    val overridesCount = cfg.trackSourceOverrides.keys.count { !it.startsWith("id::") }
    val savedLikesCount = likedIds.size
    val topArtistsCount = cfg.localArtistStats.size
    val hasCleanupItems =
        cfg.dislikedTracks.isNotEmpty() ||
            cfg.blockedArtists.isNotEmpty() ||
            mutedCount > 0 ||
            cfg.trackSourceOverrides.isNotEmpty() ||
            cfg.blacklistedVkAudioIds.isNotEmpty()
    val latestAutoBackup = autoBackups.firstOrNull()

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(top = 8.dp, bottom = 24.dp + bottomPadding),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        if (showTitleHeader) {
            Text(
                text = "Источники и ИИ-движок",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }

        // 1. Аккаунты и API
        if (section == CustomSettingsSection.ALL ||
            section == CustomSettingsSection.SERVICES_AND_API ||
            section == CustomSettingsSection.SERVICES_AND_BACKUP
        ) {
        Material3SettingsGroup(
            title = "Аккаунты и API",
            items =
                buildList {
                    add(
                        Material3SettingsItem(
                            icon = MetrolistIcons.Outlined.MusicNote,
                            title = { Text("Яндекс.Музыка") },
                            description = { Text(yandexStatusLabel) },
                            trailingContent = { ValuePillBadge(if (yandexInput.isBlank()) "Войти" else "Обновить") },
                            onClick = { activeOAuthProvider = OAuthProvider.YANDEX },
                        ),
                    )
                    add(
                        Material3SettingsItem(
                            icon = MetrolistIcons.Outlined.Language,
                            title = { Text("ВКонтакте") },
                            description = { Text(vkStatusLabel) },
                            trailingContent = { ValuePillBadge(if (vkInput.isBlank()) "Войти" else "Обновить") },
                            onClick = { activeOAuthProvider = OAuthProvider.VK },
                        ),
                    )
                    if (onOpenYouTubeLogin != null) {
                        val ytConnected = isYouTubeLoggedIn || hasSupportedYouTubeAuthCookie(Settings.shared.innerTubeCookie)
                        add(
                            Material3SettingsItem(
                                icon = MetrolistIcons.Outlined.PlayArrow,
                                title = { Text("YouTube Music") },
                                description = { Text(if (ytConnected) "Подключён" else "Не подключён (по желанию)") },
                                trailingContent = { ValuePillBadge(if (ytConnected) "Обновить" else "Войти") },
                                onClick = onOpenYouTubeLogin,
                            ),
                        )
                    }
                    add(
                        Material3SettingsItem(
                            icon = MetrolistIcons.Outlined.AutoAwesome,
                            title = { Text("Gemini API и квоты") },
                            description = { Text(geminiStatusLabel) },
                            trailingContent = { ValuePillBadge(if (geminiKeyInput.isBlank()) "Указать" else "Открыть") },
                            onClick = { showGeminiSheet = true },
                        ),
                    )
                    add(
                        Material3SettingsItem(
                            icon = MetrolistIcons.Outlined.Tune,
                            title = { Text("Ввести токены вручную") },
                            description = { Text("Прямая вставка токена Яндекса или сессии ВК") },
                            onClick = { showManualTokensDialog = true },
                        ),
                    )
                    add(
                        Material3SettingsItem(
                            icon = MetrolistIcons.Outlined.Security,
                            title = { Text(if (isCheckingApis) "Проверяю API…" else "Проверить все API") },
                            description = { Text("Тест подключения Яндекс.Музыки, VK и Gemini") },
                            enabled = !isCheckingApis,
                            onClick = {
                                persistInputs()
                                isCheckingApis = true
                                yandexCheckNote = "Проверяю…"
                                vkCheckNote = "Проверяю…"
                                geminiCheckNote = "Проверяю…"
                                scope.launch {
                                    try {
                                        coroutineScope {
                                            val yandexTask =
                                                async {
                                                    val token = yandexInput.trim()
                                                    if (token.isBlank()) {
                                                        "Не подключён"
                                                    } else {
                                                        when (yandexProvider.checkPlusStatus(token)) {
                                                            YandexPlusStatus.ACTIVE -> "OK • Плюс активен"
                                                            YandexPlusStatus.NO_PLUS -> "Нет Плюса (поток идёт на VK/YTM)"
                                                            YandexPlusStatus.INVALID_TOKEN -> "Невалидный токен"
                                                            YandexPlusStatus.NO_TOKEN -> "Не подключён"
                                                            YandexPlusStatus.UNKNOWN -> "Ошибка сети"
                                                        }
                                                    }
                                                }
                                            val vkTask =
                                                async {
                                                    val token = vkInput.trim()
                                                    if (token.isBlank()) {
                                                        "Не подключён"
                                                    } else {
                                                        vkProvider.checkTokenDetailed(token).fold(
                                                            onSuccess = { "OK • $it" },
                                                            onFailure = { "Ошибка: ${it.message ?: "проверка не прошла"}" },
                                                        )
                                                    }
                                                }
                                            val geminiTask =
                                                async {
                                                    val key = geminiKeyInput.trim()
                                                    if (key.isBlank()) {
                                                        "Ключ не указан"
                                                    } else {
                                                        geminiClient.testConnection(key).fold(
                                                            onSuccess = { "OK • $it" },
                                                            onFailure = { "Ошибка: ${it.message ?: "нет ответа"}" },
                                                        )
                                                    }
                                                }
                                            yandexCheckNote = yandexTask.await()
                                            vkCheckNote = vkTask.await()
                                            geminiCheckNote = geminiTask.await()
                                        }
                                        statusMessage = "Проверка API завершена"
                                    } finally {
                                        isCheckingApis = false
                                    }
                                }
                            },
                        ),
                    )
                },
        )
        }

        // 2. Волна и звук (разложено по смысловым карточкам)
        if (section == CustomSettingsSection.ALL || section == CustomSettingsSection.WAVE_AND_AUDIO) {
        Material3SettingsGroup(
            title = "Аудиодвижок и антицензура",
            items =
                listOf(
                    customSwitchItem(
                        icon = MetrolistIcons.Outlined.AutoAwesome,
                        title = "Гибридный резолвер",
                        description = "Я.Музыка 320 • VK • YouTube Music • SoundCloud + автофолбэк при отвале VPN",
                        checked = cfg.hybridResolverEnabled,
                        onCheckedChange = { v -> configStore.update { it.copy(hybridResolverEnabled = v) } },
                    ),
                    customSwitchItem(
                        icon = MetrolistIcons.Outlined.Security,
                        title = "Антицензура F_ckCensor → VK",
                        description = "Запиканные и удалённые треки Яндекса автоматически подтягиваются из VK или оригинала",
                        checked = cfg.preferVkForExplicit,
                        onCheckedChange = { v -> configStore.update { it.copy(preferVkForExplicit = v) } },
                    ),
                    customSwitchItem(
                        icon = MetrolistIcons.Outlined.Equalizer,
                        title = "Умная нормализация",
                        description = "Выравнивание громкости между сервисами + антиклип",
                        checked = smartLoudnessEnabled,
                        onCheckedChange = { v -> SmartLoudnessController.setEnabled(context, v) },
                    ),
                ),
        )
        Material3SettingsGroup(
            title = "Поведение «Моей волны»",
            items =
                buildList {
                    add(
                        customSwitchItem(
                            icon = MetrolistIcons.Rounded.Shuffle,
                            title = "Авторазворот волны",
                            description = "Меняет жанр после 5 быстрых скипов подряд • мягкая докрутка на 3 скипах и двойной тап по маскоту работают всегда",
                            checked = cfg.waveAutoPivotEnabled,
                            onCheckedChange = { v -> configStore.update { it.copy(waveAutoPivotEnabled = v) } },
                        ),
                    )
                    add(
                        customSwitchItem(
                            icon = MetrolistIcons.Outlined.Equalizer,
                            title = "DJ-автомикс (битматчинг и бас-свап)",
                            description = "Сводит треки в бит по сетке долей, меняет бас эквалайзером и пропускает тихие вступления",
                            checked = cfg.autoMixEnabled,
                            onCheckedChange = { v -> configStore.update { it.copy(autoMixEnabled = v) } },
                        ),
                    )
                    add(
                        customSwitchItem(
                            icon = MetrolistIcons.Rounded.Shuffle,
                            title = "Кроссфейд в «Моей волне»",
                            description = "Плавный перехлёст треков в потоке Волны",
                            checked = cfg.waveCrossfadeEnabled,
                            onCheckedChange = { v -> configStore.update { it.copy(waveCrossfadeEnabled = v) } },
                        ),
                    )
                    if (cfg.waveCrossfadeEnabled) {
                        add(
                            Material3SettingsItem(
                                icon = MetrolistIcons.Outlined.Tune,
                                title = { Text("Длительность кроссфейда") },
                                description = { Text("Нажми, чтобы переключить (2 / 3 / 4 сек)") },
                                trailingContent = { ValuePillBadge("${cfg.waveCrossfadeDurationSec} с") },
                                onClick = {
                                    val next =
                                        when (cfg.waveCrossfadeDurationSec) {
                                            2 -> 3
                                            3 -> 4
                                            else -> 2
                                        }
                                    configStore.update { it.copy(waveCrossfadeDurationSec = next) }
                                },
                            ),
                        )
                    }
                    add(
                        Material3SettingsItem(
                            icon = MetrolistIcons.Outlined.Tune,
                            title = { Text("Минимальная длина трека") },
                            description = { Text("Отсеивать короткие скиты, интро и аутро во всех волнах") },
                            trailingContent = {
                                val durLabel =
                                    when (cfg.minWaveTrackDurationSec) {
                                        0 -> "Выкл"
                                        120 -> "2 мин"
                                        else -> "${cfg.minWaveTrackDurationSec} с"
                                    }
                                ValuePillBadge(durLabel)
                            },
                            onClick = {
                                val options = listOf(0, 60, 90, 120)
                                val idx = options.indexOf(cfg.minWaveTrackDurationSec)
                                val next = options[(idx + 1) % options.size]
                                configStore.update { it.copy(minWaveTrackDurationSec = next) }
                            },
                        ),
                    )
                    if (cfg.geminiApiKey.isNotBlank()) {
                        add(
                            Material3SettingsItem(
                                icon = MetrolistIcons.Outlined.MusicNote,
                                title = { Text("Размер ИИ-плейлиста") },
                                description = { Text("Нажми, чтобы сменить объём подборок из поиска") },
                                trailingContent = { ValuePillBadge("${cfg.aiPlaylistSize} треков") },
                                onClick = {
                                    val sizes = listOf(10, 25, 50, 100)
                                    val idx = sizes.indexOf(cfg.aiPlaylistSize)
                                    val next = sizes[(idx + 1) % sizes.size]
                                    configStore.update { it.copy(aiPlaylistSize = next) }
                                },
                            ),
                        )
                    }
                },
        )
        Material3SettingsGroup(
            title = "Маскот",
            items =
                listOf(
                    customSwitchItem(
                        icon = MetrolistIcons.Outlined.PlayArrow,
                        title = "Анимированный маскот",
                        description = "Отображать маскота и реакции на экране «Волны»",
                        checked = cfg.mascotEnabled,
                        onCheckedChange = { v -> configStore.update { it.copy(mascotEnabled = v) } },
                    ),
                ),
        )
        }

        // 3. Память вкуса и диагностика (открытые базы + логи и очистка)
        if (section == CustomSettingsSection.ALL || section == CustomSettingsSection.TASTE_AND_FILTERS) {
        Material3SettingsGroup(
            title = "Открытые базы Volna",
            items =
                listOf(
                    Material3SettingsItem(
                        icon = MetrolistIcons.Outlined.Security,
                        title = { Text("F_ckCensor и ИИ-блоклист") },
                        description = {
                            Text(
                                if (communityStats.fkCensorTracksCount > 0 || communityStats.aiSlopArtistsCount > 0) {
                                    "F_ckCensor: ${communityStats.fkCensorTracksCount} треков • ИИ-артистов: ${communityStats.aiSlopArtistsCount}"
                                } else {
                                    "Автообновление баз антицензуры и фильтра ИИ-треков"
                                },
                            )
                        },
                        trailingContent = {
                            ValuePillBadge(if (communityStats.isRefreshing) "Обновл…" else "Обновить")
                        },
                        enabled = !communityStats.isRefreshing,
                        onClick = {
                            CommunityListsManager.refreshAsync(force = true) { st ->
                                statusMessage =
                                    "Базы обновлены: F_ckCensor ${st.fkCensorTracksCount}, ИИ-артистов ${st.aiSlopArtistsCount}"
                            }
                        },
                    ),
                ),
        )
        Material3SettingsGroup(
            title = "Диагностика и сброс",
            items =
                buildList {
                    add(
                        Material3SettingsItem(
                            icon = MetrolistIcons.Outlined.Info,
                            title = { Text("Лог резолвера и Волны") },
                            description = { Text("Последние треки, источники, битрейт, причины подбора и обход цензуры") },
                            trailingContent = { ValuePillBadge("${resolverLogs.size}") },
                            onClick = { showLogsSheet = true },
                        ),
                    )
                    if (hasCleanupItems) {
                        add(
                            Material3SettingsItem(
                                icon = MetrolistIcons.Outlined.Block,
                                title = { Text("Сброс списков и источников") },
                                description = {
                                    Text(
                                        "Дизлайков: ${cfg.dislikedTracks.size} • Бан артистов: ${cfg.blockedArtists.size} • ЧС VK: ${cfg.blacklistedVkAudioIds.size} • Скрытых: $mutedCount • Источников: $overridesCount",
                                    )
                                },
                                onClick = { showCleanupSheet = true },
                            ),
                        )
                    }
                },
        )
        }

        // 4. Синхронизация, импорт и бэкап
        if (section == CustomSettingsSection.ALL ||
            section == CustomSettingsSection.BACKUP_AND_SYNC ||
            section == CustomSettingsSection.SERVICES_AND_BACKUP
        ) {
        val backupDateFmt = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }
        val isTgLinked = tgProfile != null || cfg.telegramUserId != 0L || tgAuthState is TelegramAuthUiState.Authorized
        val tgDisplayName =
            tgProfile?.displayName?.takeIf { it.isNotBlank() }
                ?: cfg.telegramDisplayName.takeIf { it.isNotBlank() }
                ?: "Telegram"
        val telegramSyncDesc =
            when {
                !isTgLinked -> "Вход в аккаунт • автосинк бэкапа в «Избранное»"
                !cfg.telegramBackupEnabled -> "$tgDisplayName • копирование отключено"
                cfg.lastTelegramBackupMs > 0L -> {
                    val mode =
                        if (cfg.telegramAutoBackupEnabled) {
                            "раз в ${cfg.telegramBackupIntervalDays} дн."
                        } else {
                            "вручную"
                        }
                    "$tgDisplayName ($mode) • ${backupDateFmt.format(Date(cfg.lastTelegramBackupMs))}"
                }
                cfg.telegramAutoBackupEnabled -> "$tgDisplayName • авто в «Избранное» раз в ${cfg.telegramBackupIntervalDays} дн."
                else -> "$tgDisplayName • копирование в «Избранное» вручную"
            }
        val localBackupDesc =
            buildString {
                append("Лайков: $savedLikesCount • Скробблов: $scrobblesCount")
                if (cfg.autoBackupEnabled && latestAutoBackup != null) {
                    append(" • авто: ${backupDateFmt.format(Date(latestAutoBackup.timestampMs))}")
                }
            }
        Material3SettingsGroup(
            title = "Лайки и бэкап",
            items =
                listOf(
                    Material3SettingsItem(
                        icon = MetrolistIcons.Outlined.FavoriteBorder,
                        title = { Text("Синхронизация лайков") },
                        description = { Text(cfg.likeSyncMode.description) },
                        trailingContent = { ValuePillBadge(cfg.likeSyncMode.label) },
                        onClick = { showLikeSyncSheet = true },
                    ),
                    Material3SettingsItem(
                        icon = MetrolistIcons.Outlined.Download,
                        title = { Text("Импорт лайков в Библиотеку") },
                        description = {
                            Text("Лайков: $savedLikesCount • Топ артистов: $topArtistsCount • Скан вкуса: ${cfg.externalTasteProfile.size}")
                        },
                        trailingContent = { ValuePillBadge(if (isImporting) "Идёт…" else "Открыть") },
                        onClick = { showImportSheet = true },
                    ),
                    Material3SettingsItem(
                        icon = MetrolistIcons.Outlined.CloudUpload,
                        title = { Text("Telegram и автосинк") },
                        description = { Text(telegramSyncDesc) },
                        trailingContent = {
                            ValuePillBadge(
                                when {
                                    !isTgLinked -> "Войти"
                                    !cfg.telegramBackupEnabled -> "Выкл"
                                    else -> "Открыть"
                                },
                            )
                        },
                        onClick = { showTelegramBackupSheet = true },
                    ),
                    Material3SettingsItem(
                        icon = MetrolistIcons.Outlined.Backup,
                        title = { Text("Локальный бэкап (.json)") },
                        description = { Text(localBackupDesc) },
                        trailingContent = { ValuePillBadge("Открыть") },
                        onClick = { showLocalBackupSheet = true },
                    ),
                ),
        )
        }
    }

    if (showLikeSyncSheet) {
        val sheetState =
            rememberModalSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
        AdaptiveModalBottomSheet(
            onDismissRequest = { showLikeSyncSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Синхронизация лайков в сервисы",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Локальные лайки Volna всегда сохраняются в приложении и используются для всех волн. При желании можно дублировать новые лайки в выбранный сервис:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LikeSyncMode.entries.forEach { mode ->
                    val selected = cfg.likeSyncMode == mode
                    Surface(
                        onClick = {
                            configStore.update { it.copy(likeSyncMode = mode) }
                            showLikeSyncSheet = false
                        },
                        shape = RoundedCornerShape(14.dp),
                        color =
                            if (selected) {
                                MaterialTheme.colorScheme.secondaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            },
                        border =
                            if (selected) {
                                BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f))
                            } else {
                                null
                            },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = mode.label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color =
                                    if (selected) {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                            )
                            Text(
                                text = mode.description,
                                style = MaterialTheme.typography.bodySmall,
                                color =
                                    if (selected) {
                                        MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }

    val settingsUpdateInfo = availableUpdate
    if (showSettingsUpdateSheet && settingsUpdateInfo != null) {
        val upd = settingsUpdateInfo
        val sheetState =
            rememberModalSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
        AdaptiveModalBottomSheet(
            onDismissRequest = { showSettingsUpdateSheet = false },
            sheetState = sheetState,
        ) {
            AppUpdateSheetContent(
                update = upd,
                downloadProgress = updateDownloadProgress,
                downloadState = updateDownloadState,
                statusError = updateStatusError,
                isApkReady = AppUpdateManager.isApkReady(context, upd),
                onDownloadAndInstall = {
                    AppUpdateManager.downloadAndInstallUpdate(context, upd) { err ->
                        Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                    }
                },
                onCancelDownload = { AppUpdateManager.cancelDownload() },
                onDownloadInBrowser = {
                    showSettingsUpdateSheet = false
                    AppUpdateManager.openReleasePage(context, upd.apkDownloadUrl ?: upd.releaseUrl)
                },
                onOpenGitHub = {
                    showSettingsUpdateSheet = false
                    AppUpdateManager.openReleasePage(context, upd.releaseUrl)
                },
            )
        }
    }

    // Шторка настроек Gemini API, моделей и квот
    if (showGeminiSheet) {
        val sheetState =
            rememberModalSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
        val cooldownsSec = remember(geminiUsage, activeModel, statusMessage) { geminiClient.activeCooldownsSec() }
        AdaptiveModalBottomSheet(
            onDismissRequest = {
                persistInputs()
                showGeminiSheet = false
            },
            sheetState = sheetState,
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Gemini API и квоты",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Нажми «Получить ключ» → войди в Google → «Create API key» → «Copy». При возврате в Volna ключ AIza… подхватится и проверится автоматически.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = geminiKeyInput,
                    onValueChange = { geminiKeyInput = it },
                    label = { Text("Gemini API Key (AI Studio)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Button(
                        onClick = {
                            waitingGeminiClipboard = true
                            showGeminiWebWizard = true
                        },
                    ) {
                        Text("Получить ключ")
                    }
                    OutlinedButton(
                        onClick = {
                            waitingGeminiClipboard = true
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(GEMINI_AI_STUDIO_URL))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                                Toast.makeText(
                                    context,
                                    "Скопируй ключ в AI Studio и вернись в Volna — он подхватится сам",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }.onFailure {
                                Toast.makeText(context, "Не удалось открыть браузер", Toast.LENGTH_SHORT).show()
                            }
                        },
                    ) {
                        Text("В браузере")
                    }
                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
                            val extracted = extractGeminiApiKey(clip) ?: clip
                            if (extracted.isNotBlank()) {
                                applyCapturedGeminiKey(extracted, "буфер обмена")
                            } else {
                                Toast.makeText(context, "Буфер обмена пуст", Toast.LENGTH_SHORT).show()
                            }
                        },
                    ) {
                        Text("Вставить")
                    }
                    FilledTonalButton(
                        onClick = {
                            persistInputs()
                            statusMessage = "Gemini API ключ сохранён"
                            showGeminiSheet = false
                        },
                    ) {
                        Text("Сохранить")
                    }
                }

                FilterGroupTitle("Модель (автокаскад при 429/503)")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = cfg.geminiModelMode == CustomAppConfig.MODEL_MODE_AUTO,
                        onClick = { configStore.update { it.copy(geminiModelMode = CustomAppConfig.MODEL_MODE_AUTO) } },
                        label = { Text("AUTO (каскад)", maxLines = 1) },
                    )
                    GeminiClient.DEFAULT_MODELS.forEach { modelName ->
                        FilterChip(
                            selected = cfg.geminiModelMode == modelName,
                            onClick = { configStore.update { it.copy(geminiModelMode = modelName) } },
                            label = { Text(modelName.removePrefix("gemini-").removePrefix("gemma-"), maxLines = 1) },
                        )
                    }
                }

                if (geminiUsage.isNotEmpty() || cooldownsSec.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "Сегодня (UTC): $geminiRequestsToday запр.",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                TextButton(
                                    onClick = { GeminiUsageTracker.resetToday() },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                ) {
                                    Text("Сбросить", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            geminiUsage.take(5).forEach { stat ->
                                val shortModel = stat.model.removePrefix("gemini-").removePrefix("gemma-")
                                val r429Tag = if (stat.hits429Today > 0) " • 429: ${stat.hits429Today}" else ""
                                Text(
                                    text = "• $shortModel: ${stat.requestsToday} / ${stat.rpdLimit} RPD$r429Tag",
                                    style = MaterialTheme.typography.bodySmall,
                                    color =
                                        if (stat.hits429Today > 0 || stat.requestsToday >= stat.rpdLimit) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                )
                            }
                            if (cooldownsSec.isNotEmpty()) {
                                val cdLine =
                                    cooldownsSec.entries.take(3).joinToString(", ") { (m, sec) ->
                                        "${m.removePrefix("gemini-").removePrefix("gemma-")} (${sec}с)"
                                    }
                                Text(
                                    text = "Кулдаун: $cdLine",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    // Диалог ручного ввода токенов
    if (showManualTokensDialog) {
        Dialog(onDismissRequest = { showManualTokensDialog = false }) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth().widthIn(max = 380.dp),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "Токены вручную",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    OutlinedTextField(
                        value = yandexInput,
                        onValueChange = { yandexInput = it },
                        label = { Text("Токен Яндекс.Музыки") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = vkInput,
                        onValueChange = { vkInput = it },
                        label = { Text("Сессия / токен ВК") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = { showManualTokensDialog = false }) {
                            Text("Отмена")
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = {
                                persistInputs()
                                statusMessage = "Токены сохранены"
                                showManualTokensDialog = false
                            },
                        ) {
                            Text("Сохранить")
                        }
                    }
                }
            }
        }
    }

    // Шторка импорта лайков
    if (showImportSheet) {
        val sheetState =
            rememberModalSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
        AdaptiveModalBottomSheet(
            onDismissRequest = { showImportSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Импорт лайков в Библиотеку",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Вкус сканируется автоматически. Выбери, сколько треков добавить в «Мне нравится»:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(100 to "100", 300 to "300", 500 to "500", 0 to "Все").forEach { (limit, label) ->
                        FilterChip(
                            selected = importSyncLimit == limit,
                            enabled = !isImporting,
                            onClick = { importSyncLimit = limit },
                            label = { Text(label, maxLines = 1) },
                        )
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val yandexConnected = yandexInput.isNotBlank()
                    val vkConnected = vkInput.isNotBlank()
                    val importSources =
                        listOf(
                            Triple("Я.Музыка", yandexConnected) {
                                launchLibraryImport("Запускаю импорт из Я.Музыки…") { limit, progress ->
                                    catalogProvider.importYandexLikes(limit, progress)
                                }
                            },
                            Triple("VK", vkConnected) {
                                launchLibraryImport("Запускаю импорт из VK…") { limit, progress ->
                                    catalogProvider.importVkAudios(limit, progress)
                                }
                            },
                            Triple("YouTube", isYouTubeLoggedIn) {
                                launchLibraryImport("Запускаю импорт из YouTube…") { limit, progress ->
                                    catalogProvider.importYouTubeLikes(limit, progress)
                                }
                            },
                        )
                    importSources.forEach { (label, connected, onImportClick) ->
                        if (connected) {
                            FilledTonalButton(
                                enabled = !isImporting,
                                onClick = onImportClick,
                            ) { Text(label) }
                        } else {
                            OutlinedButton(
                                enabled = !isImporting,
                                onClick = onImportClick,
                            ) { Text(label) }
                        }
                    }
                    if (isImporting) {
                        OutlinedButton(
                            onClick = {
                                importJob?.cancel()
                                importJob = null
                                importProgressText = "Импорт остановлен (найденные треки сохранены)"
                            },
                        ) { Text("Стоп") }
                    }
                }
                if (!importProgressText.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = importProgressText.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    // Шторка лога резолвера (20 записей)
    if (showLogsSheet) {
        val sheetState =
            rememberModalSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
        AdaptiveModalBottomSheet(
            onDismissRequest = { showLogsSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Лог резолвера (${minOf(resolverLogs.size, 20)})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (resolverLogs.isNotEmpty()) {
                        TextButton(onClick = { ResolverDiagnostics.clearLogs() }) {
                            Text("Очистить")
                        }
                    }
                }
                if (resolverLogs.isEmpty()) {
                    Text(
                        text = "Лог пока пуст — включи любой трек",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    resolverLogs.take(20).forEach { entry ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                Text(
                                    text = entry.trackTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "${entry.qualityBadge} • ${entry.detail}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    // Шторка сброса списков
    if (showCleanupSheet) {
        val sheetState =
            rememberModalSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
        AdaptiveModalBottomSheet(
            onDismissRequest = { showCleanupSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Сброс списков и источников",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                )
                Material3SettingsGroup(
                    items =
                        buildList {
                            if (cfg.dislikedTracks.isNotEmpty()) {
                                add(
                                    Material3SettingsItem(
                                        title = { Text("Сбросить дизлайки") },
                                        description = { Text("Скрытых треков: ${cfg.dislikedTracks.size}") },
                                        onClick = {
                                            configStore.clearDislikedTracks()
                                            statusMessage = "Список дизлайков очищен"
                                            showCleanupSheet = false
                                        },
                                    ),
                                )
                            }
                            if (cfg.blockedArtists.isNotEmpty()) {
                                add(
                                    Material3SettingsItem(
                                        title = { Text("Очистить чёрный список артистов") },
                                        description = { Text("Заблокированных артистов: ${cfg.blockedArtists.size}") },
                                        onClick = {
                                            configStore.clearBlockedArtists()
                                            statusMessage = "Чёрный список артистов очищен"
                                            showCleanupSheet = false
                                        },
                                    ),
                                )
                            }
                            if (mutedCount > 0) {
                                add(
                                    Material3SettingsItem(
                                        title = { Text("Вернуть скрытых артистов") },
                                        description = { Text("Автоскрытых артистов: $mutedCount") },
                                        onClick = {
                                            configStore.resetMutedArtists()
                                            statusMessage = "Скрытые артисты возвращены"
                                            showCleanupSheet = false
                                        },
                                    ),
                                )
                            }
                            if (cfg.trackSourceOverrides.isNotEmpty()) {
                                add(
                                    Material3SettingsItem(
                                        title = { Text("Сбросить ручные источники") },
                                        description = { Text("Переопределённых треков: $overridesCount") },
                                        onClick = {
                                            configStore.clearTrackSourceOverrides()
                                            statusMessage = "Ручные источники сброшены"
                                            showCleanupSheet = false
                                        },
                                    ),
                                )
                            }
                            if (cfg.blacklistedVkAudioIds.isNotEmpty()) {
                                add(
                                    Material3SettingsItem(
                                        title = { Text("Очистить чёрный список файлов VK") },
                                        description = { Text("Исключённых файлов: ${cfg.blacklistedVkAudioIds.size}") },
                                        onClick = {
                                            configStore.clearBlacklistedVkAudios()
                                            statusMessage = "Чёрный список файлов VK очищен"
                                            showCleanupSheet = false
                                        },
                                    ),
                                )
                            }
                        },
                )
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    // Шторка импорта аудио-треков и ремиксов из «Избранного» Telegram
    if (showTelegramTracksSheet) {
        TelegramSavedTracksModalSheet(
            configStore = configStore,
            onDismiss = { showTelegramTracksSheet = false },
            onStatusMessage = { statusMessage = it },
        )
    }

    if (showTelegramBackupSheet) {
        val sheetState =
            rememberModalSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
        var phoneInput by remember { mutableStateOf("+7") }
        var codeInput by remember { mutableStateOf("") }
        var passwordInput by remember { mutableStateOf("") }
        var tgBusy by remember { mutableStateOf(false) }
        var tgSheetStatus by remember { mutableStateOf<String?>(null) }
        var pendingAutoSyncAfterLogin by remember { mutableStateOf(false) }

        LaunchedEffect(Unit) {
            if (TelegramSyncManager.isConfiguredInBuild() && tgAuthState is TelegramAuthUiState.Idle) {
                TelegramSyncManager.ensureStarted(context, configStore, interactive = true)
            }
        }

        // При входе на новом устройстве автоматически ищем и подтягиваем свежий бэкап из «Избранного»
        LaunchedEffect(tgAuthState, pendingAutoSyncAfterLogin) {
            if (pendingAutoSyncAfterLogin && tgAuthState is TelegramAuthUiState.Authorized) {
                pendingAutoSyncAfterLogin = false
                tgBusy = true
                tgSheetStatus = "Вход выполнен! Ищу бэкап в «Избранном»…"
                val dl = TelegramSyncManager.downloadLatestBackupFromSavedMessages(context, configStore)
                dl.onSuccess { res ->
                    val ok = restoreBackupPayload(res.rawJson, "Telegram: ${res.fileName}")
                    tgBusy = false
                    tgSheetStatus =
                        if (ok) {
                            "Синхронизировано из «Избранного» (${res.fileName})"
                        } else {
                            "Вход выполнен, но файл бэкапа не удалось применить"
                        }
                }.onFailure {
                    tgBusy = false
                    tgSheetStatus = "Вход выполнен! В «Избранном» пока нет бэкапа — можно создать первую копию."
                }
            }
        }

        AdaptiveModalBottomSheet(
            onDismissRequest = {
                if (!tgBusy) showTelegramBackupSheet = false
            },
            sheetState = sheetState,
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Telegram и автосинк",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )

                val authorizedProfile = (tgAuthState as? TelegramAuthUiState.Authorized)?.profile ?: tgProfile
                val showAuthorizedUi = authorizedProfile != null && tgAuthState !is TelegramAuthUiState.WaitPhone &&
                    tgAuthState !is TelegramAuthUiState.WaitCode && tgAuthState !is TelegramAuthUiState.WaitPassword

                if (showAuthorizedUi) {
                    val avatarFile =
                        remember(authorizedProfile?.avatarPath) {
                            authorizedProfile?.avatarPath?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf(File::exists)
                        }
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                modifier =
                                    Modifier
                                        .size(44.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (avatarFile != null) {
                                    CoilAsyncImage(
                                        model = avatarFile,
                                        contentDescription = authorizedProfile?.displayName,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                } else {
                                    Icon(
                                        imageVector = MetrolistIcons.Outlined.Person,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.size(22.dp),
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = authorizedProfile?.displayName.orEmpty().ifBlank { "Telegram" },
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val sub =
                                    authorizedProfile?.username
                                        ?.takeIf { it.isNotBlank() }
                                        ?.let { "@$it • Избранное подключено" }
                                        ?: "Аккаунт подключён • Избранное"
                                Text(
                                    text = sub,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    Material3SettingsGroup(
                        horizontalPadding = 0.dp,
                        items =
                            listOf(
                                Material3SettingsItem(
                                    title = { Text("Копирование в «Избранное»") },
                                    description = { Text("Можно полностью отключить отправку бэкапов в Telegram") },
                                    trailingContent = {
                                        ExpressiveSwitch(
                                            checked = cfg.telegramBackupEnabled,
                                            onCheckedChange = { enabled ->
                                                configStore.update { it.copy(telegramBackupEnabled = enabled) }
                                            },
                                        )
                                    },
                                    onClick = {
                                        configStore.update { it.copy(telegramBackupEnabled = !it.telegramBackupEnabled) }
                                    },
                                ),
                                Material3SettingsItem(
                                    title = { Text("Автокопирование по расписанию") },
                                    description = { Text("Тихо сохраняет .json.gz в «Избранное» по выбранному циклу") },
                                    enabled = cfg.telegramBackupEnabled,
                                    trailingContent = {
                                        ExpressiveSwitch(
                                            checked = cfg.telegramAutoBackupEnabled,
                                            onCheckedChange = { enabled ->
                                                configStore.update { it.copy(telegramAutoBackupEnabled = enabled) }
                                            },
                                        )
                                    },
                                    onClick = {
                                        if (cfg.telegramBackupEnabled) {
                                            configStore.update { it.copy(telegramAutoBackupEnabled = !it.telegramAutoBackupEnabled) }
                                        }
                                    },
                                ),
                                Material3SettingsItem(
                                    title = { Text("Включать токены сервисов") },
                                    description = { Text("Если выключено — токены VK, Яндекса, YouTube и Gemini не уходят в «Избранное»") },
                                    enabled = cfg.telegramBackupEnabled,
                                    trailingContent = {
                                        ExpressiveSwitch(
                                            checked = cfg.telegramBackupIncludeTokens,
                                            onCheckedChange = { enabled ->
                                                configStore.update { it.copy(telegramBackupIncludeTokens = enabled) }
                                            },
                                        )
                                    },
                                    onClick = {
                                        if (cfg.telegramBackupEnabled) {
                                            configStore.update { it.copy(telegramBackupIncludeTokens = !it.telegramBackupIncludeTokens) }
                                        }
                                    },
                                ),
                                Material3SettingsItem(
                                    title = { Text("Удалять треки из «Избранного» после импорта") },
                                    description = { Text("Сначала добавляет ремикс в лайки и кэш, затем очищает сообщение в чате") },
                                    trailingContent = {
                                        ExpressiveSwitch(
                                            checked = cfg.telegramDeleteImportedAudio,
                                            onCheckedChange = { enabled ->
                                                configStore.update { it.copy(telegramDeleteImportedAudio = enabled) }
                                            },
                                        )
                                    },
                                    onClick = {
                                        configStore.update { it.copy(telegramDeleteImportedAudio = !it.telegramDeleteImportedAudio) }
                                    },
                                ),
                            ),
                    )

                    if (cfg.telegramBackupEnabled && cfg.telegramAutoBackupEnabled) {
                        FilterGroupTitle("Цикл автокопирования")
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(1, 3, 5, 7, 14).forEach { days ->
                                val label = if (days == 1) "Каждый день" else "Раз в $days дн."
                                FilterChip(
                                    selected = cfg.telegramBackupIntervalDays == days,
                                    onClick = { configStore.update { it.copy(telegramBackupIntervalDays = days) } },
                                    label = { Text(label, maxLines = 1) },
                                )
                            }
                        }
                    }

                    if (!tgSheetStatus.isNullOrBlank()) {
                        Text(
                            text = tgSheetStatus.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            enabled = !tgBusy && cfg.telegramBackupEnabled,
                            onClick = {
                                persistInputs()
                                val likedSnapshot = SongLikeState.likedSongIds
                                tgBusy = true
                                tgSheetStatus = "Копирую бэкап в «Избранное»…"
                                scope.launch {
                                    val res =
                                        CustomAutoBackupManager.pushToTelegramNow(
                                            appContext = context,
                                            configStore = configStore,
                                            extraLikedIds = likedSnapshot,
                                        )
                                    tgBusy = false
                                    res.onSuccess { up ->
                                        val kb = (up.sizeBytes / 1024.0).coerceAtLeast(0.1)
                                        val msg = String.format(Locale.US, "Сохранено в «Избранное» (%.1f КБ)", kb)
                                        tgSheetStatus = msg
                                        statusMessage = msg
                                    }.onFailure { err ->
                                        tgSheetStatus = "Ошибка: ${err.message}"
                                    }
                                }
                            },
                        ) {
                            if (tgBusy) {
                                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                            } else {
                                Text("Скопировать сейчас")
                            }
                        }

                        OutlinedButton(
                            enabled = !tgBusy,
                            onClick = {
                                tgBusy = true
                                tgSheetStatus = "Ищу последний бэкап в «Избранном»…"
                                scope.launch {
                                    val dl = TelegramSyncManager.downloadLatestBackupFromSavedMessages(context, configStore)
                                    dl.onSuccess { res ->
                                        val ok = restoreBackupPayload(res.rawJson, "Telegram: ${res.fileName}")
                                        tgBusy = false
                                        if (ok) {
                                            tgSheetStatus = "Восстановлено из ${res.fileName}"
                                            showTelegramBackupSheet = false
                                        } else {
                                            tgSheetStatus = "Не удалось применить бэкап"
                                        }
                                    }.onFailure { err ->
                                        tgBusy = false
                                        tgSheetStatus = "Ошибка: ${err.message}"
                                    }
                                }
                            },
                        ) {
                            Text("Восстановить")
                        }

                        OutlinedButton(
                            enabled = !tgBusy,
                            onClick = {
                                showTelegramBackupSheet = false
                                showTelegramTracksSheet = true
                            },
                        ) {
                            Text("Треки из «Избранного»")
                        }

                        TextButton(
                            enabled = !tgBusy,
                            onClick = {
                                tgBusy = true
                                scope.launch {
                                    TelegramSyncManager.logout(context, configStore)
                                    tgBusy = false
                                    tgSheetStatus = "Вы вышли из Telegram"
                                }
                            },
                        ) {
                            Text("Выйти")
                        }
                    }
                } else {
                    Text(
                        text = "Войди в свой Telegram — профиль появится в меню, а бэкап Volna будет автоматически сохраняться в «Избранное» и подтягиваться на новых устройствах.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    when (val state = tgAuthState) {
                        is TelegramAuthUiState.Initializing -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                                Text("Подключаюсь к Telegram…", style = MaterialTheme.typography.bodySmall)
                            }
                        }

                        is TelegramAuthUiState.WaitCode -> {
                            Text(
                                text = "Код подтверждения отправлен в официальное приложение Telegram (${state.phoneNumber.ifBlank { phoneInput }}).",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            OutlinedTextField(
                                value = codeInput,
                                onValueChange = { codeInput = it.filter { ch -> ch.isDigit() } },
                                label = { Text("Код из Telegram") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = !tgBusy && codeInput.length >= 4,
                                    onClick = {
                                        tgBusy = true
                                        tgSheetStatus = null
                                        pendingAutoSyncAfterLogin = true
                                        scope.launch {
                                            val res = TelegramSyncManager.submitCode(codeInput)
                                            tgBusy = false
                                            res.onFailure { err ->
                                                pendingAutoSyncAfterLogin = false
                                                tgSheetStatus = "Ошибка: ${err.message}"
                                            }
                                        }
                                    },
                                ) {
                                    Text("Подтвердить")
                                }
                                OutlinedButton(
                                    enabled = !tgBusy,
                                    onClick = {
                                        tgBusy = true
                                        scope.launch {
                                            val res = TelegramSyncManager.resendCode()
                                            tgBusy = false
                                            tgSheetStatus =
                                                res.fold(
                                                    onSuccess = { "Код отправлен повторно" },
                                                    onFailure = { "Ошибка: ${it.message}" },
                                                )
                                        }
                                    },
                                ) {
                                    Text("Ещё раз")
                                }
                            }
                        }

                        is TelegramAuthUiState.WaitPassword -> {
                            val hintText = state.hint?.let { "Подсказка: $it" } ?: "Введи облачный пароль (2FA) от аккаунта Telegram"
                            Text(
                                text = hintText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            OutlinedTextField(
                                value = passwordInput,
                                onValueChange = { passwordInput = it },
                                label = { Text("Облачный пароль (2FA)") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(
                                enabled = !tgBusy && passwordInput.isNotEmpty(),
                                onClick = {
                                    tgBusy = true
                                    tgSheetStatus = null
                                    pendingAutoSyncAfterLogin = true
                                    scope.launch {
                                        val res = TelegramSyncManager.submitPassword(passwordInput)
                                        tgBusy = false
                                        res.onFailure { err ->
                                            pendingAutoSyncAfterLogin = false
                                            tgSheetStatus = "Ошибка: ${err.message}"
                                        }
                                    }
                                },
                            ) {
                                Text("Войти")
                            }
                        }

                        is TelegramAuthUiState.Error -> {
                            Text(
                                text = state.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                            OutlinedButton(
                                enabled = !tgBusy,
                                onClick = {
                                    scope.launch {
                                        TelegramSyncManager.ensureStarted(context, configStore, interactive = true)
                                    }
                                },
                            ) {
                                Text("Повторить подключение")
                            }
                        }

                        else -> {
                            OutlinedTextField(
                                value = phoneInput,
                                onValueChange = { phoneInput = it },
                                label = { Text("Номер телефона") },
                                placeholder = { Text("+79991234567") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    enabled = !tgBusy && phoneInput.trim().length >= 6,
                                    onClick = {
                                        tgBusy = true
                                        tgSheetStatus = null
                                        pendingAutoSyncAfterLogin = true
                                        scope.launch {
                                            TelegramSyncManager.ensureStarted(context, configStore, interactive = true)
                                            val res = TelegramSyncManager.submitPhoneNumber(phoneInput)
                                            tgBusy = false
                                            res.onFailure { err ->
                                                pendingAutoSyncAfterLogin = false
                                                tgSheetStatus = "Ошибка: ${err.message}"
                                            }
                                        }
                                    },
                                ) {
                                    if (tgBusy) {
                                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                                    } else {
                                        Text("Отправить код")
                                    }
                                }
                                TextButton(
                                    enabled = !tgBusy,
                                    onClick = { showTelegramBackupSheet = false },
                                ) {
                                    Text("Позже")
                                }
                            }
                        }
                    }

                    if (!tgSheetStatus.isNullOrBlank()) {
                        Text(
                            text = tgSheetStatus.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    if (showLocalBackupSheet) {
        val sheetState =
            rememberModalSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            )
        val localFmt = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }
        val localAutoDesc =
            when {
                !cfg.autoBackupEnabled -> "Отключено — фоновые копии не создаются"
                latestAutoBackup != null ->
                    "Последний: ${localFmt.format(Date(latestAutoBackup.timestampMs))} • копий: ${autoBackups.size}"
                else -> "Создаётся тихо раз в 5 дней (хранятся 3 копии)"
            }
        AdaptiveModalBottomSheet(
            onDismissRequest = { showLocalBackupSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Локальный бэкап (.json)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Material3SettingsGroup(
                    horizontalPadding = 0.dp,
                    items =
                        buildList {
                            add(
                                Material3SettingsItem(
                                    icon = MetrolistIcons.Outlined.Download,
                                    title = { Text("Сохранить бэкап в файл") },
                                    description = { Text("Лайки, скробблы ($scrobblesCount), вкус, настройки и ЧС (без токенов)") },
                                    onClick = {
                                        persistInputs()
                                        showLocalBackupSheet = false
                                        exportFileLauncher.launch("volna_backup.json")
                                    },
                                ),
                            )
                            add(
                                Material3SettingsItem(
                                    icon = MetrolistIcons.Outlined.SettingsBackupRestore,
                                    title = { Text("Загрузить бэкап из файла") },
                                    description = { Text("Поддерживаются .json и сжатые .json.gz") },
                                    onClick = {
                                        showLocalBackupSheet = false
                                        importFileLauncher.launch(arrayOf("application/json", "application/gzip", "text/plain", "*/*"))
                                    },
                                ),
                            )
                            add(
                                Material3SettingsItem(
                                    icon = MetrolistIcons.Outlined.ContentCopy,
                                    title = { Text("Скопировать JSON в буфер") },
                                    description = { Text("Быстрый перенос настроек и лайков без токенов") },
                                    onClick = {
                                        persistInputs()
                                        val likedSnapshot = SongLikeState.likedSongIds
                                        scope.launch {
                                            val exported =
                                                withContext(Dispatchers.Default) {
                                                    configStore.exportToJson(
                                                        extraLikedIds = likedSnapshot,
                                                        includeSecrets = false,
                                                    )
                                                }
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                            val clip = ClipData.newPlainText("volna_backup_json", exported)
                                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                                                clip.description.extras =
                                                    android.os.PersistableBundle().apply {
                                                        putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                                                    }
                                            }
                                            cm.setPrimaryClip(clip)
                                            statusMessage = "JSON скопирован в буфер (без токенов)"
                                        }
                                    },
                                ),
                            )
                            add(
                                Material3SettingsItem(
                                    icon = MetrolistIcons.Outlined.Backup,
                                    title = { Text("Тихий автобэкап на устройство") },
                                    description = { Text(localAutoDesc) },
                                    trailingContent = {
                                        ExpressiveSwitch(
                                            checked = cfg.autoBackupEnabled,
                                            onCheckedChange = { enabled ->
                                                configStore.update { it.copy(autoBackupEnabled = enabled) }
                                            },
                                        )
                                    },
                                    onClick = {
                                        configStore.update { it.copy(autoBackupEnabled = !it.autoBackupEnabled) }
                                    },
                                ),
                            )
                            add(
                                Material3SettingsItem(
                                    icon = MetrolistIcons.Outlined.CloudUpload,
                                    title = { Text("Создать локальную копию сейчас") },
                                    description = { Text("Сохранить снапшот в приватную папку приложения") },
                                    trailingContent = { ValuePillBadge("Сейчас") },
                                    onClick = {
                                        persistInputs()
                                        val likedSnapshot = SongLikeState.likedSongIds
                                        scope.launch {
                                            val created =
                                                withContext(Dispatchers.IO) {
                                                    CustomAutoBackupManager.createBackupNow(context, configStore, likedSnapshot)
                                                }
                                            autoBackups = withContext(Dispatchers.IO) { CustomAutoBackupManager.listBackups(context) }
                                            statusMessage =
                                                if (created != null) {
                                                    "Локальная копия создана (${created.fileName})"
                                                } else {
                                                    "Не удалось создать копию"
                                                }
                                        }
                                    },
                                ),
                            )
                            if (latestAutoBackup != null) {
                                add(
                                    Material3SettingsItem(
                                        icon = MetrolistIcons.Outlined.SettingsBackupRestore,
                                        title = { Text("Восстановить из автокопии") },
                                        description = { Text(latestAutoBackup.fileName) },
                                        onClick = {
                                            scope.launch {
                                                val raw = withContext(Dispatchers.IO) { CustomAutoBackupManager.readLatestBackup(context) }
                                                if (raw.isNullOrBlank()) {
                                                    statusMessage = "Локальная автокопия не найдена"
                                                    return@launch
                                                }
                                                showLocalBackupSheet = false
                                                restoreBackupPayload(raw, latestAutoBackup.fileName)
                                            }
                                        },
                                    ),
                                )
                            }
                        },
                )
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    activeOAuthProvider?.let { provider ->
        ServiceOAuthWebViewDialog(
            provider = provider,
            onTokenCaptured = { capturedToken ->
                activeOAuthProvider = null
                when (provider) {
                    OAuthProvider.VK -> {
                        vkInput = capturedToken
                        VkWebSession.invalidateCachedToken()
                        vkProvider.resetFloodCooldown()
                        configStore.update { it.copy(vkToken = capturedToken) }
                        CustomCatalogProvider.triggerBackgroundTasteScan(configStore, force = true)
                        statusMessage = "Вход в ВК выполнен — проверяю аудио…"
                        scope.launch {
                            statusMessage =
                                vkProvider.checkTokenDetailed(capturedToken).fold(
                                    onSuccess = { "VK: $it" },
                                    onFailure = { "VK: ${it.message ?: "ошибка проверки"}" },
                                )
                        }
                    }
                    OAuthProvider.YANDEX -> {
                        yandexInput = capturedToken
                        configStore.update { it.copy(yandexToken = capturedToken) }
                        CustomCatalogProvider.triggerBackgroundTasteScan(configStore, force = true)
                        statusMessage = "Вход в Яндекс выполнен — проверяю подписку Плюс…"
                        scope.launch {
                            val st = yandexProvider.checkPlusStatus(capturedToken)
                            statusMessage =
                                when (st) {
                                    YandexPlusStatus.ACTIVE -> "Яндекс подключён (Плюс активен)"
                                    YandexPlusStatus.NO_PLUS -> "Яндекс подключён (без Плюса — для потока будет VK/YTM)"
                                    else -> "Токен Яндекса сохранён"
                                }
                        }
                    }
                }
            },
            onDismiss = { activeOAuthProvider = null },
        )
    }

    if (showGeminiWebWizard) {
        GeminiApiKeyWebViewDialog(
            onKeyCaptured = { capturedKey ->
                showGeminiWebWizard = false
                applyCapturedGeminiKey(capturedKey, "AI Studio")
            },
            onOpenExternalBrowser = {
                showGeminiWebWizard = false
                waitingGeminiClipboard = true
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(GEMINI_AI_STUDIO_URL))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                    Toast.makeText(
                        context,
                        "Скопируй ключ в браузере и вернись в Volna — он подхватится сам",
                        Toast.LENGTH_LONG,
                    ).show()
                }.onFailure {
                    statusMessage = "Не удалось открыть браузер"
                }
            },
            onDismiss = { showGeminiWebWizard = false },
        )
    }
}

@Composable
fun VolnaFallbackCoverModalSheet(
    configStore: CustomConfigStore,
    onDismiss: () -> Unit,
    onStatusMessage: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cfg by configStore.config.collectAsState()
    val fallbackCoverRev by CustomMascotAssets.fallbackCoverRevision.collectAsState()
    var customCoverPreview by remember { mutableStateOf<ImageBitmap?>(null) }
    var isImportingFallbackCover by remember { mutableStateOf(false) }

    LaunchedEffect(fallbackCoverRev) {
        customCoverPreview =
            withContext(Dispatchers.IO) {
                val file = CustomMascotAssets.latestCustomTrackCoverFile(context) ?: return@withContext null
                runCatching {
                    val opts =
                        BitmapFactory.Options().apply {
                            inJustDecodeBounds = true
                        }
                    BitmapFactory.decodeFile(file.absolutePath, opts)
                    var sample = 1
                    while (maxOf(opts.outWidth, opts.outHeight) / (sample * 2) >= 320) {
                        sample *= 2
                    }
                    BitmapFactory.decodeFile(
                        file.absolutePath,
                        BitmapFactory.Options().apply { inSampleSize = sample },
                    )?.asImageBitmap()
                }.getOrNull()
            }
    }

    val importFallbackCoverLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            isImportingFallbackCover = true
            scope.launch {
                val res = CustomMascotAssets.importCustomTrackCover(context, uri)
                isImportingFallbackCover = false
                res.onSuccess {
                    configStore.update { it.copy(fallbackCoverStyle = FallbackCoverStyle.CUSTOM) }
                    onStatusMessage("Своя обложка для треков установлена")
                }.onFailure { err ->
                    onStatusMessage(err.message ?: "Не удалось загрузить обложку")
                }
            }
        }

    val sheetState =
        rememberModalSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
    val builtInStyles =
        remember {
            listOf(
                FallbackCoverStyle.VOLNA,
                FallbackCoverStyle.MASCOT,
                FallbackCoverStyle.VINYL,
                FallbackCoverStyle.CASSETTE,
                FallbackCoverStyle.SPECTRUM,
                FallbackCoverStyle.MINIMAL,
            )
        }
    AdaptiveModalBottomSheet(
        onDismissRequest = { if (!isImportingFallbackCover) onDismiss() },
        sheetState = sheetState,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Обложка для треков без обложки",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Показывается у треков, для которых сервис не отдал обложку (например, ремиксы из Telegram или VK).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            builtInStyles.chunked(2).forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    rowItems.forEach { style ->
                        val selected = cfg.fallbackCoverStyle == style
                        Surface(
                            onClick = {
                                configStore.update { it.copy(fallbackCoverStyle = style) }
                                onStatusMessage("Обложка: ${style.label}")
                            },
                            shape = RoundedCornerShape(16.dp),
                            color =
                                if (selected) {
                                    MaterialTheme.colorScheme.secondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                },
                            border =
                                if (selected) {
                                    BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                                } else {
                                    BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                                },
                            modifier = Modifier.weight(1f),
                        ) {
                            Column(
                                modifier = Modifier.padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    modifier =
                                        Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(1f)
                                            .clip(RoundedCornerShape(12.dp)),
                                ) {
                                    FallbackCoverPreviewImage(
                                        style = style,
                                        customBitmap = null,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                    if (selected) {
                                        Surface(
                                            shape = RoundedCornerShape(999.dp),
                                            color = MaterialTheme.colorScheme.primary,
                                            contentColor = MaterialTheme.colorScheme.onPrimary,
                                            modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
                                        ) {
                                            Text(
                                                text = "✓",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = style.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color =
                                        if (selected) {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                )
                            }
                        }
                    }
                    if (rowItems.size == 1) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }

            val customSelected = cfg.fallbackCoverStyle == FallbackCoverStyle.CUSTOM
            val hasCustomImg = customCoverPreview != null
            Surface(
                onClick = {
                    if (hasCustomImg) {
                        configStore.update { it.copy(fallbackCoverStyle = FallbackCoverStyle.CUSTOM) }
                        onStatusMessage("Обложка: ${FallbackCoverStyle.CUSTOM.label}")
                    } else if (!isImportingFallbackCover) {
                        importFallbackCoverLauncher.launch(arrayOf("image/*"))
                    }
                },
                shape = RoundedCornerShape(16.dp),
                color =
                    if (customSelected) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    },
                border =
                    if (customSelected) {
                        BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                    } else {
                        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                    },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier =
                            Modifier
                                .size(54.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                    ) {
                        val previewBitmap = customCoverPreview
                        if (previewBitmap != null) {
                            Image(
                                bitmap = previewBitmap,
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Icon(
                                imageVector = MetrolistIcons.Filled.Add,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = FallbackCoverStyle.CUSTOM.label,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color =
                                if (customSelected) {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                        )
                        Text(
                            text =
                                if (hasCustomImg) {
                                    if (customSelected) "Активна • можно заменить фото" else "Нажми, чтобы включить"
                                } else {
                                    "Выбрать любую картинку с устройства"
                                },
                            style = MaterialTheme.typography.bodySmall,
                            color =
                                if (customSelected) {
                                    MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.85f)
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                        )
                    }
                    FilledTonalButton(
                        enabled = !isImportingFallbackCover,
                        onClick = { importFallbackCoverLauncher.launch(arrayOf("image/*")) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text =
                                when {
                                    isImportingFallbackCover -> "Загрузка…"
                                    hasCustomImg -> "Заменить"
                                    else -> "Выбрать"
                                },
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
        }
    }
}

@Composable
fun VolnaThemePresetModalSheet(
    onDismiss: () -> Unit,
    onStatusMessage: (String) -> Unit = {},
) {
    val sheetState =
        rememberModalSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
    val settings = Settings.shared
    val adaptiveEnabled = settings.materialYouEnabled && settings.dynamicTheme
    val pureBlackEnabled = settings.themeMode == ThemeMode.PURE_BLACK
    val currentSeedColor = parseThemeSeedColor(settings.selectedThemeColor)
    val presets = remember { volnaThemePresets() }

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "Темы Volna и AMOLED",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Можно отключить адаптивные цвета под обложку и зафиксировать одну постоянную тему — в том числе чистый чёрный AMOLED.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Адаптивные цвета (под обложку)",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Если выключить — цвета интерфейса остаются постоянными",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    ExpressiveSwitch(
                        checked = adaptiveEnabled,
                        onCheckedChange = { enabled ->
                            settings.materialYouEnabled = enabled
                            settings.dynamicTheme = enabled
                            if (enabled && settings.themePaletteStyle == ThemePaletteStyle.MONOCHROME) {
                                settings.themePaletteStyle = ThemePaletteStyle.TONAL_SPOT
                            }
                            if (!enabled && settings.selectedThemeColor == 0L) {
                                settings.selectedThemeColor = Color(0xFF38BDF8).value.toLong()
                            }
                        },
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Чистый чёрный AMOLED (#000000)",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Абсолютно чёрный фон экономит заряд OLED-экрана",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    ExpressiveSwitch(
                        checked = pureBlackEnabled,
                        onCheckedChange = { on ->
                            settings.themeMode = if (on) ThemeMode.PURE_BLACK else ThemeMode.DARK
                        },
                    )
                }
            }

            Text(
                text = "Готовые фиксированные темы",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            presets.chunked(2).forEach { rowItems ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    rowItems.forEach { preset ->
                        val isSelected =
                            !adaptiveEnabled &&
                                settings.themeMode == preset.themeMode &&
                                settings.themePaletteStyle == preset.paletteStyle &&
                                currentSeedColor == preset.seedColor
                        Surface(
                            onClick = {
                                settings.materialYouEnabled = false
                                settings.dynamicTheme = false
                                settings.themeMode = preset.themeMode
                                settings.themePaletteStyle = preset.paletteStyle
                                settings.selectedThemeColor = preset.seedColor.value.toLong()
                                onStatusMessage("Тема: ${preset.title}")
                            },
                            shape = RoundedCornerShape(16.dp),
                            color =
                                if (isSelected) {
                                    MaterialTheme.colorScheme.secondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                },
                            border =
                                if (isSelected) {
                                    BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                                } else {
                                    BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
                                },
                            modifier = Modifier.weight(1f),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier =
                                        Modifier
                                            .size(34.dp)
                                            .clip(CircleShape)
                                            .background(preset.previewSurface),
                                ) {
                                    Box(
                                        modifier =
                                            Modifier
                                                .size(16.dp)
                                                .clip(CircleShape)
                                                .background(preset.previewAccent),
                                    )
                                }
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(1.dp),
                                ) {
                                    Text(
                                        text = preset.title,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        color =
                                            if (isSelected) {
                                                MaterialTheme.colorScheme.onSecondaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            },
                                    )
                                    Text(
                                        text = preset.subtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        color =
                                            if (isSelected) {
                                                MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                    )
                                }
                            }
                        }
                    }
                    if (rowItems.size == 1) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
        }
    }
}

@Composable
fun TelegramSavedTracksModalSheet(
    configStore: CustomConfigStore,
    onDismiss: () -> Unit,
    onStatusMessage: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cfg by configStore.config.collectAsState()
    val sheetState =
        rememberModalSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
    var scanning by remember { mutableStateOf(true) }
    var scanError by remember { mutableStateOf<String?>(null) }
    var candidates by remember { mutableStateOf<List<TelegramSavedAudioCandidate>>(emptyList()) }
    var editedMeta by remember { mutableStateOf<Map<Long, Pair<String, String>>>(emptyMap()) }
    var editingCandidate by remember { mutableStateOf<TelegramSavedAudioCandidate?>(null) }
    var importingMsgId by remember { mutableStateOf<Long?>(null) }
    var importingAll by remember { mutableStateOf(false) }

    fun reloadSavedAudio() {
        scanning = true
        scanError = null
        scope.launch {
            val res = TelegramSyncManager.scanSavedMessagesAudioTracks(context, configStore)
            scanning = false
            res.onSuccess { list ->
                candidates = list
            }.onFailure { err ->
                scanError = err.message ?: "Не удалось просканировать «Избранное»"
            }
        }
    }

    LaunchedEffect(Unit) {
        reloadSavedAudio()
    }

    fun formatDuration(sec: Long?): String {
        if (sec == null || sec <= 0L) return ""
        val m = sec / 60L
        val s = sec % 60L
        return "%d:%02d".format(Locale.US, m, s)
    }

    AdaptiveModalBottomSheet(
        onDismissRequest = { if (!importingAll && importingMsgId == null) onDismiss() },
        sheetState = sheetState,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Треки из «Избранного» TG",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                IconButton(
                    enabled = !scanning && !importingAll && importingMsgId == null,
                    onClick = ::reloadSavedAudio,
                ) {
                    Icon(
                        imageVector = MetrolistIcons.Outlined.Refresh,
                        contentDescription = "Обновить",
                    )
                }
            }
            Text(
                text = "Показаны только аудио-треки (без голосовых), ещё не добавленные из Telegram. Можно поправить название (✎) и добавить в лайки (+).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            when {
                scanning -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(vertical = 12.dp),
                    ) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                        Text("Сканирую «Избранное»…", style = MaterialTheme.typography.bodySmall)
                    }
                }

                !scanError.isNullOrBlank() -> {
                    Text(
                        text = scanError.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                candidates.isEmpty() -> {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "Новых треков в «Избранном» не найдено. Перешли туда любой аудиофайл/ремикс и нажми обновить.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(14.dp),
                        )
                    }
                }

                else -> {
                    if (candidates.size > 1) {
                        Button(
                            enabled = !importingAll && importingMsgId == null,
                            onClick = {
                                importingAll = true
                                scope.launch {
                                    var addedCount = 0
                                    val snapshotList = candidates.toList()
                                    for (cand in snapshotList) {
                                        importingMsgId = cand.messageId
                                        val (art, ttl) = editedMeta[cand.messageId] ?: (cand.artist to cand.title)
                                        val res =
                                            TelegramSyncManager.importSavedAudioTrack(
                                                context = context,
                                                configStore = configStore,
                                                candidate = cand,
                                                customArtist = art,
                                                customTitle = ttl,
                                                deleteFromSavedMessages = cfg.telegramDeleteImportedAudio,
                                            )
                                        if (res.isSuccess) {
                                            addedCount += 1
                                            candidates = candidates.filterNot { it.messageId == cand.messageId }
                                        }
                                    }
                                    importingMsgId = null
                                    importingAll = false
                                    onStatusMessage("Добавлено в лайки из Telegram: $addedCount")
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (importingAll) "Добавляю…" else "Добавить все (${candidates.size})")
                        }
                    }

                    candidates.forEach { cand ->
                        val (dispArtist, dispTitle) = editedMeta[cand.messageId] ?: (cand.artist to cand.title)
                        val isBusyRow = importingMsgId == cand.messageId
                        val sizeMb =
                            if (cand.fileSizeBytes > 0L) {
                                String.format(Locale.US, "%.1f МБ", cand.fileSizeBytes / (1024.0 * 1024.0))
                            } else {
                                ""
                            }
                        val durStr = formatDuration(cand.durationSec)
                        val metaLine =
                            listOfNotNull(
                                dispArtist.takeIf { it.isNotBlank() },
                                durStr.takeIf { it.isNotBlank() },
                                sizeMb.takeIf { it.isNotBlank() },
                            ).joinToString(" • ")

                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = dispTitle,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (metaLine.isNotBlank()) {
                                        Text(
                                            text = metaLine,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                IconButton(
                                    enabled = !importingAll && importingMsgId == null,
                                    onClick = { editingCandidate = cand },
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        imageVector = MetrolistIcons.Outlined.Edit,
                                        contentDescription = "Изменить название",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                if (isBusyRow) {
                                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(22.dp))
                                } else {
                                    IconButton(
                                        enabled = !importingAll && importingMsgId == null,
                                        onClick = {
                                            importingMsgId = cand.messageId
                                            scope.launch {
                                                val res =
                                                    TelegramSyncManager.importSavedAudioTrack(
                                                        context = context,
                                                        configStore = configStore,
                                                        candidate = cand,
                                                        customArtist = dispArtist,
                                                        customTitle = dispTitle,
                                                        deleteFromSavedMessages = cfg.telegramDeleteImportedAudio,
                                                    )
                                                importingMsgId = null
                                                res.onSuccess {
                                                    candidates = candidates.filterNot { it.messageId == cand.messageId }
                                                    onStatusMessage("Добавлено в лайки: $dispArtist — $dispTitle")
                                                }.onFailure { err ->
                                                    onStatusMessage("Ошибка: ${err.message}")
                                                }
                                            }
                                        },
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(
                                            imageVector = MetrolistIcons.Filled.Add,
                                            contentDescription = "Добавить в лайки",
                                            tint = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }
    }

    editingCandidate?.let { editTarget ->
        val currentPair = editedMeta[editTarget.messageId] ?: (editTarget.artist to editTarget.title)
        var artistDraft by remember(editTarget.messageId) { mutableStateOf(currentPair.first) }
        var titleDraft by remember(editTarget.messageId) { mutableStateOf(currentPair.second) }
        Dialog(onDismissRequest = { editingCandidate = null }) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth().widthIn(max = 380.dp),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "Изменить название трека",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    OutlinedTextField(
                        value = artistDraft,
                        onValueChange = { artistDraft = it },
                        label = { Text("Исполнитель") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = titleDraft,
                        onValueChange = { titleDraft = it },
                        label = { Text("Название трека") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = { editingCandidate = null }) {
                            Text("Отмена")
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = {
                                editedMeta =
                                    editedMeta + (
                                        editTarget.messageId to (
                                            artistDraft.trim().ifBlank { editTarget.artist } to
                                                titleDraft.trim().ifBlank { editTarget.title }
                                            )
                                        )
                                editingCandidate = null
                            },
                        ) {
                            Text("Сохранить")
                        }
                    }
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun GeminiApiKeyWebViewDialog(
    onKeyCaptured: (String) -> Unit,
    onOpenExternalBrowser: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var loadProgress by remember { mutableIntStateOf(10) }
    var statusNote by remember { mutableStateOf("Войди в Google и нажми «Create API key» → «Copy» — ключ подхватится сам") }
    var delivered by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    fun deliverIfKey(raw: String?): Boolean {
        if (delivered) return true
        val key = extractGeminiApiKey(raw) ?: return false
        delivered = true
        webViewRef?.stopLoading()
        onKeyCaptured(key)
        return true
    }

    fun scanPageAndClipboard(manual: Boolean) {
        if (delivered) return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
        if (deliverIfKey(clip)) return

        val wv = webViewRef
        if (wv != null) {
            wv.evaluateJavascript(
                "(function(){try{var t=(document.body&&document.body.innerText)||'';var m=t.match(/AIza[0-9A-Za-z_-]{35}/);if(m)return m[0];var ins=document.querySelectorAll('input,textarea,code,pre');for(var i=0;i<ins.length;i++){var v=ins[i].value||ins[i].textContent||'';var m2=v.match(/AIza[0-9A-Za-z_-]{35}/);if(m2)return m2[0];}}catch(e){}return '';})()",
            ) { result ->
                if (!deliverIfKey(result) && manual) {
                    statusNote = "Ключ пока не найден. Нажми «Create API key» → «Copy» или открой «В браузере»."
                }
            }
        } else if (manual) {
            statusNote = "Ключ в буфере пока не найден"
        }
    }

    LaunchedEffect(Unit) {
        while (!delivered) {
            delay(1_800L)
            if (!delivered) scanPageAndClipboard(manual = false)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize().padding(top = 24.dp),
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Ключ Gemini (AI Studio)",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = statusNote,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = MetrolistIcons.Outlined.Close,
                            contentDescription = "Закрыть",
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = { scanPageAndClipboard(manual = true) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text("Забрать ключ", style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(
                        onClick = onOpenExternalBrowser,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text("В браузере", style = MaterialTheme.typography.labelMedium)
                    }
                }

                if (loadProgress in 1..99) {
                    LinearProgressIndicator(
                        progress = { loadProgress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams =
                                ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                )
                            settings.apply {
                                javaScriptEnabled = true
                                domStorageEnabled = true
                                databaseEnabled = true
                                allowFileAccess = false
                                allowContentAccess = false
                                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                useWideViewPort = true
                                loadWithOverviewMode = true
                                javaScriptCanOpenWindowsAutomatically = true
                                userAgentString = FALLBACK_MOBILE_CHROME_UA
                            }
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            webChromeClient =
                                object : WebChromeClient() {
                                    override fun onProgressChanged(
                                        view: WebView?,
                                        newProgress: Int,
                                    ) {
                                        loadProgress = newProgress
                                    }
                                }
                            webViewClient =
                                object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(
                                        view: WebView?,
                                        request: WebResourceRequest?,
                                    ): Boolean {
                                        val u = request?.url?.toString() ?: return true
                                        return !isAllowedGeminiStudioUrl(u)
                                    }

                                    override fun onPageFinished(
                                        view: WebView?,
                                        url: String?,
                                    ) {
                                        loadProgress = 100
                                        val lower = url.orEmpty().lowercase(Locale.US)
                                        if (lower.contains("disallowed_useragent") || lower.contains("accounts.google.com/v3/signin/rejected")) {
                                            statusNote = "Google ограничил вход во встроенном окне — нажми «В браузере», скопируй ключ и вернись"
                                        } else {
                                            scanPageAndClipboard(manual = false)
                                        }
                                    }
                                }
                            webViewRef = this
                            loadUrl(GEMINI_AI_STUDIO_URL)
                        }
                    },
                    onRelease = { webView ->
                        if (webViewRef === webView) webViewRef = null
                        runCatching {
                            webView.stopLoading()
                            webView.loadUrl("about:blank")
                            webView.removeAllViews()
                            webView.destroy()
                        }
                    },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            }
        }
    }
}

private data class SearchAiPlaylistState(
    val isLoading: Boolean = true,
    val result: AiPlaylistResult? = null,
    val errorText: String? = null,
)

private object SearchAiPlaylistStore {
    private const val MAX_CACHED_QUERIES = 12
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val activeJobs = LinkedHashMap<String, Job>()
    private val _states = MutableStateFlow<Map<String, SearchAiPlaylistState>>(emptyMap())
    val states: StateFlow<Map<String, SearchAiPlaylistState>> = _states.asStateFlow()

    fun keyFor(query: String): String = query.trim().lowercase(Locale.getDefault())

    fun ensureLoaded(
        query: String,
        aiWaveEngine: AiWaveEngine,
        forceReload: Boolean = false,
    ) {
        val key = keyFor(query)
        if (key.isBlank()) return
        synchronized(lock) {
            val existing = _states.value[key]
            val runningJob = activeJobs[key]
            if (!forceReload && existing != null && (existing.result != null || (existing.isLoading && runningJob?.isActive == true))) {
                return
            }
            runningJob?.cancel()
            updateLocked(
                key,
                SearchAiPlaylistState(
                    isLoading = true,
                    result = if (forceReload) null else existing?.result,
                    errorText = null,
                ),
            )
            val job =
                scope.launch {
                    aiWaveEngine
                        .generateCustomPlaylist(
                            requestText = query,
                            onPartialReady = { partial ->
                                if (partial.isNotEmpty()) {
                                    synchronized(lock) {
                                        val cur = _states.value[key] ?: SearchAiPlaylistState()
                                        updateLocked(
                                            key,
                                            cur.copy(
                                                result = AiPlaylistResult(query = query, songs = partial),
                                                errorText = null,
                                            ),
                                        )
                                    }
                                }
                            },
                        ).onSuccess { built ->
                            synchronized(lock) {
                                val cur = _states.value[key] ?: SearchAiPlaylistState()
                                updateLocked(key, cur.copy(isLoading = false, result = built, errorText = null))
                            }
                        }.onFailure { err ->
                            synchronized(lock) {
                                val cur = _states.value[key] ?: SearchAiPlaylistState()
                                val msg = if (cur.result == null) (err.message ?: "Не удалось собрать подборку") else null
                                updateLocked(key, cur.copy(isLoading = false, errorText = msg))
                            }
                        }
                }
            activeJobs[key] = job
        }
    }

    private fun updateLocked(
        key: String,
        state: SearchAiPlaylistState,
    ) {
        val next = LinkedHashMap(_states.value)
        next.remove(key)
        next[key] = state
        while (next.size > MAX_CACHED_QUERIES) {
            val oldest = next.keys.firstOrNull() ?: break
            if (activeJobs[oldest]?.isActive == true) break
            next.remove(oldest)
            activeJobs.remove(oldest)
        }
        _states.value = next
    }
}

@Composable
fun SearchAiPlaylistCard(
    query: String,
    aiWaveEngine: AiWaveEngine,
    onPlaySongs: (List<SongItem>, Int, String) -> Unit,
    onEnqueueSongs: (List<SongItem>) -> Unit,
    onSaveToLibrary: ((String, List<SongItem>) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val allStates by SearchAiPlaylistStore.states.collectAsState()
    val stateKey = remember(query) { SearchAiPlaylistStore.keyFor(query) }
    val state = allStates[stateKey] ?: SearchAiPlaylistState()
    val isLoading = state.isLoading
    val result = state.result
    val errorText = state.errorText

    LaunchedEffect(stateKey) {
        SearchAiPlaylistStore.ensureLoaded(query = query, aiWaveEngine = aiWaveEngine, forceReload = false)
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)),
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = MetrolistIcons.Outlined.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = "ИИ-подборка: «$query»",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (isLoading && result != null) {
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(14.dp))
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            when {
                isLoading && result == null -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                        Text("Подбираю треки…", style = MaterialTheme.typography.bodySmall)
                    }
                }

                errorText != null && result == null -> {
                    Text(
                        text = errorText.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                result != null -> {
                    val readyResult = result
                    val songs = readyResult.songs
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Button(
                            onClick = { onPlaySongs(songs, 0, readyResult.query) },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        ) {
                            Icon(MetrolistIcons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Играть (${songs.size})")
                        }
                        OutlinedButton(
                            onClick = { onEnqueueSongs(songs) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text("В очередь")
                        }
                        if (onSaveToLibrary != null) {
                            OutlinedButton(
                                onClick = { onSaveToLibrary(readyResult.query, songs) },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text("В плейлисты")
                            }
                        }
                        if (!isLoading) {
                            TextButton(
                                onClick = {
                                    SearchAiPlaylistStore.ensureLoaded(
                                        query = query,
                                        aiWaveEngine = aiWaveEngine,
                                        forceReload = true,
                                    )
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            ) {
                                Text("Обновить")
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    LazyColumn(
                        modifier = Modifier.fillMaxWidth().height(260.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        itemsIndexed(songs, key = { _, item -> item.id }) { index, song ->
                            val artistText = song.artists.joinToString(", ") { it.name }
                            Row(
                                modifier =
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { onPlaySongs(songs, index, readyResult.query) }
                                        .padding(vertical = 4.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${index + 1}.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.width(26.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = song.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (artistText.isNotBlank()) {
                                        Text(
                                            text = artistText,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
