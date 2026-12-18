package com.pocketalbums.backup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.provider.MediaStore
import androidx.room.withTransaction
import androidx.work.*
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.TdApi

object BackupWork {
    private const val DRAIN = "backup-drain"
    private const val SCAN = "media-scan"
    private const val WATCH_MEDIA = "media-change-watch"

    fun isRunning(context: Context) = WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(DRAIN)
        .map { jobs -> jobs.any { it.state == WorkInfo.State.RUNNING } }

    fun install(context: Context) {
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "media-scan-periodic", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<ScanWorker>(15, TimeUnit.MINUTES).build(),
        )
        watchMedia(context, ExistingWorkPolicy.KEEP)
    }

    internal fun watchMedia(context: Context, policy: ExistingWorkPolicy): Operation {
        val changes = Constraints.Builder()
            .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
            .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
            .setTriggerContentUpdateDelay(5, TimeUnit.SECONDS)
            .setTriggerContentMaxDelay(30, TimeUnit.SECONDS)
            .build()
        return WorkManager.getInstance(context).enqueueUniqueWork(WATCH_MEDIA, policy,
            OneTimeWorkRequestBuilder<MediaChangeWorker>().setConstraints(changes).build())
    }

    fun scan(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            SCAN, ExistingWorkPolicy.APPEND_OR_REPLACE, OneTimeWorkRequestBuilder<ScanWorker>().build(),
        )
    }

    fun drain(context: Context, wifiOnly: Boolean, delayMillis: Long = 0, fromWake: Boolean = false) {
        val name = if (delayMillis > 0) "backup-wake" else DRAIN
        val work = if (delayMillis > 0) OneTimeWorkRequestBuilder<WakeWorker>()
            else OneTimeWorkRequestBuilder<BackupWorker>()
        val request = work
            .setConstraints(Constraints.Builder().setRequiredNetworkType(
                if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED,
            ).build())
            .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(name,
            when {
                delayMillis > 0 -> ExistingWorkPolicy.REPLACE
                fromWake -> ExistingWorkPolicy.APPEND_OR_REPLACE
                else -> ExistingWorkPolicy.KEEP
            }, request)
    }

    fun applyNetworkPolicy(context: Context) {
        val manager = WorkManager.getInstance(context)
        manager.cancelUniqueWork("repair-offline-previews")
        manager.cancelUniqueWork(DRAIN)
        manager.cancelUniqueWork("backup-wake")
        ReplicaWorker.cancelForNetworkChange(context)
        TripShareWorker.cancelForNetworkChange(context)
        scan(context)
    }
}

class MediaChangeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        BackupWork.watchMedia(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE).result.get()
        BackupWork.scan(applicationContext)
        Result.success()
    }
}

class ScanWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as BackupApplication
        return try {
            app.exports.recover()
            app.mediaLibrary.scan()
            app.scanIssue.value = null
            app.catalog.destination()?.let {
                BackupWork.drain(app, it.wifiOnly)
                PreviewRepair.schedule(app, it.wifiOnly)
                ReplicaWorker.schedule(app, it.wifiOnly)
                for (trip in app.database.trips().activeShares()) TripShareWorker.schedule(app, trip, it.wifiOnly)
            }
            Result.success()
        } catch (_: SecurityException) {
            app.scanIssue.value = "StillRoom couldn’t read some device files. Check its photo and file access in Folders."
            app.catalog.destination()?.let {
                BackupWork.drain(app, it.wifiOnly)
                ReplicaWorker.schedule(app, it.wifiOnly)
                for (trip in app.database.trips().activeShares()) TripShareWorker.schedule(app, trip, it.wifiOnly)
            }
            Result.success()
        } catch (_: IOException) {
            Result.retry()
        }
    }
}

class WakeWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as BackupApplication
        app.catalog.destination()?.let { BackupWork.drain(app, it.wifiOnly, fromWake = true) }
        return Result.success()
    }
}

class BackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app get() = applicationContext as BackupApplication
    private val catalog get() = app.catalog
    private val td get() = app.telegram
    private val library get() = app.mediaLibrary
    private val fileGroupsReady = linkedSetOf<String>()

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        app.transferLock.withLock {
            try {
                process()
            } catch (_: TimeoutCancellationException) {
                Result.retry()
            } catch (error: CancellationException) {
                throw error
            } catch (error: TelegramError) {
                val destination = catalog.destination() ?: return@withLock Result.success()
                if (error.rateLimited) {
                    catalog.pace(System.currentTimeMillis() + error.waitMillis)
                    BackupWork.drain(app, destination.wifiOnly, error.waitMillis)
                    Result.success()
                } else if (error.code == 401 || error.code == 403) {
                    catalog.connectionIssue("Telegram access changed. Check the backup channel and your account.")
                    Result.failure()
                } else {
                    Result.retry()
                }
            } catch (error: ItemProblem) {
                catalog.connectionIssue(error.message)
                Result.failure()
            } catch (_: IOException) {
                Result.retry()
            } catch (_: IllegalStateException) {
                Result.retry()
            } finally {
                if (fileGroupsReady.isNotEmpty()) catalog.destination()?.let { destination ->
                    for (group in fileGroupsReady) TripShareWorker.onFileReady(app, group, destination.wifiOnly)
                }
            }
        }
    }

    private suspend fun process(): Result {
        val initial = catalog.destination() ?: return Result.success()
        val notBefore = initial.nextSendAt - System.currentTimeMillis()
        if (notBefore > 1200) {
            BackupWork.drain(app, initial.wifiOnly, notBefore)
            return Result.success()
        }
        if (notBefore > 0) delay(notBefore)
        if (!td.requireReady()) {
            catalog.connectionIssue("Sign in to Telegram to resume backup.")
            return Result.success()
        }
        val account = td.account()
        if (account.id != initial.accountId) throw ItemProblem("Reconnect the Telegram account that owns this backup")
        td.validatedChat(initial.chatId)
        catalog.connectionIssue(null)

        if (initial.restoreCursor != null) {
            for (page in 1..4) {
                if (restorePage(initial.chatId)) break
                if (page == 4) {
                    BackupWork.drain(app, initial.wifiOnly, 3_000)
                    return Result.success()
                }
            }
        }
        val maxBytes = (if (account.isPremium) 4L else 2L) * 1024 * 1024 * 1024
        repeat(12) {
            val active = catalog.active()
            if (active != null) {
                if (!reconcile(initial, active)) return Result.success()
                delay(1_200)
                return@repeat
            }
            val next = catalog.oldest() ?: return Result.success()
            val due = maxOf(next.retryAt, catalog.destination()?.nextSendAt ?: 0) - System.currentTimeMillis()
            if (due > 1200) {
                BackupWork.drain(app, initial.wifiOnly, due)
                return Result.success()
            }
            if (due > 0) delay(due)
            if (next.size >= 8L * 1024 * 1024) setForeground(foreground(next.filename))
            val item = claim(next.id) ?: return@repeat
            val shouldContinue = upload(initial, item, maxBytes)
            if (!shouldContinue) return Result.success()
        }
        BackupWork.drain(app, initial.wifiOnly, 3_000)
        return Result.success()
    }

    private suspend fun claim(id: String): MediaItem? = app.database.withTransaction {
        if (catalog.active() != null || catalog.destination()?.restoreCursor != null) return@withTransaction null
        val head = catalog.oldest()?.takeIf { it.id == id } ?: return@withTransaction null
        head.copy(status = "UPLOADING", attempts = head.attempts + 1, retryAt = 0, error = null).also {
            catalog.update(it)
        }
    }

    private suspend fun upload(destination: Destination, claimed: MediaItem, maxBytes: Long): Boolean {
        val (file, hash) = try {
            library.stage(claimed, maxBytes)
        } catch (error: ItemProblem) {
            fail(claimed, error.message ?: "The original is unavailable")
            return true
        } catch (_: IOException) {
            fail(claimed, "Could not read or stage the original. Check free space and retry.")
            return true
        }
        val item = claimed.copy(stagedPath = file.path, sha256 = hash, size = file.length())
        // Repeat the content check on staged bytes, including manual and already queued items.
        val existing = if (item.albumKey.startsWith("saf:")) {
            catalog.matchingBackup(hash, item.size, item.albumKey, item.filename, item.capturedAt, item.sourceUri)
        } else {
            catalog.confirmedMedia(hash, item.size, item.sourceUri, item.albumKey, item.filename)
                ?: catalog.matchingBackup(hash, item.size, item.albumKey, item.filename, item.capturedAt, item.sourceUri)
        }
        val archived = existing?.let { app.protection.readableCopy(it, destination.chatId) }
        if (existing != null && archived != null) {
            val keepLink = library.hasOtherPhoneCopy(existing, item.sourceUri)
            app.database.withTransaction {
                app.database.trips().moveMembership(item.id, existing.id)
                app.database.trips().keepVisibleMembership(item.id, existing.id)
                catalog.remove(item.id)
                val saved = checkNotNull(catalog.item(existing.id))
                check(saved.status == "SYNCED" && saved.sha256 == hash)
                if (!keepLink) {
                    catalog.update(saved.copy(sourceUri = item.sourceUri, revision = item.revision,
                        albumKey = item.albumKey, albumLabel = item.albumLabel,
                        thumbnail = saved.thumbnail ?: item.thumbnail))
                    if (saved.albumKey != item.albumKey) catalog.pruneUnusedAlbum(saved.albumKey)
                }
            }
            removeStaged(item)
            fileGroupsReady += app.database.trips().fileGroupsWaitingFor(existing.id)
            return true
        }
        val preview = try {
            library.telegramPreview(item.thumbnail, File(file.parentFile, ".preview-${item.id}.jpg"))
        } catch (_: IOException) { null }
        // Once this commits, a crash can leave a send on Telegram. Never blindly resend this row.
        catalog.update(item)
        val started = try {
            td.send(destination.chatId, item, file, preview)
        } catch (error: TelegramError) {
            if (error.code < 0 || error.code >= 500) {
                return pauseForReconciliation(destination, item)
            }
            return handleFailedSend(destination, item, error)
        }

        if (started.sendingState == null) {
            return confirm(destination, item, started)
        }
        val pending = item.copy(temporaryMessageId = started.id)
        catalog.update(pending)
        repeat(if (item.size >= 8L * 1024 * 1024) 1_200 else 240) {
            delay(1_000)
            val response = try {
                td.sendResult(destination.chatId, started.id)
            } catch (error: TelegramError) {
                if (!error.confirmedSendFailure) throw error
                return handleFailedSend(destination, pending, error)
            }
            if (response != null && response.sendingState == null) {
                return confirm(destination, pending, response)
            }
        }
        return pauseForReconciliation(destination, pending)
    }

    private suspend fun reconcile(destination: Destination, item: MediaItem): Boolean {
        if (item.stagedPath == null) {
            catalog.update(item.copy(status = "PENDING"))
            return true
        }
        val remaining = item.retryAt - System.currentTimeMillis()
        if (remaining > 0) {
            BackupWork.drain(app, destination.wifiOnly, remaining.coerceAtLeast(3_000))
            return false
        }
        val pending = item.temporaryMessageId?.let { id ->
            try {
                td.sendResult(destination.chatId, id)
            } catch (error: TelegramError) {
                if (!error.confirmedSendFailure) throw error
                return handleFailedSend(destination, item, error)
            }
        }
        if (pending?.sendingState == null && pending != null) {
            return confirm(destination, item, pending)
        }
        var confirmationItem = item
        if (pending == null) {
            val local = td.cachedHistory(destination.chatId).firstOrNull { backupMetadata(it)?.id == item.id }
            when (val state = local?.sendingState) {
                is TdApi.MessageSendingStateFailed -> return handleFailedSend(destination, item,
                    TelegramError(state.error.code, state.error.message, state.retryAfter))
                is TdApi.MessageSendingStatePending -> confirmationItem = item.copy(temporaryMessageId = local.id)
            }
        }
        // The temporary message can outlive the corresponding successful update after Android restarts the job.
        var cursor = 0L
        for (pageNumber in 1..(if (pending == null) 4 else 1)) {
            val page = td.history(destination.chatId, cursor).filter { cursor == 0L || it.id < cursor }
            val final = page.firstOrNull { it.chatId == destination.chatId && matchingDocument(item, it) != null }
            if (final != null) {
                return confirm(destination, item, final)
            }
            cursor = page.minOfOrNull { it.id } ?: break
        }
        val final = td.findDocumentCopies(destination.chatId, item.id)
            .firstOrNull { it.chatId == destination.chatId && matchingDocument(item, it) != null }
        if (final != null) {
            return confirm(destination, item, final)
        }
        return pauseForReconciliation(destination, confirmationItem)
    }

    private suspend fun pauseForReconciliation(destination: Destination, item: MediaItem): Boolean {
        if (item.status == "RECONCILING" && item.attempts >= 6) {
            catalog.update(item.copy(status = "UNCONFIRMED", retryAt = 0,
                error = "Telegram did not confirm this upload. Check again before sending another copy."))
            return true
        }
        catalog.update(item.copy(
            status = "RECONCILING", attempts = item.attempts + 1, retryAt = System.currentTimeMillis() + 60_000,
            error = "Checking whether Telegram received this original before sending anything else",
        ))
        BackupWork.drain(app, destination.wifiOnly, 60_000)
        return false
    }

    private suspend fun handleFailedSend(destination: Destination, item: MediaItem, error: TelegramError): Boolean {
        if (error.rateLimited || error.code < 0 || error.code >= 500) {
            val seconds = (15L shl item.attempts.coerceIn(0, 7)).coerceAtMost(1_800)
            val wait = if (error.rateLimited) error.waitMillis else seconds * 1_000
            val retryAt = System.currentTimeMillis() + wait
            app.database.withTransaction {
                if (error.rateLimited) catalog.pace(retryAt)
                catalog.update(item.copy(status = "PENDING", stagedPath = null, temporaryMessageId = null,
                    retryAt = retryAt, error = "Telegram asked the app to retry later"))
            }
            removeStaged(item)
            BackupWork.drain(app, destination.wifiOnly, wait)
            return false
        }
        if (error.code == 401 || error.code == 403) {
            catalog.update(item.copy(status = "PENDING", stagedPath = null, temporaryMessageId = null,
                error = "Telegram storage access needs attention"))
            removeStaged(item)
            throw error
        }
        fail(item, "Telegram rejected this original (error ${error.code}). Check the file and retry.")
        return true
    }

    private suspend fun confirm(destination: Destination, item: MediaItem, message: TdApi.Message): Boolean {
        val document = message.content as? TdApi.MessageDocument
        val metadata = backupMetadata(message)
        if (document == null || metadata?.id != item.id || metadata.sha256 != item.sha256
            || message.chatId != destination.chatId || message.sendingState != null
            || document.document.document.size != item.size) {
            return pauseForReconciliation(destination, item)
        }
        app.database.withTransaction {
            catalog.update(item.copy(
                status = "SYNCED", messageId = message.id, fileId = document.document.document.id,
                confirmedAt = System.currentTimeMillis(), stagedPath = null, temporaryMessageId = null,
                retryAt = 0, error = null,
            ))
            app.database.protection().put(RemoteCopy(item.id, destination.chatId, message.id, "CONFIRMED"))
            catalog.pace(System.currentTimeMillis() + 1_200)
        }
        removeStaged(item)
        ReplicaWorker.schedule(app, destination.wifiOnly)
        fileGroupsReady += app.database.trips().fileGroupsWaitingFor(item.id)
        return true
    }

    private suspend fun fail(item: MediaItem, reason: String) {
        catalog.update(item.copy(status = "FAILED", error = reason, stagedPath = null, temporaryMessageId = null))
        removeStaged(item)
    }

    private fun removeStaged(item: MediaItem) {
        File(app.noBackupFilesDir, "staging/${item.id}").deleteRecursively()
    }

    private suspend fun restorePage(chatId: Long): Boolean {
        val cursor = catalog.destination()?.restoreCursor ?: return true
        val page = td.history(chatId, cursor).filter { it.id > 0 && (cursor == 0L || it.id < cursor) }
        val next = recoveryCursor(cursor, page.map { it.id })
        if (next == null) {
            app.database.withTransaction {
                catalog.resetScanAfterRestore()
                catalog.restoreCursor(null)
            }
            BackupWork.scan(app)
            catalog.destination()?.let { PreviewRepair.schedule(app, it.wifiOnly, true) }
            catalog.destination()?.let { ReplicaWorker.schedule(app, it.wifiOnly) }
            return true
        }
        for (message in page) {
            if (message.sendingState != null) continue
            val meta = backupMetadata(message) ?: continue
            val remote = (message.content as? TdApi.MessageDocument)?.document ?: continue
            val current = catalog.item(meta.id)
            if (current?.status == "SYNCED") {
                if (matchingDocument(current, message) != null) app.database.withTransaction {
                    app.database.protection().put(RemoteCopy(current.id, chatId, message.id, "CONFIRMED"))
                    catalog.update(current.copy(messageId = message.id, fileId = remote.document.id))
                }
                continue
            }
            val thumb = try {
                td.previewBitmap(remote, 1_000)?.let { library.thumbnail(meta.id, it) }
            } catch (_: IOException) { null }
            app.database.withTransaction {
            val folderName = app.restoredFolderName(meta.albumKey, meta.album)
            catalog.addAlbum(Album(meta.albumKey, folderName))
            val inserted = catalog.add(MediaItem(
                meta.id, meta.albumKey, folderName, remote.fileName, meta.mime, remote.document.size,
                meta.capturedAt, meta.captureSource, thumbnail = thumb, status = "SYNCED",
                sha256 = meta.sha256, messageId = message.id, fileId = remote.document.id,
                confirmedAt = message.date * 1_000L,
            ))
            if (inserted != -1L) app.database.protection().put(RemoteCopy(meta.id, chatId, message.id, "CONFIRMED"))
            }
        }
        catalog.restoreCursor(next)
        return false
    }

    private fun foreground(filename: String): ForegroundInfo {
        val manager = app.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("backup", "Backup transfers", NotificationManager.IMPORTANCE_LOW))
        val activity = PendingIntent.getActivity(app, 1, Intent(app, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(app, "backup")
            .setContentTitle("Backing up an original").setContentText(filename)
            .setSmallIcon(R.drawable.ic_photos).setOngoing(true).setContentIntent(activity)
            .setProgress(0, 0, true).build()
        return ForegroundInfo(42, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }
}
