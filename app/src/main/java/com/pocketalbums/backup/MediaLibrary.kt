package com.pocketalbums.backup

import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import androidx.room.withTransaction
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

internal data class SelectionResult(val queued: Int, val alreadyQueued: Int, val unavailable: Int)

internal data class FolderPreviewEntry(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val dateModified: Long?,
    val isVideo: Boolean,
)

class MediaLibrary(private val context: Context, private val database: BackupDatabase) {
    private val photoPrivacy = context.getSharedPreferences("photo-privacy", Context.MODE_PRIVATE)
    internal var usePhotoLocations: Boolean
        get() = photoPrivacy.getBoolean("locations", true) &&
            context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED
        set(value) { photoPrivacy.edit().putBoolean("locations", value).apply() }
    private val catalog get() = database.catalog()
    private val resolver = context.contentResolver
    private val scanLock = Mutex()
    private val thumbnailDir get() = File(context.noBackupFilesDir, "thumbnails").apply { mkdirs() }

    // The caller holds the transfer lock, which guards restore and upload staging.
    internal suspend fun cleanInterruptedFiles() = withContext(Dispatchers.IO) {
        scanLock.withLock {
            val staged = catalog.stagedItems().toSet()
            File(context.noBackupFilesDir, "staging").listFiles()?.forEach { directory ->
                if (isMediaId(directory.name) && directory.name !in staged) directory.deleteRecursively()
            }
            val thumbnails = catalog.referencedThumbnails().toSet()
            thumbnailDir.listFiles()?.forEach { file ->
                if (file.extension in setOf("webp", "tmp") && isMediaId(file.nameWithoutExtension) &&
                    file.path !in thumbnails) file.delete()
            }
        }
    }

    internal suspend fun cleanSkippedThumbnails() = withContext(Dispatchers.IO) {
        val directory = thumbnailDir.canonicalFile
        for (path in catalog.skippedThumbnails()) {
            database.withTransaction {
                val thumbnail = File(path).canonicalFile
                if (thumbnail.parentFile != directory || thumbnail.extension != "webp" ||
                    catalog.thumbnailInUse(path) || !thumbnail.exists() || thumbnail.delete()) {
                    catalog.clearSkippedThumbnail(path)
                }
            }
        }
    }

    suspend fun scan() = withContext(Dispatchers.IO) {
        scanLock.withLock {
            val enabled = catalog.enabledAlbums().toSet()
            val restoring = catalog.destination()?.restoreCursor != null
            if (!restoring) scanDocuments(enabled)
            val originals = usePhotoLocations
            val selection = "link3:$restoring:$originals:" + enabled.sorted().joinToString("\u001f")
            for (album in catalog.albums().first()) {
                if (!isGeneratedFolder(album.label)) continue
                val label = context.restoredFolderName(album.key, album.label)
                if (label != album.label) database.withTransaction {
                    catalog.relabelFolder(album.key, label)
                    catalog.relabelItems(album.key, label)
                }
            }
            var backedSizes: Set<Long>? = null
            val knownAlbums = mutableSetOf<String>()
            for (volume in MediaStore.getExternalVolumeNames(context)) {
                val version = MediaStore.getVersion(context, volume)
                val generation = MediaStore.getGeneration(context, volume)
                for ((collection, defaultMime) in listOf(
                    MediaStore.Images.Media.getContentUri(volume) to "image/*",
                    MediaStore.Video.Media.getContentUri(volume) to "video/*",
                )) {
                    val fields = arrayOf(
                        "_id", "_display_name", "mime_type", "_size", "date_modified",
                        "relative_path", "generation_modified",
                    )
                    val collectionKey = collection.toString()
                    val scope = catalog.checkpoint(collectionKey)
                    val permission = if (Build.VERSION.SDK_INT < 33) Manifest.permission.READ_EXTERNAL_STORAGE
                        else if (defaultMime.startsWith("image/")) Manifest.permission.READ_MEDIA_IMAGES
                        else Manifest.permission.READ_MEDIA_VIDEO
                    val fullAccess = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
                    val lower = scope?.takeIf {
                        fullAccess && it.version == version && it.selection == selection && it.generation <= generation
                    }?.generation ?: -1L
                    val where = "is_pending = 0 AND is_trashed = 0 AND generation_modified > ? AND generation_modified <= ?"
                    val args = arrayOf(lower.toString(), generation.toString())
                    val cursor = resolver.query(collection, fields, where, args, null) ?: continue
                    cursor.use { rows ->
                        if (!restoring && backedSizes == null && rows.count > 0) {
                            backedSizes = catalog.backedMediaSizes().toHashSet()
                        }
                        while (rows.moveToNext()) {
                            coroutineContext.ensureActive()
                            val relative = rows.getString(5).orEmpty().trimEnd('/')
                            val albumKey = "$volume:$relative"
                            val albumName = relative.substringAfterLast('/').ifBlank { "Device photos" }
                            if (knownAlbums.add(albumKey)) catalog.addAlbum(Album(albumKey, albumName))
                            // Discover folders now, but do not queue a partial library. Restore
                            // schedules a full scan once the last Telegram page is committed.
                            if (restoring) continue
                            val size = rows.getLong(3)
                            val filename = rows.getString(1) ?: "Original"
                            val possibleMatch = backedSizes?.contains(size) == true
                            if (albumKey !in enabled && !possibleMatch) continue
                            val uri = ContentUris.withAppendedId(collection, rows.getLong(0))
                            val modified = rows.getLong(4).takeIf { it > 0 }?.times(1_000)
                            val revision = "$version:${rows.getLong(6)}:${rows.getLong(3)}:${rows.getLong(4)}"
                            val source = catalog.source(uri.toString(), revision)
                            if (source != null && (!possibleMatch || source.status != "PENDING" ||
                                    source.manualBackup || source.attempts != 0)) continue
                            val mime = rows.getString(2) ?: defaultMime
                            if (possibleMatch && linkPhoneCopy(size, filename, uri, revision, albumKey, albumName, mime, originals, source)) continue
                            if (source != null || albumKey !in enabled) continue
                            val capture = capture(uri, mime, modified)
                            val id = UUID.randomUUID().toString()
                            val thumb = runCatching { thumbnail(id, resolver.loadThumbnail(uri, Size(256, 256), null)) }.getOrNull()
                            catalog.add(MediaItem(
                                id, albumKey, albumName, rows.getString(1) ?: "Original", mime,
                                rows.getLong(3), capture.first, capture.second,
                                sourceUri = uri.toString(), revision = revision, thumbnail = thumb,
                            ))
                        }
                    }
                    if (fullAccess) catalog.saveCheckpoint(ScanCheckpoint(collectionKey, version, generation, selection))
                    else catalog.saveCheckpoint(ScanCheckpoint(collectionKey, "", -1, ""))
                }
            }
        }
    }

    private suspend fun linkPhoneCopy(
        size: Long, filename: String, uri: Uri, revision: String, folder: String, label: String,
        mime: String, originals: Boolean, pending: MediaItem?,
    ): Boolean {
        // A restored document can have a sanitized name, a new MediaStore ID or a new timestamp.
        val target = if (originals && usePhotoLocations && mime.startsWith("image/")) MediaStore.setRequireOriginal(uri) else uri
        val hash = try {
            readHash(target)
        } catch (_: IOException) { null }
        catch (_: SecurityException) { null }
        catch (_: UnsupportedOperationException) { null }
        catch (_: IllegalArgumentException) { null } ?: return false
        val path = uri.toString()
        val item = catalog.confirmedMedia(hash, size, path, folder, filename) ?: return false
        if (currentRevision(item.copy(sourceUri = path)) != revision) return false
        val keepLink = hasOtherPhoneCopy(item, path)
        return database.withTransaction {
            // Recheck after reading the file. A channel change or another worker may have intervened.
            if (catalog.confirmedMedia(hash, size, path, folder, filename) != item) return@withTransaction false
            if (pending != null && catalog.removeUnsentDuplicate(pending.id, path, revision) != 1) {
                return@withTransaction false
            }
            if (keepLink) return@withTransaction true
            val changed = catalog.linkRestored(item.id, item.sourceUri, item.revision, hash, folder, label, path, revision)
            check(pending == null || changed == 1)
            if (changed == 1 && item.albumKey != folder) catalog.pruneUnusedAlbum(item.albumKey)
            changed == 1
        }
    }

    // An identical file in a second folder must not steal the viewer/trash link from a live original.
    internal fun hasOtherPhoneCopy(saved: MediaItem, uri: String?): Boolean =
        saved.sourceUri != null && saved.sourceUri != uri && saved.revision != null &&
            currentRevision(saved) == saved.revision

    internal suspend fun photoFolderCounts(albumKeys: List<String>, access: MediaAccess): Map<String, Int> =
        withContext(Dispatchers.IO) {
            if (access == MediaAccess.NONE || albumKeys.isEmpty()) return@withContext emptyMap()
            val volumes = MediaStore.getExternalVolumeNames(context)
            val counts = mutableMapOf<String, Int>()
            for ((volume, keys) in albumKeys.groupBy { it.substringBefore(':') }) {
                val volumeCounts = keys.associateTo(mutableMapOf()) { it.substringAfter(':', "") to 0 }
                try {
                    if (volume in volumes) {
                        val collections = listOf(MediaStore.Images.Media.getContentUri(volume), MediaStore.Video.Media.getContentUri(volume))
                        for (collection in collections) {
                            try {
                                resolver.query(collection, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH),
                                    "is_pending = 0 AND is_trashed = 0", null, null)?.use { rows ->
                                    while (rows.moveToNext()) {
                                        ensureActive()
                                        val path = rows.getString(0).orEmpty().trimEnd('/')
                                        volumeCounts.computeIfPresent(path) { _, count -> count + 1 }
                                    }
                                }
                            } catch (error: SecurityException) {
                                if (access != MediaAccess.PARTIAL) throw error
                            }
                        }
                    }
                    for (key in keys) counts[key] = volumeCounts.getValue(key.substringAfter(':', ""))
                } catch (_: SecurityException) {
                    // Leave this volume's counts hidden if Android revoked access.
                } catch (_: IOException) {
                    // Keep counts from other volumes when a provider is unavailable.
                } catch (_: IllegalArgumentException) {
                    // A removable volume can disappear during the query.
                }
            }
            counts
        }

    internal suspend fun pruneEmptyAlbums(counts: Map<String, Int>, access: MediaAccess) =
        withContext(Dispatchers.IO) {
            if (access != MediaAccess.FULL) return@withContext
            for ((key, count) in counts) {
                if (count == 0) catalog.pruneUnusedAlbum(key)
            }
        }

    internal suspend fun previewFolder(albumKey: String, access: MediaAccess): List<FolderPreviewEntry> =
        withContext(Dispatchers.IO) {
            if (albumKey.startsWith("saf:")) return@withContext previewDocuments(albumKey)
            if (access == MediaAccess.NONE || ':' !in albumKey) return@withContext emptyList()
            val volume = albumKey.substringBefore(':')
            if (volume !in MediaStore.getExternalVolumeNames(context)) return@withContext emptyList()
            val path = albumKey.substringAfter(':', "").trimEnd('/')
            val pathFilter = if (path.isEmpty()) "(relative_path IS NULL OR relative_path IN ('', '/'))"
                else "relative_path IN (?, ?)"
            val arguments = if (path.isEmpty()) null else arrayOf(path, "$path/")
            val where = "is_pending = 0 AND is_trashed = 0 AND $pathFilter"
            val projection = arrayOf("_id", "_display_name", "mime_type", "date_modified")
            val entries = mutableListOf<FolderPreviewEntry>()
            for (isVideo in listOf(false, true)) {
                val collection = if (isVideo) MediaStore.Video.Media.getContentUri(volume)
                    else MediaStore.Images.Media.getContentUri(volume)
                try {
                    // MediaStore itself filters rows to the photos and videos the user allowed.
                    resolver.query(collection, projection, where, arguments, null)?.use { rows ->
                        while (rows.moveToNext()) {
                            coroutineContext.ensureActive()
                            entries.add(FolderPreviewEntry(
                                uri = ContentUris.withAppendedId(collection, rows.getLong(0)),
                                displayName = rows.getString(1) ?: if (isVideo) "Video" else "Photo",
                                mimeType = rows.getString(2) ?: if (isVideo) "video/*" else "image/*",
                                dateModified = rows.getLong(3).takeIf { it > 0 }?.times(1_000),
                                isVideo = isVideo,
                            ))
                        }
                    }
                } catch (error: SecurityException) {
                    if (access != MediaAccess.PARTIAL) throw error
                }
            }
            entries.sortedWith(compareByDescending<FolderPreviewEntry> { it.dateModified }.thenBy { it.uri.toString() })
        }

    suspend fun grantDocuments(uri: Uri) = withContext(Dispatchers.IO) {
        val tree = DocumentsContract.isTreeUri(uri)
        val document = if (tree) DocumentsContract.buildDocumentUriUsingTree(
            uri, DocumentsContract.getTreeDocumentId(uri),
        ) else uri
        val details = documentDetails(document) ?: throw ItemProblem("Android could not read the selection.")
        val key = documentAlbum(uri)
        catalog.addAlbum(Album(key, if (tree) details.name else "Selected files", enabled = !tree))
        if (!tree) catalog.enableAlbum(key, true)
        key
    }

    private suspend fun scanDocuments(enabled: Set<String>) {
        for (grant in resolver.persistedUriPermissions) {
            val uri = grant.uri
            val key = documentAlbum(uri)
            if (!grant.isReadPermission || key !in enabled) continue
            try {
                val label = if (DocumentsContract.isTreeUri(uri)) {
                    documentDetails(DocumentsContract.buildDocumentUriUsingTree(uri,
                        DocumentsContract.getTreeDocumentId(uri)))?.name ?: continue
                } else "Selected files"
                visitDocuments(uri) { document -> indexDocument(document, key, label) }
            } catch (_: SecurityException) {
                // Access was revoked. Keep scanning the remaining sources.
            } catch (_: IOException) {
                // Retry the provider on the next scan.
            }
        }
    }

    private suspend fun visitDocuments(uri: Uri, visit: suspend (Uri) -> Unit) {
        if (!DocumentsContract.isTreeUri(uri)) {
            visit(uri)
            return
        }
        val folders = ArrayDeque<String>().apply { add(DocumentsContract.getTreeDocumentId(uri)) }
        val visited = mutableSetOf<String>()
        while (folders.isNotEmpty()) {
            coroutineContext.ensureActive()
            val folder = folders.removeFirst()
            if (!visited.add(folder)) continue
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, folder)
            resolver.query(children, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE),
                null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    coroutineContext.ensureActive()
                    val id = cursor.getString(0)
                    if (cursor.getString(1) == Document.MIME_TYPE_DIR) folders.add(id)
                    else visit(DocumentsContract.buildDocumentUriUsingTree(uri, id))
                }
            }
        }
    }

    private suspend fun previewDocuments(albumKey: String): List<FolderPreviewEntry> {
        val source = resolver.persistedUriPermissions.firstOrNull {
            it.isReadPermission && documentAlbum(it.uri) == albumKey
        }?.uri ?: throw SecurityException("Folder access has expired")
        val entries = mutableListOf<FolderPreviewEntry>()
        visitDocuments(source) { uri ->
            val file = documentDetails(uri)
            if (file != null && file.mime != Document.MIME_TYPE_DIR) {
                entries += FolderPreviewEntry(uri, file.name, file.mime, file.modified, file.mime.startsWith("video/"))
            }
        }
        return entries.sortedWith(compareByDescending<FolderPreviewEntry> { it.dateModified }.thenBy { it.uri.toString() })
    }

    internal suspend fun queueSelected(album: Album, selected: Set<Uri>, access: MediaAccess,
        tripId: String? = null): SelectionResult =
        withContext(Dispatchers.IO) {
            val permitted = previewFolder(album.key, access).filter {
                it.uri in selected && (tripId == null || it.mimeType.startsWith("image/") || it.isVideo)
            }
            scanLock.withLock {
                val originals = permitted.mapNotNull { entry ->
                    ensureActive()
                    try {
                        if (album.key.startsWith("saf:")) documentItem(entry.uri, album.key, album.label, manual = true)
                        else selectedMediaItem(album, entry)
                    } catch (_: SecurityException) {
                        null
                    } catch (_: IOException) {
                        null
                    }
                }
                database.withTransaction {
                    var queued = 0
                    val indexed = mutableListOf<String>()
                    for (item in originals) {
                        val existing = catalog.source(checkNotNull(item.sourceUri), checkNotNull(item.revision))
                        if (existing != null) {
                            queued += catalog.queueManual(existing.id)
                            indexed += existing.id
                        } else {
                            val thumb = if (!album.key.startsWith("saf:")) runCatching {
                                thumbnail(item.id, resolver.loadThumbnail(Uri.parse(item.sourceUri), Size(256, 256), null))
                            }.getOrNull() else null
                            if (catalog.add(item.copy(thumbnail = thumb)) != -1L) {
                                queued++
                                indexed += item.id
                            }
                        }
                    }
                    if (tripId != null) database.trips().addSelection(tripId, indexed)
                    SelectionResult(queued, indexed.size - queued, selected.size - indexed.size)
                }
            }
        }

    internal suspend fun queueGroupDocuments(groupId: String, uris: List<Uri>): Int = withContext(Dispatchers.IO) {
        val items = uris.distinct().mapNotNull { uri ->
            try {
                documentItem(uri, documentAlbum(uri), "Selected files", manual = true)
            } catch (_: SecurityException) {
                null
            } catch (_: IOException) {
                null
            }
        }
        scanLock.withLock {
            database.withTransaction {
                val ids = items.map { item ->
                    val source = checkNotNull(item.sourceUri)
                    val revision = checkNotNull(item.revision)
                    val existing = catalog.source(source, revision)
                    if (existing != null) {
                        catalog.queueManual(existing.id)
                        existing.id
                    } else {
                        catalog.addAlbum(Album(item.albumKey, item.albumLabel))
                        catalog.add(item)
                        checkNotNull(catalog.source(source, revision)).id
                    }
                }
                database.trips().addFilesToQueue(groupId, ids)
                ids.size
            }
        }
    }

    private fun selectedMediaItem(album: Album, entry: FolderPreviewEntry): MediaItem? {
        val volume = album.key.substringBefore(':')
        val fields = arrayOf("_display_name", "mime_type", "_size", "date_modified", "generation_modified",
            "relative_path", "is_pending", "is_trashed")
        return resolver.query(entry.uri, fields, null, null, null)?.use { row ->
            if (!row.moveToFirst() || row.getString(5).orEmpty().trimEnd('/') != album.key.substringAfter(':') ||
                row.getInt(6) != 0 || row.getInt(7) != 0) return@use null
            val size = row.getLong(2)
            val modified = row.getLong(3)
            val revision = "${MediaStore.getVersion(context, volume)}:${row.getLong(4)}:$size:$modified"
            val mime = row.getString(1) ?: entry.mimeType
            val capture = capture(entry.uri, mime, modified.takeIf { it > 0 }?.times(1_000))
            val id = UUID.randomUUID().toString()
            MediaItem(id, album.key, album.label, row.getString(0) ?: entry.displayName, mime, size,
                capture.first, capture.second, sourceUri = entry.uri.toString(), revision = revision,
                manualBackup = true)
        }
    }

    private suspend fun indexDocument(uri: Uri, key: String, label: String) {
        val item = documentItem(uri, key, label, manual = false) ?: return
        if (catalog.source(uri.toString(), checkNotNull(item.revision)) == null) catalog.add(item)
    }

    private fun documentItem(uri: Uri, key: String, label: String, manual: Boolean): MediaItem? {
        val doc = documentDetails(uri) ?: return null
        if (doc.mime == Document.MIME_TYPE_DIR) return null
        return MediaItem(
            UUID.randomUUID().toString(), key, label, doc.name, doc.mime, doc.size,
            doc.modified, if (doc.modified == null) "UNKNOWN" else "FILE_MODIFIED",
            sourceUri = uri.toString(), revision = doc.revision, manualBackup = manual,
        )
    }

    private data class DocumentDetails(val name: String, val mime: String, val size: Long, val modified: Long?) {
        val revision get() = "saf:$size:$modified:$name"
    }

    private fun documentDetails(uri: Uri): DocumentDetails? {
        val fields = arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)
        return resolver.query(uri, fields, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst() || cursor.getInt(4) and Document.FLAG_VIRTUAL_DOCUMENT != 0) return@use null
            DocumentDetails(cursor.getString(0) ?: "Original", cursor.getString(1) ?: "application/octet-stream",
                cursor.getLong(2), cursor.getLong(3).takeIf { it > 0 })
        }
    }

    private fun capture(uri: Uri, mime: String, modified: Long?): Pair<Long?, String> {
        if (mime.startsWith("image/")) {
            val exif = runCatching {
                resolver.openInputStream(uri)?.use {
                    val data = ExifInterface(it)
                    capturePhoto(data.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
                        data.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL),
                        data.getAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL))
                }
            }.getOrNull()
            if (exif != null) return exif
        } else if (mime.startsWith("video/")) {
            val video = runCatching {
                MediaMetadataRetriever().use { reader ->
                    reader.setDataSource(context, uri)
                    reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)?.let(::captureVideo)
                }
            }.getOrNull()
            if (video != null) return video to "VIDEO_METADATA"
        }
        return modified to if (modified == null) "UNKNOWN" else "FILE_MODIFIED"
    }

    private fun original(item: MediaItem): Uri {
        val uri = Uri.parse(item.sourceUri ?: throw ItemProblem("The source file is missing"))
        return if (item.mime.startsWith("image/") && uri.authority == MediaStore.AUTHORITY) {
            if (!photoPrivacy.getBoolean("locations", true) &&
                context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                throw ItemProblem("Photo locations are off. Finish turning off access in Android or allow original photos in Folders.")
            }
            MediaStore.setRequireOriginal(uri)
        } else {
            uri
        }
    }

    fun currentRevision(item: MediaItem): String? {
        val uri = Uri.parse(item.sourceUri ?: return null)
        if (item.albumKey.startsWith("saf:")) return runCatching { documentDetails(uri)?.revision }.getOrNull()
        val volume = uri.pathSegments.firstOrNull() ?: return null
        return runCatching {
            resolver.query(uri, arrayOf("generation_modified", "_size", "date_modified", "is_trashed", "is_pending"), null, null, null)
                ?.use { rows ->
                    if (!rows.moveToFirst() || rows.getInt(3) != 0 || rows.getInt(4) != 0) return@use null
                    "${MediaStore.getVersion(context, volume)}:${rows.getLong(0)}:${rows.getLong(1)}:${rows.getLong(2)}"
                }
        }.getOrNull()
    }

    suspend fun stage(item: MediaItem, maxBytes: Long): Pair<File, String> = withContext(Dispatchers.IO) {
        val revision = currentRevision(item) ?: throw ItemProblem("Original unavailable on this phone. It may have been deleted or access may have changed.")
        if (revision != item.revision) throw ItemProblem("This file changed. Select it again to back up the current version.")
        if (item.size > maxBytes) throw ItemProblem("This file is too big for your Telegram account.")
        val dir = File(context.noBackupFilesDir, "staging/${item.id}").apply { mkdirs() }
        if (item.size > 0 && dir.usableSpace < item.size + 32L * 1024 * 1024) {
            throw ItemProblem("Free up device space to prepare this original")
        }
        val name = item.filename.map { if (it in "/\\:*?\"<>|" || it.isISOControl()) '_' else it }
            .joinToString("").trim().take(140).takeUnless { it.isBlank() || it == "." || it == ".." } ?: "Original"
        val output = File(dir, name)
        val temporary = File(dir, ".partial-${UUID.randomUUID()}")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            var size = 0L
            val stream = resolver.openInputStream(original(item)) ?: throw ItemProblem("Android could not open the original")
            stream.use { source ->
                temporary.outputStream().use { target ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = source.read(buffer)
                        if (read < 0) break
                        size += read
                        if (size > maxBytes) throw ItemProblem("This file is too big for your Telegram account.")
                        digest.update(buffer, 0, read)
                        target.write(buffer, 0, read)
                    }
                }
            }
            if (currentRevision(item) != item.revision || (item.size > 0 && size != item.size)) {
                throw ItemProblem("The source changed while preparing the upload")
            }
            if (!temporary.renameTo(output)) throw IOException("Could not stage the original")
            output to digest.digest().hex()
        } catch (_: SecurityException) {
            throw ItemProblem("Allow photo location access to save the full photo, including where it was taken.")
        } catch (_: UnsupportedOperationException) {
            throw ItemProblem("Allow photo location access, then try saving the full photo again.")
        } finally {
            temporary.delete()
        }
    }

    suspend fun matchesOriginal(item: MediaItem): Boolean = withContext(Dispatchers.IO) {
        val expected = item.sha256 ?: return@withContext false
        val before = currentRevision(item) ?: return@withContext false
        val hash = readHash(original(item))
        hash == expected && currentRevision(item) == before
    }

    private suspend fun readHash(uri: Uri): String? =
        resolver.openInputStream(uri)?.use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(128 * 1024)
            while (true) {
                coroutineContext.ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
            digest.digest().hex()
        }

    @Synchronized
    fun thumbnail(id: String, bitmap: Bitmap): String {
        val file = File(thumbnailDir, "$id.webp")
        val temporary = File(thumbnailDir, "$id.tmp")
        temporary.outputStream().use {
            val compact = context.getSharedPreferences("previews", Context.MODE_PRIVATE).getBoolean("compact", false)
            val preview = if (compact) compactPreview(bitmap) else bitmap
            check(preview.compress(Bitmap.CompressFormat.WEBP_LOSSY, if (compact) 62 else 78, it))
        }
        check(temporary.renameTo(file))
        return file.path
    }

    fun telegramPreview(path: String?, destination: File): Preview? {
        val bitmap = path?.let(BitmapFactory::decodeFile) ?: return null
        val edge = maxOf(bitmap.width, bitmap.height)
        val scale = (240f / edge).coerceAtMost(1f)
        val preview = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1), true)
        destination.outputStream().use { check(preview.compress(Bitmap.CompressFormat.JPEG, 75, it)) }
        return Preview(destination, preview.width, preview.height)
    }
}

data class Preview(val file: File, val width: Int, val height: Int)

class ItemProblem(message: String) : Exception(message)

private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 0xff) }

internal fun documentAlbum(uri: Uri): String =
    "saf:" + MessageDigest.getInstance("SHA-256").digest(uri.toString().encodeToByteArray()).hex()

private fun isMediaId(value: String): Boolean =
    runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

internal fun capturePhoto(raw: String?, offset: String?, fraction: String? = null): Pair<Long, String>? = runCatching {
    val nanos = fraction?.trim()?.take(9)?.padEnd(9, '0')?.toIntOrNull()?.takeIf { it >= 0 } ?: 0
    val local = LocalDateTime.parse(raw ?: return null, DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss")
        .withResolverStyle(java.time.format.ResolverStyle.STRICT)).withNano(nanos)
    if (local.year !in 1800..2200) return null
    val zone = offset?.let { runCatching { ZoneOffset.of(it) }.getOrNull() }
    if (zone != null) local.toInstant(zone).toEpochMilli() to "EXIF"
    else local.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() to "EXIF_LOCAL_ZONE"
}.getOrNull()

internal fun captureVideo(raw: String): Long? {
    val parsed = runCatching { Instant.parse(raw) }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(raw, DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss[.SSS]X")).toInstant() }.getOrNull()
    return parsed?.takeIf { it.atOffset(ZoneOffset.UTC).year in 1800..2200 }?.toEpochMilli()
}
