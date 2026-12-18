package com.pocketalbums.backup

import android.net.Uri
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import coil3.compose.AsyncImage
import java.text.DateFormat
import java.util.Date

internal enum class MediaAccess { NONE, PARTIAL, FULL }

internal fun attentionCause(item: MediaItem): String = when (item.error) {
    "The source changed or is no longer accessible" -> "We can’t open this file. It may have changed or been deleted."
    null -> if (item.status == "RECONCILING") "Waiting for Telegram to confirm this backup." else "Backup could not finish."
    else -> item.error
}

@Composable
internal fun AttentionGallery(app: BackupApplication, onBack: () -> Unit, onOpen: (MediaItem) -> Unit) {
    val problems by remember(app) { app.catalog.problems() }.collectAsStateWithLifecycle(null)
    Column(Modifier.fillMaxSize()) {
        ScreenBar("Attention", onBack)
        val items = problems
        when {
            items == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            items.isEmpty() -> Text("No files need attention.", Modifier.padding(16.dp))
            else -> LazyVerticalGrid(columns = GridCells.Fixed(2), contentPadding = PaddingValues(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                items(items, key = { it.id }, contentType = { "issue" }) { item ->
                    var thumbnailFailed by remember(item.thumbnail) { mutableStateOf(false) }
                    val model = if (!thumbnailFailed && item.thumbnail != null) thumbnailRequest(item.thumbnail)
                        else if (item.mime.startsWith("image/")) item.sourceUri?.let(Uri::parse) else null
                    val icon = when {
                        item.mime.startsWith("video/") -> Icons.Rounded.PlayArrow
                        item.mime.startsWith("image/") -> Icons.Outlined.Image
                        else -> Icons.Outlined.Description
                    }
                    Column(Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpen(item) },
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(4.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                            Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (model != null) {
                                AsyncImage(model, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                                    onError = { thumbnailFailed = true })
                            }
                        }
                        Text(item.filename, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(attentionCause(item), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
internal fun BackupNavigationIcon(app: BackupApplication) {
    val active by remember(app) {
        combine(app.catalog.watchActive(), app.activeChannelCopy) { upload, copy -> upload != null || copy != null }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(false)
    Icon(if (active) Icons.Outlined.CloudUpload else Icons.Outlined.CloudDone, contentDescription = null, modifier = Modifier.size(22.dp))
}

@Composable
internal fun BackupHome(
    app: BackupApplication, destination: Destination, connected: Boolean, connecting: Boolean, hasFolders: Boolean,
    busy: Boolean, onSignIn: () -> Unit, onFolders: () -> Unit,
    onRun: () -> Unit, onWiFi: (Boolean) -> Unit, onExport: () -> Unit, onSafety: () -> Unit,
    onStorage: () -> Unit, onHelp: () -> Unit, onAttention: () -> Unit,
    exportStatus: @Composable () -> Unit,
) {
    val counts by remember(app) { app.catalog.counts() }.collectAsStateWithLifecycle(emptyList())
    val scanIssue by app.scanIssue.collectAsStateWithLifecycle()
    val hasManualBacklog by remember(app) { app.catalog.hasManualBacklog() }.collectAsStateWithLifecycle(false)
    val active by remember(app) {
        app.catalog.watchActive().map { item ->
            item?.let { MainTransfer(it.filename, it.status == "RECONCILING", it.stagedPath != null) }
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(null)
    val workerRunning by remember(app) { BackupWork.isRunning(app) }.collectAsStateWithLifecycle(false)
    val channelCopy by app.activeChannelCopy.collectAsStateWithLifecycle()
    val mirrorId by remember(app) { app.protection.settings.map { it?.mirrorId }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(null)
    val mirrorPaused by app.protection.mirrorPaused.collectAsStateWithLifecycle()
    val mirrorConfirmation by remember(app) { app.database.protection().watchMirrorConfirmation() }.collectAsStateWithLifecycle(null)
    val health by remember(app) { app.protection.health }.collectAsStateWithLifecycle(CopyHealth(0, 0, 0, 0, 0))
    val saved = health.primary
    val pending by remember(app) { app.catalog.pendingFolders().distinctUntilChanged() }.collectAsStateWithLifecycle(emptyList())
    val waiting = pending.sumOf { if (it.eligible) it.total else 0 }
    var showWaiting by remember { mutableStateOf(false) }
    if (showWaiting) {
        var showPaused by remember { mutableStateOf(false) }
        val titles = remember(pending) {
            folderTitles(pending.distinctBy { it.albumKey }.map { Album(it.albumKey, it.label) })
        }
        StillRoomDialog(
            onDismissRequest = { showWaiting = false },
            title = { Text(if (waiting == 0) "Nothing waiting" else "Waiting for backup · $waiting") },
            text = {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (waiting == 0) Text("No files are waiting to upload.")
                    for (group in pending.filter { it.eligible }) {
                        Text("${titles[group.albumKey] ?: group.label} · ${group.total}")
                    }
                    val paused = pending.filterNot { it.eligible }
                    if (paused.isNotEmpty()) {
                        TextButton(onClick = { showPaused = !showPaused }) {
                            Text(if (showPaused) "Hide folders" else "Show folders with backup off")
                        }
                        androidx.compose.animation.AnimatedVisibility(visible = showPaused) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("These files stay on your phone and don’t count as waiting.")
                                for (group in paused) Text("${titles[group.albumKey] ?: group.label} · ${group.total}")
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showWaiting = false }) { Text("Done") } },
        )
    }
    val skipped = counts.firstOrNull { it.status == "SKIPPED" }?.total ?: 0
    val sending = active != null && workerRunning && connected && destination.issue == null
    val attention = counts.filter { it.status in setOf("FAILED", "RECONCILING", "UNCONFIRMED") }.sumOf { it.total }
    val title = when {
        connecting -> "Connecting to Telegram…"
        !connected -> "Sign in to finish setup"
        destination.issue != null -> "Your backup needs attention"
        destination.restoreCursor != null -> "Bringing back your library"
        sending -> "Backing up now"
        channelCopy != null -> "Backing up now"
        active != null -> "Backup waiting to resume"
        waiting > 0 -> "Waiting to back up"
        health.primary < health.total -> "Main backup needs attention"
        attention > 0 -> "Some files need attention"
        mirrorId != null && !mirrorPaused && health.mirror < health.total -> "Second backup is catching up"
        !hasFolders && !hasManualBacklog -> "Choose what to back up"
        skipped > 0 -> "No backups waiting"
        saved > 0 -> "Everything is backed up"
        else -> "Automatic backup is on"
    }
    val copy = channelCopy
    val main = active
    val transferName = copy?.filename ?: main?.filename
    val description = when {
        connecting -> "Connecting to your Telegram account."
        !connected -> "Sign in to Telegram again to keep backing up."
        destination.issue != null -> destination.issue
        destination.restoreCursor != null -> "We’ll check what’s already saved before adding new photos to Waiting."
        copy != null -> if (copy.chatId == mirrorId) "Copying to second backup" else "Copying to main backup"
        main != null -> when {
            main.confirming && !sending -> "Waiting for Telegram"
            main.confirming -> "Checking your backup"
            !sending -> "Waiting to resume backup"
            !main.staged -> "Getting the file ready"
            else -> "Saving to your main backup"
        }
        waiting > 0 -> if (destination.wifiOnly) "Waiting for Wi-Fi."
            else "Your phone will start the backup when it’s online and ready."
        health.primary < health.total -> "Some files may be missing. Check Safety & second copy."
        attention > 0 -> "Tap Attention to see what went wrong."
        mirrorId != null && !mirrorPaused && health.mirror < health.total -> "Telegram is checking the second copies."
        !hasFolders && !hasManualBacklog -> "Turn on a folder like Camera to save future photos automatically."
        else -> "We’ll save new files from the folders you chose, even when you leave the app."
    }
    val statusIcon = when {
        sending || channelCopy != null || waiting > 0 || connecting -> Icons.Outlined.CloudUpload
        else -> Icons.Outlined.CloudDone
    }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        ScreenBar("Backup")
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(Modifier.fillMaxWidth(), shape = PanelShape, color = MaterialTheme.colorScheme.surfaceContainer, border = PanelBorder()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(statusIcon, contentDescription = null, tint = IosBlue)
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    BackupStatusBar(saved, waiting, attention)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        BackupStat("Saved", saved, Modifier.weight(1f))
                        BackupStat("Waiting", waiting, Modifier.weight(1f)) { showWaiting = true }
                        BackupStat("Attention", attention, Modifier.weight(1f), onAttention)
                    }
                    when {
                        connecting || !connected -> Button(onClick = onSignIn, enabled = !connecting && !busy, shape = ButtonShape,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)) {
                            Text(if (connecting) "Connecting…" else "Sign in again")
                        }
                        active == null && !hasFolders && !hasManualBacklog && waiting == 0 -> Button(
                            onClick = onFolders, shape = ButtonShape,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                        ) { Text("Choose folders") }
                        else -> Button(onClick = onRun, enabled = !busy && !sending, shape = ButtonShape,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)) { Text("Back up now") }
                    }
                    BackupTransferStatus(transferName, description, connecting || sending || copy != null)
                }
            }
            if (mirrorId != null) {
                Surface(shape = PanelShape, color = MaterialTheme.colorScheme.surfaceContainerLow, border = PanelBorder(),
                    modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        val secondStatus = if (mirrorPaused) "Second backup paused" else "Second backup"
                        Text(secondStatus, style = MaterialTheme.typography.titleSmall, maxLines = 1)
                        val confirmation = mirrorConfirmation?.takeIf { !mirrorPaused && copy?.chatId != mirrorId }
                        val progress = "${health.mirror} of ${health.total} confirmed"
                        Text(if (confirmation == null) progress else "$progress · Confirming $confirmation",
                            style = MaterialTheme.typography.bodySmall, minLines = 1, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            scanIssue?.let { issue ->
                ActionCard(Icons.Outlined.Folder, "Check folder access", issue, onFolders)
            }
            exportStatus()
            SectionLabel("Settings & safety")
            GroupedPanel {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    IconBadge(Icons.Outlined.Wifi)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Wi-Fi only", style = MaterialTheme.typography.titleMedium)
                        Text("Wait for Wi-Fi to save mobile data.", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(
                        destination.wifiOnly,
                        onWiFi,
                        enabled = !busy,
                        colors = iosSwitchColors(),
                        modifier = Modifier.semantics { contentDescription = "Wi-Fi only" },
                    )
                }
                HairlineDivider(Modifier.padding(start = 54.dp))
                GroupedActionRow(Icons.Outlined.FolderZip, "Export as ZIP", "Save photos and files together in one ZIP file.", onExport)
                HairlineDivider(Modifier.padding(start = 54.dp))
                GroupedActionRow(Icons.Outlined.VerifiedUser, "Safety & second copy", "Keep an extra copy or check that you can get your files back.", onSafety)
                HairlineDivider(Modifier.padding(start = 54.dp))
                GroupedActionRow(Icons.Outlined.Storage, "Telegram storage & account", "See your backups and groups, or sign out.", onStorage)
                HairlineDivider(Modifier.padding(start = 54.dp))
                GroupedActionRow(Icons.AutoMirrored.Outlined.HelpOutline, "Quick guide", "Learn how to save, share and get your files back.", onHelp)
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}

@Composable
private fun BackupTransferStatus(filename: String?, detail: String, inProgress: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(), shape = PanelShape, color = scheme.surfaceContainerHigh) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(filename ?: "Backup status", style = MaterialTheme.typography.titleSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
                minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp))
                .background(scheme.surfaceContainerHighest)) {
                if (inProgress) LinearProgressIndicator(
                    modifier = Modifier.matchParentSize(),
                    trackColor = scheme.surfaceContainerHighest,
                    strokeCap = StrokeCap.Round,
                )
            }
        }
    }
}

private data class MainTransfer(val filename: String, val confirming: Boolean, val staged: Boolean)

@Composable
private fun BackupStatusBar(saved: Int, waiting: Int, attention: Int) {
    val scheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
        .background(scheme.surfaceContainerHighest)) {
        if (saved > 0) Box(Modifier.weight(saved.toFloat()).fillMaxHeight().background(scheme.primary))
        if (waiting > 0) Box(Modifier.weight(waiting.toFloat()).fillMaxHeight().background(scheme.outline))
        if (attention > 0) Box(Modifier.weight(attention.toFloat()).fillMaxHeight().background(scheme.error))
    }
}

@Composable
private fun BackupStat(label: String, value: Int, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val action = if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier
    Column(modifier.clip(RoundedCornerShape(8.dp)).then(action).heightIn(min = 48.dp).padding(vertical = 8.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(value.toString(), style = MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold))
            Row(verticalAlignment = Alignment.CenterVertically) {
                val color = if (onClick == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary
                if (onClick != null) Spacer(Modifier.width(14.dp))
                Text(label, style = MaterialTheme.typography.labelSmall, color = color)
                if (onClick != null) Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(14.dp), tint = color)
            }
    }
}

@Composable
internal fun ExportOptionsScreen(
    albums: List<Album>, busy: Boolean, exportAvailable: Boolean, lastExport: ExportJob?,
    onBack: () -> Unit, onExport: (Album?) -> Unit,
) {
    var chooseFolder by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(chooseFolder) { chooseFolder = false }
    AnimatedContent(
        targetState = chooseFolder,
        transitionSpec = {
            if (targetState) applePushTransition(1f) else applePopTransition(0f)
        },
        label = "ExportOptionsNav",
    ) { pickingFolder ->
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            ScreenBar(if (pickingFolder) "Choose a folder" else "Export as ZIP",
                if (pickingFolder) ({ chooseFolder = false }) else onBack)
            LazyColumn(contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (pickingFolder) {
                    items(albums, key = { it.key }, contentType = { "exportFolder" }) { folder ->
                        ActionCard(Icons.Outlined.Folder, folder.label, "Save a copy of this folder.", {
                            chooseFolder = false
                            onExport(folder)
                        }, enabled = !busy && exportAvailable)
                    }
                } else {
                    item { Text("A ZIP packs many files into one. Save it on your phone or another drive.", style = MaterialTheme.typography.bodyMedium) }
                    if (!exportAvailable) item { Text("You’re already saving a ZIP. Check Backup to see how it’s going.") }
                    if (lastExport != null) item {
                        Text("Last ZIP · ${lastExport.total} files · ${shortDate(lastExport.createdAt)}", style = MaterialTheme.typography.bodySmall)
                    }
                    item { ActionCard(Icons.Outlined.FolderZip, "All backups", "Save your entire backed-up library.", { onExport(null) }, !busy && exportAvailable) }
                    item { ActionCard(Icons.Outlined.Folder, "One folder", "Choose a photo or document folder.", { chooseFolder = true },
                        !busy && exportAvailable && albums.isNotEmpty()) }
                }
            }
        }
    }
}

@Composable
internal fun SafetyScreen(onBack: () -> Unit, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        ScreenBar("Safety & second copy", onBack)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            content()
        }
    }
}

@Composable
internal fun HelpScreen(onBack: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        ScreenBar("Quick guide", onBack)
        LazyColumn(contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item { GuideCard("Find a photo", "Open Photos and tap a picture. If it’s only in Telegram, you’ll need internet to see it full size.") }
            item { GuideCard("Share a photo", "Open a photo and tap Share. Pick a small preview or the original, then choose an app. The original may include location details.") }
            item { GuideCard("Choose what to back up", "Open Folders. Turn on a folder to save new photos automatically. To save just a few, open it and tap Select items.") }
            item { GuideCard("Back up documents privately", "Open Folders → Documents & files. Tap Add files to save a document for yourself.") }
            item { GuideCard("Make a photo trip", "Open Share and tap New trip. Pick photos from your phone or backup. Hold one photo and drag to pick more.") }
            item { GuideCard("Share with friends", "Your trip starts out private. Send a ZIP or invite friends to a group. Approve them in Telegram, then share your photos.") }
            item { GuideCard("Join a friend’s trip", "Join the group in Telegram. Once you’re in, open Share and tap Find shared trips.") }
            item { GuideCard("Organize documents in groups", "Open Folders → Documents & files. Make a group or open one to add and read files.") }
            item { GuideCard("Remove something from a trip", "Remove from trip only changes your album. Remove from group takes the post away for everyone.") }
            item { GuideCard("Check backup progress", "Open Backup to see what’s saved and what’s waiting. Tap Attention to see any problems.") }
            item { GuideCard("Find Telegram storage", "Open Backup → Telegram storage & account. Tap Find my backups and groups to look again.") }
            item { GuideCard("Free up phone space", "Open a saved photo and tap Move phone copy to Trash. To put it back on your phone, tap Save original to device.") }
            item { GuideCard("Keep an offline copy", "Go to Backup → Export as ZIP. Choose one folder or everything. You can pause and finish later.") }
            item { GuideCard("Keep a second copy", "Open Safety & second copy. Add a second backup or tap Test my backup. Both copies must be saved before you can trash the original.") }
            item { GuideCard("Recover your backups", "Sign in with the same Telegram account and choose your old backup. If it’s gone, open Safety & second copy.") }
        }
    }
}

@Composable
private fun GuideCard(title: String, detail: String) {
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow, PanelShape)
        .border(PanelBorder(), PanelShape).padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal fun shortDate(value: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(value))
