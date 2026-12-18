package com.pocketalbums.backup

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

internal val PanelShape = RoundedCornerShape(10.dp)
internal val ButtonShape = RoundedCornerShape(8.dp)
internal val LocalTopBarHandlesStatusBar = compositionLocalOf { false }
internal val LocalIsDarkTheme = compositionLocalOf { true }

internal val AppleEaseOut = CubicBezierEasing(0.32f, 0.72f, 0.0f, 1.0f)

internal fun appleSlideSpring() = spring(
    dampingRatio = Spring.DampingRatioNoBouncy,
    stiffness = 430f,
    visibilityThreshold = IntOffset(1, 1),
)

internal fun applePushTransition(targetZIndex: Float = 1f): ContentTransform =
    ContentTransform(
        targetContentEnter = slideInHorizontally(appleSlideSpring()) { it },
        initialContentExit = slideOutHorizontally(appleSlideSpring()) { -(it * 0.28f).toInt() } +
            fadeOut(tween(280, easing = AppleEaseOut), targetAlpha = 0.85f),
        targetContentZIndex = targetZIndex,
        sizeTransform = SizeTransform(clip = true),
    )

internal fun applePopTransition(targetZIndex: Float = -1f): ContentTransform =
    ContentTransform(
        targetContentEnter = slideInHorizontally(appleSlideSpring()) { -(it * 0.28f).toInt() } +
            fadeIn(tween(280, easing = AppleEaseOut), initialAlpha = 0.85f),
        initialContentExit = slideOutHorizontally(appleSlideSpring()) { it },
        targetContentZIndex = targetZIndex,
        sizeTransform = SizeTransform(clip = true),
    )

internal fun appleTabTransition(forward: Boolean = true): ContentTransform {
    val direction = if (forward) 1 else -1
    return ContentTransform(
        targetContentEnter = slideInHorizontally(tween(260, easing = AppleEaseOut)) { direction * it / 6 } +
            fadeIn(tween(200, easing = AppleEaseOut)),
        initialContentExit = slideOutHorizontally(tween(220, easing = AppleEaseOut)) { -direction * it / 9 } +
            fadeOut(tween(170)),
        sizeTransform = null,
    )
}

internal fun appleSegmentTransition(forward: Boolean): ContentTransform =
    ContentTransform(
        targetContentEnter = slideInHorizontally(tween(300, easing = androidx.compose.animation.core.FastOutSlowInEasing)) {
            if (forward) it / 14 else -it / 14
        } + fadeIn(tween(210, delayMillis = 75)),
        initialContentExit = fadeOut(tween(135)),
        sizeTransform = null,
    )

internal val AppleOverlayPushEnter = slideInHorizontally(appleSlideSpring()) { it }
internal val AppleOverlayPopExit = slideOutHorizontally(appleSlideSpring()) { it }
internal val AppleScrimEnter = fadeIn(tween(240, easing = AppleEaseOut))
internal val AppleScrimExit = fadeOut(tween(240, easing = AppleEaseOut))
internal val AppleViewerEnter = scaleIn(
    initialScale = 0.92f,
    animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 480f),
) + fadeIn(tween(160, easing = AppleEaseOut))
internal val AppleViewerExit = scaleOut(
    targetScale = 0.92f,
    animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 480f),
) + fadeOut(tween(150, easing = AppleEaseOut))

internal val IosBlue: Color @Composable get() = MaterialTheme.colorScheme.primary
internal val IosSecondary: Color @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
internal val IosRed: Color @Composable get() = MaterialTheme.colorScheme.error
internal val IosPink: Color @Composable get() = if (LocalIsDarkTheme.current) Color(0xFFFF375F) else Color(0xFFFF2D55)
internal val IosGreen = Color(0xFF30D158)

internal val FinderBlue = Color(0xFF007AFF)
internal val FinderFolderSky = Color(0xFF4CA8F4)
internal val FinderChromeLight = Color(0xFFF6F6F8)

internal val InterFontFamily = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold),
    Font(R.font.inter_bold, FontWeight.Bold),
)

private val accent = Color(0xFF459FFF)
private val subdued = Color(0xFFB8B8BF)
private val readable = Color(0xFFFFFFFF)
private val palette = darkColorScheme(
    primary = accent, onPrimary = Color(0xFF061523),
    primaryContainer = Color(0xFF0064CB), onPrimaryContainer = Color.White,
    secondary = subdued, onSecondary = Color.Black,
    secondaryContainer = Color(0xFF1C1C1E), onSecondaryContainer = readable,
    tertiary = Color(0xFFD6E7FF), onTertiary = Color.Black,
    tertiaryContainer = Color(0xFF152942), onTertiaryContainer = Color(0xFFD6E7FF),
    background = Color.Black, onBackground = readable, surface = Color.Black, onSurface = readable,
    surfaceVariant = Color(0xFF1C1C1E), onSurfaceVariant = subdued,
    surfaceDim = Color.Black, surfaceBright = Color(0xFF2C2C2E),
    surfaceContainerLowest = Color.Black, surfaceContainerLow = Color(0xFF1C1C1E),
    surfaceContainer = Color(0xFF1C1C1E), surfaceContainerHigh = Color(0xFF2C2C2E),
    surfaceContainerHighest = Color(0xFF3A3A3C), surfaceTint = Color.Transparent,
    outline = Color(0xFF68686D), outlineVariant = Color(0xFF343437),
    inverseSurface = readable, inverseOnSurface = Color(0xFF1C1C1E), inversePrimary = FinderBlue,
    error = Color(0xFFFF8F86), onError = Color(0xFF3B0906),
    errorContainer = Color(0xFF401A17), onErrorContainer = readable,
)

private val lightPalette = lightColorScheme(
    primary = FinderBlue, onPrimary = Color.White,
    primaryContainer = FinderBlue, onPrimaryContainer = Color.White,
    secondary = Color(0xFF6E6E73), onSecondary = Color.White,
    secondaryContainer = Color(0xFFEBEBEF), onSecondaryContainer = Color(0xFF1D1D1F),
    tertiary = FinderFolderSky, onTertiary = Color.White,
    tertiaryContainer = Color(0xFFE8F3FC), onTertiaryContainer = FinderBlue,
    background = FinderChromeLight, onBackground = Color(0xFF1D1D1F),
    surface = Color.White, onSurface = Color(0xFF1D1D1F),
    surfaceVariant = Color(0xFFECECF0), onSurfaceVariant = Color(0xFF636368),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White,
    surfaceContainer = Color.White, surfaceContainerHigh = Color(0xFFF3F3F6),
    surfaceContainerHighest = Color(0xFFE6E6EA), surfaceTint = Color.Transparent,
    outline = Color(0xFFC7C7CC), outlineVariant = Color(0xFFE0E0E5),
    error = Color(0xFFFF3B30), onError = Color.White,
    errorContainer = Color(0xFFFFE5E4), onErrorContainer = Color(0xFF8B0000),
)

@Composable
internal fun isDarkAppearance(appearance: Appearance) =
    appearance == Appearance.DARK || (appearance == Appearance.SYSTEM && isSystemInDarkTheme())

@Composable
internal fun iosSwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = Color.White,
    checkedTrackColor = IosGreen,
    checkedBorderColor = Color.Transparent,
    uncheckedThumbColor = Color.White,
    uncheckedTrackColor = MaterialTheme.colorScheme.outline,
    uncheckedBorderColor = Color.Transparent,
    disabledCheckedThumbColor = Color.White.copy(alpha = 0.7f),
    disabledCheckedTrackColor = IosGreen.copy(alpha = 0.45f),
    disabledUncheckedThumbColor = Color.White.copy(alpha = 0.6f),
    disabledUncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
    disabledUncheckedBorderColor = Color.Transparent,
)

@Composable
internal fun PanelBorder(): BorderStroke {
    val dark = LocalIsDarkTheme.current
    return if (dark) BorderStroke(0.dp, Color.Transparent)
    else BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant)
}

@Composable
internal fun HairlineDivider(modifier: Modifier = Modifier) =
    HorizontalDivider(modifier, thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)

private val defaults = Typography()
private val type = defaults.copy(
    displayLarge = defaults.displayLarge.copy(fontFamily = InterFontFamily, fontSize = 36.sp, lineHeight = 42.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.8).sp),
    displayMedium = defaults.displayMedium.copy(fontFamily = InterFontFamily, fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.7).sp),
    displaySmall = defaults.displaySmall.copy(fontFamily = InterFontFamily, fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.6).sp),
    headlineLarge = defaults.headlineLarge.copy(fontFamily = InterFontFamily, fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.7).sp),
    headlineMedium = defaults.headlineMedium.copy(fontFamily = InterFontFamily, fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
    headlineSmall = defaults.headlineSmall.copy(fontFamily = InterFontFamily, fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
    titleLarge = defaults.titleLarge.copy(fontFamily = InterFontFamily, fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.35).sp),
    titleMedium = defaults.titleMedium.copy(fontFamily = InterFontFamily, fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.25).sp),
    titleSmall = defaults.titleSmall.copy(fontFamily = InterFontFamily, fontSize = 14.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.15).sp),
    bodyLarge = defaults.bodyLarge.copy(fontFamily = InterFontFamily, fontSize = 17.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal, letterSpacing = (-0.35).sp),
    bodyMedium = defaults.bodyMedium.copy(fontFamily = InterFontFamily, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal, letterSpacing = (-0.2).sp),
    bodySmall = defaults.bodySmall.copy(fontFamily = InterFontFamily, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal, letterSpacing = (-0.08).sp),
    labelLarge = defaults.labelLarge.copy(fontFamily = InterFontFamily, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    labelMedium = defaults.labelMedium.copy(fontFamily = InterFontFamily, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
    labelSmall = defaults.labelSmall.copy(fontFamily = InterFontFamily, fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.sp),
)

@Composable
internal fun PocketAlbumsTheme(appearance: Appearance = Appearance.SYSTEM, content: @Composable () -> Unit) {
    val dark = isDarkAppearance(appearance)
    androidx.compose.runtime.CompositionLocalProvider(LocalIsDarkTheme provides dark,
        LocalContentColor provides if (dark) palette.onSurface else lightPalette.onSurface) {
        MaterialTheme(
            colorScheme = if (dark) palette else lightPalette,
            typography = type,
            shapes = Shapes(
                small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(8.dp),
                large = PanelShape, extraLarge = RoundedCornerShape(14.dp),
            ),
            content = content,
        )
    }
}

@Composable
internal fun ScreenBar(
    title: String,
    onBack: (() -> Unit)? = null,
    backEnabled: Boolean = true,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val dark = LocalIsDarkTheme.current
    val inset = if (LocalTopBarHandlesStatusBar.current) Modifier else Modifier.statusBarsPadding()
    Surface(color = if (dark) MaterialTheme.colorScheme.surface else FinderChromeLight) {
        Column(inset) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = if (onBack == null) 58.dp else 48.dp)
                    .padding(start = 4.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (onBack == null) NavigationMenuButton() else {
                    IconButton(onClick = onBack, enabled = backEnabled) {
                        Icon(
                            Icons.AutoMirrored.Outlined.KeyboardArrowLeft,
                            "Back",
                            tint = if (dark) IosBlue else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                    Text(title, style = if (onBack == null) MaterialTheme.typography.headlineLarge
                        else MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!subtitle.isNullOrBlank()) Text(subtitle, color = IosSecondary,
                        style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                actions()
            }
            HairlineDivider()
        }
    }
}

// Keep both lazy lists while Folders is open. Only the active page is placed at rest.
@Composable
internal fun FolderPages(filesSelected: Boolean, page: @Composable (Boolean) -> Unit) {
    val progress = animateFloatAsState(
        if (filesSelected) 1f else 0f,
        tween(300, easing = androidx.compose.animation.core.FastOutSlowInEasing),
        label = "Folder pages",
    )
    androidx.compose.ui.layout.Layout(
        modifier = Modifier.fillMaxSize().clip(androidx.compose.ui.graphics.RectangleShape),
        content = {
            Box(Modifier.fillMaxSize()) { page(false) }
            Box(Modifier.fillMaxSize()) { page(true) }
        },
    ) { children, constraints ->
        val albums = children[0].measure(constraints)
        val documents = children[1].measure(constraints)
        layout(constraints.maxWidth, constraints.maxHeight) {
            val fraction = progress.value
            val offset = (fraction * albums.width).roundToInt()
            if (offset < albums.width) albums.placeRelativeWithLayer(-offset, 0)
            if (offset > 0) documents.placeRelativeWithLayer(albums.width - offset, 0)
        }
    }
}

@Composable
internal fun SectionPicker(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    val dark = LocalIsDarkTheme.current
    val density = LocalDensity.current
    var trackWidthPx by remember { mutableIntStateOf(0) }
    val count = options.size.coerceAtLeast(1)
    val segmentWidthPx = trackWidthPx.toFloat() / count
    val pillPosition by animateFloatAsState(
        targetValue = selected.coerceIn(0, count - 1).toFloat(),
        animationSpec = tween(300, easing = androidx.compose.animation.core.FastOutSlowInEasing),
        label = "SegmentPillOffset",
    )
    Surface(color = if (dark) MaterialTheme.colorScheme.surface else FinderChromeLight) {
        Column(Modifier.fillMaxWidth()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (dark) Color(0xFF1C1C1E) else Color(0xFFE8E8ED))
                        .padding(3.dp)
                        .onSizeChanged { trackWidthPx = it.width },
                ) {
                    if (trackWidthPx > 0) {
                        val segmentWidthDp = with(density) { segmentWidthPx.toDp() }
                        Surface(
                            shape = RoundedCornerShape(7.dp),
                            color = if (dark) Color(0xFF2C2C2E) else Color.White,
                            shadowElevation = if (dark) 0.dp else 1.dp,
                            modifier = Modifier
                                .offset { IntOffset((segmentWidthPx * pillPosition).roundToInt(), 0) }
                                .width(segmentWidthDp)
                                .height(34.dp),
                        ) {}
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(34.dp)
                            .selectableGroup(),
                    ) {
                        options.forEachIndexed { index, title ->
                            val active = selected == index
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(7.dp))
                                    .selectable(selected = active, role = Role.Tab) { onSelect(index) }
                                    .padding(horizontal = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    title,
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.Medium,
                                    ),
                                    color = if (active) MaterialTheme.colorScheme.onSurface else IosSecondary,
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
            HairlineDivider()
        }
    }
}

@Composable
internal fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.5.sp, letterSpacing = 0.4.sp, fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = 12.dp, top = 6.dp, bottom = 2.dp),
    )
}

@Composable
internal fun FinderFolderIcon(modifier: Modifier = Modifier, muted: Boolean = false) {
    val opacity = if (muted) 0.48f else 1f
    Spacer(modifier.size(24.dp).drawWithCache {
        val w = size.width
        val h = size.height
        val tab = Path().apply {
            moveTo(w * .06f, h * .34f)
            lineTo(w * .06f, h * .19f)
            quadraticTo(w * .06f, h * .13f, w * .13f, h * .13f)
            lineTo(w * .35f, h * .13f)
            quadraticTo(w * .40f, h * .13f, w * .43f, h * .17f)
            lineTo(w * .48f, h * .23f)
            lineTo(w * .87f, h * .23f)
            quadraticTo(w * .94f, h * .23f, w * .94f, h * .30f)
            lineTo(w * .94f, h * .34f)
            close()
        }
        onDrawBehind {
            drawPath(tab, Color(0xFF74C4FA), alpha = opacity)
            drawRoundRect(FinderFolderSky, Offset(w * .06f, h * .26f),
                Size(w * .88f, h * .61f), CornerRadius(w * .10f), alpha = opacity)
            drawLine(Color.White, Offset(w * .12f, h * .275f), Offset(w * .88f, h * .275f),
                strokeWidth = (h * .03f).coerceAtLeast(1f), alpha = .45f * opacity)
        }
    })
}

@Composable
internal fun IconBadge(icon: ImageVector) {
    Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(21.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun EmptyStateCard(
    icon: ImageVector,
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    action: String? = null,
    onAction: () -> Unit = {},
) {
    Surface(
        modifier.fillMaxWidth(),
        shape = PanelShape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = PanelBorder(),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            IconBadge(icon)
            Spacer(Modifier.height(2.dp))
            Text(
                title,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
            )
            Text(
                message,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                color = IosSecondary,
                textAlign = TextAlign.Center,
            )
            if (action != null) {
                Button(
                    onClick = onAction,
                    shape = ButtonShape,
                    modifier = Modifier.padding(top = 4.dp).heightIn(min = 42.dp),
                ) { Text(action) }
            }
        }
    }
}

@Composable
internal fun ActionCard(
    icon: ImageVector,
    title: String,
    detail: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = PanelShape,
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = PanelBorder(),
    ) {
        ActionRowContent(icon, title, detail, enabled)
    }
}

@Composable
internal fun ActionRowContent(
    icon: ImageVector,
    title: String,
    detail: String,
    enabled: Boolean = true,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 46.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        IconBadge(icon)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Normal,
                ),
                color = if (enabled) MaterialTheme.colorScheme.onSurface else IosSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (detail.isNotBlank()) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                    color = IosSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Icon(
            Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
internal fun GroupedPanel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = PanelShape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = PanelBorder(),
    ) {
        Column(Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
internal fun GroupedActionRow(
    icon: ImageVector,
    title: String,
    detail: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    Box(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick)) {
        ActionRowContent(icon, title, detail, enabled)
    }
}

@Composable
internal fun MediaStatus(status: String, modifier: Modifier = Modifier, iconOnly: Boolean = false, onPhoto: Boolean = false) {
    val icon = when (status) {
        "SYNCED" -> Icons.Outlined.CloudDone
        "FAILED", "PRIMARY_MISSING", "UNCONFIRMED" -> Icons.Outlined.Info
        "UPLOADING" -> Icons.Outlined.CloudUpload
        else -> Icons.Outlined.Schedule
    }
    val tint = when (status) {
        "SYNCED" -> if (onPhoto || LocalIsDarkTheme.current) IosGreen else Color(0xFF16733A)
        "UPLOADING" -> if (onPhoto) Color(0xFF69BBFF) else IosBlue
        "FAILED", "PRIMARY_MISSING", "UNCONFIRMED" -> if (onPhoto) Color(0xFFFF918C) else IosRed
        else -> if (onPhoto) Color(0xFFFFD66B) else IosSecondary
    }
    Row(
        modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(icon, if (iconOnly) statusLabel(status) else null, Modifier.size(14.dp), tint = tint)
        if (!iconOnly) Text(statusLabel(status), style = MaterialTheme.typography.labelMedium, color = IosSecondary)
    }
}

@Composable
internal fun StillRoomSnackbarHost(hostState: SnackbarHostState, modifier: Modifier = Modifier) {
    val dark = LocalIsDarkTheme.current
    SnackbarHost(hostState = hostState, modifier = modifier) { data ->
        Snackbar(
            snackbarData = data,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            shape = PanelShape,
            containerColor = if (dark) MaterialTheme.colorScheme.surfaceContainerHigh else Color.White,
            contentColor = MaterialTheme.colorScheme.onSurface,
            actionColor = MaterialTheme.colorScheme.primary,
        )
    }
}
