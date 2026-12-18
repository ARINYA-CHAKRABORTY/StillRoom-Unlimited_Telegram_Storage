package com.pocketalbums.backup

import android.net.Uri
import androidx.room.*
import androidx.work.*
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Entity(tableName = "export_jobs")
data class ExportJob(
    @PrimaryKey val id: String,
    val createdAt: Long,
    val target: String,
    val accountId: Long,
    val chatId: Long,
    val total: Int,
    val state: String = "QUEUED",
    val staged: Int = 0,
    val packed: Int = 0,
    val error: String? = null,
    val retryAt: Long = 0,
) {
    val running get() = state in setOf("QUEUED", "DOWNLOADING", "PACKING")
    val finished get() = state == "COMPLETE" || state == "CANCELLED"
}

@Entity(tableName = "export_entries", primaryKeys = ["jobId", "position"],
    foreignKeys = [ForeignKey(entity = ExportJob::class, parentColumns = ["id"],
        childColumns = ["jobId"], onDelete = ForeignKey.CASCADE)])
data class ExportEntry(
    val jobId: String,
    val position: Int,
    val messageId: Long,
    val name: String,
    val size: Long,
    val sha256: String?,
    val state: String = "PENDING",
    val mediaId: String? = null,
)

@Dao
interface ExportDao {
    @Query("SELECT * FROM export_jobs ORDER BY createdAt DESC, id DESC LIMIT 1")
    fun latest(): Flow<ExportJob?>

    @Query("SELECT * FROM export_jobs WHERE state = 'COMPLETE' ORDER BY createdAt DESC, id DESC LIMIT 1")
    fun latestCompleted(): Flow<ExportJob?>

    @Query("SELECT * FROM export_jobs WHERE id = :id")
    suspend fun job(id: String): ExportJob?

    @Query("SELECT * FROM export_jobs WHERE id = :id")
    fun watchJob(id: String): Flow<ExportJob?>

    @Query("SELECT * FROM export_jobs WHERE state NOT IN ('COMPLETE', 'CANCELLED') LIMIT 1")
    suspend fun active(): ExportJob?

    @Query("SELECT * FROM export_jobs WHERE state IN ('COMPLETE', 'CANCELLED')")
    suspend fun terminal(): List<ExportJob>

    @Insert
    suspend fun insert(job: ExportJob)

    @Insert
    suspend fun insertEntries(entries: List<ExportEntry>)

    @Query("SELECT * FROM export_entries WHERE jobId = :id ORDER BY position")
    suspend fun entries(id: String): List<ExportEntry>

    @Query("UPDATE export_entries SET state = 'STAGED' WHERE jobId = :id AND position = :position")
    suspend fun stage(id: String, position: Int)

    @Query("UPDATE export_jobs SET staged = :staged, packed = :packed WHERE id = :id")
    suspend fun progress(id: String, staged: Int, packed: Int)

    @Query("""
        UPDATE export_jobs SET state = :next, error = :error, retryAt = :retryAt
        WHERE id = :id AND state IN (:allowed)
    """)
    suspend fun transition(id: String, next: String, allowed: List<String>, error: String? = null, retryAt: Long = 0): Int

    @Query("DELETE FROM export_entries WHERE jobId = :id")
    suspend fun clearEntries(id: String)
}

internal val runningExportStates = listOf("QUEUED", "DOWNLOADING", "PACKING")

class ExportQueue(private val app: BackupApplication) {
    private val dao get() = app.database.exports()
    val latest get() = dao.latest()
    val latestCompleted get() = dao.latestCompleted()
    private val control = Mutex()

    suspend fun create(target: Uri, album: String?, tripId: String? = null) = control.withLock {
        app.database.withTransaction {
            if (dao.active() != null) throw ItemProblem("Finish or cancel the existing ZIP export first.")
            val destination = app.catalog.destination() ?: throw ItemProblem("Connect a backup channel first.")
            val trip = tripId?.let { app.database.trips().trip(it) ?: throw ItemProblem("Trip not found.") }
            val media = if (trip == null) app.catalog.exportable(album) else {
                app.database.trips().originals(tripId).also { items ->
                    if (items.any { it.status != "SYNCED" }) throw ItemProblem("Wait for all trip items to finish backing up.")
                }
            }
            if (media.isEmpty()) throw ItemProblem("No backed-up originals to export.")
            checkExportSpace(app, target, media.map { it.size }, media.map { it.size })
            val id = UUID.randomUUID().toString()
            val job = ExportJob(id, System.currentTimeMillis(), target.toString(), destination.accountId,
                destination.chatId, media.size)
            dao.insert(job)
            dao.insertEntries(media.mapIndexed { position, item ->
                val copies = app.database.protection().confirmed(item.id)
                val messageId = (copies.firstOrNull { it.chatId == destination.chatId } ?: copies.firstOrNull())?.messageId
                    ?: throw ItemProblem("One file may not be saved yet. Check Backup before making a ZIP.")
                ExportEntry(id, position, messageId,
                    "${if (trip == null) "Album-${zipName(item.albumLabel)}" else "Trip-${zipName(trip.name)}"}/${position + 1}-${zipName(item.filename)}",
                    item.size, item.sha256, mediaId = item.id)
            })
            if (tripId != null) app.database.trips().zipJob(tripId, job.id)
            job
        }.also { schedule(it.id, ExistingWorkPolicy.KEEP) }
    }

    suspend fun recover() = control.withLock {
        dao.active()?.takeIf { it.running }?.let { schedule(it.id, ExistingWorkPolicy.KEEP) }
        for (job in dao.terminal()) {
            if (folder(job.id).exists() || app.contentResolver.persistedUriPermissions.any { it.uri.toString() == job.target }) {
                schedule(job.id, ExistingWorkPolicy.KEEP, cleanup = true)
            }
        }
    }

    suspend fun pause(id: String) = control.withLock {
        if (dao.transition(id, "PAUSED", runningExportStates) == 1) withContext(Dispatchers.IO) {
            WorkManager.getInstance(app).cancelUniqueWork(workName(id)).result.get()
        }
    }

    suspend fun resume(id: String) = control.withLock {
        val previous = dao.job(id) ?: return@withLock
        if (dao.transition(id, "QUEUED", listOf("PAUSED", "FAILED"), retryAt = previous.retryAt) == 1) {
            schedule(id, ExistingWorkPolicy.REPLACE)
        }
    }

    suspend fun cancel(id: String) = control.withLock {
        if (dao.transition(id, "CANCELLED", runningExportStates + listOf("PAUSED", "FAILED")) == 1) {
            schedule(id, ExistingWorkPolicy.REPLACE, cleanup = true)
        }
    }

    internal fun folder(id: String): File = File(app.noBackupFilesDir, "export/${UUID.fromString(id)}")

    private fun workName(id: String) = "zip-export-$id"

    private fun schedule(id: String, policy: ExistingWorkPolicy, cleanup: Boolean = false) {
        val builder = OneTimeWorkRequestBuilder<ExportWorker>()
            .setInputData(workDataOf("id" to id))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
        if (!cleanup) builder.setConstraints(
            Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build(),
        )
        WorkManager.getInstance(app).enqueueUniqueWork(workName(id), policy, builder.build())
    }
}

private fun zipName(name: String) =
    name.map { if (it == '/' || it == 92.toChar() || it.isISOControl()) '_' else it }
        .joinToString("").take(150).ifBlank { "Original" }
