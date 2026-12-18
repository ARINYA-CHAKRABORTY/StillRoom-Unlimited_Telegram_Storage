package com.pocketalbums.backup

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDone
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Photo
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.SettingsBackupRestore
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.rotate
import androidx.compose.foundation.BorderStroke
import androidx.compose.material.icons.outlined.Check
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChangedBy
import org.drinkless.tdlib.TdApi

@Composable
internal fun DeveloperSetup(busy: Boolean, onBack: (() -> Unit)? = null, submit: (ApiCredentials?) -> Unit) {
    var id by remember { mutableStateOf("") }
    var hash by remember { mutableStateOf("") }
    val available = publisherCredentials() != null
    var custom by remember { mutableStateOf(!available || onBack != null) }
    var confirm by remember { mutableStateOf(false) }
    var requested by remember { mutableStateOf<ApiCredentials?>(null) }
    fun choose(value: ApiCredentials?) {
        if (onBack == null) submit(value) else {
            requested = value
            confirm = true
        }
    }
    if (confirm) StillRoomDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Change Telegram app keys?") },
        text = { Text("You’ll need to sign in again with the same phone number. Backups will wait until then. Your photos, previews and settings will stay here.") },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        confirmButton = { TextButton(onClick = { confirm = false; submit(requested) }, enabled = !busy) { Text("Continue") } }
    )
    SetupPage(if (onBack == null) "Connect to Telegram" else "Telegram app keys", onBack) {
        Text("Sign in with Telegram to save your photos and files in your own private backup.")
        if (onBack == null) TelegramSignupHelp()
        if (available) {
            Button(onClick = { choose(null) }, enabled = !busy, shape = ButtonShape, modifier = Modifier.fillMaxWidth()) {
                Text("Continue with StillRoom")
            }
            if (onBack == null) TextButton(contentPadding = PaddingValues(0.dp), onClick = { custom = !custom }, enabled = !busy) {
                Text(if (custom) "Hide advanced settings" else "Use my own app keys (advanced)")
            }
        } else Text("This version needs your own Telegram app keys.")
        if (!custom) return@SetupPage
        Text("Sign in at my.telegram.org. Open API development tools and copy your App api_id and App api_hash below. Keep them private.",
            style = MaterialTheme.typography.bodyMedium)
        FormField(id, { id = it }, label = "API ID", singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth())
        FormField(hash, { hash = it }, label = "API hash", singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
        Button(
            enabled = !busy && (id.trim().toIntOrNull() ?: 0) > 0
                && hash.trim().matches(Regex("[a-fA-F0-9]{32}")),
            onClick = { choose(ApiCredentials(id.trim().toInt(), hash.trim())) },
            shape = ButtonShape,
            modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
        ) { Text("Continue") }
    }
}

@Composable
internal fun TelegramLogin(
    app: BackupApplication,
    authorization: TdApi.AuthorizationState?,
    busy: Boolean,
    onSubmit: (String) -> Unit,
    onStart: () -> Unit,
    onBack: (() -> Unit)? = null,
    onReset: (() -> Unit)? = null,
    onChooseCredentials: (() -> Unit)? = null,
    switching: Boolean = false,
) {
    val field = when (authorization) {
        is TdApi.AuthorizationStateWaitPhoneNumber -> "Phone number"
        is TdApi.AuthorizationStateWaitCode -> "Telegram login code"
        is TdApi.AuthorizationStateWaitPassword -> "Your Telegram password"
        is TdApi.AuthorizationStateWaitEmailAddress -> "Email address"
        is TdApi.AuthorizationStateWaitEmailCode -> "Code from your email"
        else -> null
    }
    var input by remember(field) { mutableStateOf("") }
    var countryCode by rememberSaveable { mutableStateOf("+91") }
    val user by produceState<TdApi.User?>(null, authorization) {
        value = if (authorization is TdApi.AuthorizationStateReady) {
            runCatching { app.telegram.account() }.getOrNull()
        } else null
    }

    SetupPage("Telegram account", onBack) {
        if (!switching && (authorization is TdApi.AuthorizationStateWaitPhoneNumber ||
                authorization is TdApi.AuthorizationStateWaitRegistration)
        ) {
            TelegramSignupHelp(registrationRequired = authorization is TdApi.AuthorizationStateWaitRegistration)
        }
        if (switching) Text("Sign in with the same Telegram account to get your photos back.")
        if (switching && authorization is TdApi.AuthorizationStateReady) {
            Text("Checking your account…")
            if (!busy) TextButton(contentPadding = PaddingValues(0.dp), onClick = onStart) { Text("Check account") }
            return@SetupPage
        }
        var showDetails by remember { mutableStateOf(false) }
        if (authorization is TdApi.AuthorizationStateReady && user != null) {
            val account = checkNotNull(user)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(22.dp))
                                .background(IosBlue),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = account.firstName.take(1).uppercase(),
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold),
                                color = Color.White,
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = "${account.firstName} ${account.lastName}".trim(),
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold),
                                    maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                )
                                if (account.isPremium) {
                                    Text("⭐", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            val handle = account.usernames?.activeUsernames?.firstOrNull() ?: account.usernames?.editableUsername
                            if (!handle.isNullOrBlank()) {
                                Text(
                                    text = "@$handle",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = IosSecondary,
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(IosGreen),
                            )
                            Text(
                                text = "Connected",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium),
                                color = IosGreen,
                            )
                        }
                    }

                    HairlineDivider()

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val phone = if (account.phoneNumber.startsWith("+")) account.phoneNumber else "+${account.phoneNumber}"
                        AccountDetailRow("Phone", phone)
                        val handle = account.usernames?.activeUsernames?.firstOrNull() ?: account.usernames?.editableUsername
                        if (!handle.isNullOrBlank()) {
                            AccountDetailRow("Username", "@$handle")
                        }
                        AccountDetailRow("Biggest file you can save", if (account.isPremium) "4 GB" else "2 GB")
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }

        Text(
            when (authorization) {
                is TdApi.AuthorizationStateWaitCode -> "Enter the code Telegram sent you. Check Telegram or your text messages."
                is TdApi.AuthorizationStateWaitPassword -> "Enter the extra password you set up in Telegram."
                is TdApi.AuthorizationStateWaitEmailCode -> "Check your email for the code Telegram sent you."
                is TdApi.AuthorizationStateWaitEmailAddress -> "Enter your email to keep signing in."
                is TdApi.AuthorizationStateReady -> "Your backups go to a private channel in your Telegram account."
                else -> "Use your own Telegram account. Your backups will be saved there."
            },
            style = MaterialTheme.typography.bodyMedium,
        )

        if (onChooseCredentials != null && (authorization is TdApi.AuthorizationStateWaitPhoneNumber ||
                authorization is TdApi.AuthorizationStateWaitTdlibParameters ||
                authorization is TdApi.AuthorizationStateClosed ||
                (onReset != null && authorization is TdApi.AuthorizationStateReady))) {
            Column(Modifier.fillMaxWidth()) {
                val angle by animateFloatAsState(if (showDetails) 180f else 0f, tween(220), label = "Advanced arrow")
                TextButton(contentPadding = PaddingValues(0.dp), onClick = { showDetails = !showDetails }, enabled = !busy,
                    modifier = Modifier.semantics { stateDescription = if (showDetails) "Expanded" else "Collapsed" }) {
                    Text("Advanced settings")
                    Icon(Icons.Outlined.KeyboardArrowDown, null, Modifier.rotate(angle))
                }
                AnimatedVisibility(visible = showDetails) {
                    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer, PanelShape)
                        .padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        user?.let { AccountDetailRow("Telegram ID", it.id.toString()) }
                        Text("Only change these keys if you have your own Telegram app keys.", style = MaterialTheme.typography.bodySmall)
                        TextButton(contentPadding = PaddingValues(0.dp), onClick = onChooseCredentials, enabled = !busy) { Text("Change Telegram app keys") }
                    }
                }
            }
        }
        if (onReset != null) AccountTools(app, busy, onReset)
        if (field != null) {
            if (authorization is TdApi.AuthorizationStateWaitPhoneNumber) {
                PhoneNumberField(
                    countryCode = countryCode,
                    onCountryCode = { countryCode = it },
                    phone = input,
                    onPhone = { input = it },
                )
            } else {
                FormField(
                    input,
                    { input = it },
                    label = field,
                    singleLine = true,
                    visualTransformation = if (authorization is TdApi.AuthorizationStateWaitPassword)
                        PasswordVisualTransformation() else VisualTransformation.None,
                    keyboardOptions = KeyboardOptions(keyboardType = when (authorization) {
                        is TdApi.AuthorizationStateWaitEmailAddress -> KeyboardType.Email
                        is TdApi.AuthorizationStateWaitPassword -> KeyboardType.Password
                        else -> KeyboardType.Number
                    }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            val canSubmit = if (authorization is TdApi.AuthorizationStateWaitPhoneNumber) {
                input.any { it.isDigit() }
            } else input.isNotBlank()
            Button(
                enabled = !busy && canSubmit,
                onClick = {
                    val raw = input.trim()
                    val submitted = if (authorization is TdApi.AuthorizationStateWaitPhoneNumber) {
                        if (raw.startsWith("+")) raw.filter { it == '+' || it.isDigit() }
                        else countryCode + raw.filter { it.isDigit() }
                    } else raw
                    input = ""
                    onSubmit(submitted)
                },
                shape = ButtonShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
            ) { Text("Continue") }
        } else if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth(), strokeCap = StrokeCap.Round)
        } else {
            if (authorization !is TdApi.AuthorizationStateReady) {
                Text(
                    when (authorization) {
                        is TdApi.AuthorizationStateWaitRegistration -> "Create your Telegram account first using either link above."
                        is TdApi.AuthorizationStateWaitOtherDeviceConfirmation -> "Open Telegram on your other device and approve this sign-in."
                        else -> "Waiting for Telegram to start."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            OutlinedButton(onClick = onStart, enabled = !busy, shape = ButtonShape) { Text("Check connection") }
        }
    }
}

@Composable
private fun AccountDetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = IosSecondary)
        Text(value, style = MaterialTheme.typography.bodySmall.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium))
    }
}

@Composable
internal fun ChannelSetup(
    discovery: StorageDiscovery?, discoveryError: String?, busy: Boolean, onFind: () -> Unit, onConnect: (TdApi.Chat?) -> Unit,
) {
    var confirm by remember { mutableStateOf(false) }
    SetupPage("Set up your backup") {
        Text("StillRoom keeps a full-size copy of each photo and file in a private Telegram channel.",
            style = MaterialTheme.typography.bodyMedium)
        Text("Used StillRoom before? Pick your main backup below. Your photos will appear on Wi-Fi. You can add your second backup later.",
            style = MaterialTheme.typography.bodySmall)
        if (busy || (discovery == null && discoveryError == null)) {
            LinearProgressIndicator(Modifier.fillMaxWidth(), strokeCap = StrokeCap.Round)
            Text("Checking Telegram…")
        } else if (discoveryError != null) Text(discoveryError)
        else if (discovery?.channels?.isEmpty() == true) Text("We couldn’t find a private backup. Check that you can open it in Telegram and that auto-delete is off.")
        discovery?.channels.orEmpty().forEach { chat ->
            OutlinedButton(onClick = { onConnect(chat) }, enabled = !busy, shape = ButtonShape,
                modifier = Modifier.fillMaxWidth()) { Text("Restore from " + channelLabel(chat.title)) }
        }
        if (!discovery?.groups.isNullOrEmpty()) {
            Text("Private groups", style = MaterialTheme.typography.titleMedium)
            Text("You’ll see these groups once you choose a backup.", style = MaterialTheme.typography.bodySmall)
            discovery?.groups.orEmpty().forEach { Text(it.name + if (it.fileGroup) " · Files" else " · Trip") }
        }
        TextButton(onClick = onFind, enabled = !busy) { Text("Find my old backup") }
        OutlinedButton(onClick = { confirm = true }, enabled = !busy, shape = ButtonShape,
            modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp)) { Text("Start a new backup") }
    }
    if (confirm) {
        StillRoomDialog(onDismissRequest = { confirm = false }, title = { Text("Create a private channel?") },
            text = { Text("We’ll make a private place in your Telegram account for your photos, videos and files.") },
            confirmButton = { TextButton(onClick = { confirm = false; onConnect(null) }) { Text("Create channel") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } })
    }
}

internal fun folderTitles(albums: List<Album>): Map<String, String> {
    val titles = mutableMapOf<String, String>()
    for (sameName in albums.groupBy { it.label.lowercase() }.values) {
        if (sameName.size < 2) continue
        val paths = sameName.associate { album ->
            val parents = album.key.substringAfter(':').split('/').dropLast(1).reversed()
            val storage = if (album.key.startsWith("external_primary:")) "Phone" else "Memory card"
            album.key to if (album.key.startsWith("cloud:")) listOf("Backup") else parents + storage
        }
        for (album in sameName) {
            val parts = paths.getValue(album.key)
            val length = (1..parts.size).firstOrNull { n ->
                paths.values.count { it.take(n) == parts.take(n) } == 1
            } ?: parts.size
            // Show the first part of the path that tells these folders apart.
            titles[album.key] = album.label + " · " + parts[length - 1]
        }
    }
    return titles
}

@Composable
internal fun AlbumsScreen(
    library: MediaLibrary, listState: LazyListState, albums: List<Album>, counts: Map<String, Int>, access: MediaAccess,
    canReadOriginals: Boolean,
    onPermission: () -> Unit, onOriginalPermission: () -> Unit,
    onToggle: (Album, Boolean) -> Unit, onStar: (Album, Boolean) -> Unit,
    onOpen: (Album) -> Unit, onBrowse: (Album) -> Unit,
    onRename: (Album, String) -> Unit,
    savedFolders: Set<String>,
) {
    var editing by remember { mutableStateOf<Album?>(null) }
    var explainOriginals by remember { mutableStateOf(false) }
    if (explainOriginals) StillRoomDialog(
        onDismissRequest = { explainOriginals = false },
        title = { Text(if (canReadOriginals) "Turn off photo locations?" else "Keep photo locations?") },
        text = {
            Text(if (canReadOriginals) "Some photos may stop backing up if Android hides where they were taken. Photos already saved or being sent won’t change."
                else "Some photos include the place they were taken. Allow access to keep that detail in your backup. This doesn’t track where you are now. If you skip this, some photos may not back up.")
        },
        dismissButton = { TextButton(onClick = { explainOriginals = false }) { Text("Cancel") } },
        confirmButton = {
            TextButton(onClick = {
                explainOriginals = false
                onOriginalPermission()
            }) { Text(if (canReadOriginals) "Turn off" else "Allow") }
        },
    )
    editing?.let { target ->
        var name by remember(target.key) { mutableStateOf(target.label) }
        StillRoomDialog(
            onDismissRequest = { editing = null },
            title = { Text("Name restored folder") },
            text = {
                Column {
                    FormField(name, { name = it }, label = "Folder name")
                    Text("Only changes the name in StillRoom on this device.")
                }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text("Cancel") } },
            confirmButton = {
                TextButton(enabled = name.isNotBlank() && name.length <= 512 && name.none(Char::isISOControl),
                    onClick = { onRename(target, name.trim()); editing = null }) { Text("Save") }
            },
        )
    }
    var pendingAnchor by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val sortedAlbums = remember(albums) {
        albums.filterNot { it.key.startsWith("cloud:") }.sortedWith(compareByDescending<Album> { it.starred }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }
    val restored = remember(albums) { albums.filter { it.key.startsWith("cloud:") } }
    val titles = remember(albums) { folderTitles(albums) }
    pendingAnchor?.let { (key, expected) ->
        if (sortedAlbums.firstOrNull { it.key == key }?.starred == expected) SideEffect {
            // Override key-based anchoring before the reordered list is measured.
            if (listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key == key && !listState.isScrollInProgress) {
                listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
            }
            pendingAnchor = null
        }
    }
    LaunchedEffect(library, counts, access) {
        if (counts.isNotEmpty()) library.pruneEmptyAlbums(counts, access)
    }
    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "albums-top-anchor", contentType = "anchor") {
            Spacer(Modifier.height(0.dp))
        }
        if (access == MediaAccess.NONE) item {
            EmptyStateCard(Icons.Outlined.Folder, "See folders on your phone",
                "Let StillRoom find folders like Camera and match photos you’ve already saved. This won’t turn on backup.",
                action = "Allow photo and video access", onAction = onPermission)
        }
        if (access == MediaAccess.PARTIAL) item {
            ActionCard(Icons.Outlined.PhotoLibrary, "Allow photo and video access",
                "We can only see some photos. Allow all photos and videos to back up whole folders.", onPermission)
        }
        if (access != MediaAccess.NONE) item(key = "photo-location") {
            ActionCard(Icons.Outlined.Photo, if (canReadOriginals) "Photo locations allowed" else "Allow original photos",
                if (canReadOriginals) "Backups can include where photos were taken. Tap to turn off."
                else "Keep where each photo was taken. Tap to learn more.", { explainOriginals = true })
        }
        if (access != MediaAccess.NONE && sortedAlbums.isEmpty() && restored.isEmpty()) item {
            EmptyStateCard(Icons.Outlined.Folder, "No folders found", "Device folders appear here when Android finds photos or videos.",
                action = "Check media access", onAction = onPermission)
        }
        if (restored.isNotEmpty() && sortedAlbums.isNotEmpty()) item { SectionLabel("On this phone") }
        items(sortedAlbums, key = { it.key }, contentType = { "album" }) { album ->
            FolderCard(
                album, counts[album.key], onToggle, onOpen, onBrowse.takeIf { album.enabled || album.key in savedFolders },
                onStar = { target, starred ->
                    pendingAnchor = target.key to starred
                    onStar(target, starred)
                },
                countPlaceholder = null,
                displayTitle = titles[album.key] ?: album.label,
                modifier = Modifier.animateItem(fadeInSpec = null, placementSpec = tween(410), fadeOutSpec = null),
            )
        }
        if (restored.isNotEmpty()) item {
            Column {
                SectionLabel("From your backup")
                Text("Photos we can’t match to a phone folder stay here. Open a folder to see what’s inside, then give it a name.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        items(restored, key = { it.key }, contentType = { "restored" }) { album ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    ActionCard(Icons.Outlined.CloudDone, titles[album.key] ?: album.label, "View photos and videos", { onBrowse(album) })
                }
                TextButton(onClick = { editing = album }) { Text("Rename") }
            }
        }
    }
}

@Composable
internal fun FolderCard(album: Album, count: Int?, onToggle: (Album, Boolean) -> Unit,
    onPreview: (Album) -> Unit, onBrowse: ((Album) -> Unit)? = null,
    onStar: ((Album, Boolean) -> Unit)? = null,
    countPlaceholder: String? = "Tap to preview",
    displayTitle: String = album.label,
    modifier: Modifier = Modifier) {
    Surface(shape = PanelShape, color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = PanelBorder(),
        modifier = modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(Modifier.weight(1f).clip(MaterialTheme.shapes.medium)
                    .clickable { onPreview(album) }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FinderFolderIcon(Modifier.size(26.dp), muted = !album.enabled)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(displayTitle, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        val subtitle = when (count) {
                            null -> countPlaceholder
                            1 -> "1 item · Tap to preview"
                            else -> "$count items · Tap to preview"
                        }
                        Text(subtitle.orEmpty(), style = MaterialTheme.typography.bodySmall, color = IosSecondary,
                            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                }
                if (onBrowse != null) {
                    IconButton(onClick = { onBrowse(album) }) {
                        Icon(Icons.Outlined.CloudDone, "View backed-up photos in $displayTitle", tint = IosBlue,
                            modifier = Modifier.size(21.dp))
                    }
                }
                if (onStar != null) {
                    val fill by animateFloatAsState(if (album.starred) 1f else 0f,
                        animationSpec = tween(320), label = "Favorite fill")
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(CircleShape)
                            .clickable { onStar(album, !album.starred) }
                            .semantics {
                                contentDescription = if (album.starred) "Remove ${album.label} from favorites"
                                else "Favorite ${album.label}"
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FavoriteBorder,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp).graphicsLayer { alpha = 1f - fill },
                        )
                        Icon(
                            imageVector = Icons.Rounded.Favorite,
                            contentDescription = null,
                            tint = IosPink,
                            modifier = Modifier.size(18.dp).graphicsLayer {
                                alpha = fill
                                scaleX = 0.8f + 0.2f * fill
                                scaleY = scaleX
                            },
                        )
                    }
                }
                Switch(
                    checked = album.enabled,
                    onCheckedChange = { onToggle(album, it) },
                    colors = iosSwitchColors(),
                    modifier = Modifier.semantics { contentDescription = "Automatic backup for $displayTitle" },
                )
            }
        }
    }
}

@Composable
internal fun ProtectionControls(
    app: BackupApplication, destination: Destination,
    choices: List<TdApi.Chat>?, busy: Boolean, onPauseMirror: (Boolean) -> Unit,
    onCreateMirror: () -> Unit, onFind: () -> Unit,
    onLink: (TdApi.Chat) -> Unit, onUnlink: () -> Unit, onPromote: (Long) -> Unit,
    onRebuild: () -> Unit, onRetry: () -> Unit, onVerify: () -> Unit,
) {
    val settings by remember(app) {
        app.protection.settings.distinctUntilChangedBy { it?.copy(mirrorCursor = null) }
    }.collectAsStateWithLifecycle(null)
    val health by remember(app) { app.protection.health }.collectAsStateWithLifecycle(CopyHealth(0, 0, 0, 0, 0))
    val mirrorPaused by app.protection.mirrorPaused.collectAsStateWithLifecycle()
    var confirmation by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var linkHelp by remember { mutableStateOf(false) }
    var recovery by remember { mutableStateOf(false) }
    val clipboard = LocalContext.current.getSystemService(ClipboardManager::class.java)
    val mirror = settings?.mirrorId
    SafetyCard(Icons.Outlined.VerifiedUser, "Check your backup") {
        Text("Main backup · ${health.primary} of ${health.total} saved",
            style = MaterialTheme.typography.bodyMedium)
        if (mirror != null) Text("Second backup · ${health.mirror} of ${health.total} saved",
            style = MaterialTheme.typography.bodyMedium)
        if (health.waiting > 0) Text("Waiting for Telegram to confirm ${health.waiting} copies.",
            style = MaterialTheme.typography.bodySmall)
        if (health.blocked > 0) {
            Text("${health.blocked} copies need attention.", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onRetry, enabled = !busy) { Text("Retry missing copies") }
        }
        val checkedAt = settings?.verifiedAt
        Text(if (checkedAt == null) "Can you get your files back? Try a test below."
            else "Last successful check: ${shortDate(checkedAt)} · ${settings?.verifiedFilename.orEmpty()}",
            style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = onVerify, enabled = !busy && health.primary > 0, shape = ButtonShape) {
            Text("Test my backup")
        }
        Text("We’ll download one small file from each backup and check that it matches the original.",
            style = MaterialTheme.typography.bodySmall)
    }

    SafetyCard(Icons.Outlined.CloudDone, "Second backup copy") {
        if (mirror != null) {
            Text(if (mirrorPaused) "Copying is paused. Existing copies in ${channelLabel(settings?.mirrorTitle.orEmpty())} stay available."
                else "After your main backup, we’ll save another copy in ${channelLabel(settings?.mirrorTitle.orEmpty())}.",
                style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { onPauseMirror(!mirrorPaused) }, enabled = !busy, shape = ButtonShape) {
                Text(if (mirrorPaused) "Resume second backup" else "Pause second backup")
            }
            TextButton(enabled = !busy, onClick = {
                confirmation = "Stop making second copies? Files already in that channel will stay there." to onUnlink
            }) { Text("Stop making second copies") }
        } else {
            Text("Keep an extra copy in a second private channel. You can use your account or another account.",
                style = MaterialTheme.typography.bodyMedium)
            Button(enabled = !busy, shape = ButtonShape, onClick = {
                confirmation = "Create a second private channel and copy your backups into it?" to onCreateMirror
            }) { Text("Create a second copy") }
        }
        TextButton(enabled = !busy, onClick = { linkHelp = !linkHelp }) {
            Text(if (linkHelp) "Hide channel setup" else "Use a channel I already have")
        }
        if (linkHelp) {
            Text("To use a channel owned by another account, create a private channel with any name. Leave auto-delete and discussions off. Add your main account as the only other member, with permission to post.",
                style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = {
                clipboard?.setPrimaryClip(ClipData.newPlainText("Channel description",
                    CHANNEL_DESCRIPTION))
            }) { Text("Copy the required channel description") }
            Text("Paste the description into the channel settings. Open the channel once in Telegram, then find it here.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = onFind, enabled = !busy, shape = ButtonShape) { Text("Find channels") }
            if (choices?.isEmpty() == true) Text("No eligible private channels found.", style = MaterialTheme.typography.bodySmall)
            choices.orEmpty().filter { it.id != destination.chatId && it.id != mirror }.forEach { chat ->
                TextButton(enabled = !busy, onClick = {
                    confirmation = "Copy your backups into ${channelLabel(chat.title)}?" to { onLink(chat) }
                }) { Text(channelLabel(chat.title)) }
            }
        }
    }

    SafetyCard(Icons.Outlined.SettingsBackupRestore, "Recover your backup") {
        TextButton(onClick = { recovery = !recovery }) {
            Text(if (recovery) "Hide recovery options" else "Lost your main backup?")
        }
        if (recovery) {
            Text("Only use these options if you can’t open your main backup anymore.",
                style = MaterialTheme.typography.bodySmall)
            if (mirror != null) TextButton(enabled = !busy, onClick = {
                confirmation = "Make the second channel your main channel for future backups?" to { onPromote(mirror) }
            }) { Text("Switch to my second channel") }
            TextButton(enabled = !busy, onClick = {
                confirmation = "Make a new backup from the copies we can still find and the originals on this phone?" to onRebuild
            }) { Text("Make a new main backup") }
        }
    }

    confirmation?.let { (title, action) ->
        StillRoomDialog(onDismissRequest = { confirmation = null }, title = { Text(title) },
            confirmButton = { TextButton(onClick = { confirmation = null; action() }) { Text("Continue") } },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text("Cancel") } })
    }
}

@Composable
private fun SafetyCard(icon: ImageVector, title: String, content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth(), shape = PanelShape, border = PanelBorder(),
        colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                IconBadge(icon)
                Text(title, style = MaterialTheme.typography.titleMedium)
            }
            content()
        }
    }
}

@Composable
internal fun ExportStatus(job: ExportJob, onPause: () -> Unit, onResume: () -> Unit, onCancel: () -> Unit) {
    var confirm by remember(job.id) { mutableStateOf(false) }
    val label = when (job.state) {
        "QUEUED" -> "Waiting to save ZIP"
        "DOWNLOADING" -> "Downloaded ${job.staged} of ${job.total}"
        "PACKING" -> "Saving ZIP · ${job.packed} of ${job.total} files"
        "PAUSED" -> "ZIP export paused"
        "FAILED" -> "ZIP export needs attention"
        "COMPLETE" -> "ZIP saved · ${job.total} files"
        else -> "ZIP export cancelled"
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        job.error?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        if (!job.finished) {
            val progress = if (job.state == "PACKING") job.packed else job.staged
            LinearProgressIndicator(
                progress = { (progress.toFloat() / job.total.coerceAtLeast(1)).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                trackColor = MaterialTheme.colorScheme.outlineVariant,
                strokeCap = StrokeCap.Butt,
                gapSize = 0.dp,
                drawStopIndicator = {},
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (job.running) TextButton(onClick = onPause) { Text("Pause") }
                else TextButton(onClick = onResume) { Text("Resume") }
                TextButton(onClick = { confirm = true }) { Text("Cancel") }
            }
        }
    }
    if (confirm) StillRoomDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Cancel ZIP export?") },
        text = { Text("We’ll remove the temporary files. You may need to delete an unfinished ZIP where you chose to save it.") },
        confirmButton = { TextButton(onClick = { confirm = false; onCancel() }) { Text("Discard export") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Keep export") } },
    )
}

@Composable
private fun SetupPage(title: String, onBack: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        ScreenBar(title, onBack)
        Column(Modifier.fillMaxWidth().widthIn(max = 540.dp).padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

private data class CountryCodeOption(val code: String, val country: String)

private val CountryCodeOptions = listOf(
    CountryCodeOption("+91", "India"),
    CountryCodeOption("+1", "United States / Canada"),
    CountryCodeOption("+44", "United Kingdom"),
    CountryCodeOption("+971", "UAE"),
    CountryCodeOption("+65", "Singapore"),
    CountryCodeOption("+61", "Australia"),
    CountryCodeOption("+49", "Germany"),
    CountryCodeOption("+33", "France"),
    CountryCodeOption("+39", "Italy"),
    CountryCodeOption("+34", "Spain"),
    CountryCodeOption("+81", "Japan"),
    CountryCodeOption("+82", "South Korea"),
    CountryCodeOption("+86", "China"),
    CountryCodeOption("+60", "Malaysia"),
    CountryCodeOption("+62", "Indonesia"),
    CountryCodeOption("+63", "Philippines"),
    CountryCodeOption("+66", "Thailand"),
    CountryCodeOption("+84", "Vietnam"),
    CountryCodeOption("+966", "Saudi Arabia"),
    CountryCodeOption("+92", "Pakistan"),
    CountryCodeOption("+880", "Bangladesh"),
    CountryCodeOption("+94", "Sri Lanka"),
    CountryCodeOption("+977", "Nepal"),
    CountryCodeOption("+55", "Brazil"),
    CountryCodeOption("+52", "Mexico"),
    CountryCodeOption("+7", "Russia / Kazakhstan"),
    CountryCodeOption("+27", "South Africa"),
    CountryCodeOption("+234", "Nigeria"),
)

@Composable
private fun PhoneNumberField(
    countryCode: String,
    onCountryCode: (String) -> Unit,
    phone: String,
    onPhone: (String) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val dark = LocalIsDarkTheme.current
    var expanded by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Phone number", style = MaterialTheme.typography.titleSmall)
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = scheme.surfaceContainer,
                    border = BorderStroke(1.dp, scheme.outlineVariant),
                    modifier = Modifier
                        .fillMaxHeight()
                        .heightIn(min = 56.dp)
                        .clickable(role = Role.DropdownList) { expanded = true }
                        .semantics { contentDescription = "Country code $countryCode" },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = countryCode,
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                            color = scheme.onSurface,
                        )
                        Icon(
                            Icons.Outlined.KeyboardArrowDown,
                            contentDescription = "Choose country code",
                            modifier = Modifier.size(18.dp),
                            tint = scheme.onSurfaceVariant,
                        )
                    }
                }
                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    offset = DpOffset(0.dp, 6.dp),
                    shape = RoundedCornerShape(14.dp),
                    containerColor = if (dark) Color(0xFF252528) else Color.White,
                    tonalElevation = 0.dp,
                    shadowElevation = 8.dp,
                    border = BorderStroke(0.5.dp, scheme.outlineVariant.copy(alpha = 0.65f)),
                    modifier = Modifier.width(250.dp).heightIn(max = 320.dp),
                ) {
                    CountryCodeOptions.forEachIndexed { index, option ->
                        if (index > 0) HairlineDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    expanded = false
                                    onCountryCode(option.code)
                                }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (option.code == countryCode) {
                                Icon(
                                    Icons.Outlined.Check,
                                    contentDescription = "Selected",
                                    modifier = Modifier.size(16.dp),
                                    tint = scheme.primary,
                                )
                            } else {
                                Spacer(Modifier.size(16.dp))
                            }
                            Text(
                                text = option.code,
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = scheme.onSurface,
                                modifier = Modifier.width(46.dp),
                            )
                            Text(
                                text = option.country,
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            OutlinedTextField(
                value = phone,
                onValueChange = onPhone,
                modifier = Modifier.weight(1f).semantics { contentDescription = "Phone number" },
                placeholder = { Text("Mobile number") },
                singleLine = true,
                shape = RoundedCornerShape(8.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = scheme.surfaceContainer,
                    unfocusedContainerColor = scheme.surfaceContainer,
                    unfocusedBorderColor = scheme.outlineVariant,
                ),
            )
        }
    }
}

@Composable
private fun TelegramSignupHelp(registrationRequired: Boolean = false) {
    val links = androidx.compose.ui.platform.LocalUriHandler.current
    var linkFailed by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(if (registrationRequired) "Telegram account needed" else "New to Telegram?", style = MaterialTheme.typography.titleMedium)
        Text(
            "1. Create a Telegram account in your browser or the app.\n" +
                "2. Return to StillRoom and sign in with the same number.\n" +
                "3. Choose or start a backup and allow photo access.",
            style = MaterialTheme.typography.bodyMedium,
        )
        TextButton(contentPadding = PaddingValues(0.dp), onClick = {
            linkFailed = if (runCatching { links.openUri("https://web.telegram.org") }.isFailure) {
                "Open web.telegram.org in your browser."
            } else null
        }) { Text("Create account in browser (Telegram Web)") }
        TextButton(contentPadding = PaddingValues(0.dp), onClick = {
            linkFailed = if (runCatching { links.openUri("https://play.google.com/store/apps/details?id=org.telegram.messenger") }.isFailure) {
                "Open Google Play and install Telegram."
            } else null
        }) { Text("Get Telegram on Google Play") }
        linkFailed?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}


