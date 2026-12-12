package com.metrolist.android.custom

import android.content.Context
import android.os.Build
import android.util.Log
import com.metrolist.android.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

sealed class TelegramAuthUiState {
    data object Idle : TelegramAuthUiState()

    data object Initializing : TelegramAuthUiState()

    data object WaitPhone : TelegramAuthUiState()

    data class WaitCode(
        val phoneNumber: String,
    ) : TelegramAuthUiState()

    data class WaitPassword(
        val hint: String?,
    ) : TelegramAuthUiState()

    data class Authorized(
        val profile: TelegramUserProfile,
    ) : TelegramAuthUiState()

    data class Error(
        val message: String,
    ) : TelegramAuthUiState()
}

data class TelegramUserProfile(
    val userId: Long,
    val displayName: String,
    val username: String,
    val phoneNumber: String,
    val avatarPath: String?,
)

data class TelegramBackupUploadResult(
    val fileName: String,
    val sizeBytes: Int,
)

data class TelegramBackupDownloadResult(
    val fileName: String,
    val rawJson: String,
    val messageDateSec: Int,
)

/**
 * TDLib-клиент для входа в личный аккаунт Telegram и синхронизации бэкапа Volna
 * через «Избранное» (Saved Messages) без сторонних ботов.
 */
object TelegramSyncManager {
    private const val TAG = "TelegramSyncManager"
    private const val BACKUP_HASHTAG = "#volna_backup"
    private const val LEGACY_HASHTAG = "#metrolist_backup"
    private const val FILE_PREFIX = "volna_backup_"
    private const val LEGACY_FILE_PREFIX = "metrolist_backup_"
    private const val REQUEST_TIMEOUT_MS = 35_000L
    private const val SEND_TIMEOUT_MS = 45_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clientMutex = Mutex()
    private val updates =
        MutableSharedFlow<TdApi.Object>(
            extraBufferCapacity = 512,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var configStoreRef: CustomConfigStore? = null

    @Volatile
    private var client: Client? = null

    @Volatile
    private var clientGeneration = 0

    @Volatile
    private var isInteractiveLoginFlow = false

    private val _authState = MutableStateFlow<TelegramAuthUiState>(TelegramAuthUiState.Idle)
    val authState: StateFlow<TelegramAuthUiState> = _authState.asStateFlow()

    private val _profile = MutableStateFlow<TelegramUserProfile?>(null)
    val profile: StateFlow<TelegramUserProfile?> = _profile.asStateFlow()

    val isAuthorized: Boolean
        get() = _authState.value is TelegramAuthUiState.Authorized

    fun isConfiguredInBuild(): Boolean = BuildConfig.TG_API_ID > 0 && BuildConfig.TG_API_HASH.isNotBlank()

    /**
     * Инициализация при старте приложения: восстанавливает профиль из кэша и
     * тихо поднимает TDLib только если ранее уже была активная сессия на диске.
     */
    fun initOnStartup(
        context: Context,
        configStore: CustomConfigStore,
    ) {
        appContext = context.applicationContext
        configStoreRef = configStore
        val cfg = configStore.current
        if (cfg.telegramUserId != 0L && cfg.telegramDisplayName.isNotBlank()) {
            _profile.value =
                TelegramUserProfile(
                    userId = cfg.telegramUserId,
                    displayName = cfg.telegramDisplayName,
                    username = cfg.telegramUsername,
                    phoneNumber = "",
                    avatarPath = cfg.telegramAvatarPath.takeIf { it.isNotBlank() && File(it).exists() },
                )
        }
        val dbDir = File(File(context.applicationContext.filesDir, "tdlib"), "db")
        val hasExistingSession = dbDir.exists() && (dbDir.listFiles()?.isNotEmpty() == true)
        if (hasExistingSession && isConfiguredInBuild()) {
            scope.launch {
                runCatching { ensureStarted(context, configStore, interactive = false) }
                    .onFailure { Log.w(TAG, "TDLib auto-connect failed: ${it.message}") }
            }
        }
    }

    suspend fun ensureStarted(
        context: Context,
        configStore: CustomConfigStore,
        interactive: Boolean = true,
    ): Result<Unit> =
        clientMutex.withLock {
            appContext = context.applicationContext
            configStoreRef = configStore
            if (interactive) {
                isInteractiveLoginFlow = true
            }
            if (!isConfiguredInBuild()) {
                val msg = "Ключи Telegram API не встроены в эту сборку"
                _authState.value = TelegramAuthUiState.Error(msg)
                return@withLock Result.failure(IllegalStateException(msg))
            }
            if (client != null && _authState.value !is TelegramAuthUiState.Idle && _authState.value !is TelegramAuthUiState.Error) {
                return@withLock Result.success(Unit)
            }
            runCatching {
                _authState.value = TelegramAuthUiState.Initializing
                runCatching { Client.execute(TdApi.SetLogVerbosityLevel(1)) }
                val gen = ++clientGeneration
                client =
                    Client.create(
                        { obj -> handleUpdate(gen, obj) },
                        { err -> Log.w(TAG, "TDLib update error: ${err.message}") },
                        { err -> Log.w(TAG, "TDLib default error: ${err.message}") },
                    )
                Unit
            }.onFailure { err ->
                Log.e(TAG, "Failed to create TDLib client", err)
                _authState.value = TelegramAuthUiState.Error(err.message ?: "Ошибка запуска Telegram")
            }
        }

    suspend fun submitPhoneNumber(phone: String): Result<Unit> =
        runCatching {
            val clean = phone.trim()
            require(clean.length >= 6) { "Укажи корректный номер телефона с кодом страны (например, +7...)" }
            isInteractiveLoginFlow = true
            val readyState =
                withTimeoutOrNull(15_000L) {
                    _authState.first {
                        it is TelegramAuthUiState.WaitPhone ||
                            it is TelegramAuthUiState.Authorized ||
                            it is TelegramAuthUiState.Error
                    }
                } ?: error("Telegram ещё инициализируется — попробуй ещё раз")
            if (readyState is TelegramAuthUiState.Error) {
                error(readyState.message)
            }
            if (readyState is TelegramAuthUiState.Authorized) {
                return@runCatching
            }
            send<TdApi.Ok>(
                TdApi.SetAuthenticationPhoneNumber(
                    clean,
                    TdApi.PhoneNumberAuthenticationSettings(),
                ),
            )
            Unit
        }

    suspend fun submitCode(code: String): Result<Unit> =
        runCatching {
            val clean = code.trim()
            require(clean.length >= 4) { "Введи код подтверждения из Telegram" }
            send<TdApi.Ok>(TdApi.CheckAuthenticationCode(clean))
            Unit
        }

    suspend fun resendCode(): Result<Unit> =
        runCatching {
            send<TdApi.Ok>(TdApi.ResendAuthenticationCode(null))
            Unit
        }

    suspend fun submitPassword(password: String): Result<Unit> =
        runCatching {
            require(password.isNotEmpty()) { "Введи облачный пароль (2FA)" }
            send<TdApi.Ok>(TdApi.CheckAuthenticationPassword(password))
            Unit
        }

    suspend fun logout(
        context: Context,
        configStore: CustomConfigStore,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                runCatching { send<TdApi.Ok>(TdApi.LogOut()) }
                runCatching { send<TdApi.Ok>(TdApi.Close()) }
                delay(300)
                clientMutex.withLock {
                    client = null
                    clientGeneration++
                    isInteractiveLoginFlow = false
                    _profile.value = null
                    _authState.value = TelegramAuthUiState.Idle
                }
                File(context.applicationContext.filesDir, "tdlib").deleteRecursively()
                configStore.update {
                    it.copy(
                        localAccountName = "Локальный профиль",
                        telegramUserId = 0L,
                        telegramDisplayName = "",
                        telegramUsername = "",
                        telegramAvatarPath = "",
                    )
                }
                Unit
            }
        }

    /**
     * Загружает сжатый `.json.gz` бэкап в «Избранное» (Saved Messages) текущего аккаунта.
     */
    suspend fun uploadBackupToSavedMessages(
        context: Context,
        configStore: CustomConfigStore,
        jsonPayload: String,
        likesCount: Int,
        scrobblesCount: Int,
        includesTokens: Boolean,
    ): Result<TelegramBackupUploadResult> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensureAuthorizedOrWait(context, configStore)
                val chatId = resolveSavedMessagesChatId()
                val compressed = gzipBytes(jsonPayload.toByteArray(Charsets.UTF_8))
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val fileName = "${FILE_PREFIX}${stamp}.json.gz"
                val tempDir = File(context.applicationContext.cacheDir, "tg_backup_out").apply { mkdirs() }
                val staleCutoff = System.currentTimeMillis() - 60L * 60L * 1_000L
                tempDir.listFiles()?.filter { it.isFile && it.lastModified() < staleCutoff }?.forEach {
                    runCatching { it.delete() }
                }
                val tempFile = File(tempDir, fileName)
                tempFile.writeBytes(compressed)

                val humanDate = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date())
                val caption =
                    buildString {
                        append("Volna v${BuildConfig.VERSION_NAME} • $humanDate\n")
                        append("Лайков: $likesCount • Скробблов: $scrobblesCount")
                        if (includesTokens) append(" • с токенами")
                        append("\n$BACKUP_HASHTAG")
                    }

                val content =
                    TdApi.InputMessageDocument(
                        TdApi.InputFileLocal(tempFile.absolutePath),
                        null,
                        true,
                        TdApi.FormattedText(caption, emptyArray()),
                    )

                val subscribed = CompletableDeferred<Unit>()
                val pendingMessageId = CompletableDeferred<Long>()
                val outcome =
                    coroutineScope {
                        val waiter =
                            async {
                                withTimeoutOrNull(SEND_TIMEOUT_MS) {
                                    updates.onSubscription { subscribed.complete(Unit) }.first { upd ->
                                        val pid = pendingMessageId.await()
                                        (upd is TdApi.UpdateMessageSendSucceeded && upd.oldMessageId == pid) ||
                                            (upd is TdApi.UpdateMessageSendFailed && upd.oldMessageId == pid)
                                    }
                                }
                            }
                        subscribed.await()
                        val sentMsg = send<TdApi.Message>(TdApi.SendMessage(chatId, null, null, null, null, content))
                        pendingMessageId.complete(sentMsg.id)
                        waiter.await()
                    }
                when (outcome) {
                    is TdApi.UpdateMessageSendFailed -> {
                        runCatching { tempFile.delete() }
                        error("Ошибка Telegram (${outcome.error.code}): ${outcome.error.message}")
                    }
                    is TdApi.UpdateMessageSendSucceeded -> {
                        runCatching { tempFile.delete() }
                        TelegramBackupUploadResult(fileName = fileName, sizeBytes = compressed.size)
                    }
                    else -> {
                        // Сообщение остаётся в очереди TDLib — не удаляем tempFile до следующей сессии
                        TelegramBackupUploadResult(fileName = fileName, sizeBytes = compressed.size)
                    }
                }
            }
        }

    /**
     * Ищет и скачивает самый свежий бэкап `#volna_backup` (или `#metrolist_backup`) из «Избранного».
     */
    suspend fun downloadLatestBackupFromSavedMessages(
        context: Context,
        configStore: CustomConfigStore,
    ): Result<TelegramBackupDownloadResult> =
        withContext(Dispatchers.IO) {
            runCatching {
                ensureAuthorizedOrWait(context, configStore)
                val chatId = resolveSavedMessagesChatId()
                runCatching { send<TdApi.Ok>(TdApi.OpenChat(chatId)) }

                val found =
                    findLatestBackupMessage(chatId, BACKUP_HASHTAG)
                        ?: findLatestBackupMessage(chatId, LEGACY_HASHTAG)
                        ?: findLatestBackupMessage(chatId, "")
                        ?: error("Бэкап Volna в «Избранном» не найден")

                val doc =
                    (found.content as? TdApi.MessageDocument)?.document
                        ?: error("Последнее сообщение не содержит файл бэкапа")
                val fileId = doc.document.id
                val downloaded = send<TdApi.File>(TdApi.DownloadFile(fileId, 16, 0, 0, true))
                val localPath =
                    downloaded.local?.path?.takeIf { it.isNotBlank() && File(it).exists() }
                        ?: error("Не удалось скачать файл бэкапа из Telegram")

                val bytes = File(localPath).readBytes()
                val rawJson = decodeBackupBytes(bytes)
                require(rawJson.trimStart().startsWith("{")) {
                    "Файл в «Избранном» не является JSON-бэкапом Volna"
                }
                TelegramBackupDownloadResult(
                    fileName = doc.fileName.ifBlank { "volna_backup.json.gz" },
                    rawJson = rawJson,
                    messageDateSec = found.date,
                )
            }
        }

    fun decodeBackupBytes(bytes: ByteArray): String {
        val isGzip = bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
        return if (isGzip) {
            GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes().toString(Charsets.UTF_8) }
        } else {
            bytes.toString(Charsets.UTF_8)
        }
    }

    private fun gzipBytes(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    private suspend fun findLatestBackupMessage(
        chatId: Long,
        query: String,
    ): TdApi.Message? {
        val result =
            runCatching {
                send<TdApi.FoundChatMessages>(
                    TdApi.SearchChatMessages(
                        chatId,
                        null,
                        query,
                        null,
                        0L,
                        0,
                        25,
                        TdApi.SearchMessagesFilterDocument(),
                    ),
                )
            }.getOrNull() ?: return null

        return result.messages
            .orEmpty()
            .filter { msg ->
                val doc = (msg.content as? TdApi.MessageDocument) ?: return@filter false
                val fileName = doc.document.fileName.lowercase(Locale.US)
                val caption = doc.caption?.text.orEmpty()
                fileName.startsWith(FILE_PREFIX) ||
                    fileName.startsWith(LEGACY_FILE_PREFIX) ||
                    caption.contains(BACKUP_HASHTAG, ignoreCase = true) ||
                    caption.contains(LEGACY_HASHTAG, ignoreCase = true)
            }.maxByOrNull { it.date }
    }

    private suspend fun resolveSavedMessagesChatId(): Long {
        val me = send<TdApi.User>(TdApi.GetMe())
        val chat = send<TdApi.Chat>(TdApi.CreatePrivateChat(me.id, false))
        return chat.id
    }

    private suspend fun ensureAuthorizedOrWait(
        context: Context,
        configStore: CustomConfigStore,
    ) {
        if (!isAuthorized) {
            ensureStarted(context, configStore, interactive = false).getOrThrow()
            val ready =
                withTimeoutOrNull(12_000L) {
                    _authState.first {
                        it is TelegramAuthUiState.Authorized ||
                            it is TelegramAuthUiState.WaitPhone ||
                            it is TelegramAuthUiState.Error
                    }
                }
            if (ready !is TelegramAuthUiState.Authorized) {
                error("Сначала войди в аккаунт Telegram")
            }
        }
    }

    private fun handleUpdate(
        generation: Int,
        update: TdApi.Object,
    ) {
        if (generation != clientGeneration) return
        updates.tryEmit(update)
        if (update is TdApi.UpdateAuthorizationState) {
            handleAuthorizationState(generation, update.authorizationState)
        }
    }

    private fun handleAuthorizationState(
        generation: Int,
        state: TdApi.AuthorizationState,
    ) {
        if (generation != clientGeneration) return
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                scope.launch { sendTdlibParameters() }
            }
            is TdApi.AuthorizationStateWaitPhoneNumber -> {
                _authState.value = TelegramAuthUiState.WaitPhone
            }
            is TdApi.AuthorizationStateWaitCode -> {
                _authState.value = TelegramAuthUiState.WaitCode(state.codeInfo.phoneNumber.orEmpty())
            }
            is TdApi.AuthorizationStateWaitPassword -> {
                _authState.value = TelegramAuthUiState.WaitPassword(state.passwordHint?.takeIf { it.isNotBlank() })
            }
            is TdApi.AuthorizationStateReady -> {
                scope.launch { loadCurrentProfile() }
            }
            is TdApi.AuthorizationStateLoggingOut,
            is TdApi.AuthorizationStateClosing,
            -> {
                _authState.value = TelegramAuthUiState.Initializing
            }
            is TdApi.AuthorizationStateClosed -> {
                client = null
                _profile.value = null
                _authState.value = TelegramAuthUiState.Idle
            }
            else -> Unit
        }
    }

    private suspend fun sendTdlibParameters() {
        val ctx = appContext ?: return
        val base = File(ctx.filesDir, "tdlib")
        val params =
            TdApi.SetTdlibParameters().apply {
                useTestDc = false
                databaseDirectory = File(base, "db").absolutePath
                filesDirectory = File(base, "files").absolutePath
                databaseEncryptionKey = ByteArray(0)
                useFileDatabase = true
                useChatInfoDatabase = true
                useMessageDatabase = true
                useSecretChats = false
                apiId = BuildConfig.TG_API_ID
                apiHash = BuildConfig.TG_API_HASH
                systemLanguageCode = Locale.getDefault().toLanguageTag().ifBlank { "ru" }
                deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
                systemVersion = "Android ${Build.VERSION.RELEASE}"
                applicationVersion = BuildConfig.VERSION_NAME
            }
        runCatching { send<TdApi.Ok>(params) }
            .onFailure { err ->
                Log.e(TAG, "SetTdlibParameters failed: ${err.message}")
                _authState.value = TelegramAuthUiState.Error(err.message ?: "Ошибка инициализации Telegram")
            }
    }

    private suspend fun loadCurrentProfile() {
        runCatching {
            val user = send<TdApi.User>(TdApi.GetMe())
            val fullName = listOf(user.firstName, user.lastName).filter { !it.isNullOrBlank() }.joinToString(" ").trim()
            val username =
                user.usernames?.editableUsername?.takeIf { it.isNotBlank() }
                    ?: user.usernames?.activeUsernames?.firstOrNull().orEmpty()
            val avatarPath =
                user.profilePhoto?.small?.let { small ->
                    runCatching {
                        val existing = small.local?.path?.takeIf { it.isNotBlank() && File(it).exists() }
                        if (existing != null) {
                            existing
                        } else {
                            val dl = send<TdApi.File>(TdApi.DownloadFile(small.id, 16, 0, 0, true))
                            dl.local?.path?.takeIf { it.isNotBlank() && File(it).exists() }
                        }
                    }.getOrNull()
                }
            val prof =
                TelegramUserProfile(
                    userId = user.id,
                    displayName = fullName.ifBlank { username.ifBlank { "Telegram" } },
                    username = username,
                    phoneNumber = user.phoneNumber.orEmpty(),
                    avatarPath = avatarPath,
                )
            _profile.value = prof
            _authState.value = TelegramAuthUiState.Authorized(prof)
            configStoreRef?.update { cfg ->
                cfg.copy(
                    localAccountName = prof.displayName,
                    telegramUserId = prof.userId,
                    telegramDisplayName = prof.displayName,
                    telegramUsername = prof.username,
                    telegramAvatarPath = prof.avatarPath.orEmpty(),
                    telegramBackupEnabled = if (isInteractiveLoginFlow) true else cfg.telegramBackupEnabled,
                )
            }
            isInteractiveLoginFlow = false
        }.onFailure { err ->
            Log.w(TAG, "Failed to load Telegram profile: ${err.message}")
        }
    }

    private suspend fun <T : TdApi.Object> send(function: TdApi.Function<T>): T {
        val active = client ?: error("Telegram-клиент не запущен")
        return withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                active.send(function) { result ->
                    if (!cont.isActive) return@send
                    if (result is TdApi.Error) {
                        cont.resumeWithException(IllegalStateException("${result.message} (${result.code})"))
                    } else {
                        @Suppress("UNCHECKED_CAST")
                        cont.resume(result as T)
                    }
                }
            }
        } ?: error("Превышено время ожидания ответа Telegram")
    }
}
