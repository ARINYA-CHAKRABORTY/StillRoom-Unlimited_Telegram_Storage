package com.pocketalbums.backup

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Size
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.*
import java.io.File
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhotoShareButton(item: MediaItem, original: Uri?) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var preparing by remember { mutableStateOf(false) }
    fun share(small: Boolean) {
        if (preparing) return
        preparing = true
        scope.launch {
            // Use the existing preview cleanup policy. The receiving app may read after we close.
            val dir = File(context.cacheDir, "document-previews/${UUID.randomUUID()}")
            var sent = false
            try {
                val send = withContext(Dispatchers.IO) {
                    preparePhoto(context, dir, item, original, small)
                }
                context.startActivity(Intent.createChooser(send, "Share photo"))
                sent = true
                open = false
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                Toast.makeText(context, if (small) "Preview unavailable. Try the original."
                    else "Couldn’t share the original. Check your free space and try again.", Toast.LENGTH_LONG).show()
            } finally {
                if (!sent) withContext(NonCancellable + Dispatchers.IO) { dir.deleteRecursively() }
                preparing = false
            }
        }
    }
    IconButton(onClick = { open = true }) {
        Icon(Icons.Outlined.Share, "Share photo", Modifier.size(22.dp), tint = IosBlue)
    }
    if (open) ModalBottomSheet(onDismissRequest = { if (!preparing) open = false }) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Share photo", style = MaterialTheme.typography.titleLarge)
            Text("The preview is a small JPEG. The original may include where the photo was taken.",
                style = MaterialTheme.typography.bodyMedium)
            OutlinedButton({ share(true) }, Modifier.fillMaxWidth(),
                enabled = !preparing && (item.thumbnail != null || original != null)) { Text("Small preview") }
            Button({ share(false) }, Modifier.fillMaxWidth(), enabled = !preparing && original != null) {
                Text(if (original == null) "Original not ready" else "Original quality")
            }
            if (preparing) LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}

private suspend fun preparePhoto(context: Context, dir: File, item: MediaItem, source: Uri?, small: Boolean): Intent {
    check(dir.mkdirs())
    val resolver = context.contentResolver
    val mime = if (small) "image/jpeg" else item.mime
    val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
        ?: item.filename.substringAfterLast('.', "").takeIf { it.matches(Regex("[a-zA-Z0-9]{1,10}")) }
        ?: "img"
    val file = File(dir, "Photo.$ext")
    file.outputStream().use { out ->
        if (small) {
            val bitmap = item.thumbnail?.let { BitmapFactory.decodeFile(it) }
                ?: resolver.loadThumbnail(requireNotNull(source), Size(256, 256), null)
            try { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)) }
            finally { bitmap.recycle() }
        } else {
            requireNotNull(resolver.openInputStream(requireNotNull(source))).use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                }
            }
        }
    }
    check(file.length() > 0)
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.previews", file)
    return Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri("Photo", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
