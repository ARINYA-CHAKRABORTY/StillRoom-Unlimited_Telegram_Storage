package com.pocketalbums.backup

import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil3.ImageLoader
import coil3.compose.AsyncImage
import coil3.compose.rememberAsyncImagePainter
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun FolderPreview(
    app: BackupApplication, album: Album, access: MediaAccess, busy: Boolean,
    onBack: () -> Unit, onPermission: () -> Unit, onToggle: ((Boolean) -> Unit)? = null,
    onQueue: (Set<Uri>, () -> Unit) -> Unit,
) {
    var items by remember(album.key, access) { mutableStateOf<List<FolderPreviewEntry>?>(null) }
    var error by remember(album.key, access) { mutableStateOf<String?>(null) }
    var queryAttempt by remember { mutableIntStateOf(0) }
    var selectedUri by rememberSaveable(album.key) { mutableStateOf<String?>(null) }
    val addingToTrip = onToggle == null
    var selectingForBackup by remember(album.key) { mutableStateOf(false) }
    val selectMode = addingToTrip || selectingForBackup
    var checked by remember(album.key) { mutableStateOf(emptySet<Uri>()) }
    var dragStart by remember(album.key) { mutableStateOf(emptySet<Uri>()) }
    val documentFolder = album.key.startsWith("saf:")
    val canBrowse = documentFolder || access != MediaAccess.NONE
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, album.key, access, queryAttempt) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            error = null
            try {
                val current = app.mediaLibrary.previewFolder(album.key, access).filter {
                    !addingToTrip || it.mimeType.startsWith("image/") || it.isVideo
                }
                items = current
                checked = checked.intersect(current.map { it.uri }.toSet())
                if (current.none { it.uri.toString() == selectedUri }) selectedUri = null
            } catch (_: SecurityException) {
                items = null
                selectedUri = null
                error = if (documentFolder) "Choose this folder again to let StillRoom open it."
                    else "Your photo access changed. Check which photos StillRoom can see."
            } catch (_: IOException) {
                items = null
                error = "This folder could not be opened."
            } catch (_: IllegalArgumentException) {
                items = null
                error = "This folder is unavailable."
            }
            awaitCancellation()
        }
    }
    val selected = items?.firstOrNull { it.uri.toString() == selectedUri }
    var lastSelected by remember(album.key) { mutableStateOf<FolderPreviewEntry?>(null) }
    if (selected != null) lastSelected = selected
    val activeSelected = selected ?: lastSelected
    val grid = rememberLazyGridState()
    fun goBack() {
        when {
            selectedUri != null -> selectedUri = null
            selectingForBackup -> { selectingForBackup = false; checked = emptySet() }
            else -> onBack()
        }
    }
    BackHandler { if (!busy || !addingToTrip) goBack() }
    val thumbnails = app.folderThumbnails
    val countSubtitle = items?.let { if (it.size == 1) "1 item" else "${it.size} items" }
    val previews = items
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            ScreenBar(
                title = if (selectingForBackup) "Select items" else album.label,
                onBack = ::goBack,
                backEnabled = !busy || !addingToTrip,
                subtitle = if (selectingForBackup && checked.isNotEmpty()) "${checked.size} selected" else countSubtitle,
            ) {
                if (!selectMode && canBrowse && error == null && !previews.isNullOrEmpty()) {
                    TextButton(
                        onClick = { selectingForBackup = true },
                        enabled = !busy,
                        colors = ButtonDefaults.textButtonColors(contentColor = IosBlue),
                    ) { Text("Select") }
                }
            }
            if (onToggle != null && !selectingForBackup) {
                Surface(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    shape = PanelShape,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = PanelBorder(),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Automatic backup", style = MaterialTheme.typography.titleMedium)
                            if (!album.enabled) Text("Turn on to back up this folder.", style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(
                            checked = album.enabled,
                            onCheckedChange = onToggle,
                            enabled = !busy && !selectMode && canBrowse,
                            colors = iosSwitchColors(),
                            modifier = Modifier.semantics { contentDescription = "Automatic backup for ${album.label}" },
                        )
                    }
                }
            } else if (onToggle == null) {
                Text(
                    "We’ll back up your picks if they aren’t saved yet.",
                    Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!documentFolder && access == MediaAccess.PARTIAL) {
                Text(
                    "You’re seeing only the photos and videos you allowed.",
                    Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (canBrowse && error == null && !previews.isNullOrEmpty() && selectMode) {
                FolderSelectionControls(addingToTrip, !busy, { checked.size }, onApply = {
                    onQueue(checked) { checked = emptySet(); selectingForBackup = false }
                }, onSelectAll = { checked = previews.mapTo(mutableSetOf()) { it.uri } }, onClear = { checked = emptySet() })
            }
            when {
                !canBrowse || error != null -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(error ?: "Allow access to see the photos and videos in this folder.", style = MaterialTheme.typography.bodyMedium)
                    if (!documentFolder && (access == MediaAccess.NONE || error?.startsWith("Android changed") == true)) {
                        Button(onClick = onPermission, shape = ButtonShape) { Text("Allow photo and video access") }
                    } else {
                        OutlinedButton(onClick = { queryAttempt++ }, shape = ButtonShape) { Text("Try again") }
                    }
                }
                previews == null -> LinearProgressIndicator(
                    Modifier.fillMaxWidth().padding(16.dp),
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    strokeCap = StrokeCap.Round,
                )
                previews.isEmpty() -> EmptyStateCard(
                    Icons.Outlined.Folder,
                    "This folder is empty",
                    "New photos and videos will show up here.",
                    Modifier.padding(16.dp),
                )
                else -> Box(Modifier.weight(1f).fillMaxWidth()) {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3), state = grid,
                        contentPadding = PaddingValues(top = 2.dp, bottom = 16.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .dragSelection(selectMode && !busy, indexAt = { point ->
                                grid.layoutInfo.visibleItemsInfo.firstOrNull {
                                    point.x >= it.offset.x && point.x < it.offset.x + it.size.width &&
                                        point.y >= it.offset.y && point.y < it.offset.y + it.size.height
                                }?.index
                            }, scrollBy = { grid.scrollBy(it) }, selectRange = { range, starting ->
                                if (starting) dragStart = checked
                                checked = dragStart + range.mapNotNull { previews.getOrNull(it)?.uri }
                            }),
                        horizontalArrangement = Arrangement.spacedBy(1.5.dp),
                        verticalArrangement = Arrangement.spacedBy(1.5.dp),
                    ) {
                        items(previews, key = { it.uri.toString() }, contentType = { "previewTile" }) { item ->
                            FolderPreviewTile(item, thumbnails, selectMode, isSelected = { item.uri in checked }) {
                                if (!selectMode) selectedUri = item.uri.toString()
                                else if (!busy) checked = if (item.uri in checked) checked - item.uri else checked + item.uri
                            }
                        }
                    }
                    GridFastScrollbar(
                        gridState = grid,
                        totalCount = previews.size,
                        resolveLabel = { targetIndex ->
                            val item = previews.getOrNull(targetIndex)
                                ?: grid.layoutInfo.visibleItemsInfo.firstOrNull()?.index?.let { previews.getOrNull(it) }
                            val date = item?.dateModified?.let {
                                Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate()
                            }
                            if (date != null) dayLabel(date) else item?.displayName
                        },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .fillMaxHeight()
                            .padding(vertical = 8.dp),
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = selected != null,
            enter = AppleViewerEnter,
            exit = AppleViewerExit,
            modifier = Modifier.fillMaxSize(),
        ) {
            val entries = items.orEmpty()
            val currentSelected = activeSelected
            if (currentSelected != null && entries.isNotEmpty()) {
                val pager = rememberPagerState(initialPage = entries.indexOf(currentSelected).coerceAtLeast(0)) { entries.size }
                var showChrome by rememberSaveable(album.key) { mutableStateOf(true) }
                val activeEntry = entries.getOrNull(pager.currentPage) ?: currentSelected
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                    HorizontalPager(
                        state = pager,
                        modifier = Modifier.fillMaxSize(),
                        beyondViewportPageCount = 1,
                        key = { index -> entries[index].uri.toString() },
                    ) { index ->
                        LocalFolderViewer(
                            entry = entries[index],
                            thumbnails = thumbnails,
                            active = index == pager.settledPage,
                            showChrome = showChrome,
                            onToggleChrome = { showChrome = !showChrome },
                            onShowChrome = { showChrome = true },
                        )
                    }
                    AnimatedVisibility(
                        visible = showChrome,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth(),
                    ) {
                        ScreenBar(activeEntry.displayName, ::goBack) {
                            PhotoInfoButton(activeEntry.displayName, album.label, album.key)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FolderSelectionControls(addingToTrip: Boolean, enabled: Boolean, selectedCount: () -> Int,
    onApply: () -> Unit, onSelectAll: () -> Unit, onClear: () -> Unit) {
    val count = selectedCount()
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Button(
            enabled = count > 0 && enabled,
            onClick = onApply,
            shape = ButtonShape,
            modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp),
        ) {
            val label = if (addingToTrip) "Add selected to trip" else "Back up selected"
            Text(if (count == 0) label else "$label ($count)")
        }
        BulkSelectionActions(count, enabled, onSelectAll, onClear)
    }
}

@Composable
private fun FolderPreviewTile(entry: FolderPreviewEntry, thumbnails: ImageLoader, selecting: Boolean,
    isSelected: () -> Boolean, onOpen: () -> Unit) {
    var failed by remember(entry) { mutableStateOf(false) }
    val selected = selecting && rememberSelected(isSelected)
    val action = if (selecting) Modifier.toggleable(selected, role = Role.Checkbox) { onOpen() }
        else Modifier.clickable(onClick = onOpen)
    val visual = entry.isVideo || entry.mimeType.startsWith("image/")
    Box(Modifier.fillMaxWidth().aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceVariant)
        .then(action), contentAlignment = Alignment.Center) {
        if (visual) AsyncImage(model = entry, contentDescription = entry.displayName, imageLoader = thumbnails,
            modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
            onError = { failed = true }, onSuccess = { failed = false })
        if (!visual || failed) Text(entry.displayName, Modifier.padding(8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelSmall)
        if (selecting) {
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(if (selected) IosBlue else Color(0x73000000)),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) {
                    Icon(Icons.Rounded.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
                } else {
                    Icon(Icons.Rounded.RadioButtonUnchecked, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
                }
            }
        } else if (entry.isVideo) {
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

@Composable
private fun LocalFolderViewer(
    entry: FolderPreviewEntry,
    thumbnails: ImageLoader,
    active: Boolean,
    showChrome: Boolean,
    onToggleChrome: () -> Unit,
    onShowChrome: () -> Unit,
) {
    var error by remember(entry.uri) { mutableStateOf<String?>(null) }
    var photoReady by remember(entry.uri) { mutableStateOf(false) }
    val preview = rememberAsyncImagePainter(entry, imageLoader = thumbnails, contentScale = ContentScale.Fit)
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        val message = error
        when {
            message != null -> Text(message, Modifier.padding(20.dp), color = Color(0xFFD1D1D6))
            entry.isVideo -> {
                if (active) VideoViewport(
                    uri = entry.uri,
                    controlsVisible = showChrome,
                    onToggleControls = onToggleChrome,
                    onShowControls = onShowChrome,
                    placeholder = { PhotoPlaceholder(preview, entry.displayName, isVideo = true) },
                    onError = { error = "This video could not be played." },
                ) else PhotoPlaceholder(preview, entry.displayName, isVideo = true)
            }
            entry.mimeType.startsWith("image/") -> {
                if (!photoReady) PhotoPlaceholder(preview, entry.displayName)
                PhotoViewport(
                    uri = entry.uri,
                    name = entry.displayName,
                    active = active,
                    onTap = onToggleChrome,
                    onReady = { photoReady = true },
                    onError = { error = "This photo could not be opened." },
                )
            }
            else -> Text(entry.mimeType, Modifier.padding(20.dp), color = Color(0xFFD1D1D6))
        }
    }
}

internal class ZoomPanState(
    private val scope: CoroutineScope,
) {
    private val scaleAnim = Animatable(1f)
    private val panXAnim = Animatable(0f)
    private val panYAnim = Animatable(0f)
    private var animJob: Job? = null

    var containerSize by mutableStateOf(androidx.compose.ui.unit.IntSize(1, 1))
    var contentRatio by mutableStateOf<Float?>(null)

    val scale: Float get() = scaleAnim.value
    val panX: Float get() = panXAnim.value
    val panY: Float get() = panYAnim.value

    private fun clampPan(rawX: Float, rawY: Float, targetScale: Float): Offset {
        val w = containerSize.width.toFloat().coerceAtLeast(1f)
        val h = containerSize.height.toFloat().coerceAtLeast(1f)
        val ratio = contentRatio ?: (w / h)
        val containerRatio = w / h
        val fittedW = if (ratio > containerRatio) w else h * ratio
        val fittedH = if (ratio > containerRatio) w / ratio else h
        val maxX = ((fittedW * targetScale - w) / 2f).coerceAtLeast(0f)
        val maxY = ((fittedH * targetScale - h) / 2f).coerceAtLeast(0f)
        return Offset(
            x = rawX.coerceIn(-maxX, maxX),
            y = rawY.coerceIn(-maxY, maxY),
        )
    }

    private fun animateTo(targetScale: Float, targetPan: Offset) {
        animJob?.cancel()
        val spec = spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 420f)
        animJob = scope.launch {
            coroutineScope {
                launch { scaleAnim.animateTo(targetScale, spec) }
                launch { panXAnim.animateTo(targetPan.x, spec) }
                launch { panYAnim.animateTo(targetPan.y, spec) }
            }
        }
    }

    suspend fun resetImmediate() {
        animJob?.cancel()
        animJob = null
        scaleAnim.snapTo(1f)
        panXAnim.snapTo(0f)
        panYAnim.snapTo(0f)
    }

    fun toggleDoubleTap(tapOffset: Offset) {
        if (scaleAnim.value > 1.08f) {
            animateTo(1f, Offset.Zero)
        } else {
            val targetScale = 2.5f
            val w = containerSize.width.toFloat().coerceAtLeast(1f)
            val h = containerSize.height.toFloat().coerceAtLeast(1f)
            val fromCenter = tapOffset - Offset(w / 2f, h / 2f)
            val rawPan = -fromCenter * (targetScale - 1f)
            animateTo(targetScale, clampPan(rawPan.x, rawPan.y, targetScale))
        }
    }

    suspend fun handleTransformGestures(pointerScope: PointerInputScope) {
        with(pointerScope) {
            awaitEachGesture {
                var zoom = 1f
                var pan = Offset.Zero
                var pastTouchSlop = false
                val touchSlop = viewConfiguration.touchSlop
                var lockedToZoomOrPan = false

                awaitFirstDown(requireUnconsumed = false)
                animJob?.cancel()
                animJob = null
                var gestureScale = scaleAnim.value
                var gesturePan = Offset(panXAnim.value, panYAnim.value)

                do {
                    val event = awaitPointerEvent()
                    if (event.changes.any { it.isConsumed }) break

                    val pointerCount = event.changes.count { it.pressed }
                    val zoomChange = event.calculateZoom()
                    val panChange = event.calculatePan()

                    if (!pastTouchSlop) {
                        zoom *= zoomChange
                        pan += panChange
                        val centroidSize = event.calculateCentroidSize(useCurrent = false)
                        val zoomMotion = abs(1f - zoom) * centroidSize
                        val panMotion = pan.getDistance()
                        if (pointerCount >= 2 || zoomMotion > touchSlop || (gestureScale > 1.01f && panMotion > touchSlop)) {
                            pastTouchSlop = true
                            lockedToZoomOrPan = pointerCount >= 2 || gestureScale > 1.01f
                        }
                    }

                    if (pastTouchSlop && lockedToZoomOrPan) {
                        val centroid = event.calculateCentroid(useCurrent = false)
                        if (zoomChange != 1f || panChange != Offset.Zero) {
                            val newScale = (gestureScale * zoomChange).coerceIn(0.85f, 4.5f)
                            val actualZoom = newScale / gestureScale
                            val center = Offset(
                                containerSize.width / 2f,
                                containerSize.height / 2f,
                            )
                            val fromCenter = if (centroid.isSpecified) centroid - center else Offset.Zero
                            val rawPan = gesturePan * actualZoom + fromCenter * (1f - actualZoom) + panChange
                            val clamped = clampPan(rawPan.x, rawPan.y, newScale.coerceAtLeast(1f))
                            gestureScale = newScale
                            gesturePan = clamped
                            scope.launch {
                                scaleAnim.snapTo(newScale)
                                panXAnim.snapTo(clamped.x)
                                panYAnim.snapTo(clamped.y)
                            }
                        }
                        event.changes.forEach { change ->
                            if (pointerCount >= 2 || change.positionChanged()) change.consume()
                        }
                    }
                } while (event.changes.any { it.pressed })

                if (lockedToZoomOrPan) {
                    when {
                        gestureScale < 1.05f -> animateTo(1f, Offset.Zero)
                        else -> {
                            val targetScale = gestureScale.coerceIn(1f, 4f)
                            val clamped = clampPan(gesturePan.x, gesturePan.y, targetScale)
                            if (targetScale != gestureScale || clamped != gesturePan) {
                                animateTo(targetScale, clamped)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun rememberZoomPanState(key: Any?): ZoomPanState {
    val scope = rememberCoroutineScope()
    return remember(key, scope) { ZoomPanState(scope) }
}

@Composable
internal fun PhotoViewport(
    uri: Uri,
    name: String?,
    active: Boolean = true,
    onTap: () -> Unit = {},
    onReady: () -> Unit = {},
    onError: () -> Unit,
) {
    val zoomState = rememberZoomPanState(uri)
    LaunchedEffect(active) {
        if (!active) zoomState.resetImmediate()
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .onSizeChanged { zoomState.containerSize = it }
            .pointerInput(uri) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { offset -> zoomState.toggleDoubleTap(offset) },
                )
            }
            .pointerInput(uri) {
                zoomState.handleTransformGestures(this)
            },
        contentAlignment = Alignment.Center,
    ) {
        AsyncImage(
            model = uri,
            contentDescription = name,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = zoomState.scale
                    scaleY = zoomState.scale
                    translationX = zoomState.panX
                    translationY = zoomState.panY
                },
            onSuccess = { success ->
                val intrinsic = success.painter.intrinsicSize
                if (intrinsic.isSpecified && intrinsic.width > 0f && intrinsic.height > 0f) {
                    zoomState.contentRatio = intrinsic.width / intrinsic.height
                }
                onReady()
            },
            onError = { onError() },
        )
    }
}

@Composable
internal fun VideoViewport(
    uri: Uri,
    controlsVisible: Boolean? = null,
    onToggleControls: (() -> Unit)? = null,
    onShowControls: (() -> Unit)? = null,
    scrubberBottomPadding: androidx.compose.ui.unit.Dp = 0.dp,
    placeholder: @Composable () -> Unit,
    background: Color = Color.Black,
    onFrameAvailable: (Boolean) -> Unit = {},
    onError: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    var videoRatio by remember(uri) { mutableStateOf<Float?>(null) }
    var prepared by remember(uri) { mutableStateOf(false) }
    var seekCompleted by remember(uri) { mutableStateOf(false) }
    var firstFrame by remember(uri) { mutableStateOf(false) }
    var hidePlaceholder by remember(uri) { mutableStateOf(false) }
    val frameAvailable by rememberUpdatedState(onFrameAvailable)
    var playing by remember(uri) { mutableStateOf(false) }
    var muted by rememberSaveable { mutableStateOf(false) }
    var durationMs by remember(uri) { mutableIntStateOf(0) }
    var positionMs by remember(uri) { mutableIntStateOf(0) }
    var scrubbing by remember(uri) { mutableStateOf(false) }
    var scrubTargetMs by remember(uri) { mutableIntStateOf(0) }
    var localControls by remember(uri) { mutableStateOf(true) }
    val showHud = controlsVisible ?: localControls

    fun revealControls() {
        if (controlsVisible == null) localControls = true else onShowControls?.invoke()
    }

    // Determine display aspect ratio cleanly including rotation metadata
    LaunchedEffect(uri) {
        videoRatio = withContext(Dispatchers.IO) {
            runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, uri)
                    val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                    val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                    val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    if (w > 0 && h > 0) {
                        if (rot == 90 || rot == 270) h.toFloat() / w.toFloat() else w.toFloat() / h.toFloat()
                    } else null
                } finally {
                    retriever.release()
                }
            }.getOrNull()
        }
    }

    var mediaPlayer by remember(uri) { mutableStateOf<MediaPlayer?>(null) }
    var activeSurface by remember(uri) { mutableStateOf<Surface?>(null) }

    fun togglePlay() {
        val mp = mediaPlayer ?: return
        if (!prepared) return
        if (mp.isPlaying) {
            mp.pause()
            playing = false
            revealControls()
        } else {
            if (durationMs > 0 && mp.currentPosition >= durationMs - 200) {
                mp.seekTo(0)
                positionMs = 0
            }
            mp.start()
            playing = true
        }
    }

    fun toggleMute() {
        muted = !muted
        val vol = if (muted) 0f else 1f
        runCatching { mediaPlayer?.setVolume(vol, vol) }
    }

    // Pause automatically on background / lifecycle pause
    DisposableEffect(lifecycle, mediaPlayer) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                runCatching {
                    mediaPlayer?.let { mp ->
                        if (mp.isPlaying) mp.pause()
                    }
                }
                playing = false
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // Fallback in case a codec seeks without triggering onSurfaceTextureUpdated
    LaunchedEffect(prepared, seekCompleted) {
        if (prepared && seekCompleted && !firstFrame) {
            delay(120)
            firstFrame = true
        }
    }

    // Keep player progress synced smoothly while playing
    LaunchedEffect(playing, prepared, mediaPlayer) {
        while (playing && prepared) {
            val mp = mediaPlayer
            if (mp != null && !scrubbing) {
                runCatching { positionMs = mp.currentPosition.coerceAtLeast(0) }
            }
            delay(80)
        }
    }

    // Release MediaPlayer and Surface off the main thread on dispose or URI change
    DisposableEffect(uri) {
        onDispose {
            val playerToRelease = mediaPlayer
            val surfaceToRelease = activeSurface
            mediaPlayer = null
            activeSurface = null
            releasePlayerAsync(playerToRelease, surfaceToRelease)
        }
    }

    val zoomState = rememberZoomPanState(uri)
    LaunchedEffect(videoRatio) {
        if (videoRatio != null) zoomState.contentRatio = videoRatio
    }

    var containerSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize(1, 1)) }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .onSizeChanged {
                containerSize = it
                zoomState.containerSize = it
            }
            .background(background)
            .pointerInput(uri) {
                detectTapGestures(
                    onTap = {
                        if (controlsVisible == null) localControls = !localControls
                        else onToggleControls?.invoke()
                    },
                    onDoubleTap = { offset ->
                        if (hidePlaceholder && prepared) zoomState.toggleDoubleTap(offset)
                    },
                )
            }
            .pointerInput(uri) {
                zoomState.handleTransformGestures(this)
            },
        contentAlignment = Alignment.Center,
    ) {
        val ratio = videoRatio ?: (16f / 9f)
        val containerW = containerSize.width.toFloat().coerceAtLeast(1f)
        val containerH = containerSize.height.toFloat().coerceAtLeast(1f)
        val containerRatio = containerW / containerH
        val videoModifier = if (ratio > containerRatio) {
            Modifier.fillMaxWidth().aspectRatio(ratio)
        } else {
            Modifier.fillMaxHeight().aspectRatio(ratio)
        }
        val showVideoSurface = firstFrame && videoRatio != null

        LaunchedEffect(showVideoSurface) {
            if (showVideoSurface) {
                delay(36)
                hidePlaceholder = true
                frameAvailable(true)
            } else {
                hidePlaceholder = false
                frameAvailable(false)
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = zoomState.scale
                    scaleY = zoomState.scale
                    translationX = zoomState.panX
                    translationY = zoomState.panY
                },
            contentAlignment = Alignment.Center,
        ) {
            if (!hidePlaceholder) placeholder()

            key(uri) {
                AndroidView(
                    modifier = videoModifier.graphicsLayer { alpha = if (showVideoSurface) 1f else 0f },
                factory = { ctx ->
                    TextureView(ctx).apply {
                        isOpaque = false
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            private var initialTimestamp = 0L
                            private var renderingStarted = false

                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                initialTimestamp = st.timestamp
                                renderingStarted = false
                                seekCompleted = false
                                val surface = Surface(st)
                                activeSurface = surface
                                val mp = MediaPlayer()
                                mediaPlayer = mp
                                try {
                                    mp.setAudioAttributes(
                                        AudioAttributes.Builder()
                                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                                            .setUsage(AudioAttributes.USAGE_MEDIA)
                                            .build(),
                                    )
                                    mp.setDataSource(ctx, uri)
                                    mp.setSurface(surface)
                                    mp.setOnInfoListener { _, what, _ ->
                                        if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) renderingStarted = true
                                        false
                                    }
                                    mp.setOnVideoSizeChangedListener { _, vw, vh ->
                                        if (videoRatio == null && vw > 0 && vh > 0) {
                                            videoRatio = vw.toFloat() / vh.toFloat()
                                        }
                                    }
                                    mp.setOnSeekCompleteListener {
                                        seekCompleted = true
                                    }
                                    mp.setOnPreparedListener { player ->
                                        prepared = true
                                        durationMs = player.duration.coerceAtLeast(0)
                                        val vol = if (muted) 0f else 1f
                                        player.setVolume(vol, vol)
                                        runCatching { player.seekTo(1) }
                                    }
                                    mp.setOnCompletionListener { player ->
                                        playing = false
                                        revealControls()
                                        positionMs = durationMs
                                        runCatching { player.seekTo(0) }
                                    }
                                    mp.setOnErrorListener { _, _, _ ->
                                        playing = false
                                        onError()
                                        true
                                    }
                                    mp.prepareAsync()
                                } catch (_: Exception) {
                                    mediaPlayer = null
                                    activeSurface = null
                                    releasePlayerAsync(mp, surface)
                                    onError()
                                }
                            }

                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}

                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                firstFrame = false
                                seekCompleted = false
                                hidePlaceholder = false
                                frameAvailable(false)
                                prepared = false
                                playing = false
                                scrubbing = false
                                durationMs = 0
                                positionMs = 0
                                val playerToRelease = mediaPlayer
                                val surfaceToRelease = activeSurface
                                mediaPlayer = null
                                activeSurface = null
                                releasePlayerAsync(playerToRelease, surfaceToRelease)
                                return true
                            }

                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                                if (!firstFrame && prepared && (st.timestamp != initialTimestamp || renderingStarted || seekCompleted)) {
                                    firstFrame = true
                                }
                            }
                        }
                    }
                },
            )
        }
        }

        if (hidePlaceholder && prepared && !playing && showHud) {
            Box(
                modifier = Modifier
                    .size(60.dp)
                    .clip(CircleShape)
                    .background(Color(0x991C1C1E))
                    .clickable { togglePlay() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.PlayArrow,
                    contentDescription = "Play video",
                    tint = Color.White,
                    modifier = Modifier.size(34.dp),
                )
            }
        }

        AnimatedVisibility(
            visible = prepared && showHud,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 12.dp + scrubberBottomPadding),
        ) {
            val shownPos = if (scrubbing) scrubTargetMs else positionMs
            val fraction = if (durationMs > 0) (shownPos.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xCC1C1C1E))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconButton(onClick = ::togglePlay, modifier = Modifier.size(34.dp)) {
                    Icon(
                        if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = if (playing) "Pause" else "Play",
                        tint = Color.White,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Text(
                    formatDuration(shownPos),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        fontFeatureSettings = "tnum",
                    ),
                    color = Color.White,
                )
                IosScrubber(
                    fraction = fraction,
                    modifier = Modifier.weight(1f),
                    onScrub = { newFraction ->
                        scrubbing = true
                        scrubTargetMs = (newFraction * durationMs).toInt().coerceIn(0, durationMs)
                    },
                    onScrubEnd = {
                        val target = scrubTargetMs
                        scrubbing = false
                        positionMs = target
                        runCatching { mediaPlayer?.seekTo(target) }
                    },
                )
                Text(
                    formatDuration(durationMs),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        fontFeatureSettings = "tnum",
                    ),
                    color = Color(0xFFD1D1D6),
                )
                IconButton(onClick = ::toggleMute, modifier = Modifier.size(34.dp)) {
                    Icon(
                        if (muted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                        contentDescription = if (muted) "Unmute" else "Mute",
                        tint = Color.White,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun IosScrubber(
    fraction: Float,
    modifier: Modifier = Modifier,
    onScrub: (Float) -> Unit,
    onScrubEnd: () -> Unit,
) {
    var widthPx by remember { mutableIntStateOf(1) }
    val clamped = fraction.coerceIn(0f, 1f)
    Box(
        modifier = modifier
            .height(28.dp)
            .onSizeChanged { widthPx = it.width.coerceAtLeast(1) }
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val f = (offset.x / widthPx.toFloat()).coerceIn(0f, 1f)
                    onScrub(f)
                    onScrubEnd()
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        onScrub((offset.x / widthPx.toFloat()).coerceIn(0f, 1f))
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        onScrub((change.position.x / widthPx.toFloat()).coerceIn(0f, 1f))
                    },
                    onDragEnd = { onScrubEnd() },
                    onDragCancel = { onScrubEnd() },
                )
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(RoundedCornerShape(1.5.dp))
                .background(Color(0x4DFFFFFF)),
        )
        Box(
            Modifier
                .fillMaxWidth(clamped)
                .height(3.dp)
                .clip(RoundedCornerShape(1.5.dp))
                .background(Color.White),
        )
        val thumbOffsetDp = with(androidx.compose.ui.platform.LocalDensity.current) {
            ((widthPx - 12.dp.toPx()).coerceAtLeast(0f) * clamped).toDp()
        }
        Box(
            Modifier
                .offset(x = thumbOffsetDp)
                .size(12.dp)
                .clip(CircleShape)
                .background(Color.White),
        )
    }
}

private fun formatDuration(millis: Int): String {
    val totalSeconds = (millis / 1000).coerceAtLeast(0)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%d:%02d".format(minutes, seconds)
}

private fun releasePlayerAsync(player: MediaPlayer?, surface: Surface?) {
    if (player == null && surface == null) return
    runCatching {
        player?.setOnPreparedListener(null)
        player?.setOnCompletionListener(null)
        player?.setOnErrorListener(null)
        player?.setOnInfoListener(null)
        player?.setOnVideoSizeChangedListener(null)
        player?.setOnSeekCompleteListener(null)
        player?.setSurface(null)
    }
    CoroutineScope(Dispatchers.IO).launch {
        runCatching {
            if (player?.isPlaying == true) player.stop()
        }
        runCatching { player?.release() }
        runCatching { surface?.release() }
    }
}
