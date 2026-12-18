package com.pocketalbums.backup

import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.NoteAdd
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.paging.LoadState
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import coil3.compose.AsyncImage
import coil3.imageLoader
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

@Composable
internal fun PhotoSkeleton(showHeader: Boolean = false) {
    val shade = MaterialTheme.colorScheme.surfaceVariant
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        if (showHeader) {
            ScreenBar("Photos")
            Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (width in listOf(88, 68, 102, 76)) {
                    Box(Modifier.size(width.dp, 36.dp).background(shade, RoundedCornerShape(8.dp)))
                }
            }
        }
        Box(Modifier.padding(start = 14.dp, top = 16.dp, bottom = 10.dp)
            .size(82.dp, 18.dp).background(shade, RoundedCornerShape(5.dp)))
        Column(verticalArrangement = Arrangement.spacedBy(1.5.dp)) {
            repeat(8) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(1.5.dp)) {
                    repeat(3) { Box(Modifier.weight(1f).aspectRatio(1f).background(shade)) }
                }
            }
        }
    }
}

@Composable
internal fun Timeline(
    filter: List<String>,
    albums: List<Album>,
    incoming: LazyPagingItems<GalleryRow>,
    onFilter: (List<String>) -> Unit,
    onAlbums: () -> Unit,
    onOpen: (MediaItem) -> Unit,
    gridState: LazyGridState = rememberLazyGridState(),
) {
    val photoAlbums = remember(albums) { albums.filterNot { it.key.startsWith("saf:") } }
    val titles = remember(photoAlbums) { folderTitles(photoAlbums) }
    // A completed empty result is also a page. Room refreshes should never
    // replace it with the launch skeleton while another folder is restored.
    val context = LocalContext.current
    var displayed by remember {
        mutableStateOf(incoming.takeIf { it.itemCount > 0 || it.loadState.refresh is LoadState.NotLoading })
    }
    var prevFilter by rememberSaveable { mutableStateOf(filter) }
    LaunchedEffect(incoming) {
        if (displayed === incoming && prevFilter == filter) return@LaunchedEffect
        snapshotFlow { incoming.itemCount > 0 || incoming.loadState.refresh !is LoadState.Loading }.first { it }
        val start = if (prevFilter == filter) gridState.firstVisibleItemIndex else 0
        val page = incoming.itemSnapshotList
        val paths = (start until minOf(start + 18, page.size)).mapNotNull { index ->
            (page[index] as? GalleryRow.Tile)?.item?.thumbnail
        }.take(15)
        // Decode local previews with the same loader and size used by MediaTile.
        // Don't hold up the switch on a missing or slow file.
        if (paths.isNotEmpty()) withTimeoutOrNull(100L) {
            val loader = context.imageLoader
            for (path in paths) launch {
                loader.execute(ImageRequest.Builder(context).data(File(path)).size(256).build())
            }
        }
        if (prevFilter != filter) gridState.requestScrollToItem(0)
        prevFilter = filter
        displayed = incoming
    }
    val gallery = displayed
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        ScreenBar("Photos") {
            TextButton(
                onClick = onAlbums,
                colors = ButtonDefaults.textButtonColors(contentColor = IosBlue),
            ) {
                Text("Folders", style = MaterialTheme.typography.labelLarge)
            }
        }
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "all-photos", contentType = "albumChip") {
                IosFilterChip(selected = filter.isEmpty(), onClick = { onFilter(emptyList()) }, label = "All Photos")
            }
            items(photoAlbums, key = { it.key }, contentType = { "albumChip" }) { album ->
                val selected = album.key in filter
                IosFilterChip(selected = selected, onClick = {
                    onFilter(if (selected) filter - album.key else filter + album.key)
                }, label = titles[album.key] ?: album.label)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (gallery == null) {
                PhotoSkeleton()
            } else if (gallery.itemCount == 0) {
                if (gallery.loadState.refresh is LoadState.Error) {
                    EmptyStateCard(
                        Icons.Outlined.PhotoLibrary,
                        "Couldn’t load photos",
                        "Try opening the library again.",
                        Modifier.padding(16.dp),
                        "Retry",
                        gallery::retry,
                    )
                } else {
                    EmptyStateCard(
                        Icons.Outlined.PhotoLibrary,
                        if (prevFilter.isEmpty()) "No photos here yet" else "No backups here yet",
                        if (prevFilter.isEmpty()) "Choose a folder like Camera to start backing up photos and videos."
                        else "Open Folders to see photos on your phone or choose what to back up.",
                        Modifier.padding(16.dp),
                        "Choose folders",
                        onAlbums,
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    state = gridState,
                    contentPadding = PaddingValues(bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(1.5.dp),
                    horizontalArrangement = Arrangement.spacedBy(1.5.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(
                        gallery.itemCount,
                        key = { index ->
                            when (val row = gallery.peek(index)) {
                                is GalleryRow.Tile -> row.item.id
                                is GalleryRow.Header -> "date-${row.date}-${row.anchorId}"
                                null -> "loading-$index"
                            }
                        },
                        contentType = { index -> if (gallery.peek(index) is GalleryRow.Header) "header" else "tile" },
                        span = { index -> GridItemSpan(if (gallery.peek(index) is GalleryRow.Header) maxLineSpan else 1) },
                    ) { index ->
                        when (val row = gallery[index]) {
                            is GalleryRow.Header -> Text(
                                dayLabel(row.date),
                                Modifier.padding(start = 14.dp, end = 14.dp, top = 16.dp, bottom = 6.dp),
                                style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp, fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            is GalleryRow.Tile -> MediaTile(row.item, row.primaryConfirmed) {
                                if (gallery === incoming) onOpen(row.item)
                            }
                            null -> Box(
                                Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(1f)
                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                            )
                        }
                    }
                }
                TimelineFastScrollbar(
                    gridState = gridState,
                    gallery = gallery,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .fillMaxHeight()
                        .padding(vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun IosFilterChip(selected: Boolean, onClick: () -> Unit, label: String) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = when {
            selected -> MaterialTheme.colorScheme.primaryContainer
            dark -> MaterialTheme.colorScheme.surfaceContainer
            else -> MaterialTheme.colorScheme.secondaryContainer
        },
        contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.widthIn(max = 180.dp).heightIn(min = 36.dp).semantics { this.selected = selected },
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private data class ViewerPageMeta(
    val item: MediaItem? = null,
    val playback: Uri? = null,
    val hasPhoneCopy: Boolean = false,
    val originalUnavailable: Boolean = false,
    val canTrash: Boolean? = null,
    val primaryConfirmed: Boolean? = null,
    val confirmedChannelsEmpty: Boolean = false,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TimelineViewer(
    app: BackupApplication,
    initialId: String,
    initialItem: MediaItem?,
    destination: Destination,
    busy: Boolean,
    backLabel: String,
    loadIds: suspend () -> List<String>,
    onBack: () -> Unit,
    onTrash: (MediaItem) -> Unit,
    onSave: (MediaItem, Uri) -> Unit,
    onRetry: (MediaItem) -> Unit,
    onSkip: (MediaItem) -> Unit,
) {
    BackHandler(onBack = onBack)
    val initialPreview = initialItem?.thumbnail?.let {
        rememberAsyncImagePainter(thumbnailRequest(it), contentScale = ContentScale.Fit)
    }
    val loaded by produceState<List<String>?>(null, initialId) {
        val raw = loadIds()
        value = if (raw.isEmpty() || initialId !in raw) listOf(initialId) else raw
    }
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    var showChrome by rememberSaveable { mutableStateOf(true) }
    val ids = loaded
    if (ids == null) {
        PhotoPlaceholder(
            preview = initialPreview,
            filename = initialItem?.filename,
            background = if (isDark || !showChrome) Color.Black else Color.White,
            isVideo = initialItem?.mime?.startsWith("video/") == true,
        )
        return
    }

    val pager = rememberPagerState(initialPage = ids.indexOf(initialId).coerceAtLeast(0)) { ids.size }
    var removal by remember { mutableStateOf<MediaItem?>(null) }
    var trashTarget by remember { mutableStateOf<MediaItem?>(null) }
    var bottomBarHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val bottomBarHeightDp = with(density) { bottomBarHeightPx.toDp() }

    val requiredChannels by remember(destination.chatId) {
        app.protection.settings.map { setOfNotNull(destination.chatId, it?.mirrorId) }
    }.collectAsStateWithLifecycle(null)

    val activeId = ids[pager.currentPage.coerceIn(0, ids.lastIndex)]
    val activeItem by remember(activeId) { app.catalog.watchItem(activeId) }
        .collectAsStateWithLifecycle(initialItem?.takeIf { it.id == activeId })
    // Keep the state of every page, so the bottom bar shows the right item at once when a swipe ends.
    val pageMeta = remember(ids) { mutableStateMapOf<String, ViewerPageMeta>() }
    val activeMeta = pageMeta[activeId] ?: ViewerPageMeta()
    val current = activeItem?.takeIf { it.id == activeId } ?: activeMeta.item?.takeIf { it.id == activeId }
    val downloaded = activeMeta.playback?.takeIf { it.scheme == "file" }
    val showTrashAction = current != null && activeMeta.canTrash == true && current.status == "SYNCED" &&
        current.confirmedAt != null && current.sha256 != null && activeMeta.hasPhoneCopy
    val showFailure = current?.status in setOf("FAILED", "SKIPPED", "UNCONFIRMED")
    val canCancelQueue = current?.status == "PENDING"
    val showTrashHint = current?.status == "SYNCED" && activeMeta.hasPhoneCopy && activeMeta.canTrash == false
    val canShare = current?.mime?.startsWith("image/") == true
    val showActions = showChrome && (canShare || showFailure || downloaded != null || showTrashAction || canCancelQueue || showTrashHint)
    val scrubberBottomPadding by animateDpAsState(
        targetValue = if (showActions) bottomBarHeightDp else 0.dp,
        animationSpec = tween(durationMillis = 160),
        label = "Scrubber bottom padding",
    )

    val viewerBg by animateColorAsState(
        targetValue = if (isDark || !showChrome) Color.Black else Color.White,
        animationSpec = tween(durationMillis = 180),
        label = "Viewer background",
    )
    // Keep the date independent of preview, download, and playback changes below it.
    val barBg = if (isDark) Color(0xFF0B0B0D) else Color.White
    val heading = remember(activeId) { mutableStateOf<Pair<String, String>?>(null) }
    val title = remember(activeId, current?.capturedAt, current?.filename) {
        current?.let { dayLabel(day(it)) to it.filename }
    }
    if (title != null && title != heading.value) SideEffect { heading.value = title }
    val shownTitle = title ?: heading.value

    Box(Modifier.fillMaxSize().background(viewerBg)) {
        HorizontalPager(
            state = pager,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 1,
            key = { index -> ids[index] },
        ) { index ->
            val pageId = ids[index]
            val activePage = index == pager.settledPage
            TimelineMediaPage(
                app = app,
                id = pageId,
                initialItem = initialItem?.takeIf { it.id == pageId },
                initialPreview = initialPreview.takeIf { pageId == initialId },
                destination = destination,
                requiredChannels = requiredChannels,
                viewerBg = viewerBg,
                activePage = activePage,
                showChrome = showChrome,
                scrubberBottomPadding = scrubberBottomPadding,
                onToggleChrome = { showChrome = !showChrome },
                onShowChrome = { showChrome = true },
                onMetaChanged = { meta -> pageMeta[pageId] = meta },
            )
        }

        AnimatedVisibility(
            visible = showChrome,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(150)),
            modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth(),
        ) {
            val statusHandled = LocalTopBarHandlesStatusBar.current
            Surface(color = barBg, contentColor = MaterialTheme.colorScheme.onSurface) {
                Column(if (statusHandled) Modifier else Modifier.statusBarsPadding()) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    ) {
                        TextButton(
                            onClick = onBack,
                            modifier = Modifier.align(Alignment.CenterStart),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                            colors = ButtonDefaults.textButtonColors(contentColor = IosBlue),
                        ) {
                            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, contentDescription = null, modifier = Modifier.size(26.dp))
                            Text(backLabel, style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Normal))
                        }
                        Column(
                            modifier = Modifier.align(Alignment.Center).padding(horizontal = 86.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                text = shownTitle?.first.orEmpty(),
                                style = MaterialTheme.typography.titleLarge.copy(fontSize = 15.5.sp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center,
                            )
                            shownTitle?.second?.let { name ->
                                Text(
                                    text = name,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = IosSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                        current?.let { shown ->
                            Row(Modifier.align(Alignment.CenterEnd), verticalAlignment = Alignment.CenterVertically) {
                                val badge = backupBadge(shown.status, activeMeta.primaryConfirmed)
                                MediaStatus(badge, iconOnly = true)
                                PhotoInfoButton(shown.filename, shown.albumLabel, shown.albumKey, badge)
                            }
                        }
                    }
                    HairlineDivider()
                }
            }
        }

        AnimatedVisibility(
            visible = showActions,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(150)),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .onSizeChanged { bottomBarHeightPx = it.height },
        ) {
            if (current != null) {
                Surface(color = barBg, contentColor = MaterialTheme.colorScheme.onSurface) {
                    Column(Modifier.fillMaxWidth()) {
                        HairlineDivider()
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (showFailure) {
                                    Text(attentionCause(current), style = MaterialTheme.typography.bodySmall)
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(onClick = { onRetry(current) }, enabled = !busy) {
                                            Text(if (current.status == "UNCONFIRMED") "Check Telegram again" else "Retry backup")
                                        }
                                        if (current.status == "FAILED" && activeMeta.originalUnavailable && activeMeta.confirmedChannelsEmpty) {
                                            TextButton(onClick = { removal = current }, enabled = !busy) { Text("Dismiss") }
                                        }
                                    }
                                }
                                if (downloaded != null) {
                                    Text(
                                        "This copy is temporary. Tap Save to keep it.",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                } else if (showTrashHint) {
                                    Text(
                                        "You can use Trash once all backups are saved.",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                                if (downloaded != null || showTrashAction || canCancelQueue) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        if (downloaded != null) {
                                            Button(
                                                onClick = { onSave(current, downloaded) },
                                                shape = ButtonShape,
                                                modifier = Modifier.heightIn(min = 40.dp),
                                            ) {
                                                Icon(Icons.Outlined.Download, null, Modifier.size(18.dp))
                                                Spacer(Modifier.width(6.dp))
                                                Text("Save to device")
                                            }
                                        }
                                        if (showTrashAction) {
                                            OutlinedButton(
                                                enabled = !busy,
                                                onClick = { trashTarget = current },
                                                shape = ButtonShape,
                                                modifier = Modifier.heightIn(min = 40.dp),
                                            ) {
                                                Icon(Icons.Outlined.DeleteOutline, null, Modifier.size(18.dp))
                                                Spacer(Modifier.width(6.dp))
                                                Text("Trash phone copy")
                                            }
                                        }
                                        if (canCancelQueue) {
                                            val destructiveColor = if (!busy) IosRed else IosRed.copy(alpha = 0.4f)
                                            TextButton(
                                                enabled = !busy,
                                                onClick = { removal = current },
                                                shape = ButtonShape,
                                                colors = ButtonDefaults.textButtonColors(
                                                    contentColor = IosRed,
                                                    disabledContentColor = IosRed.copy(alpha = 0.4f),
                                                ),
                                                modifier = Modifier.heightIn(min = 40.dp),
                                            ) {
                                                Icon(Icons.Outlined.HighlightOff, null, Modifier.size(18.dp), tint = destructiveColor)
                                                Spacer(Modifier.width(6.dp))
                                                Text("Stop this backup")
                                            }
                                        }
                                    }
                                }
                            }
                            if (canShare) {
                                key(current.id) { PhotoShareButton(current, activeMeta.playback) }
                            }
                        }
                    }
                }
            }
        }
    }

    removal?.let { item ->
        val issue = item.status == "FAILED"
        val action = if (issue) "Dismiss" else "Stop backup"
        val destructiveRed = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) {
            Color(0xFFFF453A)
        } else {
            Color(0xFFFF3B30)
        }
        StillRoomDialog(
            onDismissRequest = { if (!busy) removal = null },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Warning,
                    contentDescription = null,
                    tint = Color(0xFFFF3B30),
                    modifier = Modifier.size(46.dp),
                )
            },
            title = { Text(if (issue) "Dismiss this problem?" else "Stop backing up this file?") },
            text = {
                Text(
                    text = if (issue) {
                        "We’ll remove ${item.filename} from Attention and Photos and clear its preview."
                    } else {
                        "We’ll remove ${item.filename} from StillRoom. The file stays on your phone."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.88f),
                )
            },
            confirmButton = {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(enabled = !busy) {
                            removal = null
                            onSkip(item)
                        }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = action,
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = if (!busy) destructiveRed else destructiveRed.copy(alpha = 0.4f),
                        maxLines = 1,
                    )
                }
            },
            dismissButton = {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(enabled = !busy) { removal = null }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "Cancel",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Normal),
                        color = if (!busy) IosBlue else IosBlue.copy(alpha = 0.4f),
                        maxLines = 1,
                    )
                }
            },
        )
    }

    trashTarget?.let { item ->
        val destructiveRed = if (isDark) Color(0xFFFF453A) else Color(0xFFFF3B30)
        StillRoomDialog(
            onDismissRequest = { if (!busy) trashTarget = null },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Warning,
                    contentDescription = null,
                    tint = destructiveRed,
                    modifier = Modifier.size(46.dp),
                )
            },
            title = { Text("Move Phone Copy to Trash?") },
            text = {
                Text(
                    text = "Are you sure you want to move \"${item.filename}\" from your phone to Trash? Your confirmed backup in Telegram stays safe.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.88f),
                )
            },
            confirmButton = {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(enabled = !busy) {
                            trashTarget = null
                            onTrash(item)
                        }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "Move to Trash",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = if (!busy) destructiveRed else destructiveRed.copy(alpha = 0.4f),
                        maxLines = 1,
                    )
                }
            },
            dismissButton = {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(enabled = !busy) { trashTarget = null }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "Cancel",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Normal),
                        color = if (!busy) IosBlue else IosBlue.copy(alpha = 0.4f),
                        maxLines = 1,
                    )
                }
            },
        )
    }
}

@Composable
private fun TimelineMediaPage(
    app: BackupApplication,
    id: String,
    initialItem: MediaItem?,
    initialPreview: Painter?,
    destination: Destination,
    requiredChannels: Set<Long>?,
    viewerBg: Color,
    activePage: Boolean,
    showChrome: Boolean,
    scrubberBottomPadding: Dp,
    onToggleChrome: () -> Unit,
    onShowChrome: () -> Unit,
    onMetaChanged: (ViewerPageMeta) -> Unit,
) {
    val item by remember(id) { app.catalog.watchItem(id) }.collectAsStateWithLifecycle(initialItem)
    var localPlayback by remember(id) { mutableStateOf<Uri?>(null) }
    var remotePlayback by remember(id) { mutableStateOf<Uri?>(null) }
    var needsRemote by remember(id) { mutableStateOf(false) }
    var fetchingRemote by remember(id) { mutableStateOf(false) }
    var downloadProgress by remember(id) { mutableStateOf<Float?>(null) }
    var hasPhoneCopy by remember(id) { mutableStateOf(false) }
    var originalUnavailable by remember(id) { mutableStateOf(false) }
    var loadFailure by remember(id) { mutableStateOf<String?>(null) }
    var attempt by remember(id) { mutableIntStateOf(0) }
    val current = item
    val copyFlow = remember(id) { app.database.protection().watchConfirmedChannels(id) }
    val confirmedChannels by copyFlow.collectAsStateWithLifecycle(null)
    val confirmedState = rememberUpdatedState(confirmedChannels)
    val canTrash = requiredChannels?.let { confirmedChannels?.containsAll(it) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    val thumb = current?.thumbnail
    val thumbPainter = when {
        thumb != null && initialItem?.thumbnail == thumb && initialPreview != null -> initialPreview
        thumb != null -> rememberAsyncImagePainter(thumbnailRequest(thumb), contentScale = ContentScale.Fit)
        else -> null
    }

    val playback = localPlayback ?: remotePlayback
    LaunchedEffect(current, playback, hasPhoneCopy, originalUnavailable, canTrash, confirmedChannels) {
        onMetaChanged(
            ViewerPageMeta(
                item = current,
                playback = playback,
                hasPhoneCopy = hasPhoneCopy,
                originalUnavailable = originalUnavailable,
                canTrash = canTrash,
                primaryConfirmed = confirmedChannels?.contains(destination.chatId),
                confirmedChannelsEmpty = confirmedChannels?.isEmpty() == true,
            ),
        )
    }

    // Resolve local phone copy state immediately (including neighbor pages) without cancelling on swipe settle or Room confirmations.
    LaunchedEffect(current?.id, current?.status, current?.revision, attempt) {
        val target = current ?: return@LaunchedEffect
        loadFailure = null
        needsRemote = false
        val (phoneCopy, unavailable, localUri) = withContext(Dispatchers.IO) {
            val revision = app.mediaLibrary.currentRevision(target)
            val uri = target.sourceUri?.toUri()
            val copy = revision != null && uri?.authority == android.provider.MediaStore.AUTHORITY
            val missing = revision == null || revision != target.revision
            Triple(copy, missing, uri?.takeIf { !missing })
        }
        hasPhoneCopy = phoneCopy
        originalUnavailable = unavailable
        localPlayback = localUri
        needsRemote = localUri == null
    }

    val online = if (activePage && needsRemote) {
        remember(app) { app.internetChanges() }.collectAsStateWithLifecycle(null).value
    } else null
    val offline = online == false && remotePlayback == null && needsRemote && activePage
    val allowDownload = online == true || remotePlayback != null

    // Download remote-only originals only when this page is active.
    LaunchedEffect(lifecycle, current?.id, current?.status, needsRemote, attempt, activePage, allowDownload) {
        val target = current ?: return@LaunchedEffect
        if (!activePage || !needsRemote || !allowDownload) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            loadFailure = null
            remotePlayback = null
            fetchingRemote = false
            downloadProgress = null
            try {
                withContext(Dispatchers.IO) {
                    val channels = if (target.status != "SYNCED") {
                        confirmedState.value ?: snapshotFlow { confirmedState.value }.filterNotNull().first()
                    } else null
                    if (target.status != "SYNCED" && channels?.isEmpty() == true) {
                        throw ItemProblem("We couldn’t find the file on your phone or confirm a saved copy in Telegram.")
                    }
                    fetchingRemote = true
                    if (!app.telegram.requireReady() || app.telegram.account().id != destination.accountId) {
                        throw ItemProblem("Sign in with the same Telegram account you used before.")
                    }
                    val onProgress: ((Float?) -> Unit)? = if (target.mime.startsWith("image/") ||
                        target.mime.startsWith("video/")) ({ progress -> downloadProgress = progress }) else null
                    app.protection.withOriginal(target, destination.chatId, onProgress) { file ->
                        remotePlayback = Uri.fromFile(file)
                        app.rememberPreview(target, file)
                        awaitCancellation()
                    }
                }
            } catch (_: TimeoutCancellationException) {
                loadFailure = "The download timed out."
            } catch (error: CancellationException) {
                throw error
            } catch (error: ItemProblem) {
                loadFailure = error.message
            } catch (_: Exception) {
                loadFailure = "Can’t open this file. Check your internet and file access."
            } finally {
                remotePlayback = null
                fetchingRemote = false
            }
        }
    }

    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val isVideo = current?.mime?.startsWith("video/") == true
    if (current == null || isVideo || current.mime.startsWith("image/")) {
        val source = playback
        var fullReady by remember(source) { mutableStateOf(false) }
        LaunchedEffect(activePage, isVideo) {
            if (isVideo && !activePage) fullReady = false
        }
        val parentHandlesTap = source == null || loadFailure != null || (isVideo && !activePage)
        Box(
            Modifier
                .fillMaxSize()
                .background(viewerBg)
                .then(
                    if (parentHandlesTap) {
                        Modifier.clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onToggleChrome,
                        )
                    } else {
                        Modifier
                    },
                ),
        ) {
            if (!fullReady || (isVideo && !activePage) || loadFailure != null) {
                if (thumbPainter != null || current != null || initialPreview != null) {
                    PhotoPlaceholder(
                        preview = thumbPainter,
                        filename = current?.filename ?: initialItem?.filename,
                        background = Color.Transparent,
                        isVideo = isVideo,
                    )
                }
            }
            if (activePage && isVideo && source != null && loadFailure == null) {
                VideoViewport(
                    uri = source,
                    controlsVisible = showChrome,
                    onToggleControls = onToggleChrome,
                    onShowControls = onShowChrome,
                    scrubberBottomPadding = scrubberBottomPadding,
                    placeholder = {},
                    background = Color.Transparent,
                    onFrameAvailable = { fullReady = it },
                    onError = { loadFailure = "Your phone can’t play this kind of video." },
                )
            } else if (!isVideo && source != null && loadFailure == null) {
                PhotoViewport(
                    uri = source,
                    name = current?.filename,
                    active = activePage,
                    onTap = onToggleChrome,
                    onReady = { fullReady = true },
                    onError = { loadFailure = "Your phone can’t show this kind of picture." },
                )
            }
            if (activePage && fetchingRemote && !fullReady && loadFailure == null) {
                OriginalMediaProgress(
                    downloadProgress,
                    source != null,
                    isVideo,
                    Modifier.align(Alignment.BottomCenter).padding(bottom = scrubberBottomPadding + 16.dp),
                )
            }
            val error = loadFailure
            if (offline && showChrome) {
                Surface(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = scrubberBottomPadding + 16.dp),
                    shape = PanelShape, color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    Text(if (thumbPainter != null) "Offline · Saved preview" else "Offline · Connect to load original",
                        Modifier.padding(horizontal = 14.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall)
                }
            } else if (activePage && !offline && error != null) {
                Surface(
                    Modifier.align(Alignment.Center).padding(24.dp).widthIn(max = 360.dp),
                    shape = PanelShape, color = MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(error, textAlign = TextAlign.Center)
                        if (current?.status !in setOf("FAILED", "SKIPPED")) {
                            TextButton(onClick = { attempt++ }) { Text("Try again") }
                        }
                    }
                }
            }
        }
        return
    }

    Box(
        Modifier.fillMaxSize().background(viewerBg),
        contentAlignment = Alignment.Center,
    ) {
        val source = playback
        val error = loadFailure
        when {
            !activePage -> {
                if (thumbPainter != null) {
                    Image(
                        painter = thumbPainter,
                        contentDescription = current.filename,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                } else {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.onSurface, strokeWidth = 2.dp, modifier = Modifier.size(28.dp))
                }
            }
            error != null -> Column(
                Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                current.thumbnail?.let { path ->
                    AsyncImage(
                        File(path),
                        "Saved thumbnail",
                        Modifier.fillMaxWidth().heightIn(max = 230.dp),
                        contentScale = ContentScale.Fit,
                    )
                    Text("Saved thumbnail", style = MaterialTheme.typography.labelMedium, color = IosSecondary)
                }
                Text(error, color = if (isDark || !showChrome) Color(0xFFE5E5EA) else Color(0xFF3C3C43), textAlign = TextAlign.Center)
                if (current.status !in setOf("FAILED", "SKIPPED")) {
                    Button(onClick = { attempt++ }, shape = ButtonShape) { Text("Try again") }
                }
            }
            source == null -> CircularProgressIndicator(color = MaterialTheme.colorScheme.onSurface, strokeWidth = 2.dp, modifier = Modifier.size(28.dp))
            else -> {
                when {
                    isPdfDocument(current.filename, current.mime) -> PdfPreview(source)
                    isTextDocument(current.filename, current.mime) -> TextFilePreview(source)
                    else -> Text("We can’t show a preview of this file.", Modifier.padding(16.dp), color = IosSecondary)
                }
            }
        }
    }
}

@Composable
internal fun PhotoPlaceholder(
    preview: Painter?,
    filename: String?,
    background: Color = Color.Black,
    isVideo: Boolean = false,
) {
    val painter = preview
    Box(
        Modifier.fillMaxSize().background(background),
        contentAlignment = Alignment.Center,
    ) {
        when {
            painter == null && !isVideo -> Icon(
                Icons.Outlined.Image,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(32.dp),
            )
            painter != null -> Image(painter, filename, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        }
        if (isVideo) {
            Box(
                modifier = Modifier
                    .size(60.dp)
                    .clip(CircleShape)
                    .background(Color(0x991C1C1E)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.PlayArrow,
                    contentDescription = "Video",
                    tint = Color.White,
                    modifier = Modifier.size(34.dp),
                )
            }
        }
    }
}

@Composable
internal fun OriginalMediaProgress(progress: Float?, opening: Boolean, isVideo: Boolean, modifier: Modifier) {
    val target = if (opening) 1f else progress
    val animated by animateFloatAsState(
        targetValue = target ?: 0f,
        animationSpec = tween(durationMillis = 360, easing = LinearEasing),
        label = "Download progress",
    )
    Surface(
        modifier.padding(horizontal = 24.dp).widthIn(max = 360.dp).fillMaxWidth(),
        shape = PanelShape, color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val label = when {
                !opening && isVideo -> "Downloading video…"
                !opening -> "Downloading original…"
                isVideo -> "Opening video…"
                else -> "Opening photo…"
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isVideo) {
                    Icon(
                        Icons.Outlined.VideoFile,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Text(label, style = MaterialTheme.typography.labelLarge)
            }
            if (target == null) {
                LinearProgressIndicator(
                    Modifier.fillMaxWidth(),
                    trackColor = MaterialTheme.colorScheme.outlineVariant,
                )
            } else {
                LinearProgressIndicator(
                    progress = { animated.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                    trackColor = MaterialTheme.colorScheme.outlineVariant,
                    strokeCap = androidx.compose.ui.graphics.StrokeCap.Butt,
                    gapSize = 0.dp,
                    drawStopIndicator = {},
                )
            }
        }
    }
}

@Composable
internal fun thumbnailRequest(path: String): ImageRequest {
    val context = LocalContext.current
    return remember(context, path) { ImageRequest.Builder(context).data(File(path)).size(256).build() }
}

@Composable
internal fun FileBackupScreen(app: BackupApplication, albums: List<Album>, onFolder: () -> Unit, onFiles: () -> Unit,
    onPreview: (Album) -> Unit, onToggle: (Album, Boolean) -> Unit, onSave: (MediaItem) -> Unit, onBack: () -> Unit) {
    var search by rememberSaveable { mutableStateOf("") }
    var showIndividualSettings by rememberSaveable { mutableStateOf(false) }
    val files = remember(search) {
        Pager(PagingConfig(pageSize = 40, enablePlaceholders = false)) { app.catalog.files(search.trim()) }.flow
    }.collectAsLazyPagingItems()
    val resolver = LocalContext.current.contentResolver
    val treeKeys by produceState(emptySet<String>(), resolver, albums) {
        value = withContext(Dispatchers.IO) {
            resolver.persistedUriPermissions.asSequence().filter { it.isReadPermission && DocumentsContract.isTreeUri(it.uri) }
                .map { grant -> documentAlbum(grant.uri) }.toSet()
        }
    }
    val folders = albums.filter { it.key in treeKeys || (it.key.startsWith("saf:") && it.label != "Selected files") }
    val individualFiles = albums.filter { it.key.startsWith("saf:") && it.key !in treeKeys && it.label == "Selected files" }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        ScreenBar("Private file backup", onBack)
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onFolder, shape = ButtonShape,
                        modifier = Modifier.weight(1f).heightIn(min = 42.dp)) {
                        Icon(Icons.Outlined.CreateNewFolder, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Add folder")
                    }
                    Button(onClick = onFiles, shape = ButtonShape,
                        modifier = Modifier.weight(1f).heightIn(min = 42.dp)) {
                        Icon(Icons.AutoMirrored.Outlined.NoteAdd, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Add files")
                    }
                }
            }
            if (search.isBlank() && folders.isNotEmpty()) {
                item { SectionLabel("Document folders") }
                items(folders, key = { it.key }, contentType = { "documentFolder" }) { folder -> FolderCard(folder, null, onToggle, onPreview) }
            }
            if (search.isBlank() && individualFiles.isNotEmpty()) {
                item { TextButton(onClick = { showIndividualSettings = !showIndividualSettings }) {
                    Text(if (showIndividualSettings) "Hide individual file settings" else "Individual file settings")
                } }
                if (showIndividualSettings) items(individualFiles, key = { it.key }, contentType = { "documentSetting" }) { source ->
                    val filename by produceState<String?>(null, source.key) {
                        value = try {
                            app.mediaLibrary.previewFolder(source.key, MediaAccess.NONE).firstOrNull()?.displayName
                        } catch (_: SecurityException) {
                            null
                        } catch (_: java.io.IOException) {
                            null
                        } catch (_: IllegalArgumentException) {
                            null
                        }
                    }
                    FolderCard(source.copy(label = filename ?: "Selected file"), null, onToggle, onPreview)
                }
            }
            item {
                FormField(search, { search = it }, label = "Search files", leadingIcon = { Icon(Icons.Outlined.Search, null) })
            }
            if (files.itemCount == 0 && files.loadState.refresh is LoadState.NotLoading) item {
                if (search.isBlank() && folders.isEmpty()) EmptyStateCard(Icons.Outlined.Description, "No documents yet",
                    "Pick a document or folder to start backing up files.", action = "Add files", onAction = onFiles)
                else if (search.isNotBlank()) EmptyStateCard(Icons.Outlined.Search, "No matches", "Try a different file name.",
                    action = "Clear search", onAction = { search = "" })
            }
            if (files.loadState.refresh is LoadState.Loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (files.loadState.refresh is LoadState.Error) item {
                EmptyStateCard(Icons.Outlined.Info, "Couldn’t load files", "Try opening the file list again.",
                    action = "Retry", onAction = files::retry)
            }
            items(files.itemCount, key = files.itemKey { it.id }, contentType = { "file" }) { index ->
                val item = files[index] ?: return@items
                val icon = when {
                    item.mime == "application/pdf" -> Icons.Outlined.PictureAsPdf
                    item.mime.startsWith("audio/") -> Icons.Outlined.AudioFile
                    item.mime.startsWith("video/") -> Icons.Outlined.VideoFile
                    item.mime.startsWith("image/") -> Icons.Outlined.Image
                    item.mime.contains("zip") -> Icons.Outlined.FolderZip
                    else -> Icons.Outlined.Description
                }
                Surface(shape = PanelShape, color = MaterialTheme.colorScheme.surfaceContainerLow, border = PanelBorder()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        IconBadge(icon)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(item.filename, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                            Text(item.albumLabel, style = MaterialTheme.typography.bodySmall)
                            MediaStatus(item.status)
                        }
                        IconButton(onClick = { onSave(item) }) {
                            Icon(Icons.Outlined.Download, "Save a copy of ${item.filename}", tint = IosBlue)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TimelineFastScrollbar(
    gridState: LazyGridState,
    gallery: LazyPagingItems<GalleryRow>,
    modifier: Modifier = Modifier,
) {
    GridFastScrollbar(
        gridState = gridState,
        totalCount = gallery.itemCount,
        resolveLabel = { targetIndex ->
            resolveGalleryDate(gallery, gridState, targetIndex)?.let(::dayLabel)
                ?: when (val row = gallery.peek(targetIndex)) {
                    is GalleryRow.Header -> dayLabel(row.date)
                    is GalleryRow.Tile -> dayLabel(row.date)
                    null -> null
                }
        },
        modifier = modifier,
    )
}

@Composable
internal fun GridFastScrollbar(
    gridState: LazyGridState,
    totalCount: Int,
    resolveLabel: (Int) -> String?,
    modifier: Modifier = Modifier,
) {
    val canScroll by remember(gridState, totalCount) {
        derivedStateOf { totalCount > 0 && (gridState.canScrollForward || gridState.canScrollBackward) }
    }
    if (!canScroll) return

    val density = LocalDensity.current
    val thumbHeightDp = 42.dp
    val thumbHeightPx = with(density) { thumbHeightDp.toPx() }

    var trackHeightPx by remember { mutableIntStateOf(1) }
    val travelPx = (trackHeightPx.toFloat() - thumbHeightPx).coerceAtLeast(1f)
    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }

    val listFraction by remember(gridState, totalCount) {
        derivedStateOf {
            when {
                !gridState.canScrollBackward -> 0f
                !gridState.canScrollForward -> 1f
                else -> {
                    val info = gridState.layoutInfo
                    val maxIndex = (totalCount - info.visibleItemsInfo.size).coerceAtLeast(1)
                    val firstHeight = info.visibleItemsInfo.firstOrNull()?.size?.height?.coerceAtLeast(1) ?: 1
                    val subOffset = (gridState.firstVisibleItemScrollOffset.toFloat() / firstHeight.toFloat()).coerceIn(0f, 1f)
                    ((gridState.firstVisibleItemIndex.toFloat() + subOffset) / maxIndex.toFloat()).coerceIn(0f, 1f)
                }
            }
        }
    }

    var recentlyActive by remember { mutableStateOf(false) }
    LaunchedEffect(gridState.isScrollInProgress, isDragging) {
        if (gridState.isScrollInProgress || isDragging) {
            recentlyActive = true
        } else {
            delay(1400)
            recentlyActive = false
        }
    }

    val handleAlpha by animateFloatAsState(
        targetValue = when {
            isDragging -> 1f
            recentlyActive -> 0.92f
            else -> 0.62f
        },
        animationSpec = tween(durationMillis = 220),
        label = "Scrollbar alpha",
    )

    val latestCount by rememberUpdatedState(totalCount)
    val targetIndex = (dragFraction * (totalCount - 1).coerceAtLeast(0)).roundToInt().coerceIn(0, (totalCount - 1).coerceAtLeast(0))
    LaunchedEffect(isDragging) {
        if (!isDragging) return@LaunchedEffect
        snapshotFlow { dragFraction to latestCount }
            .collectLatest { (fraction, count) ->
                if (count <= 0) return@collectLatest
                val idx = (fraction * (count - 1)).roundToInt().coerceIn(0, count - 1)
                gridState.scrollToItem(idx)
            }
    }

    var lastKnownLabel by remember { mutableStateOf<String?>(null) }
    val resolvedLabel = if (isDragging) resolveLabel(targetIndex) else null
    LaunchedEffect(isDragging, resolvedLabel) {
        if (!isDragging) {
            lastKnownLabel = null
        } else if (resolvedLabel != null) {
            lastKnownLabel = resolvedLabel
        }
    }

    val currentTravel by rememberUpdatedState(travelPx)
    val fractionReader by rememberUpdatedState({ listFraction })

    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val pillBg = if (isDark) Color(0xEB2C2C2E) else Color(0xF5FFFFFF)
    val pillBorder = if (isDark) Color(0x33FFFFFF) else Color(0x26000000)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { trackHeightPx = it.height.coerceAtLeast(1) },
    ) {
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset {
                    val fraction = if (isDragging) dragFraction else listFraction
                    IntOffset(0, (fraction.coerceIn(0f, 1f) * travelPx).roundToInt())
                }
                .alpha(handleAlpha),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AnimatedVisibility(
                visible = isDragging && lastKnownLabel != null,
                enter = fadeIn(tween(100)),
                exit = fadeOut(tween(150)),
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = pillBg,
                    border = BorderStroke(0.5.dp, pillBorder),
                    shadowElevation = 6.dp,
                ) {
                    Text(
                        text = lastKnownLabel.orEmpty(),
                        style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    )
                }
            }
            Box(
                modifier = Modifier
                    .width(40.dp)
                    .height(thumbHeightDp + 12.dp)
                    .pointerInput(Unit) {
                        detectVerticalDragGestures(
                            onDragStart = {
                                dragFraction = fractionReader()
                                isDragging = true
                            },
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                dragFraction = (dragFraction + dragAmount / currentTravel).coerceIn(0f, 1f)
                            },
                            onDragEnd = { isDragging = false },
                            onDragCancel = { isDragging = false },
                        )
                    },
                contentAlignment = Alignment.CenterEnd,
            ) {
                val handleWidth by animateDpAsState(if (isDragging) 30.dp else 24.dp, tween(120), label = "Handle width")
                Surface(
                    shape = RoundedCornerShape(topStart = 21.dp, bottomStart = 21.dp),
                    color = pillBg,
                    border = BorderStroke(0.5.dp, pillBorder),
                    shadowElevation = if (isDragging) 6.dp else 3.dp,
                    modifier = Modifier.width(handleWidth).height(thumbHeightDp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.UnfoldMore,
                            contentDescription = "Fast scroll gallery",
                            tint = if (isDragging) IosBlue else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun resolveGalleryDate(
    gallery: LazyPagingItems<GalleryRow>,
    gridState: LazyGridState,
    targetIndex: Int,
): LocalDate? {
    val count = gallery.itemCount
    if (count == 0) return null
    val clamped = targetIndex.coerceIn(0, count - 1)
    when (val direct = gallery.peek(clamped)) {
        is GalleryRow.Tile -> return direct.date
        is GalleryRow.Header -> return direct.date
        null -> Unit
    }
    for (delta in 1..12) {
        val after = clamped + delta
        if (after < count) {
            when (val row = gallery.peek(after)) {
                is GalleryRow.Tile -> return row.date
                is GalleryRow.Header -> return row.date
                null -> Unit
            }
        }
        val before = clamped - delta
        if (before >= 0) {
            when (val row = gallery.peek(before)) {
                is GalleryRow.Tile -> return row.date
                is GalleryRow.Header -> return row.date
                null -> Unit
            }
        }
    }
    for (visible in gridState.layoutInfo.visibleItemsInfo) {
        if (visible.index !in 0 until count) continue
        val row = gallery.peek(visible.index)
        if (row is GalleryRow.Tile) return row.date
        if (row is GalleryRow.Header) return row.date
    }
    return null
}

internal sealed interface GalleryRow {
    data class Tile(val item: MediaItem, val primaryConfirmed: Boolean, val date: LocalDate?) : GalleryRow
    data class Header(val date: LocalDate?, val anchorId: String = "") : GalleryRow
}

internal fun day(item: MediaItem, zone: ZoneId = ZoneId.systemDefault()): LocalDate? =
    item.capturedAt?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }

internal fun dayLabel(day: LocalDate?): String = when (day) {
    null -> "Unknown Date"
    LocalDate.now() -> "Today"
    LocalDate.now().minusDays(1) -> "Yesterday"
    else -> day.format(DateTimeFormatter.ofPattern("d MMMM yyyy"))
}

internal fun statusLabel(status: String): String = when (status) {
    "PRIMARY_MISSING" -> "Check your main backup in Safety & second copy"
    "SYNCED" -> "Backed up"
    "UPLOADING" -> "Uploading"
    "FAILED" -> "Needs attention"
    "SKIPPED" -> "Skipped"
    "RECONCILING" -> "Checking backup"
    "UNCONFIRMED" -> "Backup not yet confirmed"
    else -> "Waiting"
}

@Composable
internal fun PhotoInfoButton(filename: String, folder: String, key: String, status: String? = null) {
    var visible by remember(filename, key) { mutableStateOf(false) }
    IconButton(onClick = { visible = true }) {
        Icon(Icons.Outlined.Info, "Photo information", tint = IosBlue)
    }
    if (visible) StillRoomDialog(
        onDismissRequest = { visible = false },
        title = { Text("File information") },
        text = {
            val path = key.substringAfter(':', "").trim('/')
            Text(buildString {
                append(filename)
                append("\n\nFolder: ").append(folder)
                if (!key.startsWith("saf:") && path.contains('/') && path != folder) append("\n").append(path)
                if (status != null) append("\n\n").append(statusLabel(status))
            })
        },
        confirmButton = { TextButton(onClick = { visible = false }) { Text("Done") } },
    )
}

@Composable
private fun MediaTile(item: MediaItem, primaryConfirmed: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        val thumbnail = item.thumbnail
        if (thumbnail != null) {
            AsyncImage(
                model = thumbnailRequest(thumbnail),
                contentDescription = item.filename,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(
                item.filename,
                Modifier.padding(6.dp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall,
                color = IosSecondary,
            )
        }
        MediaStatus(
            backupBadge(item.status, primaryConfirmed),
            modifier = Modifier.align(Alignment.TopEnd).padding(7.dp),
            iconOnly = true,
            onPhoto = true,
        )
        if (item.mime.startsWith("video/")) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(26.dp)
                    .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x88000000)))),
            )
            Icon(
                Icons.Rounded.PlayArrow,
                "Video",
                tint = Color.White,
                modifier = Modifier.align(Alignment.BottomEnd).padding(5.dp).size(15.dp),
            )
        }
    }
}
