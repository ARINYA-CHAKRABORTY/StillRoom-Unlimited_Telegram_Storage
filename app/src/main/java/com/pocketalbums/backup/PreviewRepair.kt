package com.pocketalbums.backup

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Size
import androidx.work.*
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*

internal fun compactPreview(image: Bitmap): Bitmap {
    val edge = maxOf(image.width, image.height)
    if (edge <= 160) return image
    return Bitmap.createScaledBitmap(image, maxOf(1, image.width * 160 / edge),
        maxOf(1, image.height * 160 / edge), true)
}

internal fun backupBadge(status: String, primary: Boolean?) = when {
    status != "SYNCED" -> status
    primary == null -> "RECONCILING"
    primary -> "SYNCED"
    else -> "PRIMARY_MISSING"
}

internal fun exportBytes(total: Long, remaining: Long, largest: Long, local: Boolean): Long {
    require(minOf(total, remaining, largest) >= 0)
    // Staging plus one temporary TDLib file, or the final ZIP while staging still exists.
    return maxOf(remaining + largest, remaining + if (local) total + total / 50 else 0L) + 64L * 1024 * 1024
}

internal fun checkExportSpace(app: BackupApplication, target: Uri, sizes: List<Long>, missing: List<Long>) {
    val local = target.authority == "com.android.providers.downloads.documents" ||
        (target.authority == "com.android.externalstorage.documents" &&
            target.lastPathSegment.orEmpty().startsWith("primary:"))
    val needed = exportBytes(sizes.sum(), missing.sum(), missing.maxOrNull() ?: 0L, local)
    if (app.noBackupFilesDir.usableSpace < needed) {
        val amount = android.text.format.Formatter.formatFileSize(app, needed)
        throw ItemProblem("This export needs about $amount free on your phone. Free space or export a smaller folder.")
    }
}

class PreviewRepair(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        private const val NAME = "repair-offline-previews"
        fun schedule(app: BackupApplication, wifi: Boolean, force: Boolean = false) {
            val prefs = app.getSharedPreferences("previews", Context.MODE_PRIVATE)
            if (force) prefs.edit().remove("checked").remove("cursor").apply()
            if (System.currentTimeMillis() - prefs.getLong("checked", 0) in 0L until TimeUnit.HOURS.toMillis(12)) return
            val work = OneTimeWorkRequestBuilder<PreviewRepair>()
                .setConstraints(Constraints.Builder().setRequiresStorageNotLow(true)
                    .setRequiredNetworkType(if (wifi) NetworkType.UNMETERED else NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS).build()
            WorkManager.getInstance(app).enqueueUniqueWork(NAME,
                if (force) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, work)
        }
    }

    private val app = context.applicationContext as BackupApplication
    private val prefs = app.getSharedPreferences("previews", Context.MODE_PRIVATE)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val dest = app.catalog.destination() ?: return@withContext Result.success()
        if (dest.restoreCursor != null) return@withContext Result.success()
        if (dest.wifiOnly && app.getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered)
            return@withContext Result.retry()
        if (dest.nextSendAt > System.currentTimeMillis() || prefs.getLong("retry", 0) > System.currentTimeMillis())
            return@withContext Result.retry()
        val dir = File(app.noBackupFilesDir, "thumbnails")
        val compact = prefs.getBoolean("compact", false)
        var excess = if (compact) (dir.listFiles()?.sumOf { it.length() } ?: 0L) - 128L * 1024 * 1024 else 0L
        var cursor = prefs.getString("cursor", "").orEmpty()
        var ready = false
        val deadline = android.os.SystemClock.elapsedRealtime() + 120_000
        try {
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                val batch = app.catalog.previewBatch(cursor)
                if (batch.isEmpty()) {
                    prefs.edit().remove("cursor").putLong("checked", System.currentTimeMillis()).apply()
                    return@withContext Result.success()
                }
                for (item in batch) {
                    ensureActive()
                    if (android.os.SystemClock.elapsedRealtime() >= deadline) return@withContext Result.retry()
                    val file = File(dir, item.id + ".webp")
                    val size = file.length()
                    if (size > 0) {
                        if (item.thumbnail != file.path) app.catalog.setPreview(item.id, file.path)
                        if (excess > 0 && size > 4096) {
                            val image = BitmapFactory.decodeFile(file.path)
                            if (image != null && maxOf(image.width, image.height) > 160) {
                                app.mediaLibrary.thumbnail(item.id, image)
                                excess -= size - file.length()
                            }
                        }
                    } else {
                        val local = try {
                            item.sourceUri?.takeIf { item.revision != null && app.mediaLibrary.currentRevision(item) == item.revision }
                                ?.let { app.contentResolver.loadThumbnail(Uri.parse(it), Size(256, 256), null) }
                        } catch (_: IOException) { null } catch (_: SecurityException) { null }
                        catch (_: IllegalArgumentException) { null }
                        val bitmap = local ?: run {
                            if (!ready) {
                                if (!app.telegram.requireReady() || app.telegram.account().id != dest.accountId)
                                    return@withContext Result.retry()
                                ready = true
                            }
                            delay(450)
                            remotePreview(item)
                        }
                        if (bitmap != null) {
                            val path = app.mediaLibrary.thumbnail(item.id, bitmap)
                            app.catalog.setPreview(item.id, path)
                        }
                        prefs.edit().putString("cursor", item.id).apply()
                    }
                    cursor = item.id
                }
                prefs.edit().putString("cursor", cursor).apply()
            }
            Result.retry()
        } catch (error: TelegramError) {
            if (error.rateLimited) prefs.edit().putLong("retry", System.currentTimeMillis() + error.waitMillis).apply()
            Result.retry()
        } catch (_: TimeoutCancellationException) { Result.retry() }
        catch (error: CancellationException) { throw error }
        catch (_: IOException) { Result.retry() }
        catch (_: ItemProblem) { Result.retry() }
        catch (_: IllegalStateException) { Result.retry() }
    }

    private suspend fun remotePreview(item: MediaItem): Bitmap? {
        for (copy in app.database.protection().confirmed(item.id)) {
            val id = copy.messageId ?: continue
            try {
                val message = app.telegram.message(copy.chatId, id)
                val document = matchingDocument(item, message) ?: continue
                app.telegram.previewBitmap(document, 15_000)?.let { return it }
            } catch (e: TelegramError) {
                if (e.rateLimited || e.code !in listOf(400, 403, 404)) throw e
            } catch (_: IOException) { continue }
            catch (_: ItemProblem) { continue }
        }
        return null
    }
}
