package com.pocketalbums.backup

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun BulkSelectionActions(selected: Int, enabled: Boolean, onSelectAll: () -> Unit, onClear: () -> Unit) {
    Column {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onSelectAll, enabled = enabled) { Text("Select all") }
            TextButton(onClick = onClear, enabled = enabled && selected > 0) { Text("Clear selection") }
        }
        Text("Touch and hold an item, then drag to select as you scroll.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun rememberSelected(isSelected: () -> Boolean): Boolean {
    val current by rememberUpdatedState(isSelected)
    val selected by remember { derivedStateOf(structuralEqualityPolicy()) { current() } }
    return selected
}

@Composable
internal fun Modifier.dragSelection(
    enabled: Boolean,
    indexAt: (Offset) -> Int?,
    scrollBy: suspend (Float) -> Float,
    selectRange: (IntRange, Boolean) -> Unit,
): Modifier {
    if (!enabled) return this
    val hit by rememberUpdatedState(indexAt)
    val scroll by rememberUpdatedState(scrollBy)
    val select by rememberUpdatedState(selectRange)
    return pointerInput(Unit) {
        coroutineScope {
            var anchor: Int? = null
            var point = Offset.Zero
            var last: Int? = null
            var autoScroll: Job? = null
            val edge = 64.dp.toPx()
            val step = 22.dp.toPx()

            fun selectAt(point: Offset) {
                val start = anchor ?: return
                val end = hit(point) ?: return
                if (end == last) return
                last = end
                select(minOf(start, end)..maxOf(start, end), false)
            }

            fun finish() {
                autoScroll?.cancel()
                anchor = null
                last = null
            }

            detectDragGesturesAfterLongPress(
                onDragStart = { start ->
                    point = start
                    anchor = hit(start)
                    anchor?.let { index ->
                        last = index
                        select(index..index, true)
                        autoScroll = launch {
                            while (true) {
                                delay(16)
                                val zone = edge.coerceAtMost(size.height / 3f).coerceAtLeast(1f)
                                val speed = when {
                                    point.y < zone -> -((zone - point.y) / zone).coerceIn(0f, 1f) * step
                                    point.y > size.height - zone -> ((point.y - size.height + zone) / zone).coerceIn(0f, 1f) * step
                                    else -> 0f
                                }
                                if (speed != 0f && scroll(speed) != 0f) {
                                    selectAt(Offset(point.x, point.y.coerceIn(0f, (size.height - 1).coerceAtLeast(0).toFloat())))
                                }
                            }
                        }
                    }
                },
                onDrag = { change, _ ->
                    if (anchor != null) {
                        change.consume()
                        point = change.position
                        selectAt(point)
                    }
                },
                onDragEnd = ::finish,
                onDragCancel = ::finish,
            )
        }
    }
}
