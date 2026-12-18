package com.pocketalbums.backup

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun isPdfDocument(name: String, mime: String) = mime == "application/pdf" || name.endsWith(".pdf", ignoreCase = true)
internal fun isTextDocument(name: String, mime: String) = mime.startsWith("text/") ||
    mime in setOf("application/json", "application/xml") ||
    name.substringAfterLast('.', "").lowercase() in setOf("txt", "md", "csv", "json", "xml", "log", "yaml", "yml")
internal val GroupFile.isPdf get() = isPdfDocument(name, mime)
internal val GroupFile.isText get() = isTextDocument(name, mime)
internal val GroupFile.hasInlinePreview get() = isPhoto || isVideo || isPdf || isText

private data class PdfPage(val image: Bitmap, val count: Int)

@Composable
internal fun PdfPreview(file: Uri) {
    val resolver = LocalContext.current.contentResolver
    var page by remember(file) { mutableIntStateOf(0) }
    var failed by remember(file, page) { mutableStateOf(false) }
    val rendered by produceState<PdfPage?>(null, file, page) {
        value = null
        try {
            value = withContext(Dispatchers.IO) {
                val descriptor = resolver.openFileDescriptor(file, "r") ?: throw IOException("Cannot open PDF")
                val renderer = try {
                    PdfRenderer(descriptor)
                } catch (error: Exception) {
                    descriptor.close()
                    throw error
                }
                renderer.use {
                    it.openPage(page).use { original ->
                        val scale = minOf(1800f / original.width, 1800f / original.height)
                        val bitmap = Bitmap.createBitmap((original.width * scale).toInt().coerceAtLeast(1),
                            (original.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(android.graphics.Color.WHITE)
                        original.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        PdfPage(bitmap, it.pageCount)
                    }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            failed = true
        }
    }
    val frame = rendered
    when {
        failed -> Text("Can’t show this PDF. Try opening it in another app.", Modifier.padding(20.dp))
        frame == null -> CircularProgressIndicator()
        else -> Column(Modifier.fillMaxSize()) {
            var zoom by remember(file, page) { mutableFloatStateOf(1f) }
            var pan by remember(file, page) { mutableStateOf(Offset.Zero) }
            val transform = rememberTransformableState { scale, offset, _ ->
                zoom = (zoom * scale).coerceIn(1f, 4f)
                pan = if (zoom > 1f) pan + offset else Offset.Zero
            }
            Box(Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).clipToBounds(),
                contentAlignment = Alignment.Center) {
                Image(frame.image.asImageBitmap(), "Page ${page + 1}", contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().transformable(transform).graphicsLayer {
                        scaleX = zoom
                        scaleY = zoom
                        translationX = pan.x.coerceIn(-size.width * (zoom - 1) / 2, size.width * (zoom - 1) / 2)
                        translationY = pan.y.coerceIn(-size.height * (zoom - 1) / 2, size.height * (zoom - 1) / 2)
                    })
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { page-- }, enabled = page > 0) { Text("Previous") }
                Text("${page + 1} of ${frame.count}")
                TextButton(onClick = { page++ }, enabled = page + 1 < frame.count) { Text("Next") }
            }
        }
    }
}

private data class TextPage(val lines: List<String>, val truncated: Boolean)

@Composable
internal fun TextFilePreview(file: Uri) {
    val resolver = LocalContext.current.contentResolver
    var failed by remember(file) { mutableStateOf(false) }
    val preview by produceState<TextPage?>(null, file) {
        try {
            value = withContext(Dispatchers.IO) {
                val characters = CharArray(64 * 1024 + 1)
                val input = resolver.openInputStream(file) ?: throw IOException("Cannot open text document")
                val count = input.reader(Charsets.UTF_8).use { reader ->
                    var filled = 0
                    while (filled < characters.size) {
                        val read = reader.read(characters, filled, characters.size - filled)
                        if (read < 0) break
                        filled += read
                    }
                    filled
                }
                val content = String(characters, 0, minOf(count, characters.lastIndex))
                val lines = content.lineSequence().flatMap { if (it.isEmpty()) sequenceOf("") else it.chunked(320).asSequence() }.toList()
                TextPage(lines, count == characters.size)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            failed = true
        }
    }
    val document = preview
    when {
        failed -> Text("Can’t show this text file here.", Modifier.padding(20.dp))
        document == null -> CircularProgressIndicator()
        else -> SelectionContainer {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
                if (document.truncated) item { Text("Showing the first part of this file.", Modifier.padding(bottom = 12.dp)) }
                items(document.lines) { line -> Text(line.ifEmpty { " " }, style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }
}
