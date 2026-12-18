package com.pocketalbums.backup

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal data class StorageChannel(val id: Long, val title: String, val role: String)

private sealed interface GroupStage {
    val key: String
    val depth: Int
    data object List : GroupStage { override val key = "list"; override val depth = 0 }
    data class Channel(val channel: StorageChannel) : GroupStage { override val key = "channel:${channel.id}"; override val depth = 1 }
    data class Group(val group: Trip) : GroupStage { override val key = "group:${group.id}"; override val depth = 1 }
    data class PickBackups(val group: Trip) : GroupStage { override val key = "pick:${group.id}"; override val depth = 2 }
}

@Composable
internal fun GroupDirectory(
    app: BackupApplication, groups: List<Trip>?, openGroup: String?, filesOnly: Boolean, busy: Boolean,
    destination: Destination?, foundChannels: List<StorageChannel>,
    onBack: () -> Unit, onOpen: (String?) -> Unit, onAccount: () -> Unit,
    onCreate: (String) -> Unit, onFind: () -> Unit, onPickFiles: (Trip) -> Unit,
    onAddFromBackup: (Trip, List<String>, () -> Unit) -> Unit, onRetry: (Trip) -> Unit,
    onSave: (Trip, GroupFile) -> Unit,
    onOpenFile: (Trip, GroupFile) -> Unit,
    onSaveChannelFile: (Long, GroupFile) -> Unit,
    onPickFolder: (() -> Unit)? = null,
    onPickGlobalFiles: (() -> Unit)? = null,
    onCancelItemQueue: (Trip, String) -> Unit = { _, _ -> },
    onCancelGroupQueue: (Trip) -> Unit = {},
    handleBack: Boolean = true,
) {
    val dao = app.database.trips()
    val group = groups?.firstOrNull { it.id == openGroup && it.chatId != null && (!filesOnly || it.fileGroup) }
    val channels = if (destination != null) {
        val mirror by remember(app) {
            app.protection.settings.map { settings -> settings?.mirrorId?.let { it to settings.mirrorTitle } }.distinctUntilChanged()
        }.collectAsStateWithLifecycle(null)
        remember(destination.chatId, destination.title, mirror, foundChannels) {
            buildList {
                add(StorageChannel(destination.chatId, destination.title, "Main backup channel"))
                mirror?.let { (id, title) -> add(StorageChannel(id, title ?: "Second backup", "Second backup channel")) }
                addAll(foundChannels)
            }.distinctBy { it.id }.map { channel ->
                foundChannels.firstOrNull { it.id == channel.id }?.let { channel.copy(title = it.title) } ?: channel
            }
        }
    } else emptyList()
    var channelId by rememberSaveable(filesOnly) { mutableStateOf<Long?>(null) }
    val channel = channels.firstOrNull { it.id == channelId }
    var creating by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    var choosingBackups by rememberSaveable(openGroup) { mutableStateOf(false) }
    var choosingSource by rememberSaveable(openGroup) { mutableStateOf(false) }
    fun goBack() {
        when {
            choosingBackups -> choosingBackups = false
            channelId != null -> channelId = null
            openGroup != null -> onOpen(null)
            else -> onBack()
        }
    }
    BackHandler(enabled = handleBack) { if (!busy) goBack() }

    if (groups == null || (openGroup != null && group == null)) {
        val title = when {
            openGroup != null -> "Group"
            !filesOnly -> "Telegram storage & account"
            else -> null
        }
        DirectoryLoading(title, ::goBack)
        return
    }

    val groupStage: GroupStage = when {
        channel != null -> GroupStage.Channel(channel)
        group == null -> GroupStage.List
        choosingBackups -> GroupStage.PickBackups(group)
        else -> GroupStage.Group(group)
    }
    AnimatedContent(
        targetState = groupStage,
        contentKey = { it.key },
        transitionSpec = {
            when {
                targetState.depth > initialState.depth -> applePushTransition(targetState.depth.toFloat())
                targetState.depth < initialState.depth -> applePopTransition(targetState.depth.toFloat())
                else -> appleTabTransition()
            }
        },
        label = "GroupDirectoryNav",
    ) { stage ->
        when (stage) {
            is GroupStage.Channel -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                val activeChannel = stage.channel
                GroupContents(app, channelLabel(activeChannel.title), activeChannel.id, StorageKind.BACKUP,
                    onBack = ::goBack, onSave = { onSaveChannelFile(activeChannel.id, it) })
            }
            GroupStage.List -> Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            if (!filesOnly) ScreenBar("Telegram storage & account", ::goBack, !busy)
            if (busy) LinearProgressIndicator(
                Modifier.fillMaxWidth(),
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                strokeCap = StrokeCap.Round,
            )
            val visible = remember(groups, filesOnly) { groups.filter { it.chatId != null && (!filesOnly || it.fileGroup) } }
            LazyColumn(contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (filesOnly) item {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { creating = true },
                            enabled = !busy,
                            shape = ButtonShape,
                            modifier = Modifier.heightIn(min = 42.dp),
                        ) {
                            Icon(Icons.Outlined.CreateNewFolder, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("New file group")
                        }
                        if (onPickGlobalFiles != null) {
                            OutlinedButton(
                                onClick = onPickGlobalFiles,
                                enabled = !busy,
                                shape = ButtonShape,
                                modifier = Modifier.heightIn(min = 42.dp),
                            ) {
                                Icon(Icons.Outlined.Description, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Add files")
                            }
                        }
                        if (onPickFolder != null) {
                            OutlinedButton(
                                onClick = onPickFolder,
                                enabled = !busy,
                                shape = ButtonShape,
                                modifier = Modifier.heightIn(min = 42.dp),
                            ) {
                                Icon(Icons.Outlined.FolderOpen, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Add folder")
                            }
                        }
                    }
                }
                if (!filesOnly) {
                    item { ActionCard(Icons.Outlined.AccountCircle, "Telegram account", "See your account, get missing photos back or sign out.", onAccount, !busy) }
                    item {
                        OutlinedButton(
                            onClick = onFind,
                            enabled = !busy,
                            shape = ButtonShape,
                            modifier = Modifier.heightIn(min = 42.dp),
                        ) { Text("Find my backups and groups") }
                    }
                    if (channels.isNotEmpty()) item { SectionLabel("Backup channels") }
                }
                if (visible.isEmpty() && channels.isEmpty()) item {
                    if (filesOnly) EmptyStateCard(Icons.Outlined.FolderShared, "No file groups yet",
                        "Create a group, then open it to add documents.")
                    else EmptyStateCard(Icons.Outlined.Storage, "No storage found", "Find your StillRoom backups and groups in Telegram.",
                        action = "Find my backups and groups", onAction = onFind)
                }
                items(channels, key = { it.id }, contentType = { "channel" }) { entry ->
                    ActionCard(Icons.Outlined.CloudDone, channelLabel(entry.title), entry.role, { channelId = entry.id }, !busy)
                }
                if (!filesOnly && visible.isNotEmpty()) item { SectionLabel("Private groups") }
                items(visible, key = { it.id }, contentType = { "group" }) { entry ->
                    val kind = if (entry.fileGroup) "File group" else "Trip group"
                    ActionCard(if (entry.fileGroup) Icons.Outlined.FolderShared else Icons.Outlined.PhotoAlbum,
                        entry.name, if (entry.joined) "$kind · Shared with you" else kind, { onOpen(entry.id) }, !busy)
                }
            }
        }
        is GroupStage.PickBackups -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            val activeGroup = stage.group
            BackupTripPicker(app, activeGroup, null, "My file backup", busy, ::goBack) { ids ->
                onAddFromBackup(activeGroup, ids) { choosingBackups = false }
            }
        }
        is GroupStage.Group -> Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            val activeGroup = stage.group
            val queue by remember(activeGroup.id) { dao.watchItems(activeGroup.id) }.collectAsStateWithLifecycle(emptyList())
            val copied = queue.count { it.shareState == "SHARED" }
            val waiting = queue.count { it.shareState in setOf("QUEUED", "CHECKING") && it.status != "FAILED" }
            val failed = queue.count { it.shareState == "FAILED" ||
                (it.shareState == "QUEUED" && it.status in setOf("FAILED", "SKIPPED")) }
            var refreshAfterCopy by remember(activeGroup.id) { mutableIntStateOf(0) }
            LaunchedEffect(waiting, copied) { if (waiting == 0) refreshAfterCopy = copied }
            GroupContents(app, activeGroup.name, checkNotNull(activeGroup.chatId), if (activeGroup.fileGroup) StorageKind.FILES else StorageKind.TRIP,
                onBack = ::goBack, refreshKey = refreshAfterCopy, busy = busy,
                onSave = if (activeGroup.fileGroup) ({ file -> onSave(activeGroup, file) }) else null,
                onOpenExternal = if (activeGroup.fileGroup) ({ file -> onOpenFile(activeGroup, file) }) else null) {
                if (activeGroup.fileGroup && !activeGroup.joined) Column(
                    Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(
                        onClick = { choosingSource = true },
                        enabled = !busy,
                        shape = ButtonShape,
                        modifier = Modifier.heightIn(min = 42.dp),
                    ) {
                        Icon(Icons.Outlined.Add, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Add documents")
                    }

                    val waitingList = remember(queue) {
                        queue.filter { it.shareState == "CHECKING" ||
                            (it.shareState == "QUEUED" && it.status !in setOf("FAILED", "SKIPPED")) }
                    }
                    if (waitingList.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "Waiting to save or add · ${waitingList.size}",
                                style = MaterialTheme.typography.bodySmall,
                                color = IosSecondary,
                            )
                            if (waitingList.any { it.shareState == "QUEUED" }) TextButton(
                                onClick = { onCancelGroupQueue(activeGroup) },
                                enabled = !busy,
                            ) {
                                Icon(Icons.Outlined.HighlightOff, null, Modifier.size(16.dp), tint = IosRed)
                                Spacer(Modifier.width(4.dp))
                                Text("Remove waiting files", color = IosRed)
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            waitingList.forEach { waitingItem ->
                                Surface(
                                    shape = PanelShape,
                                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                                    border = PanelBorder(),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        IconBadge(Icons.Outlined.CloudUpload)
                                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                            Text(
                                                text = waitingItem.filename,
                                                style = MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp),
                                                color = MaterialTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = when {
                                                    waitingItem.shareState == "CHECKING" -> "Confirming group copy"
                                                    waitingItem.status == "UPLOADING" -> "Backing up the original"
                                                    waitingItem.status == "SYNCED" -> "Waiting to add to group"
                                                    else -> "Waiting for backup"
                                                },
                                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                                                color = IosSecondary,
                                            )
                                        }
                                        if (waitingItem.shareState == "QUEUED") IconButton(
                                            onClick = { onCancelItemQueue(activeGroup, waitingItem.id) },
                                            enabled = !busy,
                                        ) {
                                            Icon(
                                                Icons.Outlined.HighlightOff,
                                                contentDescription = "Stop adding to group",
                                                tint = IosRed,
                                                modifier = Modifier.size(20.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (failed > 0) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("$failed files need attention.", style = MaterialTheme.typography.bodySmall, color = IosRed)
                            TextButton(onClick = { onRetry(activeGroup) }, enabled = !busy) { Text("Retry files") }
                        }
                    }
                }
            }
        }
        }
    }
    if (choosingSource && group != null) StillRoomDialog(
        onDismissRequest = { choosingSource = false }, title = { Text("Add documents") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Anyone you invite to this group can see the documents you add.")
                ActionCard(Icons.Outlined.PhoneAndroid, "From this phone", "Pick files from your phone.", {
                    choosingSource = false
                    onPickFiles(group)
                })
                ActionCard(Icons.Outlined.CloudDone, "From private backup", "Pick files you’ve saved in StillRoom.", {
                    choosingSource = false
                    choosingBackups = true
                })
            }
        },
        confirmButton = { TextButton(onClick = { choosingSource = false }) { Text("Cancel") } },
    )
    if (creating) StillRoomDialog(
        onDismissRequest = { creating = false }, title = { Text("Name your file group") },
        text = {
            FormField(name, { name = it.take(64) }, singleLine = true,
                label = "Group name", placeholder = { Text("Important documents") })
        },
        confirmButton = { TextButton(enabled = !busy && name.isNotBlank(), onClick = {
            onCreate(name.trim())
            creating = false
            name = ""
        }) { Text("Create private group") } },
        dismissButton = { TextButton(onClick = { creating = false }) { Text("Cancel") } },
    )
}
