package com.pocketalbums.backup

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog

internal enum class Appearance(val label: String) {
    DARK("Dark"), LIGHT("Light"), SYSTEM("Match phone"),
}

internal val LocalOpenNavigation = compositionLocalOf<(() -> Unit)?> { null }

@Composable
internal fun DirectoryLoading(title: String?, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        if (title != null) ScreenBar(title, onBack)
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        }
    }
}

@Composable
internal fun NavigationMenuButton() {
    val open = LocalOpenNavigation.current ?: return
    IconButton(onClick = open) {
        Icon(Icons.Outlined.Menu, "Open navigation menu", tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun FormField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String,
    placeholder: @Composable (() -> Unit)? = null,
    leadingIcon: @Composable (() -> Unit)? = null,
    singleLine: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    visualTransformation: VisualTransformation = VisualTransformation.None,
) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(
            value, onValueChange, Modifier.fillMaxWidth().semantics { contentDescription = label },
            placeholder = placeholder, leadingIcon = leadingIcon, singleLine = singleLine,
            shape = RoundedCornerShape(8.dp), keyboardOptions = keyboardOptions,
            visualTransformation = visualTransformation,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = scheme.surfaceContainer,
                unfocusedContainerColor = scheme.surfaceContainer,
                unfocusedBorderColor = scheme.outlineVariant,
            ),
        )
    }
}

@Composable
internal fun StillRoomDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: (@Composable () -> Unit)? = null,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
) {
    val dark = LocalIsDarkTheme.current
    Dialog(onDismissRequest = onDismissRequest) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = if (dark) MaterialTheme.colorScheme.surfaceContainerHigh else Color.White,
            modifier = Modifier.widthIn(max = 352.dp).fillMaxWidth(),
        ) {
            Column {
                Column(
                    Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())
                        .padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    icon?.invoke()
                    ProvideTextStyle(MaterialTheme.typography.titleLarge.copy(textAlign = TextAlign.Center), title)
                    if (text != null) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium.copy(textAlign = TextAlign.Center), text)
                    }
                }
                HairlineDivider()
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    if (dismissButton != null) {
                        Box(Modifier.weight(1f).heightIn(min = 52.dp), contentAlignment = Alignment.Center) { dismissButton() }
                        VerticalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)
                    }
                    Box(Modifier.weight(1f).heightIn(min = 52.dp), contentAlignment = Alignment.Center) { confirmButton() }
                }
            }
        }
    }
}

@Composable
internal fun AppearanceScreen(appearance: Appearance, onChange: (Appearance) -> Unit, onBack: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    var suppressMenu by remember { mutableStateOf(false) }
    val darkSurface = LocalIsDarkTheme.current
    Column(Modifier.fillMaxSize()) {
        ScreenBar("Appearance", onBack)
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionLabel("Display")
            Box(Modifier.fillMaxWidth()) {
                Surface(
                    shape = PanelShape,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = PanelBorder(),
                    modifier = Modifier.fillMaxWidth().clickable(role = Role.Button) {
                        suppressMenu = false
                        expanded = true
                    },
                ) {
                    Row(
                        Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Color theme", Modifier.weight(1f))
                        Text(appearance.label, color = MaterialTheme.colorScheme.primary)
                        Icon(Icons.Outlined.KeyboardArrowDown, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Box(Modifier.align(Alignment.BottomEnd)) {
                    if (!suppressMenu) {
                        DropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false },
                            offset = DpOffset(0.dp, 6.dp),
                            shape = RoundedCornerShape(14.dp),
                            containerColor = if (darkSurface) Color(0xFF252528) else Color.White,
                            tonalElevation = 0.dp,
                            shadowElevation = 8.dp,
                            border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
                            modifier = Modifier.width(232.dp),
                        ) {
                            Appearance.entries.forEachIndexed { index, option ->
                                if (index > 0) HairlineDivider()
                                val icon = when (option) {
                                    Appearance.DARK -> Icons.Outlined.DarkMode
                                    Appearance.LIGHT -> Icons.Outlined.LightMode
                                    Appearance.SYSTEM -> Icons.Outlined.Smartphone
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 44.dp)
                                        .clickable {
                                            suppressMenu = true
                                            expanded = false
                                            onChange(option)
                                        }
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    if (option == appearance) {
                                        Icon(
                                            Icons.Outlined.Check,
                                            contentDescription = "Selected",
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.onSurface,
                                        )
                                    } else {
                                        Spacer(Modifier.size(16.dp))
                                    }
                                    Text(
                                        text = option.label,
                                        style = MaterialTheme.typography.bodyLarge.copy(
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Normal,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Icon(
                                        imageVector = icon,
                                        contentDescription = null,
                                        modifier = Modifier.size(19.dp),
                                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
