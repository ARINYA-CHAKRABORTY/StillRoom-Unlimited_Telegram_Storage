package com.pocketalbums.backup

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.DocumentsContract
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.room.withTransaction
import kotlinx.coroutines.sync.withLock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.togetherWith
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.insertSeparators
import androidx.paging.map
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.TdApi

private data class ViewerTarget(val id: String, val item: MediaItem? = null)

class MainActivity : ComponentActivity() {
    private val app get() = application as BackupApplication
    private val handler = Handler(Looper.getMainLooper())
    private var mediaRevision by mutableIntStateOf(0)
    private val enqueueScan = Runnable {
        mediaRevision++
        BackupWork.scan(app)
    }
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            handler.removeCallbacks(enqueueScan)
            handler.postDelayed(enqueueScan, 2_000)
        }
    }
    private var mediaAccess by mutableStateOf(MediaAccess.NONE)
    private var originalAccess by mutableStateOf(false)
    private val mediaPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshPermissions()
        BackupWork.scan(app)
    }
    private val originalPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshPermissions()
        BackupWork.scan(app)
    }
    private val trash = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
        BackupWork.scan(app)
    }
    private var pickedFolderKey by mutableStateOf<String?>(null)

    private fun pickedDocuments(uris: List<Uri>) {
        if (uris.isEmpty()) return
        lifecycleScope.launch {
            var rejected = 0
            for (uri in uris) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    val key = app.mediaLibrary.grantDocuments(uri)
                    if (DocumentsContract.isTreeUri(uri)) pickedFolderKey = key
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    rejected++
                }
            }
            if (uris.any { !DocumentsContract.isTreeUri(it) }) BackupWork.scan(app)
            if (rejected > 0) Toast.makeText(this@MainActivity, "Couldn’t open $rejected of your picks",
                Toast.LENGTH_LONG).show()
        }
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        if (it != null) pickedDocuments(listOf(it))
    }
    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments(), ::pickedDocuments)
    private var fileGroupPick: String? = null
    private val pickGroupFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val groupId = fileGroupPick
        fileGroupPick = null
        if (groupId == null || uris.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            try {
                val destination = app.catalog.destination() ?: throw ItemProblem("Connect your Telegram backup first.")
                val permitted = uris.distinct().filter { uri ->
                    try {
                        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        true
                    } catch (_: SecurityException) {
                        false
                    }
                }
                val queued = app.mediaLibrary.queueGroupDocuments(groupId, permitted)
                if (queued > 0) {
                    BackupWork.drain(app, destination.wifiOnly)
                    TripShareWorker.onFileReady(app, groupId, destination.wifiOnly)
                }
                val unavailable = uris.distinct().size - queued
                val message = if (queued == 0) "Could not access the selected files."
                    else "$queued files selected for the group" + if (unavailable > 0) " · $unavailable unavailable" else ""
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Toast.makeText(this@MainActivity, (error as? ItemProblem)?.message ?: "Could not add the selected files.",
                    Toast.LENGTH_LONG).show()
            }
        }
    }

    private var exporting by mutableStateOf(false)

    private fun chooseFile(item: MediaItem) {
        if (exporting) return
        exportItem = item.id
        export.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = item.mime.takeUnless { it.endsWith("/*") } ?: "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, item.filename)
        })
    }

    private fun chooseGroupFile(group: Trip, file: GroupFile) {
        if (!group.fileGroup || group.chatId == null) return
        chooseTelegramFile("groupfile:${group.id}:${file.messageId}", file)
    }

    private fun chooseTelegramFile(source: String, file: GroupFile) {
        if (exporting) return
        exportItem = source
        export.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = file.mime.takeUnless { it.isBlank() || it.endsWith("/*") } ?: "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, file.name)
        })
    }

    private var externalPreviewId: String? = null
    private val temporaryPreviews get() = File(cacheDir, "document-previews")
    private val openDocumentPreview = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        externalPreviewId = null
    }

    private suspend fun openGroupDocument(group: Trip, file: GroupFile) {
        if (externalPreviewId != null) return
        val id = java.util.UUID.randomUUID().toString()
        val directory = File(temporaryPreviews, id)
        val filename = file.name.substringAfterLast('/').substringAfterLast('\\')
            .filterNot { it.isISOControl() }.take(160).takeUnless { it.isBlank() || it == "." || it == ".." } ?: "Document"
        val output = File(directory, filename)
        var handedOff = false
        try {
            withContext(Dispatchers.IO) {
                if (!directory.mkdirs()) throw IOException("Could not prepare the preview")
                output.outputStream().use { copyTelegramFile("groupfile:${group.id}:${file.messageId}", it) }
            }
            val uri = FileProvider.getUriForFile(this, "$packageName.previews", output)
            val mime = file.mime.takeUnless { it.isBlank() || it.endsWith("/*") || it == "application/octet-stream" }
                ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(filename.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                clipData = android.content.ClipData.newRawUri(filename, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            externalPreviewId = id
            openDocumentPreview.launch(Intent.createChooser(intent, "Open document"))
            handedOff = true
        } finally {
            if (!handedOff) {
                externalPreviewId = null
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { directory.deleteRecursively() }
            }
        }
    }

    private fun chooseArchive(album: Album? = null, trip: Trip? = null) {
        if (exporting) return
        exportItem = if (trip != null) "tripzip:${trip.id}" else "zip:" + album?.key.orEmpty()
        export.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, "StillRoom - " + (trip?.name ?: album?.label ?: "All backups") + ".zip")
        })
    }

    private val exportNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private var exportItem: String? = null
    private val export = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val source = exportItem
        exportItem = null
        val target = result.data?.data
        if (result.resultCode == RESULT_OK && source != null && target != null) {
            if (source.startsWith("zip:") || source.startsWith("tripzip:")) {
                lifecycleScope.launch {
                    try {
                        val tripId = source.takeIf { it.startsWith("tripzip:") }?.removePrefix("tripzip:")
                        val flags = Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                            (if (tripId != null) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0)
                        contentResolver.takePersistableUriPermission(target, flags)
                        val previousJob = tripId?.let { app.database.trips().trip(it)?.zipJobId }
                            ?.let { app.database.exports().job(it) }
                        app.exports.create(target, if (tripId == null) source.removePrefix("zip:").ifEmpty { null } else null, tripId)
                        previousJob?.let {
                            runCatching { contentResolver.releasePersistableUriPermission(Uri.parse(it.target),
                                Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                        }
                        if (Build.VERSION.SDK_INT >= 33 &&
                            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                        ) runCatching { exportNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (problem: Exception) {
                        withContext(Dispatchers.IO) {
                            runCatching { contentResolver.releasePersistableUriPermission(target, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
                            runCatching { contentResolver.releasePersistableUriPermission(target, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                        }
                        Toast.makeText(this@MainActivity, if (problem is ItemProblem) problem.message
                            else "Choose another place to save your ZIP.", Toast.LENGTH_LONG).show()
                    }
                }
                return@registerForActivityResult
            }
            exporting = true
            lifecycleScope.launch {
                val saved = withContext(Dispatchers.IO) {
                    try {
                        val destination = app.catalog.destination() ?: throw IOException("Missing channel")
                        val output = contentResolver.openOutputStream(target, "wt") ?: throw IOException("Missing target")
                        output.use {
                            if (source.startsWith("groupfile:") || source.startsWith("channelfile:")) copyTelegramFile(source, it)
                            else {
                                val media = app.catalog.item(source) ?: throw IOException("Missing item")
                                copyOriginal(destination, media, it)
                            }
                        }
                        true
                    } catch (_: TimeoutCancellationException) {
                        false
                    } catch (_: IOException) {
                        false
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                }
                exporting = false
                Toast.makeText(this@MainActivity, if (saved) "Export saved" else "The ZIP didn’t finish. You may find an incomplete file where you saved it.",
                    Toast.LENGTH_LONG).show()
            }
        }
    }

    private suspend fun copyTelegramFile(source: String, output: OutputStream) {
        app.protection.requireAccount()
        val target = source.substringAfter(':').substringBefore(':')
        val messageId = source.substringAfterLast(':').toLongOrNull() ?: throw IOException("Missing file")
        val fromChannel = source.startsWith("channelfile:")
        val chatId = if (fromChannel) {
            val id = target.toLongOrNull() ?: throw IOException("Missing backup channel")
            app.telegram.validatedChat(id)
            id
        } else {
            val id = app.database.trips().trip(target)?.takeIf { it.fileGroup }?.chatId ?: throw IOException("Missing file group")
            app.telegram.validateAppGroup(id, requireOwner = false, fileGroup = true)
            id
        }
        val message = app.telegram.message(chatId, messageId)
        if (fromChannel && (message == null || backupMetadata(message) == null)) throw IOException("Missing backup file")
        val file = (message?.content as? TdApi.MessageDocument)?.document?.document
            ?: throw IOException("Missing file")
        app.telegram.withTemporaryDocument(chatId, file.id) { local -> local.inputStream().use { copyBytes(it, output) } }
    }

    private suspend fun copyOriginal(destination: Destination, media: MediaItem,
        output: OutputStream) {
        if (media.sourceUri != null && app.mediaLibrary.currentRevision(media) == media.revision) {
            contentResolver.openInputStream(Uri.parse(media.sourceUri))?.use { copyBytes(it, output) }
                ?: throw IOException("Missing source")
            return
        }
        if (!app.telegram.requireReady() || app.telegram.account().id != destination.accountId) {
            throw IOException("Reconnect to Telegram")
        }
        app.protection.withOriginal(media, destination.chatId) { file ->
            file.inputStream().use { copyBytes(it, output) }
        }
    }

    private suspend fun copyBytes(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(128 * 1024)
        while (true) {
            coroutineContext.ensureActive()
            val count = input.read(buffer)
            if (count < 0) return
            output.write(buffer, 0, count)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        exportItem = savedInstanceState?.getString("exportItem")
        fileGroupPick = savedInstanceState?.getString("fileGroupPick")
        externalPreviewId = savedInstanceState?.getString("externalPreviewId")
        val openPreview = externalPreviewId
        lifecycleScope.launch(Dispatchers.IO) {
            val cutoff = System.currentTimeMillis() - 60 * 60 * 1000
            temporaryPreviews.listFiles()?.filter { it.name != openPreview && it.lastModified() < cutoff }
                ?.forEach { it.deleteRecursively() }
        }
        lifecycleScope.launch {
            app.mediaLibrary.cleanSkippedThumbnails()
            app.transferLock.withLock { app.mediaLibrary.cleanInterruptedFiles() }
        }
        val transparent = android.graphics.Color.TRANSPARENT
        enableEdgeToEdge(SystemBarStyle.dark(transparent), SystemBarStyle.dark(transparent))
        BackupWork.install(app)
        val preferences = getSharedPreferences("appearance", MODE_PRIVATE)
        setContent {
            var appearance by remember {
                mutableStateOf(Appearance.entries.firstOrNull { it.name == preferences.getString("mode", null) }
                    ?: Appearance.SYSTEM)
            }
            PocketAlbumsTheme(appearance) {
                PocketAlbums(appearance) { next ->
                    appearance = next
                    preferences.edit().putString("mode", next.name).apply()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("exportItem", exportItem)
        outState.putString("fileGroupPick", fileGroupPick)
        outState.putString("externalPreviewId", externalPreviewId)
    }

    override fun onStart() {
        super.onStart()
        contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer)
        contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer)
        BackupWork.scan(app)
    }

    override fun onStop() {
        contentResolver.unregisterContentObserver(observer)
        handler.removeCallbacks(enqueueScan)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
        mediaRevision++
    }

    private fun refreshPermissions() {
        fun has(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        mediaAccess = if (Build.VERSION.SDK_INT < 33) {
            if (has(Manifest.permission.READ_EXTERNAL_STORAGE)) MediaAccess.FULL else MediaAccess.NONE
        } else {
            val images = has(Manifest.permission.READ_MEDIA_IMAGES)
            val videos = has(Manifest.permission.READ_MEDIA_VIDEO)
            when {
                images && videos -> MediaAccess.FULL
                images || videos || (Build.VERSION.SDK_INT >= 34 && has(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)) ->
                    MediaAccess.PARTIAL
                else -> MediaAccess.NONE
            }
        }
        originalAccess = app.mediaLibrary.usePhotoLocations
    }

    private fun requestMediaPermission() {
        val permissions = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        mediaPermission.launch(permissions)
    }

    @Composable
    private fun PocketAlbums(appearance: Appearance, onAppearance: (Appearance) -> Unit) {
        val scope = rememberCoroutineScope()
        val authorization by app.telegram.authorization.collectAsStateWithLifecycle()
        val destinationResult by remember(app) {
            // The UI only needs to know if recovery is running, not its page cursor.
            app.catalog.destinationFlow().distinctUntilChangedBy {
                it?.copy(nextSendAt = 0L, restoreCursor = it.restoreCursor?.let { 0L })
            }
                .map { Result.success(it) }
        }.collectAsStateWithLifecycle(null)
        val destination = destinationResult?.getOrNull()
        val albums by remember(app) { app.catalog.albums().distinctUntilChanged() }.collectAsStateWithLifecycle(emptyList())
        val tripDirectory = remember(app) { app.database.trips().watch().distinctUntilChanged().map { trips ->
            trips.map { it.copy(name = channelLabel(it.name)) }
        } }
            .collectAsStateWithLifecycle(initialValue = null)
        val snackbar = remember { SnackbarHostState() }
        var busy by remember { mutableStateOf(false) }
        var configured by remember { mutableStateOf<Boolean?>(null) }
        val switching by app.secrets.changingApi.collectAsStateWithLifecycle()
        var editingApi by remember { mutableStateOf(false) }
        var route by rememberSaveable { mutableStateOf("Photos") }
        val tab = when (route) {
            "Tools" -> "Safety"
            "Files", "Albums", "FileGroups" -> "Folders"
            else -> route
        }
        var folderTab by rememberSaveable { mutableStateOf("Albums") }
        var accountParent by rememberSaveable { mutableStateOf("Backup") }
        var settingsParent by rememberSaveable { mutableStateOf("Photos") }
        var openTrip by rememberSaveable { mutableStateOf<String?>(null) }
        var openGroup by rememberSaveable { mutableStateOf<String?>(null) }
        var foundChannels by remember { mutableStateOf(emptyList<StorageChannel>()) }
        var filter by rememberSaveable { mutableStateOf(emptyList<String>()) }
        val folderListState = rememberLazyListState()
        val savedFolderState = remember(app) { app.catalog.savedPhoneFolders().distinctUntilChanged() }
            .collectAsStateWithLifecycle(emptyList())
        var folderCounts by remember(mediaAccess) { mutableStateOf(emptyMap<String, Int>()) }
        // Hold the photo list here, so the Photos tab opens with the photos already there.
        val primaryChat = destination?.chatId ?: 0L
        val timelineFlow = remember(app, filter, primaryChat) {
            val selectedFolders = filter
            Pager(PagingConfig(pageSize = 72, prefetchDistance = 36, enablePlaceholders = true, jumpThreshold = 144)) {
                app.catalog.timeline(selectedFolders, primaryChat)
            }.flow.map { data ->
                val zone = java.time.ZoneId.systemDefault()
                data.map<TimelineRecord, GalleryRow> {
                    GalleryRow.Tile(it.media, it.primaryConfirmed, day(it.media, zone))
                }.insertSeparators { before, after ->
                    val tile = after as? GalleryRow.Tile ?: return@insertSeparators null
                    if (before !is GalleryRow.Tile || before.date != tile.date)
                        GalleryRow.Header(tile.date, tile.item.id) else null
                }
            }
        }
        val gallery = timelineFlow.collectAsLazyPagingItems()
        val photoAlbumKeys = remember(albums) { albums.map { it.key }.filterNot { it.startsWith("saf:") } }
        // Tab switches and star changes don't invalidate MediaStore counts.
        LaunchedEffect(photoAlbumKeys, mediaAccess, mediaRevision) {
            folderCounts = app.mediaLibrary.photoFolderCounts(photoAlbumKeys, mediaAccess)
        }
        var openItem by remember { mutableStateOf<ViewerTarget?>(null) }
        var tripViewerIds by remember { mutableStateOf(emptyList<String>()) }
        var previewFolderKey by rememberSaveable { mutableStateOf<String?>(null) }
        LaunchedEffect(pickedFolderKey) {
            val folder = pickedFolderKey ?: return@LaunchedEffect
            route = "FileBackup"
            previewFolderKey = folder
            pickedFolderKey = null
        }
        var discovered by remember(authorization) { mutableStateOf<StorageDiscovery?>(null) }
        var discoveryError by remember(authorization) { mutableStateOf<String?>(null) }

        fun operation(action: suspend () -> Unit) {
            if (busy) return
            busy = true
            scope.launch {
                val failure = try {
                    action()
                    null
                } catch (_: TimeoutCancellationException) {
                    "Telegram took too long to respond. Try again."
                } catch (error: CancellationException) {
                    throw error
                } catch (error: TelegramError) {
                    if (error.rateLimited) "Telegram asked you to wait before trying again."
                    else "Telegram couldn’t do that. Please try again. (Error ${error.code})"
                } catch (error: ItemProblem) {
                    error.message ?: "This item is unavailable."
                } catch (_: SecurityException) {
                    "Allow access to this file and try again."
                } catch (_: IOException) {
                    "The file could not be read."
                } catch (_: IllegalStateException) {
                    "That didn’t work. Please try again."
                } finally {
                    busy = false
                }
                if (failure != null) snackbar.showSnackbar(failure)
            }
        }

        suspend fun recoverGroups(includeFiles: Boolean, result: StorageDiscovery? = null): List<TdApi.Chat> {
            app.protection.requireAccount()
            val dao = app.database.trips()
            val storage = result ?: app.telegram.discoverStorage(channels = includeFiles)
            val groups = storage.groups.filter { includeFiles || !it.fileGroup }
            app.database.withTransaction {
                for (group in groups) if (dao.byChat(group.id) == null) {
                    dao.create(Trip(java.util.UUID.randomUUID().toString(), group.name, System.currentTimeMillis(),
                        chatId = group.id, joined = !group.owned, fileGroup = group.fileGroup))
                } else dao.refreshName(group.id, group.name)
            }
            if (includeFiles) foundChannels = storage.channels.map { StorageChannel(it.id, it.title, "Backup channel") }
            if (groups.isEmpty() && !includeFiles) scope.launch {
                snackbar.showSnackbar("Join your friend’s group in Telegram first.")
            }
            return storage.channels
        }

        suspend fun discoverForSetup() {
            discoveryError = null
            try {
                discovered = app.telegram.discoverStorage()
            } finally {
                if (discovered == null) discoveryError = "Couldn’t check Telegram. Reconnect and try again."
            }
        }

        suspend fun removeGroupCopy(tripId: String, messageId: Long, mediaId: String? = null) {
            app.transferLock.withLock {
                app.protection.requireAccount()
                val dao = app.database.trips()
                val trip = dao.trip(tripId)?.takeUnless { it.fileGroup }
                val chatId = trip?.chatId ?: throw ItemProblem("This trip has no Telegram group.")
                val membership = if (mediaId == null) null else {
                    dao.membership(tripId, mediaId)?.takeIf { it.state == "SHARED" && it.sharedMessageId == messageId }
                        ?: throw ItemProblem("Open the shared group to find the original post.")
                }
                val key = app.telegram.removeOutgoingTripMessage(chatId, messageId)
                val candidates = if (membership == null) dao.sharedMemberships(tripId, messageId, key) else emptyList()
                val linked = membership ?: candidates.firstOrNull { it.sharedMessageId == messageId } ?: candidates.singleOrNull()
                if (linked != null) dao.update(linked.copy(state = "PRIVATE", pendingId = null, remoteKey = null,
                    sharedMessageId = null, removed = linked.removed || mediaId != null))
            }
        }

        LaunchedEffect(Unit) {
            operation {
                configured = withContext(Dispatchers.IO) { app.secrets.credentials() != null }
                if (configured == true) app.telegram.start()
            }
        }
        LaunchedEffect(destination?.chatId, authorization) {
            val storage = destination ?: return@LaunchedEffect
            if (authorization is TdApi.AuthorizationStateReady) {
                runCatching {
                    if (app.telegram.account().id == storage.accountId) {
                        app.telegram.clearUnusedDocuments(storage.chatId)
                        app.telegram.cleanThumbnailCache()
                    }
                }
            }
        }
        val exportFlow = remember { app.exports.latest }
        val exportJob = exportFlow.collectAsStateWithLifecycle(null)
        val completedFlow = remember { app.exports.latestCompleted }
        val completedExport = completedFlow.collectAsStateWithLifecycle(null)
        val exportControls: @Composable (ExportJob) -> Unit = { current ->
            ExportStatus(current, { operation { app.exports.pause(current.id) } },
                    { operation { app.exports.resume(current.id) } },
                    { operation { app.exports.cancel(current.id) } })
        }
        var mirrorChoices by remember { mutableStateOf<List<TdApi.Chat>?>(null) }
        var verificationAttempted by remember { mutableStateOf(false) }
        LaunchedEffect(switching, authorization, busy) {
            if (!switching || authorization !is TdApi.AuthorizationStateReady) verificationAttempted = false
            else if (!busy && !verificationAttempted) {
                verificationAttempted = true
                operation { app.finishApiSwitch() }
            }
        }
        val connected = destination.takeUnless { switching }
        val discoveryOnline by remember(app) { app.internetChanges() }.collectAsStateWithLifecycle(null)
        LaunchedEffect(connected?.accountId, authorization, discoveryOnline) {
            if (connected == null || authorization !is TdApi.AuthorizationStateReady) return@LaunchedEffect
            if (discoveryOnline != true) return@LaunchedEffect
            try {
                recoverGroups(includeFiles = true, result = discovered)
                discovered = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                snackbar.showSnackbar("Couldn’t check Telegram. Tap Find my backups and groups to try again.")
            }
        }
        val previewFolder = albums.firstOrNull { it.key == previewFolderKey }
        val shareRoot = tab == "Trips" && openTrip == null
        val foldersRoot = tab == "Folders" && openGroup == null
        val toggleAlbum: (Album, Boolean) -> Unit = { album, enabled -> operation {
            app.catalog.enableAlbum(album.key, enabled)
            BackupWork.scan(app)
        } }
        val starAlbum: (Album, Boolean) -> Unit = { album, starred ->
            scope.launch { app.catalog.starAlbum(album.key, starred) }
        }
        val section = when (tab) {
            "Folders" -> "Folders"
            "Trips" -> "Share"
            "Photos" -> "Photos"
            else -> "Backup"
        }
        fun goToAccount(parent: String) {
            accountParent = parent
            route = "Account"
        }
        val drawer = rememberDrawerState(DrawerValue.Closed)
        val dark = isDarkAppearance(appearance)
        SideEffect {
            val controller = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            if (controller.isAppearanceLightStatusBars != !dark) {
                controller.isAppearanceLightStatusBars = !dark
            }
            if (controller.isAppearanceLightNavigationBars != !dark) {
                controller.isAppearanceLightNavigationBars = !dark
            }
        }
        fun navigate(label: String) {
            if (label == "Photos") filter = emptyList()
            if (label == "Share") { openTrip = null; openGroup = null }
            if (label == "Folders" || label == "Storage") openGroup = null
            if (label == "Appearance") settingsParent = tab
            route = when (label) {
                "Share" -> "Trips"
                else -> label
            }
        }
        BackHandler(!drawer.isOpen && previewFolder == null && openItem == null && (tab == "Appearance" ||
            (connected != null && (tab != "Photos" || filter.isNotEmpty())))) {
            if (tab == "Photos") filter = emptyList()
            else route = when (tab) {
                "Account" -> accountParent
                "Appearance" -> settingsParent
                "Safety", "Export", "Storage", "Help", "FileBackup", "Attention" -> "Backup"
                else -> "Photos"
            }
        }
        BackHandler(editingApi) { if (!busy) editingApi = false }
        BackHandler(drawer.isOpen) { scope.launch { drawer.close() } }
        val timelineGridState = rememberLazyGridState()
        val job = if (tab != "Backup" && previewFolder == null && openItem == null) exportJob.value else null
        val activeTopJob = job?.takeUnless { it.finished }
        val hasTopBanner = activeTopJob != null || exporting
        val showBottomBar = connected != null && (tab == "Photos" || tab == "Backup" || foldersRoot || shareRoot)
        ModalNavigationDrawer(
            drawerState = drawer,
            gesturesEnabled = drawer.isOpen,
            drawerContent = {
                val drawerColors = NavigationDrawerItemDefaults.colors(
                    selectedContainerColor = if (dark) MaterialTheme.colorScheme.primaryContainer else FinderBlue,
                    selectedTextColor = if (dark) MaterialTheme.colorScheme.onPrimaryContainer else Color.White,
                    selectedIconColor = if (dark) MaterialTheme.colorScheme.onPrimaryContainer else Color.White,
                    unselectedContainerColor = Color.Transparent,
                    unselectedTextColor = MaterialTheme.colorScheme.onSurface,
                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ModalDrawerSheet(drawerContainerColor = if (dark) MaterialTheme.colorScheme.surface else FinderChromeLight) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("StillRoom", Modifier.padding(20.dp), style = MaterialTheme.typography.headlineSmall)
                    if (connected != null) {
                        listOf(
                            Triple("Photos", "Photos", Icons.Outlined.PhotoLibrary),
                            Triple("Folders", "Folders", Icons.Outlined.Folder),
                            Triple("Share", "Share", Icons.Outlined.Group),
                            Triple("Backup", "Backup", Icons.Outlined.CloudDone),
                            Triple("Storage", "Telegram storage", Icons.Outlined.Storage),
                            Triple("Help", "Quick guide", Icons.AutoMirrored.Outlined.HelpOutline),
                        ).forEach { (target, label, icon) ->
                            val isSelected = target == tab || target == section && target in setOf("Folders", "Share")
                            NavigationDrawerItem(
                                label = { Text(label) }, selected = isSelected,
                                icon = { Icon(icon, null) },
                                colors = drawerColors,
                                onClick = { navigate(target); scope.launch { drawer.close() } },
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 1.dp),
                            )
                        }
                        HairlineDivider(Modifier.padding(vertical = 8.dp))
                    }
                    NavigationDrawerItem(
                        label = { Text("Appearance") }, selected = tab == "Appearance",
                        icon = { Icon(Icons.Outlined.Palette, null) },
                        colors = drawerColors,
                        shape = RoundedCornerShape(8.dp),
                        onClick = {
                            if (tab != "Appearance") navigate("Appearance")
                            scope.launch { drawer.close() }
                        },
                        modifier = Modifier.padding(horizontal = 12.dp),
                    )
                    }
                }
            },
        ) {
        Box(Modifier.fillMaxSize()) {
        val topStage = when {
            connected == null && tab == "Appearance" -> "Appearance"
            switching && configured != false -> "Login"
            connected != null -> "Main"
            configured == null || destinationResult == null -> "Loading"
            configured == false -> "DevSetup"
            authorization !is TdApi.AuthorizationStateReady -> "Login"
            else -> "ChannelSetup"
        }
        val windowColor = if (topStage == "Loading") Color.Black else MaterialTheme.colorScheme.background
        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
            topBar = {
                AnimatedVisibility(
                    visible = activeTopJob != null || exporting,
                    enter = slideInVertically(tween(220, easing = AppleEaseOut)) { -it } + fadeIn(tween(150)),
                    exit = slideOutVertically(tween(180, easing = AppleEaseOut)) { -it } + fadeOut(tween(130)),
                ) {
                    if (activeTopJob != null) {
                        Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.statusBarsPadding()) {
                            Column {
                                exportControls(activeTopJob)
                                HairlineDivider()
                            }
                        }
                    } else if (exporting) {
                        Surface(color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.statusBarsPadding()) {
                            Column(Modifier.fillMaxWidth()) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Text("Saving original…", style = MaterialTheme.typography.titleSmall)
                                }
                                HairlineDivider()
                            }
                        }
                    }
                }
            },
            containerColor = windowColor,
        ) { padding ->
            CompositionLocalProvider(
                LocalTopBarHandlesStatusBar provides hasTopBanner,
                LocalOpenNavigation provides { scope.launch { drawer.open() }; Unit },
            ) {
            Surface(Modifier.fillMaxSize().padding(padding), color = windowColor) {
                AnimatedContent(
                    targetState = topStage,
                    transitionSpec = {
                        if (initialState == "Loading") fadeIn(tween(120)) togetherWith fadeOut(tween(120))
                        else appleTabTransition()
                    },
                    label = "TopStageTransition",
                ) { stage ->
                    when (stage) {
                        "Appearance" -> AppearanceScreen(appearance, onAppearance) { route = settingsParent }
                        "Main" -> if (connected != null) {
                            fun tabOrder(screen: String) = when (screen) {
                                "Photos" -> 0
                                "Folders" -> 1
                                "Trips" -> 2
                                else -> 3
                            }
                            fun screenDepth(screen: String): Int = when (screen) {
                                "Photos", "Trips", "Backup", "Folders" -> 0
                                "Account" -> if (accountParent == "Storage") 2 else 1
                                "Appearance" -> when (settingsParent) {
                                    "Photos", "Folders", "Trips", "Backup" -> 1
                                    "Account" -> if (accountParent == "Storage") 3 else 2
                                    else -> 2
                                }
                                else -> 1
                            }
                            var lastFileGroupId by remember { mutableStateOf<String?>(null) }
                            if (tab == "Folders" && openGroup != null) lastFileGroupId = openGroup
                            val mainScreenKey = when (tab) {
                                "Folders" -> if (openGroup == null) "Folders" else "FileGroupDetail"
                                else -> tab
                            }
                            AnimatedContent(
                                targetState = mainScreenKey,
                                transitionSpec = {
                                    val fromDepth = screenDepth(initialState)
                                    val toDepth = screenDepth(targetState)
                                    when {
                                        targetState == "Help" || initialState == "Help" ->
                                            appleSegmentTransition(forward = targetState == "Help")
                                        toDepth > fromDepth -> applePushTransition(toDepth.toFloat())
                                        toDepth < fromDepth -> applePopTransition(toDepth.toFloat())
                                        else -> appleTabTransition(forward = tabOrder(targetState) > tabOrder(initialState))
                                    }
                                },
                                label = "MainRouteTransition",
                            ) { activeScreen ->
                                val rootBottomPadding = if (activeScreen in setOf("Photos", "Folders", "Backup")) 55.dp else 0.dp
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .background(MaterialTheme.colorScheme.background)
                                        .padding(bottom = rootBottomPadding),
                                ) {
                                when (activeScreen) {
                                    "Appearance" -> AppearanceScreen(appearance, onAppearance) { route = settingsParent }
                                    "Folders", "FileGroupDetail" -> Column(Modifier.fillMaxSize()) {
                                        if (activeScreen == "Folders") {
                                            ScreenBar("Folders")
                                            SectionPicker(
                                                listOf("Photos & videos", "Documents & files"),
                                                if (folderTab == "Albums") 0 else 1,
                                            ) {
                                                openGroup = null
                                                folderTab = if (it == 0) "Albums" else "FileGroups"
                                            }
                                        }
                                        Box(Modifier.weight(1f).fillMaxWidth()) {
                                            val renderFileGroups: @Composable (String?) -> Unit = { activeGroupId ->
                                                GroupDirectory(app, tripDirectory.value, activeGroupId,
                                                    filesOnly = true, busy = busy, handleBack = tab == "Folders" && activeGroupId != null && activeGroupId == openGroup,
                                                    destination = null, foundChannels = foundChannels,
                                                    onBack = { route = "Photos" }, onOpen = { openGroup = it },
                                                    onAccount = { goToAccount("Storage") },
                                                    onCreate = { name -> operation {
                                                        app.protection.requireAccount()
                                                        val group = app.telegram.createTripGroup(name, fileGroup = true)
                                                        val id = java.util.UUID.randomUUID().toString()
                                                        app.database.trips().create(Trip(id, name, System.currentTimeMillis(), chatId = group.id, fileGroup = true))
                                                        openGroup = id
                                                    } },
                                                    onFind = {},
                                                    onPickFiles = { group ->
                                                        fileGroupPick = group.id
                                                        pickGroupFiles.launch(arrayOf("*/*"))
                                                    },
                                                    onAddFromBackup = { group, ids, done -> operation {
                                                        app.database.withTransaction {
                                                            app.database.trips().addFilesToQueue(group.id, ids)
                                                            ids.forEach { app.catalog.queueManual(it) }
                                                        }
                                                        BackupWork.drain(app, connected.wifiOnly)
                                                        TripShareWorker.onFileReady(app, group.id, connected.wifiOnly)
                                                        done()
                                                    } },
                                                    onRetry = { group -> operation {
                                                        app.database.withTransaction {
                                                            val dao = app.database.trips()
                                                            dao.originals(group.id).filter { it.status == "FAILED" || it.status == "SKIPPED" }
                                                                .forEach { app.catalog.queueManual(it.id) }
                                                            dao.queue(group.id)
                                                        }
                                                        BackupWork.drain(app, connected.wifiOnly)
                                                        TripShareWorker.onFileReady(app, group.id, connected.wifiOnly)
                                                    } }, onSave = ::chooseGroupFile,
                                                    onOpenFile = { group, file -> operation { openGroupDocument(group, file) } },
                                                    onSaveChannelFile = { chatId, file -> chooseTelegramFile("channelfile:$chatId:${file.messageId}", file) },
                                                    onPickFolder = { pickFolder.launch(null) },
                                                    onPickGlobalFiles = { pickFiles.launch(arrayOf("*/*")) },
                                                    onCancelItemQueue = { group, id -> operation {
                                                        app.transferLock.withLock {
                                                            if (app.database.trips().cancelQueuedFiles(group.id, id) == 0) {
                                                                throw ItemProblem("This file is already in the group or on its way.")
                                                            }
                                                        }
                                                    } },
                                                    onCancelGroupQueue = { group -> operation {
                                                        app.transferLock.withLock {
                                                            if (app.database.trips().cancelQueuedFiles(group.id) == 0) {
                                                                throw ItemProblem("No files are waiting to join this group.")
                                                            }
                                                        }
                                                    } })
                                            }
                                            if (activeScreen == "Folders") {
                                                FolderPages(filesSelected = folderTab == "FileGroups") { files ->
                                                    if (!files) {
                                                        val savedFolders by savedFolderState
                                                        AlbumsScreen(app.mediaLibrary, folderListState, remember(albums) { albums.filterNot { it.key.startsWith("saf:") } },
                                                            folderCounts, mediaAccess, originalAccess, ::requestMediaPermission, {
                                                                if (originalAccess) {
                                                                    app.mediaLibrary.usePhotoLocations = false
                                                                    originalAccess = false
                                                                    if (Build.VERSION.SDK_INT >= 33) {
                                                                        revokeSelfPermissionOnKill(Manifest.permission.ACCESS_MEDIA_LOCATION)
                                                                        scope.launch { snackbar.showSnackbar("Off in StillRoom. Android will remove access after you leave the app.") }
                                                                    } else {
                                                                        startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                                            Uri.fromParts("package", packageName, null)))
                                                                    }
                                                                } else {
                                                                    app.mediaLibrary.usePhotoLocations = true
                                                                    originalPermission.launch(Manifest.permission.ACCESS_MEDIA_LOCATION)
                                                                }
                                                        }, onToggle = toggleAlbum, onStar = starAlbum, onOpen = { previewFolderKey = it.key },
                                                            savedFolders = remember(savedFolders) { savedFolders.toSet() },
                                                            onBrowse = { filter = listOf(it.key); route = "Photos" },
                                                            onRename = { album, name -> operation {
                                                                app.applyFolderNames(mapOf(album.key to name))
                                                            } })
                                                    } else {
                                                        renderFileGroups(null)
                                                    }
                                                }
                                            } else {
                                                renderFileGroups(openGroup ?: lastFileGroupId)
                                            }
                                        }
                                    }
                                    "Trips" -> TripHome(app, tripDirectory.value, openTrip, busy, albums, mediaAccess,
                                    bottomBarPadding = 55.dp,
                                    onPermission = ::requestMediaPermission, onOpen = { openTrip = it },
                                    onCreate = { name -> operation {
                                        val id = java.util.UUID.randomUUID().toString()
                                        app.database.trips().create(Trip(id, name, System.currentTimeMillis()))
                                        openTrip = id
                                    } },
                                    onDiscover = { operation {
                                        recoverGroups(includeFiles = false)
                                    } },
                                    onOpenMedia = { id, ids ->
                                        tripViewerIds = ids
                                        openItem = ViewerTarget(id)
                                    },
                                    onAdd = { id, items, done -> operation {
                                        app.database.trips().addSelection(id, items)
                                        done()
                                    } },
                                    onAddFromFolder = { id, folder, selected, done -> operation {
                                        val result = app.mediaLibrary.queueSelected(folder, selected, mediaAccess, tripId = id)
                                        if (result.queued > 0) BackupWork.drain(app, connected.wifiOnly)
                                        if (result.unavailable < selected.size) done()
                                        val message = buildList {
                                            if (result.unavailable < selected.size) add("Trip updated")
                                            if (result.queued > 0) add("${result.queued} waiting for backup")
                                            if (result.unavailable > 0) add("${result.unavailable} unavailable")
                                        }.joinToString(" · ")
                                        scope.launch { snackbar.showSnackbar(message) }
                                    } },
                                    onRemove = { id, item -> operation { app.database.trips().hide(id, item) } },
                                    onRemovePublished = { id, messageId, mediaId, done -> operation {
                                        removeGroupCopy(id, messageId, mediaId)
                                        done()
                                    } },
                                    onCreateGroup = { trip -> operation {
                                        app.protection.requireAccount()
                                        val dao = app.database.trips()
                                        if (dao.trip(trip.id)?.chatId == null) {
                                            val group = app.telegram.createTripGroup(trip.name)
                                            dao.link(trip.id, group.id)
                                        }
                                    } },
                                    onInvite = { trip -> operation {
                                        app.protection.requireAccount()
                                        val link = app.telegram.tripInvite(checkNotNull(trip.chatId))
                                        val send = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_TEXT, "Join my private trip group in Telegram: $link")
                                        }
                                        startActivity(Intent.createChooser(send, "Share trip invite"))
                                    } },
                                    onPublish = { trip -> operation {
                                        app.transferLock.withLock {
                                            val destination = app.protection.requireAccount()
                                            val groupId = checkNotNull(trip.chatId)
                                            if (trip.joined) app.telegram.tripGroup(groupId, requireOwner = false)
                                            else app.telegram.prepareTripGroup(groupId)
                                            val dao = app.database.trips()
                                            app.database.withTransaction {
                                                val items = dao.originals(trip.id)
                                                if (items.isEmpty() || items.any { it.status != "SYNCED" }) {
                                                    throw ItemProblem("Wait for all trip items to finish backing up.")
                                                }
                                                dao.queue(trip.id)
                                            }
                                            TripShareWorker.schedule(app, trip.id, destination.wifiOnly)
                                        }
                                    } },
                                    onZip = { chooseArchive(trip = it) },
                                    onShareZip = { uri -> operation {
                                        val send = Intent(Intent.ACTION_SEND).apply {
                                            type = "application/zip"
                                            putExtra(Intent.EXTRA_STREAM, uri)
                                            clipData = android.content.ClipData.newRawUri("Trip ZIP", uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        startActivity(Intent.createChooser(send, "Share trip ZIP"))
                                    } })
                                "Storage" -> GroupDirectory(app, tripDirectory.value, openGroup,
                                    filesOnly = false, busy = busy,
                                    destination = connected, foundChannels = foundChannels,
                                    onBack = { route = "Backup" }, onOpen = { openGroup = it },
                                    onAccount = { goToAccount("Storage") },
                                    onCreate = { name -> operation {
                                        app.protection.requireAccount()
                                        val group = app.telegram.createTripGroup(name, fileGroup = true)
                                        val id = java.util.UUID.randomUUID().toString()
                                        app.database.trips().create(Trip(id, name, System.currentTimeMillis(), chatId = group.id, fileGroup = true))
                                        openGroup = id
                                    } },
                                    onFind = { operation {
                                        val beforeCount = app.database.trips().allTrips().size
                                        val channels = recoverGroups(includeFiles = true)
                                        val afterCount = app.database.trips().allTrips().size
                                        val newGroups = (afterCount - beforeCount).coerceAtLeast(0)
                                        val message = if (newGroups > 0 || channels.isNotEmpty())
                                            "Found backups · ${channels.size}    New groups · $newGroups"
                                        else
                                            "Your backups and groups are up to date."
                                        scope.launch { snackbar.showSnackbar(message) }
                                    } },
                                    onPickFiles = { group ->
                                        fileGroupPick = group.id
                                        pickGroupFiles.launch(arrayOf("*/*"))
                                    },
                                    onAddFromBackup = { group, ids, done -> operation {
                                        app.database.withTransaction {
                                            app.database.trips().addFilesToQueue(group.id, ids)
                                            ids.forEach { app.catalog.queueManual(it) }
                                        }
                                        BackupWork.drain(app, connected.wifiOnly)
                                        TripShareWorker.onFileReady(app, group.id, connected.wifiOnly)
                                        done()
                                    } },
                                    onRetry = { group -> operation {
                                        app.database.withTransaction {
                                            val dao = app.database.trips()
                                            dao.originals(group.id).filter { it.status == "FAILED" || it.status == "SKIPPED" }
                                                .forEach { app.catalog.queueManual(it.id) }
                                            dao.queue(group.id)
                                        }
                                        BackupWork.drain(app, connected.wifiOnly)
                                        TripShareWorker.onFileReady(app, group.id, connected.wifiOnly)
                                    } }, onSave = ::chooseGroupFile,
                                    onOpenFile = { group, file -> operation { openGroupDocument(group, file) } },
                                    onSaveChannelFile = { chatId, file -> chooseTelegramFile("channelfile:$chatId:${file.messageId}", file) },
                                    onPickFolder = { pickFolder.launch(null) },
                                    onPickGlobalFiles = { pickFiles.launch(arrayOf("*/*")) },
                                    onCancelItemQueue = { group, id -> operation {
                                        app.transferLock.withLock {
                                            if (app.database.trips().cancelQueuedFiles(group.id, id) == 0) {
                                                throw ItemProblem("This file is already in the group or on its way.")
                                            }
                                        }
                                    } },
                                    onCancelGroupQueue = { group -> operation {
                                        app.transferLock.withLock {
                                            if (app.database.trips().cancelQueuedFiles(group.id) == 0) {
                                                throw ItemProblem("No files are waiting to join this group.")
                                            }
                                        }
                                    } })
                                "Backup" -> BackupHome(app, connected, authorization is TdApi.AuthorizationStateReady,
                                    authorization == null || authorization is TdApi.AuthorizationStateWaitTdlibParameters,
                                    remember(albums) { albums.any { it.enabled } }, busy,
                                    onSignIn = { goToAccount("Backup") }, onFolders = { folderTab = "Albums"; navigate("Folders") },
                                    onRun = {
                                        BackupWork.scan(app)
                                        scope.launch { snackbar.showSnackbar("Backup will start when ready. You can leave the app.") }
                                    },
                                    onWiFi = { enabled -> operation {
                                        app.catalog.wifiOnly(enabled)
                                        BackupWork.applyNetworkPolicy(app)
                                    } },
                                    onExport = { route = "Export" }, onSafety = { route = "Safety" },
                                    onStorage = { openGroup = null; route = "Storage" },
                                    onHelp = { route = "Help" },
                                    onAttention = { route = "Attention" },
                                    exportStatus = {
                                        val visibleExport = exportJob.value?.takeUnless { it.finished } ?: completedExport.value?.takeIf {
                                            System.currentTimeMillis() - it.createdAt < 48L * 60 * 60 * 1_000
                                        }
                                        if (visibleExport != null) OutlinedCard(shape = PanelShape, border = PanelBorder(),
                                            colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                                            exportControls(visibleExport)
                                        }
                                    })
                                "Attention" -> AttentionGallery(app, onBack = { route = "Backup" },
                                    onOpen = { openItem = ViewerTarget(it.id, it) })
                                "Export" -> ExportOptionsScreen(albums, busy, exportAvailable = exportJob.value?.finished != false,
                                    lastExport = completedExport.value, onBack = { route = "Backup" }, onExport = { chooseArchive(it) })
                                "Safety" -> SafetyScreen(onBack = { route = "Backup" }) {
                                    ProtectionControls(
                                        app, connected, mirrorChoices, busy,
                                        onPauseMirror = { paused -> operation { app.protection.setMirrorPaused(paused) } },
                                        onCreateMirror = { operation {
                                            app.protection.requireAccount()
                                            val channel = app.telegram.createChannel("StillRoom Second Copy")
                                            app.protection.link(channel)
                                            mirrorChoices = null
                                        } },
                                        onFind = { operation {
                                            app.protection.requireAccount()
                                            val mirrorId = app.database.protection().settings()?.mirrorId
                                            mirrorChoices = app.telegram.findChannels().filter {
                                                it.id != connected.chatId && it.id != mirrorId
                                            }
                                        } },
                                        onLink = { chat -> operation {
                                            app.protection.link(chat)
                                            mirrorChoices = null
                                        } },
                                        onUnlink = { operation { app.protection.unlink() } },
                                        onPromote = { id -> operation {
                                            app.protection.switch(app.telegram.validatedChat(id))
                                        } },
                                        onRebuild = { operation { app.protection.switch(null) } },
                                        onRetry = { operation { app.protection.retry() } },
                                        onVerify = { operation {
                                            val name = app.protection.verifySample()
                                            snackbar.showSnackbar("Restore check passed for $name")
                                        } },
                                    )
                                }
                                "Help" -> HelpScreen { route = "Backup" }
                                "Account" -> if (editingApi) {
                                    DeveloperSetup(busy, onBack = { if (!busy) editingApi = false }) { next ->
                                        operation {
                                            try {
                                                app.switchApi(next)
                                            } finally {
                                                if (app.secrets.changingApi.value) editingApi = false
                                            }
                                        }
                                    }
                                } else TelegramLogin(app, authorization, busy, onSubmit = { value ->
                                    operation { app.telegram.submit(value); BackupWork.scan(app) }
                                }, onStart = { operation {
                                    app.telegram.start()
                                    val account = app.telegram.account()
                                    val name = "${account.firstName} ${account.lastName}".trim()
                                    val phone = if (account.phoneNumber.startsWith("+")) account.phoneNumber else "+${account.phoneNumber}"
                                    scope.launch { snackbar.showSnackbar("Signed in as $name ($phone).") }
                                } }, onBack = { route = accountParent },
                                    onChooseCredentials = if (authorization is TdApi.AuthorizationStateReady) ({ editingApi = true }) else null,
                                    onReset = { operation { app.disconnectAndClear() } })
                                else -> Timeline(filter, albums, gallery, onFilter = { filter = it },
                                    onAlbums = { folderTab = "Albums"; navigate("Folders") }, onOpen = { openItem = ViewerTarget(it.id, it) },
                                    gridState = timelineGridState)
                            }
                            }
                            }
                        }
                        "Loading" -> Box(Modifier.fillMaxSize().background(Color.Black))
                        "DevSetup" -> DeveloperSetup(busy) { credentials ->
                            operation {
                                withContext(Dispatchers.IO) { app.secrets.saveCredentials(credentials) }
                                configured = true
                                app.telegram.start()
                            }
                        }
                        "Login" -> TelegramLogin(
                            app, authorization, busy, onSubmit = { value -> operation { app.telegram.submit(value) } },
                            switching = switching,
                            onStart = { operation {
                                if (switching && authorization is TdApi.AuthorizationStateReady) app.finishApiSwitch()
                                else app.telegram.start()
                            } },
                            onChooseCredentials = { operation { app.telegram.closeBeforeSignIn(); configured = false } },
                        )
                        else -> {
                            LaunchedEffect(authorization, busy, discoveryOnline) {
                                if (discoveryOnline != true) {
                                    if (discoveryOnline == false) discoveryError = "Connect to the internet to find backups."
                                    return@LaunchedEffect
                                }
                                if (discoveryError == "Connect to the internet to find backups.") discoveryError = null
                                if (authorization is TdApi.AuthorizationStateReady && !busy && discovered == null && discoveryError == null && destination == null) {
                                    operation { discoverForSetup() }
                                }
                            }
                            ChannelSetup(discovered, discoveryError, busy, onFind = {
                            operation { discoverForSetup() }
                        }, onConnect = { existing ->
                            operation {
                                val account = app.telegram.account()
                                val chat = app.telegram.validatedChat(existing?.id ?: app.telegram.createChannel().id)
                                app.catalog.connect(Destination(accountId = account.id, chatId = chat.id, title = chat.title,
                                    restoreCursor = if (existing == null) null else 0))
                                if (existing != null) BackupWork.drain(app, wifiOnly = true)
                                BackupWork.scan(app)
                                if (existing == null) { folderTab = "Albums"; navigate("Folders") } else route = "Photos"
                            }
                        })
                        }
                    }
                }
            }
            }
        }
        AnimatedVisibility(
            visible = showBottomBar,
            enter = slideInVertically(appleSlideSpring()) { it } + fadeIn(tween(160, easing = AppleEaseOut)),
            exit = slideOutVertically(appleSlideSpring()) { it } + fadeOut(tween(130, easing = AppleEaseOut)),
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
        ) {
            Surface(color = if (dark) MaterialTheme.colorScheme.surfaceContainerLow else FinderChromeLight) {
                Column {
                    HairlineDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .height(54.dp)
                            .padding(horizontal = 4.dp)
                            .selectableGroup(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        for ((label, icon) in listOf(
                            "Photos" to Icons.Outlined.PhotoLibrary,
                            "Folders" to Icons.Outlined.Folder,
                            "Share" to Icons.Outlined.Group,
                            "Backup" to Icons.Outlined.CloudDone,
                        )) {
                            val isSelected = section == label
                            val itemTint = if (isSelected) IosBlue else IosSecondary
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .selectable(selected = isSelected, role = Role.Tab) { navigate(label) },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                CompositionLocalProvider(LocalContentColor provides itemTint) {
                                    if (label == "Backup") BackupNavigationIcon(app)
                                    else Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
                                }
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = itemTint,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
        AnimatedVisibility(
            visible = connected != null && previewFolder != null,
            enter = AppleScrimEnter,
            exit = AppleScrimExit,
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.22f)))
        }
        var lastPreviewFolder by remember { mutableStateOf<Album?>(null) }
        if (previewFolder != null) lastPreviewFolder = previewFolder
        AnimatedVisibility(
            visible = connected != null && previewFolder != null,
            enter = AppleOverlayPushEnter,
            exit = AppleOverlayPopExit,
            modifier = Modifier.fillMaxSize(),
        ) {
            val activeFolder = previewFolder ?: lastPreviewFolder
            if (connected != null && activeFolder != null) {
                key(activeFolder.key) {
                    CompositionLocalProvider(LocalTopBarHandlesStatusBar provides false) {
                        FolderPreview(app, activeFolder,
                            mediaAccess, busy, onBack = { previewFolderKey = null },
                            onPermission = ::requestMediaPermission, onToggle = { toggleAlbum(activeFolder, it) },
                            onQueue = { selected, clear -> operation {
                                val result = app.mediaLibrary.queueSelected(activeFolder, selected, mediaAccess)
                                if (result.queued > 0) app.catalog.destination()?.let { BackupWork.drain(app, it.wifiOnly) }
                                clear()
                                val message = buildList {
                                    if (result.queued > 0) add("${result.queued} waiting for backup")
                                    if (result.alreadyQueued > 0) add("${result.alreadyQueued} already waiting or saved")
                                    if (result.unavailable > 0) add("${result.unavailable} unavailable")
                                }.joinToString(" · ")
                                scope.launch { snackbar.showSnackbar(message) }
                            } })
                    }
                }
            }
        }
        var lastOpened by remember { mutableStateOf<ViewerTarget?>(null) }
        if (openItem != null) lastOpened = openItem
        AnimatedVisibility(
            visible = connected != null && openItem != null,
            enter = AppleViewerEnter,
            exit = AppleViewerExit,
            modifier = Modifier.fillMaxSize(),
        ) {
            val activeOpened = openItem ?: lastOpened
            if (connected != null && activeOpened != null) {
                key(activeOpened.id) {
                    CompositionLocalProvider(LocalTopBarHandlesStatusBar provides false) {
                        TimelineViewer(
                            app = app,
                            initialId = activeOpened.id,
                            initialItem = activeOpened.item,
                            destination = connected,
                            busy = busy,
                            backLabel = when (tab) {
                                "Photos" -> "Photos"
                                "Attention" -> "Attention"
                                "Trips" -> "Trip"
                                else -> "Back"
                            },
                            loadIds = {
                                when (tab) {
                                    "Photos" -> app.catalog.timelineIds(filter)
                                    "Attention" -> app.catalog.problemIds()
                                    "Trips" -> tripViewerIds
                                    else -> listOf(activeOpened.id)
                                }
                            },
                            onBack = { openItem = null },
                            onTrash = { current -> operation { trashVerifiedOriginal(connected, current) } },
                            onRetry = { item -> operation check@{
                                if (item.status == "UNCONFIRMED") {
                                    if (app.catalog.recheckUnconfirmed(item.id) == 0) {
                                        throw ItemProblem("Wait for the current upload to finish, then check again.")
                                    }
                                    BackupWork.drain(app, connected.wifiOnly, fromWake = true)
                                    return@check
                                }
                                val revision = withContext(Dispatchers.IO) { app.mediaLibrary.currentRevision(item) }
                                    ?: throw ItemProblem("Put the file back from Trash or allow access. Then try again.")
                                if (revision != item.revision) {
                                    BackupWork.scan(app)
                                    throw ItemProblem("This file changed. Pick it again from its folder.")
                                }
                                app.catalog.retry(item.id)
                                BackupWork.scan(app)
                            } },
                            onSkip = { item -> operation {
                                val changed = if (item.status == "FAILED") app.catalog.skipFailed(item.id)
                                    else app.catalog.cancelQueue(item.id)
                                if (changed == 0) throw ItemProblem("This item is in use or its backup status changed.")
                                openItem = null
                                app.mediaLibrary.cleanSkippedThumbnails()
                            } },
                            onSave = { item, _ -> chooseFile(item) },
                        )
                    }
                }
            }
        }
        val snackbarBottom by animateDpAsState(
            targetValue = if (showBottomBar && openItem == null && previewFolder == null) 54.dp else 0.dp,
            animationSpec = tween(180, easing = AppleEaseOut),
            label = "SnackbarBottom",
        )
        StillRoomSnackbarHost(
            snackbar,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = snackbarBottom),
        )
        }
        }
    }

    private suspend fun trashVerifiedOriginal(destination: Destination, item: MediaItem) {
        val uri = withContext(Dispatchers.IO) {
            val latest = app.catalog.item(item.id)?.takeIf { it.status == "SYNCED" && it.confirmedAt != null }
                ?: throw ItemProblem("Backup confirmation is required.")
            val sourceUri = latest.sourceUri ?: throw ItemProblem("The device original is unavailable.")
            if (!app.telegram.requireReady() || app.telegram.account().id != destination.accountId) {
                throw ItemProblem("Reconnect to Telegram to verify the backup.")
            }
            val activeDestination = app.catalog.destination() ?: throw ItemProblem("No backup channel is linked.")
            val originalMatches = try { app.mediaLibrary.matchesOriginal(latest) } catch (_: SecurityException) {
                throw ItemProblem("Allow original photos in Folders, then try again.")
            } catch (_: UnsupportedOperationException) {
                throw ItemProblem("Allow original photos in Folders, then try again.")
            }
            if (!originalMatches || !app.protection.checkForTrash(latest, activeDestination)) {
                throw ItemProblem("We couldn’t check that your phone’s copy matches your backup.")
            }
            Uri.parse(sourceUri)
        }
        val request = MediaStore.createTrashRequest(contentResolver, listOf(uri), true)
        trash.launch(IntentSenderRequest.Builder(request.intentSender).build())
    }
}
