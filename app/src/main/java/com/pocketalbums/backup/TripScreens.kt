package com.pocketalbums.backup

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import coil3.compose.AsyncImage
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.drinkless.tdlib.TdApi

private sealed interface TripStage {
    val key: String
    val depth: Int
    data object List : TripStage { override val key = "list"; override val depth = 0 }
    data class Detail(val trip: Trip) : TripStage { override val key = "detail:${trip.id}"; override val depth = 1 }
    data class Group(val trip: Trip, override val depth: Int) : TripStage { override val key = "group:${trip.id}" }
    data class Adding(val trip: Trip) : TripStage { override val key = "adding:${trip.id}"; override val depth = 2 }
}

private sealed interface TripPickerStage {
    val key: String
    val depth: Int
    data class List(val fromBackup: Boolean) : TripPickerStage {
        override val key = "list:$fromBackup"
        override val depth = if (fromBackup) 1 else 0
    }
    data class Backup(val folderKey: String?, val folderLabel: String) : TripPickerStage {
        override val key = "backup:${folderKey ?: "all"}"
        override val depth = 2
    }
    data class Folder(val folder: Album) : TripPickerStage {
        override val key = "folder:${folder.key}"
        override val depth = 1
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TripHome(
    app: BackupApplication, trips: List<Trip>?, openId: String?, busy: Boolean, albums: List<Album>, access: MediaAccess,
    bottomBarPadding: Dp = 0.dp,
    onPermission: () -> Unit, onOpen: (String?) -> Unit,
    onCreate: (String) -> Unit, onDiscover: () -> Unit, onOpenMedia: (String, List<String>) -> Unit,
    onAdd: (String, List<String>, () -> Unit) -> Unit, onRemove: (String, String) -> Unit,
    onRemovePublished: (String, Long, String?, () -> Unit) -> Unit,
    onAddFromFolder: (String, Album, Set<Uri>, () -> Unit) -> Unit,
    onCreateGroup: (Trip) -> Unit, onInvite: (Trip) -> Unit, onPublish: (Trip) -> Unit,
    onZip: (Trip) -> Unit, onShareZip: (Uri) -> Unit,
) {
    val dao = app.database.trips()
    val trip = trips?.firstOrNull { it.id == openId && !it.fileGroup }
    var creating by remember { mutableStateOf(false) }
    var title by rememberSaveable { mutableStateOf("") }
    var adding by rememberSaveable(openId) { mutableStateOf(false) }
    var confirmPublish by remember { mutableStateOf(false) }
    var viewGroup by remember(openId) { mutableStateOf(false) }
    var managingGuest by remember(openId) { mutableStateOf(false) }
    var removal by remember(openId) { mutableStateOf<TripRow?>(null) }
    var showTripHelp by remember { mutableStateOf(false) }

    BackHandler(openId != null) {
        when {
            adding -> adding = false
            managingGuest -> managingGuest = false
            viewGroup -> viewGroup = false
            else -> onOpen(null)
        }
    }
    if (trips == null || (openId != null && trip == null)) {
        DirectoryLoading(if (openId != null) "Trip" else null, onBack = { onOpen(null) })
        return
    }
    val tripStage: TripStage = when {
        trip == null -> TripStage.List
        (trip.joined && !managingGuest) || viewGroup -> TripStage.Group(trip, if (trip.joined && !managingGuest) 1 else 2)
        adding -> TripStage.Adding(trip)
        else -> TripStage.Detail(trip)
    }
    AnimatedContent(
        targetState = tripStage,
        contentKey = { it.key },
        transitionSpec = {
            when {
                targetState.depth > initialState.depth -> applePushTransition(targetState.depth.toFloat())
                targetState.depth < initialState.depth -> applePopTransition(targetState.depth.toFloat())
                else -> appleTabTransition()
            }
        },
        label = "TripHomeNav",
    ) { stage ->
        when (stage) {
            TripStage.List -> Column(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .padding(bottom = bottomBarPadding),
            ) {
                ScreenBar("Share", subtitle = "Make an album to share with friends")
                val photoTrips = remember(trips) { trips.filterNot { it.fileGroup } }
                LazyColumn(contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = { creating = true },
                                shape = ButtonShape,
                                modifier = Modifier.heightIn(min = 42.dp),
                            ) {
                                Text("New trip")
                            }
                            OutlinedButton(
                                onClick = onDiscover,
                                enabled = !busy,
                                shape = ButtonShape,
                                modifier = Modifier.heightIn(min = 42.dp),
                            ) {
                                Text("Find shared trips")
                            }
                            IconButton(
                                onClick = { showTripHelp = true },
                                modifier = Modifier.size(42.dp),
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Outlined.HelpOutline,
                                    contentDescription = "How shared trips work",
                                    tint = IosSecondary,
                                )
                            }
                        }
                    }
                    item {
                        Text(
                            text = "Keep trip photos together. You choose when to share them.",
                            style = MaterialTheme.typography.labelSmall,
                            color = IosSecondary,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                    }
                    if (photoTrips.isEmpty()) item {
                        EmptyStateCard(
                            Icons.Outlined.PhotoAlbum,
                            "No trips yet",
                            "Make your first trip and pick a few photos. Only you can see them until you share.",
                        )
                    }
                    items(photoTrips, key = { it.id }, contentType = { "trip" }) { entry ->
                        ActionCard(
                            Icons.Outlined.PhotoAlbum,
                            entry.name,
                            when {
                                entry.joined -> "Shared with you"
                                entry.chatId == null -> "Only you (Private)"
                                else -> "Private Telegram group linked"
                            },
                            { onOpen(entry.id) },
                        )
                    }
                }
            }
            is TripStage.Group -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                val activeTrip = stage.trip
                GroupContents(app, activeTrip.name, checkNotNull(activeTrip.chatId), StorageKind.TRIP,
                    onBack = { if (viewGroup) viewGroup = false else onOpen(null) },
                    onRemove = { file, done -> onRemovePublished(activeTrip.id, file.messageId, null, done) },
                    onContribute = if (activeTrip.joined) ({ managingGuest = true }) else null)
            }
            is TripStage.Adding -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                val activeTrip = stage.trip
                TripPicker(app, activeTrip, busy, albums, access, onPermission, onBack = { adding = false },
                    onAdd = { ids -> onAdd(activeTrip.id, ids) { adding = false } },
                    onAddFromFolder = { folder, selected, done -> onAddFromFolder(activeTrip.id, folder, selected, done) })
            }
            is TripStage.Detail -> {
                val activeTrip = stage.trip
                val rows by remember(activeTrip.id) { dao.watchItems(activeTrip.id) }.collectAsStateWithLifecycle(emptyList())
                val zip = activeTrip.zipJobId?.let { id ->
                    val flow = remember(id) { app.database.exports().watchJob(id) }
                    flow.collectAsStateWithLifecycle(null).value
                }
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    ScreenBar(
                        title = activeTrip.name,
                        onBack = { if (managingGuest) managingGuest = false else onOpen(null) },
                        subtitle = "${rows.size} items · Private until shared",
                    )
                    LazyColumn(contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        item {
                            OutlinedCard(shape = PanelShape, border = PanelBorder(),
                                colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { adding = true }, enabled = !busy, shape = ButtonShape,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)) { Text("Add photos and videos") }
                                    if (rows.any { it.status != "SYNCED" }) {
                                        Text("Wait for these photos and videos to finish saving. Then share them or make a ZIP.",
                                            style = MaterialTheme.typography.bodySmall)
                                    }
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        OutlinedButton(onClick = { onZip(activeTrip) }, shape = ButtonShape,
                                            enabled = !busy && rows.isNotEmpty() && rows.all { it.status == "SYNCED" } &&
                                                zip?.finished != false) { Text("Save trip as ZIP") }
                                        if (zip?.state == "COMPLETE") TextButton(onClick = { onShareZip(Uri.parse(zip.target)) }) {
                                            Text("Share saved ZIP")
                                        }
                                    }
                                    if (zip?.finished == false) Text("Saving your trip as one ZIP file. See Backup for progress.",
                                        style = MaterialTheme.typography.bodySmall)
                                    HairlineDivider()
                                    if (activeTrip.chatId == null) {
                                        Text("Only you can see this trip. Make a Telegram group to invite friends.",
                                            style = MaterialTheme.typography.bodySmall)
                                        OutlinedButton(onClick = { onCreateGroup(activeTrip) }, enabled = !busy, shape = ButtonShape) {
                                            Text("Create private trip group")
                                        }
                                    } else {
                                        val shared = rows.count { it.shareState == "SHARED" }
                                        val pending = rows.count { it.shareState in setOf("QUEUED", "CHECKING") }
                                        val failed = rows.count { it.shareState == "FAILED" }
                                        Text("$shared shared · $pending to send or confirm" + if (failed > 0) " · $failed need retry" else "",
                                            style = MaterialTheme.typography.titleSmall)
                                        if (!activeTrip.joined) {
                                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                TextButton(onClick = { onInvite(activeTrip) }, enabled = !busy) { Text("Share invite") }
                                                TextButton(onClick = { viewGroup = true }) { Text("View shared group") }
                                            }
                                        }
                                        OutlinedButton(onClick = { confirmPublish = true }, shape = ButtonShape, enabled = !busy && pending == 0 &&
                                            rows.any { it.shareState in setOf("PRIVATE", "FAILED") } && rows.all { it.status == "SYNCED" }) {
                                            Text("Share items to the group")
                                        }
                                        Text(if (activeTrip.joined) "Only the photos you share go to the group. The group owner controls who can post."
                                            else "New photos stay private until you share them. Approve friends in Telegram.",
                                            style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                        if (rows.isNotEmpty()) item {
                            GroupedPanel {
                                rows.forEachIndexed { index, row ->
                                    if (index > 0) HairlineDivider(Modifier.padding(start = 74.dp))
                                    ListItem(
                                        headlineContent = { Text(row.filename, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        supportingContent = { when (row.shareState) {
                                            "SHARED" -> Text("Shared in group")
                                            "QUEUED", "CHECKING" -> Text("Waiting for Telegram")
                                            "FAILED" -> Text("Sharing needs retry")
                                            else -> MediaStatus(row.status)
                                        } },
                                        leadingContent = {
                                            row.thumbnail?.let {
                                                AsyncImage(File(it), null, contentScale = ContentScale.Crop,
                                                    modifier = Modifier.size(46.dp).clip(RoundedCornerShape(8.dp)))
                                            }
                                        },
                                        trailingContent = {
                                            if (row.shareState !in setOf("QUEUED", "CHECKING")) {
                                                TextButton(onClick = { removal = row }, enabled = !busy) { Text("Remove from trip") }
                                            }
                                        },
                                        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                                        modifier = Modifier.clickable { onOpenMedia(row.id, rows.map { it.id }) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (showTripHelp) StillRoomDialog(
        onDismissRequest = { showTripHelp = false },
        icon = { Icon(Icons.Outlined.Info, contentDescription = null, tint = IosBlue) },
        title = { Text("How to share a trip") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Tap New trip and pick photos. Only you can see them at first.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "To share, make a group and send friends the invite. Approve them in Telegram, then share your photos.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "Got an invite? Join the group in Telegram. Once you’re in, tap Find shared trips here.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { showTripHelp = false }) {
                Text("Got it")
            }
        },
    )
    if (creating) StillRoomDialog(
        onDismissRequest = { creating = false },
        title = { Text("Name your trip") },
        text = {
            FormField(title, { title = it.take(64) }, singleLine = true, label = "Trip name")
        },
        confirmButton = {
            TextButton(enabled = title.isNotBlank() && !busy, onClick = {
                creating = false
                onCreate(title.trim())
                title = ""
            }) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = { creating = false }) { Text("Cancel") } },
    )
    val row = removal
    if (row != null && trip != null) StillRoomDialog(
        onDismissRequest = { if (!busy) removal = null }, title = { Text("Remove ${row.filename}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (row.shareState == "SHARED")
                    "This removes the photo from your trip. Friends can still see it in the group."
                    else "This only removes it from the trip. You keep the original and your backup.")
                if (row.sharedMessageId != null) {
                    Text("Remove from trip and group also deletes the post for everyone.")
                    OutlinedButton(onClick = {
                        onRemovePublished(trip.id, row.sharedMessageId, row.id) { removal = null }
                    }, enabled = !busy, shape = ButtonShape) { Text("Remove from trip and group") }
                } else if (row.shareState == "SHARED") {
                    TextButton(onClick = { removal = null; viewGroup = true }) { Text("Find the post in the shared group") }
                }
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = { removal = null; onRemove(trip.id, row.id) }) {
            Text(if (row.shareState == "SHARED") "Remove from trip only" else "Remove from trip")
        } },
        dismissButton = { TextButton(enabled = !busy, onClick = { removal = null }) { Text("Cancel") } },
    )
    if (confirmPublish && trip != null) StillRoomDialog(
        onDismissRequest = { confirmPublish = false },
        title = { Text("Share these files?") },
        text = { Text("Everyone in the group can download the files you added to this trip. Photos may show where you took them.") },
        confirmButton = { TextButton(onClick = { confirmPublish = false; onPublish(trip) }) { Text("Share in group") } },
        dismissButton = { TextButton(onClick = { confirmPublish = false }) { Text("Cancel") } },
    )
}

@Composable
private fun TripPicker(app: BackupApplication, trip: Trip, busy: Boolean,
    albums: List<Album>, access: MediaAccess, onPermission: () -> Unit, onBack: () -> Unit,
    onAdd: (List<String>) -> Unit, onAddFromFolder: (Album, Set<Uri>, () -> Unit) -> Unit) {
    var fromBackup by rememberSaveable(trip.id) { mutableStateOf(false) }
    var folderKey by rememberSaveable(trip.id) { mutableStateOf<String?>(null) }
    var allBackups by rememberSaveable(trip.id) { mutableStateOf(false) }
    val deviceFolders = remember(albums) { albums.filterNot { it.key.startsWith("saf:") } }
    val folders = if (fromBackup) {
        remember(trip.id) { app.database.trips().candidateFolders(trip.id) }.collectAsStateWithLifecycle(emptyList()).value
    } else deviceFolders
    val folder = folders.firstOrNull { it.key == folderKey }
    fun goBack() {
        when {
            folderKey != null || allBackups -> { folderKey = null; allBackups = false }
            fromBackup -> fromBackup = false
            else -> onBack()
        }
    }
    BackHandler { if (!busy) goBack() }
    val pickerStage: TripPickerStage = when {
        fromBackup && (folderKey != null || allBackups) ->
            TripPickerStage.Backup(folderKey, folder?.label ?: "My backup")
        folder != null -> TripPickerStage.Folder(folder)
        else -> TripPickerStage.List(fromBackup)
    }
    AnimatedContent(
        targetState = pickerStage,
        contentKey = { it.key },
        transitionSpec = {
            when {
                targetState.depth > initialState.depth -> applePushTransition(targetState.depth.toFloat())
                targetState.depth < initialState.depth -> applePopTransition(targetState.depth.toFloat())
                else -> appleTabTransition()
            }
        },
        label = "TripPickerNav",
    ) { stage ->
        when (stage) {
            is TripPickerStage.Backup -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                BackupTripPicker(app, trip, stage.folderKey, stage.folderLabel, busy, ::goBack, onAdd)
            }
            is TripPickerStage.Folder -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                val activeFolder = stage.folder
                FolderPreview(app, activeFolder, access, busy,
                    onBack = ::goBack, onPermission = onPermission, onQueue = { selected, clear ->
                        onAddFromFolder(activeFolder, selected) { clear(); folderKey = null }
                    })
            }
            is TripPickerStage.List -> Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                val backupList = stage.fromBackup
                ScreenBar(if (backupList) "Choose a backup folder" else "Add to ${trip.name}", ::goBack, !busy)
                val canBrowse = backupList || access != MediaAccess.NONE
                Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(onClick = {
                        folderKey = null
                        if (backupList) allBackups = true else fromBackup = true
                    }, enabled = !busy, shape = ButtonShape) {
                        Text(if (backupList) "Show all backup items" else "Choose from my backup")
                    }
                    if (!canBrowse) TextButton(onClick = onPermission, enabled = !busy) { Text("Allow photo and video access") }
                    if (!backupList && access == MediaAccess.PARTIAL) {
                        Text("Only photos and videos you let StillRoom see are shown.", style = MaterialTheme.typography.bodySmall)
                    }
                    if (canBrowse && folders.isEmpty()) Text(if (backupList) "No backup folders with items to add."
                        else "No phone folders available yet.", Modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
                }
                if (canBrowse) LazyColumn(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(folders, key = { it.key }, contentType = { "tripFolder" }) { entry ->
                        val path = entry.key.substringAfter(':').takeIf { it.isNotEmpty() && it != entry.label }
                        ActionCard(Icons.Outlined.Folder, entry.label, path ?: "Folder", { folderKey = entry.key }, !busy)
                    }
                }
            }
        }
    }
}

@Composable
internal fun BackupTripPicker(app: BackupApplication, trip: Trip, folderKey: String?, folderLabel: String,
    busy: Boolean, onBack: () -> Unit, onAdd: (List<String>) -> Unit) {
    val dao = app.database.trips()
    val candidates = remember(trip.id, folderKey) {
        Pager(PagingConfig(pageSize = 48, enablePlaceholders = false)) {
            dao.candidates(trip.id, folderKey, trip.fileGroup)
        }.flow
    }.collectAsLazyPagingItems()
    var selection by remember(trip.id, folderKey) { mutableStateOf(emptySet<String>()) }
    var dragStart by remember(trip.id, folderKey) { mutableStateOf(emptySet<String>()) }
    var selectingAll by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val enabled = !busy && !selectingAll
    Column {
        ScreenBar(folderLabel, onBack, !busy, subtitle = "Choose items to add to ${trip.name}")
        TripPickerSelectionControls(enabled, candidates.itemCount > 0, { selection.size },
            onAdd = { onAdd(selection.toList()) }, onSelectAll = {
                selectingAll = true
                scope.launch {
                    try {
                        selection = dao.candidateIds(trip.id, folderKey, trip.fileGroup).toSet()
                    } finally {
                        selectingAll = false
                    }
                }
            }, onClear = { selection = emptySet() })
        if (candidates.itemCount == 0 && candidates.loadState.refresh is androidx.paging.LoadState.NotLoading) Text("No items to add.",
            Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
        LazyColumn(state = list, modifier = Modifier.dragSelection(enabled, indexAt = { point ->
            list.layoutInfo.visibleItemsInfo.firstOrNull { point.y >= it.offset && point.y < it.offset + it.size }?.index
        }, scrollBy = { list.scrollBy(it) }, selectRange = { range, starting ->
            if (starting) dragStart = selection
            val visibleRange = range.first.coerceAtLeast(0)..range.last.coerceAtMost(candidates.itemCount - 1)
            selection = dragStart + visibleRange.mapNotNull { candidates.peek(it)?.id }
        })) {
            items(candidates.itemCount, key = candidates.itemKey { it.id }, contentType = { "candidate" }) { index ->
                val row = candidates[index] ?: return@items
                TripCandidateRow(row, enabled, isSelected = { row.id in selection }) {
                    selection = if (it) selection + row.id else selection - row.id
                }
            }
        }
    }
}

@Composable
private fun TripPickerSelectionControls(enabled: Boolean, hasCandidates: Boolean, selectedCount: () -> Int,
    onAdd: () -> Unit, onSelectAll: () -> Unit, onClear: () -> Unit) {
    val count = selectedCount()
    Column(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Button(onClick = onAdd, enabled = count > 0 && enabled, shape = ButtonShape,
            modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp)) { Text("Add selected ($count)") }
        if (hasCandidates) BulkSelectionActions(count, enabled, onSelectAll, onClear)
    }
}

@Composable
private fun TripCandidateRow(row: TripRow, enabled: Boolean, isSelected: () -> Boolean, onToggle: (Boolean) -> Unit) {
    val checked = rememberSelected(isSelected)
    val date = remember(row.capturedAt) { row.capturedAt?.let(::shortDate) ?: "Date unknown" }
    val thumbnail = remember(row.thumbnail) { row.thumbnail?.let(::File) }
    ListItem(
        headlineContent = { Text(row.filename, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(date) },
        leadingContent = {
            thumbnail?.let {
                AsyncImage(it, null, contentScale = ContentScale.Crop,
                    modifier = Modifier.size(46.dp).clip(RoundedCornerShape(8.dp)))
            }
        },
        trailingContent = { Checkbox(checked, onCheckedChange = null) },
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.background),
        modifier = Modifier.toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = onToggle),
    )
}

internal data class GroupFile(val name: String, val fileId: Int, val mime: String,
    val messageId: Long, val isOutgoing: Boolean = false, val folder: String? = null) {
    val isVideo get() = mime.startsWith("video/")
    val isPhoto get() = mime.startsWith("image/")
}

internal enum class StorageKind { TRIP, FILES, BACKUP }

@Composable
internal fun GroupContents(app: BackupApplication, title: String, chatId: Long, kind: StorageKind,
    onBack: () -> Unit,
    onContribute: (() -> Unit)? = null, onSave: ((GroupFile) -> Unit)? = null,
    onRemove: ((GroupFile, () -> Unit) -> Unit)? = null, onOpenExternal: ((GroupFile) -> Unit)? = null,
    refreshKey: Int = 0, busy: Boolean = false, controls: @Composable () -> Unit = {}) {
    var media by remember(chatId) { mutableStateOf<List<GroupFile>>(emptyList()) }
    var pending by remember(chatId) { mutableStateOf(true) }
    var failure by remember(chatId) { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var cursor by remember(chatId, refreshKey) { mutableLongStateOf(0) }
    var older by remember(chatId) { mutableStateOf<Long?>(null) }
    var selected by remember(chatId) { mutableStateOf<GroupFile?>(null) }
    var removal by remember(chatId) { mutableStateOf<GroupFile?>(null) }
    LaunchedEffect(chatId, reload, refreshKey) {
        pending = true
        failure = false
        try {
            app.protection.requireAccount()
            if (kind == StorageKind.BACKUP) app.telegram.validatedChat(chatId)
            else app.telegram.validateAppGroup(chatId, requireOwner = false, fileGroup = kind == StorageKind.FILES)
            val before = cursor
            val page = app.telegram.history(chatId, before = before, limit = 100).filter { before == 0L || it.id < before }
            val files = page.mapNotNull { message ->
                if (message.sendingState != null) return@mapNotNull null
                val metadata = if (kind == StorageKind.BACKUP) backupMetadata(message) ?: return@mapNotNull null else null
                when (val content = message.content) {
                    is TdApi.MessageDocument -> {
                        val doc = content.document
                        val mime = metadata?.mime ?: doc.mimeType
                        if (kind != StorageKind.TRIP || mime.startsWith("image/") || mime.startsWith("video/")) {
                            val folder = if (metadata != null) {
                                app.catalog.item(metadata.id)?.albumLabel ?: app.restoredFolderName(metadata.albumKey, metadata.album)
                            } else app.database.trips().sharedFolder(chatId, message.id)
                            GroupFile(doc.fileName.ifBlank { "Document" }, doc.document.id, mime, message.id, message.isOutgoing, folder)
                        } else null
                    }
                    is TdApi.MessagePhoto -> content.photo.sizes.maxByOrNull { it.width.toLong() * it.height }?.let {
                        if (kind != StorageKind.TRIP) null else GroupFile("Photo", it.photo.id, "image/jpeg", message.id, message.isOutgoing)
                    }
                    is TdApi.MessageVideo -> if (kind != StorageKind.TRIP) null else
                        GroupFile(content.video.fileName.ifBlank { "Video" }, content.video.video.id, "video/mp4", message.id, message.isOutgoing)
                    else -> null
                }
            }
            media = if (before == 0L) files else (media + files).distinctBy { it.messageId }
            older = page.minOfOrNull { it.id }
        } catch (_: TimeoutCancellationException) {
            failure = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failure = true
        } finally {
            pending = false
        }
    }
    val opened = selected
    var lastOpened by remember(chatId) { mutableStateOf<GroupFile?>(null) }
    if (opened != null) lastOpened = opened
    val activeOpened = opened ?: lastOpened
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            ScreenBar(
                title = title,
                onBack = onBack,
                subtitle = when (kind) {
                    StorageKind.TRIP -> "Photos and videos shared in this group"
                    StorageKind.FILES -> "Documents and files in this Telegram group"
                    StorageKind.BACKUP -> "Originals saved in this Telegram channel"
                },
            ) {
                IconButton(onClick = { cursor = 0; reload++ }, enabled = !pending, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Outlined.Refresh, "Refresh", modifier = Modifier.size(21.dp))
                }
            }
            controls()
            if (onContribute != null) Row(Modifier.padding(horizontal = 10.dp)) {
                TextButton(onClick = onContribute) { Text("Add my photos and videos") }
            }
            if (pending) LinearProgressIndicator(
                Modifier.fillMaxWidth(),
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                strokeCap = StrokeCap.Round,
            )
            else if (failure) Text("Check your internet and make sure you can open this group in Telegram. Then tap Refresh.",
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
            else if (media.isEmpty()) Text(if (kind == StorageKind.TRIP) "No shared photos or videos on this page." else "No files on this page.",
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
            LazyColumn(contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(media, key = { it.messageId }, contentType = { "groupFile" }) { file ->
                    Surface(shape = PanelShape, color = MaterialTheme.colorScheme.surfaceContainerLow, border = PanelBorder()) {
                        ListItem(
                            headlineContent = { Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            supportingContent = { Text(file.folder ?: when {
                                file.isVideo -> "Video"
                                file.isPhoto -> "Photo"
                                else -> file.mime.ifBlank { "File" }
                            }) },
                            trailingContent = {
                                Row {
                                    if (onSave != null) IconButton(onClick = { onSave(file) }) {
                                        Icon(Icons.Outlined.Download, "Save a copy of ${file.name}")
                                    }
                                    if (onRemove != null && file.isOutgoing) IconButton(onClick = { removal = file }) {
                                        Icon(Icons.Outlined.DeleteOutline, "Remove ${file.name} from the Telegram group")
                                    }
                                }
                            },
                            leadingContent = { IconBadge(when {
                                file.isVideo -> Icons.Outlined.VideoFile
                                file.isPhoto -> Icons.Outlined.Image
                                else -> Icons.Outlined.Description
                            }) },
                            colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            modifier = if (kind == StorageKind.FILES || file.isPhoto || file.isVideo) {
                                Modifier.clickable { selected = file }
                            } else Modifier,
                        )
                    }
                }
                older?.let { next -> item {
                    TextButton(onClick = { cursor = next; reload++ }, enabled = !pending) { Text("Show older items") }
                } }
            }
        }
        AnimatedVisibility(
            visible = opened != null,
            enter = AppleViewerEnter,
            exit = AppleViewerExit,
            modifier = Modifier.fillMaxSize(),
        ) {
            val currentOpened = activeOpened
            if (currentOpened != null) {
                BackHandler { selected = null }
                val visualItems = media.filter { it.isPhoto || it.isVideo }
                val previewItems = if (currentOpened in visualItems) visualItems else listOf(currentOpened)
                val pager = rememberPagerState(initialPage = previewItems.indexOf(currentOpened).coerceAtLeast(0)) { previewItems.size }
                val activeEntry = previewItems.getOrNull(pager.currentPage) ?: currentOpened
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                    ScreenBar(activeEntry.name, { selected = null }) {
                        if (onSave != null) IconButton(onClick = { onSave(activeEntry) }, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Outlined.Download, "Save a copy", modifier = Modifier.size(21.dp), tint = IosBlue)
                        }
                    }
                    if (kind == StorageKind.FILES && onOpenExternal != null && (activeEntry.isPdf || activeEntry.isText)) {
                        TextButton(onClick = { onOpenExternal(activeEntry) }, Modifier.padding(horizontal = 8.dp), enabled = !busy) {
                            Text("Open with another app")
                        }
                    }
                    if (kind == StorageKind.FILES && busy) LinearProgressIndicator(
                        Modifier.fillMaxWidth(),
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        strokeCap = StrokeCap.Round,
                    )
                    HorizontalPager(
                        state = pager,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        key = { index -> previewItems[index].messageId.toString() },
                    ) { index ->
                        val entry = previewItems[index]
                        val active = index == pager.settledPage
                        var uri by remember(entry.fileId) { mutableStateOf<Uri?>(null) }
                        var downloadProgress by remember(entry.fileId) { mutableStateOf<Float?>(null) }
                        var error by remember(entry.fileId) { mutableStateOf(false) }
                        val lifecycle = LocalLifecycleOwner.current.lifecycle
                        LaunchedEffect(lifecycle, entry.fileId, active) {
                            if (!active || !entry.hasInlinePreview) return@LaunchedEffect
                            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                                error = false
                                downloadProgress = null
                                try {
                                    val onProgress: ((Float?) -> Unit)? =
                                        if (entry.isPhoto || entry.isVideo) ({ progress -> downloadProgress = progress }) else null
                                    app.telegram.withTemporaryDocument(chatId, entry.fileId, onProgress) {
                                        uri = Uri.fromFile(it)
                                        awaitCancellation()
                                    }
                                } catch (_: TimeoutCancellationException) {
                                    error = true
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    error = true
                                } finally {
                                    uri = null
                                }
                            }
                        }
                        Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black), contentAlignment = Alignment.Center) {
                            val current = uri
                            var photoReady by remember(current) { mutableStateOf(false) }
                            when {
                                !active -> Icon(Icons.Outlined.Image, null)
                                error -> Text("Could not open this shared file.", color = androidx.compose.ui.graphics.Color(0xFFD1D1D6))
                                !entry.hasInlinePreview -> EmptyStateCard(Icons.Outlined.Description, "Open in another app",
                                    "Open this file with another app.", Modifier.padding(16.dp),
                                    action = if (onOpenExternal != null && !busy) "Open with another app" else null,
                                    onAction = { onOpenExternal?.invoke(entry) })
                                entry.isPhoto || entry.isVideo -> {
                                    if (current != null && entry.isVideo) VideoViewport(
                                        uri = current, placeholder = { PhotoPlaceholder(null, entry.name, isVideo = true) },
                                        onFrameAvailable = { photoReady = it }, onError = { error = true },
                                    ) else {
                                        if (!photoReady) PhotoPlaceholder(null, entry.name, isVideo = entry.isVideo)
                                        if (current != null) PhotoViewport(current, entry.name, onReady = { photoReady = true }) { error = true }
                                    }
                                    if (!photoReady) OriginalMediaProgress(downloadProgress, current != null, entry.isVideo,
                                        Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp))
                                }
                                current == null -> CircularProgressIndicator(color = androidx.compose.ui.graphics.Color.White, strokeWidth = 2.dp, modifier = Modifier.size(28.dp))
                                entry.isPdf -> PdfPreview(current)
                                entry.isText -> TextFilePreview(current)
                            }
                        }
                    }
                }
            }
        }
    }
    val deleting = removal
    if (deleting != null && onRemove != null) StillRoomDialog(
        onDismissRequest = { removal = null }, title = { Text("Remove from Telegram group?") },
        text = { Text("This removes ${deleting.name} for everyone in this group. Your private backup stays saved.") },
        confirmButton = { TextButton(onClick = {
            removal = null
            onRemove(deleting) { media = media.filterNot { it.messageId == deleting.messageId } }
        }) { Text("Remove from group") } },
        dismissButton = { TextButton(onClick = { removal = null }) { Text("Cancel") } },
    )
}
