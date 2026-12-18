package com.pocketalbums.backup

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.LruCache
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private const val CHANNEL_TITLE = "StillRoom Backup"
internal const val CHANNEL_DESCRIPTION = "StillRoom v1 backup archive. Keep this channel private."
private const val TRIP_DESCRIPTION = "StillRoom shared trip album."
private const val TRIP_PREFIX = "StillRoom Trip: "
private const val FILE_GROUP_DESCRIPTION = "StillRoom private file group."
internal fun matchesDescription(actual: String, expected: String) =
    actual == expected || actual == expected.replaceFirst("StillRoom", "Pocket Albums")
private const val FILE_GROUP_PREFIX = "StillRoom Files: "

internal data class AppTelegramGroup(val id: Long, val name: String, val fileGroup: Boolean, val owned: Boolean)
internal data class StorageDiscovery(val channels: List<TdApi.Chat>, val groups: List<AppTelegramGroup>)

internal fun storageGroupName(title: String) = title
    .removePrefix(TRIP_PREFIX).removePrefix(FILE_GROUP_PREFIX)
    .removePrefix("Pocket Albums Trip: ").removePrefix("Pocket Albums Files: ").ifBlank { title }
    .let(::channelLabel)

private val oldBrand = Regex("""(?i)\bPocket\s*Albums?\b""")
internal fun channelLabel(title: String) = title.replace(oldBrand, "StillRoom")
private const val CAPTION_PREFIX = "StillRoom/1\n"
internal fun backupPayload(caption: String): String? = when {
    caption.startsWith(CAPTION_PREFIX) -> caption.removePrefix(CAPTION_PREFIX)
    caption.startsWith("PocketAlbums/1\n") -> caption.removePrefix("PocketAlbums/1\n")
    else -> null
}

class TelegramError(
    val code: Int, val detail: String, private val retryAfter: Double = 0.0,
    val confirmedSendFailure: Boolean = false,
) : Exception(detail) {
    val rateLimited get() = code == 429 || retryAfter > 0 ||
        detail.startsWith("FLOOD_WAIT") || detail.startsWith("FLOOD_PREMIUM_WAIT") || detail.startsWith("SLOWMODE_WAIT")
    val waitMillis get(): Long {
        val seconds = Regex("(?:retry after |FLOOD_WAIT_|FLOOD_PREMIUM_WAIT_|SLOWMODE_WAIT_)([0-9]+)", RegexOption.IGNORE_CASE)
            .find(detail)?.groupValues?.get(1)?.toLongOrNull()
        return (maxOf(seconds ?: 0, kotlin.math.ceil(retryAfter).toLong()).takeIf { it > 0 }
            ?: 60L).coerceAtMost(Long.MAX_VALUE / 1_000 - 1).plus(1) * 1_000
    }
}

internal fun thumbnailSweepDue(last: Long, now: Long): Boolean =
    last <= 0L || last > now || now - last >= 7L * 86_400_000

internal fun TelegramError.isMessageMissing(): Boolean =
    !rateLimited && code in listOf(400, 404) &&
        (detail.contains("message not found", true) || detail == "MESSAGE_ID_INVALID")

class TelegramStorage(private val context: Context, private val secrets: DeviceSecrets) {
    @Volatile private var client: Client? = null
    private val auth = MutableStateFlow<TdApi.AuthorizationState?>(null)
    val authorization = auth.asStateFlow()
    private val online = MutableStateFlow(false)
    private val sendUpdates = LruCache<Pair<Long, Long>, TdApi.Update>(256)
    private val sendingTrips = LruCache<Long, Long>(64)
    private val albumIdentifiers by lazy { context.getSharedPreferences("backup-album-identifiers", Context.MODE_PRIVATE) }
    private val appChatIds = ConcurrentHashMap.newKeySet<Long>()
    private val updates = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    suspend fun start() = withContext(Dispatchers.IO) {
        synchronized(this@TelegramStorage) {
            if (client != null && auth.value !is TdApi.AuthorizationStateClosed) return@synchronized
            val creds = secrets.credentials() ?: return@synchronized
            Client.execute(TdApi.SetLogVerbosityLevel(0))
            auth.value = null
            online.value = false
            client = Client.create({ update ->
                when (update) {
                    is TdApi.UpdateConnectionState -> online.value = update.state is TdApi.ConnectionStateReady
                    is TdApi.UpdateAuthorizationState -> auth.value = update.authorizationState
                    is TdApi.UpdateFile -> {
                        val file = update.file
                        downloadProgress[file.id]?.let { progress ->
                            val fraction = when {
                                file.local.isDownloadingCompleted -> 1f
                                file.size > 0 -> {
                                    val percent = (100.0 * file.local.downloadedSize / file.size).toInt().coerceIn(0, 99)
                                    percent / 100f
                                }
                                else -> null
                            }
                            progress.value = DocumentProgress(file.local.downloadedSize, fraction)
                        }
                    }
                    is TdApi.UpdateNewChat -> if (update.chat.type is TdApi.ChatTypeSupergroup) appChatIds.add(update.chat.id)
                    is TdApi.UpdateDeleteMessages -> if (!secrets.changingApi.value && update.isPermanent && !update.fromCache) {
                        updates.launch {
                            val app = context as BackupApplication
                            for (ids in update.messageIds.toList().chunked(500)) {
                                app.database.protection().deleted(update.chatId, ids)
                            }
                        }
                    }
                    is TdApi.UpdateMessageSendSucceeded -> if (tracksSend(update.message)) {
                        sendUpdates.put(update.message.chatId to update.oldMessageId, update)
                    }
                    is TdApi.UpdateMessageSendFailed -> if (tracksSend(update.message)) {
                        sendUpdates.put(update.message.chatId to update.oldMessageId, update)
                    }
                }
            }, null, null)
        }
        val state = auth.value ?: withTimeout(20_000) { auth.first { it != null } }
        if (state is TdApi.AuthorizationStateWaitTdlibParameters) configure()
    }

    private val configureLock = kotlinx.coroutines.sync.Mutex()

    private suspend fun configure() {
        configureLock.lock()
        try {
            if (auth.value !is TdApi.AuthorizationStateWaitTdlibParameters) return
            val creds = secrets.credentials() ?: return
            val directory = File(context.noBackupFilesDir, "telegram").apply { mkdirs() }
            val dbDir = File(directory, "db")
            request(TdApi.SetTdlibParameters().apply {
                databaseDirectory = dbDir.path
                filesDirectory = File(directory, "files").path
                databaseEncryptionKey = secrets.databaseKey()
                useFileDatabase = true
                useChatInfoDatabase = true
                useMessageDatabase = true
                useSecretChats = false
                apiId = creds.id
                apiHash = creds.hash
                systemLanguageCode = Locale.getDefault().language.ifBlank { "en" }
                deviceModel = Build.MODEL
                systemVersion = Build.VERSION.RELEASE
                applicationVersion = "StillRoom ${BuildConfig.VERSION_NAME}"
            })
            withTimeout(20_000) { auth.first { it !is TdApi.AuthorizationStateWaitTdlibParameters } }
        } finally {
            configureLock.unlock()
        }
    }

    suspend fun submit(input: String) {
        when (auth.value) {
            is TdApi.AuthorizationStateWaitPhoneNumber -> request(TdApi.SetAuthenticationPhoneNumber(input.trim(), null))
            is TdApi.AuthorizationStateWaitCode -> request(TdApi.CheckAuthenticationCode(input.trim()))
            is TdApi.AuthorizationStateWaitPassword -> request(TdApi.CheckAuthenticationPassword(input))
            is TdApi.AuthorizationStateWaitEmailAddress -> request(TdApi.SetAuthenticationEmailAddress(input.trim()))
            is TdApi.AuthorizationStateWaitEmailCode -> request(TdApi.CheckAuthenticationEmailCode(TdApi.EmailAddressAuthenticationCode(input.trim())))
            else -> error("Telegram is not asking for credentials right now")
        }
    }

    suspend fun closeBeforeSignIn() {
        if (auth.value is TdApi.AuthorizationStateClosed) return
        if (auth.value !is TdApi.AuthorizationStateWaitPhoneNumber &&
            auth.value !is TdApi.AuthorizationStateWaitTdlibParameters)
            throw ItemProblem("Wait for the phone number screen.")
        request(TdApi.Close())
        withTimeout(20_000) { auth.first { it is TdApi.AuthorizationStateClosed } }
    }

    suspend fun logOut() {
        if (auth.value !is TdApi.AuthorizationStateReady) throw ItemProblem("Reconnect to Telegram before signing out.")
        request(TdApi.LogOut())
        withTimeout(30_000) { auth.first { it is TdApi.AuthorizationStateClosed } }
        sendUpdates.evictAll()
        sendingTrips.evictAll()
        appChatIds.clear()
        viewerLock.withLock { sweptChats.clear() }
    }

    suspend fun account(): TdApi.User = request(TdApi.GetMe())

    suspend fun createChannel(channelTitle: String = CHANNEL_TITLE): TdApi.Chat {
        return request(TdApi.CreateNewSupergroupChat().apply {
            title = channelTitle
            isChannel = true
            description = CHANNEL_DESCRIPTION
            messageAutoDeleteTime = 0
        })
    }

    private suspend fun discoverChatIds(): Set<Long> {
        val ids = linkedSetOf<Long>()
        for (list in listOf(TdApi.ChatListMain(), TdApi.ChatListArchive())) {
            while (true) {
                try {
                    request(TdApi.LoadChats(list, 100))
                } catch (error: TelegramError) {
                    if (error.code != 404) throw error
                    break
                }
            }
        }
        ids += appChatIds
        return ids
    }

    private val discoveryLock = Mutex()
    private val hydrationLock = Mutex()

    // Without saved messages the chat list can still be loading after a cold start.
    private suspend fun knownChat(id: Long): TdApi.Chat {
        try {
            return request(TdApi.GetChat(id))
        } catch (e: TelegramError) {
            if (e.rateLimited || e.code !in listOf(400, 404)) throw e
        }
        return hydrationLock.withLock {
            if (id !in appChatIds) discoverChatIds()
            request(TdApi.GetChat(id))
        }
    }

    suspend fun findChannels(): List<TdApi.Chat> = discoverStorage(groups = false).channels

    internal suspend fun discoverStorage(groups: Boolean = true, channels: Boolean = true): StorageDiscovery = discoveryLock.withLock {
        // Android can be online while Telegram is still synchronizing its chat lists.
        kotlinx.coroutines.withTimeoutOrNull(8_000) { online.first { it } }
        for (attempt in 0..2) {
            try {
                val result = scanStorage(groups, channels)
                if (attempt > 0 || result.channels.isNotEmpty() || result.groups.isNotEmpty()) return@withLock result
            } catch (error: TelegramError) {
                if (error.rateLimited || error.code !in 500..599 || attempt == 2) throw error
            } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
                if (attempt > 0) throw error
            }
            delay(1500L * (attempt + 1))
        }
        error("Telegram discovery exhausted")
    }

    private suspend fun scanStorage(groups: Boolean, channels: Boolean): StorageDiscovery {
        val candidates = mutableListOf<TdApi.Chat>()
        val found = mutableListOf<AppTelegramGroup>()
        for (id in discoverChatIds()) {
            try {
                val chat = request(TdApi.GetChat(id))
                val type = chat.type as? TdApi.ChatTypeSupergroup ?: continue
                if (type.isChannel) {
                    if (channels && isBackupChannel(chat)) candidates.add(chat)
                    continue
                }
                if (!groups) continue
                val info = request(TdApi.GetSupergroup(type.supergroupId))
                if (info.usernames?.activeUsernames?.isNotEmpty() == true) continue
                val member = info.status
                if (member !is TdApi.ChatMemberStatusCreator && member !is TdApi.ChatMemberStatusAdministrator &&
                    member !is TdApi.ChatMemberStatusMember) continue
                val details = request(TdApi.GetSupergroupFullInfo(type.supergroupId))
                val files = when {
                    matchesDescription(details.description, FILE_GROUP_DESCRIPTION) -> true
                    matchesDescription(details.description, TRIP_DESCRIPTION) -> false
                    else -> continue
                }
                val (_, owner) = privateGroup(id, requireOwner = false, fileGroup = files)
                found.add(AppTelegramGroup(id, storageGroupName(chat.title), files, owner))
            } catch (_: ItemProblem) {
                continue
            } catch (error: TelegramError) {
                if (error.rateLimited || error.code !in setOf(400, 403, 404)) throw error
            }
        }
        return StorageDiscovery(candidates.sortedBy { it.title }, found.sortedBy { it.name })
    }

    suspend fun createTripGroup(name: String, fileGroup: Boolean = false): TdApi.Chat =
        request(TdApi.CreateNewSupergroupChat().apply {
            title = (if (fileGroup) FILE_GROUP_PREFIX else TRIP_PREFIX) + name
            description = if (fileGroup) FILE_GROUP_DESCRIPTION else TRIP_DESCRIPTION
            isChannel = false
            messageAutoDeleteTime = 0
        })

    suspend fun tripGroup(id: Long, requireOwner: Boolean): TdApi.Chat =
        privateGroup(id, requireOwner, fileGroup = false).first

    suspend fun removeOutgoingTripMessage(chatId: Long, messageId: Long): String? {
        tripGroup(chatId, requireOwner = false)
        val entry = message(chatId, messageId) ?: return null
        val content = entry.content
        if (!entry.isOutgoing || entry.sendingState != null ||
            (content !is TdApi.MessageDocument && content !is TdApi.MessagePhoto && content !is TdApi.MessageVideo)) {
            throw ItemProblem("Only your own shared trip items can be removed here.")
        }
        if (!request(TdApi.GetMessageProperties(chatId, messageId)).canBeDeletedForAllUsers) {
            throw ItemProblem("Telegram doesn’t allow removing this item for everyone.")
        }
        request(TdApi.DeleteMessages(chatId, longArrayOf(messageId), true))
        return (content as? TdApi.MessageDocument)?.document?.document?.remote?.uniqueId
    }

    suspend fun validateAppGroup(id: Long, requireOwner: Boolean, fileGroup: Boolean) {
        privateGroup(id, requireOwner, fileGroup)
    }

    private suspend fun privateGroup(id: Long, requireOwner: Boolean, fileGroup: Boolean): Pair<TdApi.Chat, Boolean> {
        val chat = knownChat(id)
        val group = chat.type as? TdApi.ChatTypeSupergroup
            ?: throw ItemProblem("This Telegram group is unavailable.")
        if (group.isChannel || (fileGroup && chat.messageAutoDeleteTime != 0)) {
            throw ItemProblem("This group must be private with auto-delete off for file storage.")
        }
        val info = request(TdApi.GetSupergroup(group.supergroupId))
        val details = request(TdApi.GetSupergroupFullInfo(group.supergroupId))
        val member = info.status
        val owner = member is TdApi.ChatMemberStatusCreator && member.isMember
        if (info.usernames?.activeUsernames?.isNotEmpty() == true ||
            !matchesDescription(details.description, if (fileGroup) FILE_GROUP_DESCRIPTION else TRIP_DESCRIPTION) ||
            (!owner && (requireOwner || (member !is TdApi.ChatMemberStatusMember &&
                member !is TdApi.ChatMemberStatusAdministrator)))) {
            throw ItemProblem("This group must be private and accessible to your Telegram account.")
        }
        return chat to owner
    }

    suspend fun prepareTripGroup(id: Long) {
        val chat = tripGroup(id, requireOwner = true)
        val group = chat.type as TdApi.ChatTypeSupergroup
        val info = request(TdApi.GetSupergroupFullInfo(group.supergroupId))
        if (info.linkedChatId != 0L || request(TdApi.GetSupergroup(group.supergroupId)).isForum) {
            throw ItemProblem("Use a private trip group without topics or a linked channel to hide earlier posts.")
        }
        if (info.isAllHistoryAvailable) request(TdApi.ToggleSupergroupIsAllHistoryAvailable(group.supergroupId, false))
    }

    suspend fun tripInvite(id: Long): String {
        prepareTripGroup(id)
        val expiry = (System.currentTimeMillis() / 1000L + 7 * 86_400L).toInt()
        return request(TdApi.CreateChatInviteLink(id, "StillRoom trip", expiry, 0, true)).inviteLink
    }

    fun trackTripCopies(chatId: Long) {
        sendingTrips.put(chatId, SystemClock.elapsedRealtime() + 30 * 60_000L)
    }

    private fun tracksSend(message: TdApi.Message): Boolean =
        backupMetadata(message) != null || (sendingTrips.get(message.chatId) ?: 0L) > SystemClock.elapsedRealtime()

    @Synchronized
    private fun backupAlbumIdentifier(albumKey: String): String {
        val id = albumIdentifiers.getString(albumKey, null) ?: UUID.randomUUID().toString().also {
            check(albumIdentifiers.edit().putString(albumKey, it).commit()) { "Could not save the backup folder identifier" }
        }
        return if (albumKey.startsWith("saf:")) "saf:cloud:$id" else "cloud:$id"
    }

    suspend fun validatedChat(id: Long): TdApi.Chat {
        val chat = knownChat(id)
        if (!isBackupChannel(chat)) throw ItemProblem("Choose a private StillRoom backup channel with posting access and auto-delete disabled.")
        return chat
    }

    private suspend fun isBackupChannel(chat: TdApi.Chat): Boolean {
        val type = chat.type as? TdApi.ChatTypeSupergroup ?: return false
        if (!type.isChannel || chat.messageAutoDeleteTime != 0) return false
        val channel = request(TdApi.GetSupergroup(type.supergroupId))
        val status = channel.status
        if (status !is TdApi.ChatMemberStatusCreator &&
            (status !is TdApi.ChatMemberStatusAdministrator || !status.rights.canPostMessages)) return false
        if (channel.usernames?.activeUsernames?.isNotEmpty() == true) return false
        val info = request(TdApi.GetSupergroupFullInfo(type.supergroupId))
        return matchesDescription(info.description, CHANNEL_DESCRIPTION) && info.memberCount <= 2 && info.linkedChatId == 0L
    }

    suspend fun copyDocument(target: Long, origin: Long, messageId: Long, removeCaption: Boolean = false): TdApi.Message? =
        request(TdApi.ForwardMessages(target, null, origin, longArrayOf(messageId), null, true, removeCaption))
            .messages.firstOrNull()

    suspend fun findDocumentCopies(chatId: Long, mediaId: String): List<TdApi.Message> =
        request(TdApi.SearchChatMessages(chatId, null, mediaId, null, 0, 0, 20,
            TdApi.SearchMessagesFilterDocument())).messages.toList()

    suspend fun send(chatId: Long, item: MediaItem, file: File, preview: Preview?): TdApi.Message {
        val content = TdApi.InputMessageDocument().apply {
            document = TdApi.InputDocument(
                TdApi.InputFileLocal(file.path),
                preview?.let { TdApi.InputThumbnail(TdApi.InputFileLocal(it.file.path), it.width, it.height) },
                true,
            )
            caption = TdApi.FormattedText(encodeBackup(item, backupAlbumIdentifier(item.albumKey)), emptyArray())
        }
        return request(TdApi.SendMessage().apply {
            this.chatId = chatId
            inputMessageContent = content
        })
    }

    suspend fun sendResult(chatId: Long, messageId: Long): TdApi.Message? {
        when (val update = sendUpdates.remove(chatId to messageId)) {
            is TdApi.UpdateMessageSendSucceeded -> return update.message
            is TdApi.UpdateMessageSendFailed -> {
                val failed = update.message.sendingState as? TdApi.MessageSendingStateFailed
                throw TelegramError(update.error.code, update.error.message, failed?.retryAfter ?: 0.0,
                        confirmedSendFailure = true)
            }
        }
        val message = try {
            message(chatId, messageId)
        } catch (e: TelegramError) {
            // A temporary ID can expire on restart. Let the worker look up the final message.
            if (e.rateLimited || e.code != 404) throw e
            null
        } ?: return null
        val failed = message.sendingState as? TdApi.MessageSendingStateFailed
        if (failed != null) throw TelegramError(failed.error.code, failed.error.message, failed.retryAfter, confirmedSendFailure = true)
        return message
    }

    suspend fun message(chatId: Long, messageId: Long): TdApi.Message? {
        if (chatId !in appChatIds) knownChat(chatId)
        return try {
            request(TdApi.GetMessage(chatId, messageId))
        } catch (error: TelegramError) {
            if (error.isMessageMissing()) null else throw error
        }
    }

    suspend fun history(chatId: Long, before: Long = 0, limit: Int = 50): List<TdApi.Message> =
        request(TdApi.GetChatHistory(chatId, before, 0, limit, false)).messages.toList()

    // Optional hints only. A cache miss must never authorize re-uploading a file.
    suspend fun cachedHistory(chatId: Long, limit: Int = 50): List<TdApi.Message> =
        request(TdApi.GetChatHistory(chatId, 0, 0, limit, true)).messages.toList()

    // TDLib keeps downloaded thumbnails separately from our own offline WebP files.
    private val thumbnailLock = Mutex()

    suspend fun readThumbnail(id: Int, timeout: Long): android.graphics.Bitmap? = thumbnailLock.withLock {
        val file = download(id, timeout)
        try {
            android.graphics.BitmapFactory.decodeFile(file.path)
        } finally {
            // The returned bitmap owns its pixels. Only discard TDLib's temporary copy.
            withContext(NonCancellable) {
                runCatching { request(TdApi.DeleteFile(id), 5_000) }
            }
        }
    }

    suspend fun cleanThumbnailCache() = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences("telegram-storage", Context.MODE_PRIVATE)
        val last = prefs.getLong("thumbnailSweep", 0L)
        if (!thumbnailSweepDue(last, System.currentTimeMillis())) return@withContext
        thumbnailLock.withLock {
            request(TdApi.OptimizeStorage(0, 0, 0, 60, arrayOf(TdApi.FileTypeThumbnail()),
                longArrayOf(), longArrayOf(), true, 0), 120_000)
            prefs.edit().putLong("thumbnailSweep", System.currentTimeMillis()).apply()

        }
    }

    private val viewerLock = Mutex()
    private val readers = mutableMapOf<Int, Int>()
    private data class DocumentProgress(val bytes: Long = -1, val fraction: Float? = null)
    private val downloadProgress = ConcurrentHashMap<Int, MutableStateFlow<DocumentProgress>>()
    private val sweptChats = mutableSetOf<Long>()

    // Recover cached originals from older builds and from a process killed before cleanup.
    suspend fun clearUnusedDocuments(chatId: Long) = viewerLock.withLock {
        if (chatId in sweptChats || readers.isNotEmpty()) return@withLock
        request(TdApi.OptimizeStorage(0, 0, 0, 0, arrayOf(TdApi.FileTypeDocument()),
            longArrayOf(chatId), longArrayOf(), false, 0))
        sweptChats.add(chatId)
    }

    suspend fun <T> withTemporaryDocument(
        chatId: Long, fileId: Int, onProgress: ((Float?) -> Unit)? = null, use: suspend (File) -> T,
    ): T {
        clearUnusedDocuments(chatId)
        val progress = viewerLock.withLock {
            readers[fileId] = (readers[fileId] ?: 0) + 1
            downloadProgress.getOrPut(fileId) { MutableStateFlow(DocumentProgress()) }
        }
        try {
            val file = coroutineScope {
                val observer = onProgress?.let { report ->
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        progress.map { it.fraction }.distinctUntilChanged().collect { report(it) }
                    }
                }
                val transfer = async { download(fileId, Long.MAX_VALUE) }
                val inactivity = async {
                    var lastBytes = -1L
                    while (true) {
                        lastBytes = withTimeout(900_000) { progress.first { it.bytes > lastBytes }.bytes }
                    }
                }
                try {
                    select {
                        transfer.onAwait { it }
                        inactivity.onAwait { error("Download monitor ended unexpectedly") }
                    }
                } finally {
                    observer?.cancel()
                    inactivity.cancel()
                    transfer.cancel()
                }
            }
            return use(file)
        } finally {
            withContext(NonCancellable) {
                viewerLock.withLock {
                    val remaining = readers.getValue(fileId) - 1
                    if (remaining > 0) readers[fileId] = remaining else {
                        readers.remove(fileId)
                        downloadProgress.remove(fileId)
                        runCatching { request(TdApi.CancelDownloadFile(fileId, false), 5_000) }
                        runCatching { request(TdApi.DeleteFile(fileId), 5_000) }
                            .onFailure { sweptChats.remove(chatId) }
                    }
                }
            }
        }
    }

    suspend fun download(fileId: Int, timeout: Long = 900_000): File {
        val file = request(TdApi.DownloadFile(fileId, 16, 0, 0, true), timeout)
        if (!file.local.isDownloadingCompleted) throw ItemProblem("Telegram has not finished downloading the file")
        return File(file.local.path).also {
            if (!it.isFile) throw ItemProblem("The downloaded file could not be opened")
        }
    }

    suspend fun requireReady(): Boolean {
        if (secrets.changingApi.value) return false
        start()
        if (client == null) return false
        return withTimeout(20_000) {
            authorization.first { state ->
                state != null && state !is TdApi.AuthorizationStateWaitTdlibParameters
            } is TdApi.AuthorizationStateReady
        }
    }

    private suspend inline fun <reified T : TdApi.Object> request(
        function: TdApi.Function<T>, timeout: Long = 30_000,
    ): T = withTimeout(timeout) {
        suspendCancellableCoroutine { pending ->
            val nativeClient = client
            if (nativeClient == null) {
                pending.resumeWithException(IllegalStateException("Telegram is not connected"))
                return@suspendCancellableCoroutine
            }
            nativeClient.send(function) { result ->
                when (result) {
                    is TdApi.Error -> {
                        val failure = TelegramError(result.code, result.message)
                        if (failure.rateLimited || result.code == 401 || result.message.startsWith("API_ID_")) {
                            val kind = when {
                                result.message.startsWith("API_ID_") -> "API credentials rejected"
                                failure.rateLimited -> "Rate limit"
                                else -> "Authorization rejected"
                            }
                            context.getSharedPreferences("telegram-health", Context.MODE_PRIVATE).edit()
                                .putString("event", kind).putLong("time", System.currentTimeMillis()).apply()
                        }
                        pending.resumeWithException(failure)
                    }
                    is T -> pending.resume(result)
                    else -> pending.resumeWithException(IllegalStateException("Unexpected Telegram response"))
                }
            }
        }
    }
}

data class BackupMetadata(
    val id: String, val capturedAt: Long?, val captureSource: String,
    val albumKey: String, val album: String, val mime: String, val sha256: String,
)

fun backupMetadata(message: TdApi.Message): BackupMetadata? {
    val document = message.content as? TdApi.MessageDocument ?: return null
    val caption = document.caption.text
    val payload = backupPayload(caption) ?: return null
    return runCatching {
        val json = JSONObject(payload)
        val hash = json.getString("sha")
        require(hash.matches(Regex("[0-9a-f]{64}")))
        BackupMetadata(
            UUID.fromString(json.getString("id")).toString(),
            json.optLong("at").takeIf { !json.isNull("at") },
            json.getString("date"),
            json.getString("key"),
            json.getString("album"),
            json.getString("mime"),
            hash,
        )
    }.getOrNull()
}

private fun encodeBackup(item: MediaItem, albumId: String): String = CAPTION_PREFIX + JSONObject().apply {
    put("id", item.id)
    put("at", item.capturedAt ?: JSONObject.NULL)
    put("date", item.captureSource)
    put("key", albumId)
    val group = if (albumId.startsWith("saf:")) "Restored files" else "Restored media"
    put("album", group)
    put("mime", item.mime.take(70))
    put("sha", checkNotNull(item.sha256))
}.toString()
