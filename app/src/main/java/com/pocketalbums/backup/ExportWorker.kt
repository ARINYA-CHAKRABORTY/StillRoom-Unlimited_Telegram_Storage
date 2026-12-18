package com.pocketalbums.backup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import androidx.room.withTransaction
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import org.drinkless.tdlib.TdApi

class ExportWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private val app get() = applicationContext as BackupApplication
    private val dao get() = app.database.exports()

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val id = inputData.getString("id") ?: return@withContext Result.failure()
        app.exportLock.withLock {
            val job = dao.job(id) ?: return@withLock Result.success()
            if (job.finished) {
                cleanup(job)
                return@withLock Result.success()
            }
            if (!job.running) return@withLock Result.success()
            if (job.retryAt > System.currentTimeMillis()) return@withLock Result.retry()
            try {
                export(job)
                Result.success()
            } catch (_: TimeoutCancellationException) {
                retry(job, "Waiting to retry a timed-out transfer")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: TelegramError) {
                when {
                    error.rateLimited -> retry(job, "Waiting for Telegram", System.currentTimeMillis() + error.waitMillis)
                    error.code < 0 || error.code >= 500 -> retry(job, "Waiting for Telegram")
                    else -> fail(job, "Telegram could not retrieve an original (error ${error.code}).")
                }
            } catch (error: ItemProblem) {
                fail(job, error.message ?: "An original could not be exported.")
            } catch (_: SecurityException) {
                fail(job, "The export destination denied access.")
            } catch (_: IOException) {
                fail(job, "Export could not read or write a file. Check free space and the destination, then resume.")
            } catch (_: IllegalStateException) {
                fail(job, "Android could not start the export. Open the app and tap Resume.")
            }
        }
    }

    private suspend fun retry(job: ExportJob, message: String, at: Long = 0): Result {
        val done = dao.transition(job.id, "QUEUED", runningExportStates, message, at)
        return if (done == 1) Result.retry() else Result.success()
    }

    private suspend fun fail(job: ExportJob, reason: String): Result {
        dao.transition(job.id, "FAILED", runningExportStates, reason)
        return Result.failure()
    }

    private suspend fun export(job: ExportJob) {
        val entries = dao.entries(job.id)
        val directory = app.exports.folder(job.id)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create export folder")
        val missing = entries.filter { entry ->
            val file = File(directory, entry.position.toString() + ".original")
            !file.isFile || file.length() != entry.size
        }
        checkExportSpace(app, Uri.parse(job.target), entries.map { it.size }, missing.map { it.size })
        if (dao.transition(job.id, "DOWNLOADING", runningExportStates) == 0) return
        setForeground(notification(job.total, job.staged, "Preparing export"))
        var staged = 0
        var signedIn = false
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            val final = File(directory, "${entry.position}.original")
            // An atomic rename can survive a stop between the file commit and its Room checkpoint.
            if (!final.isFile || final.length() != entry.size) {
                if (!signedIn) {
                    if (!app.telegram.requireReady() || app.telegram.account().id != job.accountId) {
                        throw ItemProblem("Sign in to the original Telegram account, then resume.")
                    }
                    signedIn = true
                }
                if (directory.usableSpace < entry.size) throw ItemProblem("Free up device space, then resume.")
                if (final.exists() && !final.delete()) throw IOException("Cannot replace incomplete staging file")
                setForeground(notification(job.total, staged, "Downloading ${staged + 1} of ${job.total}"))
                stage(job, entry, final)
            }
            staged++
            app.database.withTransaction {
                dao.stage(job.id, entry.position)
                dao.progress(job.id, staged, 0)
            }
        }
        if (dao.transition(job.id, "PACKING", runningExportStates) == 0) return
        setForeground(notification(job.total, 0, "Writing ZIP"))
        val output = app.contentResolver.openOutputStream(Uri.parse(job.target), "wt")
            ?: throw IOException("Missing ZIP destination")
        ZipOutputStream(output.buffered()).use { zip ->
            zip.setLevel(0)
            entries.forEachIndexed { index, entry ->
                currentCoroutineContext().ensureActive()
                zip.putNextEntry(ZipEntry(entry.name))
                File(directory, "${entry.position}.original").inputStream().use { copy(it, zip) }
                zip.closeEntry()
                dao.progress(job.id, staged, index + 1)
                setForeground(notification(job.total, index + 1, "Writing ZIP ${index + 1} of ${job.total}"))
            }
        }
        if (dao.transition(job.id, "COMPLETE", runningExportStates) == 1) withContext(NonCancellable) {
            cleanup(job.copy(state = "COMPLETE"))
        }
    }

    private suspend fun stage(job: ExportJob, entry: ExportEntry, final: File) {
        val id = entry.mediaId ?: app.database.protection().mediaId(job.chatId, entry.messageId)
        val item = id?.let { app.catalog.item(it) }
        val partial = File(final.parentFile, "${entry.position}.partial")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            val write: suspend (File) -> Unit = { file ->
                FileOutputStream(partial).use { target ->
                    file.inputStream().use { copy(it, target, digest) }
                    target.fd.sync()
                }
            }
            if (item != null) app.protection.withOriginal(item, job.chatId, use = write) else {
                val message = app.telegram.message(job.chatId, entry.messageId)
                val metadata = message?.takeIf { it.sendingState == null && it.chatId == job.chatId }?.let(::backupMetadata)
                if (metadata == null || (id != null && metadata.id != id) ||
                    (entry.sha256 != null && metadata.sha256 != entry.sha256)) {
                    throw ItemProblem("Telegram could not confirm the identity of an original in this export.")
                }
                val doc = (message?.content as? TdApi.MessageDocument)?.document
                    ?: throw ItemProblem("A backed-up original is missing from Telegram.")
                app.telegram.withTemporaryDocument(job.chatId, doc.document.id, use = write)
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (partial.length() != entry.size || (entry.sha256 != null && hash != entry.sha256)) {
                throw ItemProblem("One file didn’t match the original. Tap Resume to try again.")
            }
            if (!partial.renameTo(final)) throw IOException("Cannot commit staged original")
        } finally {
            partial.delete()
        }
    }

    private suspend fun copy(input: InputStream, output: OutputStream, digest: MessageDigest? = null) {
        val buffer = ByteArray(128 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) return
            output.write(buffer, 0, count)
            digest?.update(buffer, 0, count)
        }
    }

    private suspend fun cleanup(job: ExportJob) {
        val uri = Uri.parse(job.target)
        val resolver = app.contentResolver
        if (job.state == "CANCELLED") {
            runCatching { resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        runCatching { resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        app.exports.folder(job.id).deleteRecursively()
        dao.clearEntries(job.id)
    }

    private fun notification(total: Int, progress: Int, status: String): ForegroundInfo {
        app.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("zip-export", "ZIP exports", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(app, 4, Intent(app, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(app, "zip-export")
            .setContentTitle("StillRoom ZIP export")
            .setContentText(status)
            .setSmallIcon(R.drawable.ic_photos)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(total, progress, false)
            .build()
        return ForegroundInfo(43, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }
}
