package com.pocketalbums.backup

import androidx.paging.PagingSource
import androidx.room.AutoMigration
import androidx.room.migration.AutoMigrationSpec
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "destination")
data class Destination(
    @PrimaryKey val slot: Int = 1,
    val accountId: Long,
    val chatId: Long,
    val title: String,
    val restoreCursor: Long? = null,
    val nextSendAt: Long = 0,
    val wifiOnly: Boolean = true,
    val issue: String? = null,
)

@Entity(tableName = "albums")
data class Album(
    @PrimaryKey val key: String,
    val label: String,
    val enabled: Boolean = false,
    @ColumnInfo(defaultValue = "0") val starred: Boolean = false,
)

@Entity(tableName = "scan_checkpoint")
data class ScanCheckpoint(
    @PrimaryKey val collection: String,
    val version: String,
    val generation: Long,
    val selection: String,
)

@Entity(
    tableName = "media",
    indices = [
        Index("status", "captureOrder", "id"),
        Index("albumKey", "captureOrder", "id"),
        Index("capturedAt", "id"),
        Index("sha256", "size", "albumKey"),
        Index(value = ["sourceUri", "revision"], unique = true),
        Index(value = ["messageId"], unique = true),
    ],
)
data class MediaItem(
    @PrimaryKey val id: String,
    val albumKey: String,
    val albumLabel: String,
    val filename: String,
    val mime: String,
    val size: Long,
    val capturedAt: Long?,
    val captureSource: String,
    val captureOrder: Long = capturedAt ?: Long.MAX_VALUE,
    val sourceUri: String? = null,
    val revision: String? = null,
    val thumbnail: String? = null,
    val status: String = "PENDING",
    @ColumnInfo(defaultValue = "0") val manualBackup: Boolean = false,
    val sha256: String? = null,
    val messageId: Long? = null,
    val fileId: Int? = null,
    val confirmedAt: Long? = null,
    val stagedPath: String? = null,
    val temporaryMessageId: Long? = null,
    val attempts: Int = 0,
    val retryAt: Long = 0,
    val error: String? = null,
)

data class TimelineRecord(@androidx.room.Embedded val media: MediaItem, val primaryConfirmed: Boolean)

data class StatusCount(val status: String, val total: Int)

data class PendingFolder(val albumKey: String, val label: String, val eligible: Boolean, val total: Int)



@Dao
interface Catalog {
    @Query("SELECT * FROM destination WHERE slot = 1")
    fun destinationFlow(): Flow<Destination?>

    @Query("SELECT * FROM destination WHERE slot = 1")
    suspend fun destination(): Destination?

    @Update
    suspend fun changeDestination(destination: Destination)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun connect(destination: Destination)

    @Query("UPDATE destination SET restoreCursor = :cursor WHERE slot = 1")
    suspend fun restoreCursor(cursor: Long?)

    @Query("UPDATE destination SET restoreCursor=0 WHERE slot=1 AND chatId=:chat AND restoreCursor IS NULL")
    suspend fun requestRecovery(chat: Long): Int

    @Query("UPDATE destination SET nextSendAt = :at WHERE slot = 1")
    suspend fun pace(at: Long)

    @Query("UPDATE destination SET issue = :issue WHERE slot = 1 AND issue IS NOT :issue")
    suspend fun connectionIssue(issue: String?)

    @Query("UPDATE destination SET wifiOnly = :enabled WHERE slot = 1")
    suspend fun wifiOnly(enabled: Boolean)

    @Query("SELECT * FROM albums ORDER BY label COLLATE NOCASE")
    fun albums(): Flow<List<Album>>

    @Query("SELECT DISTINCT albumKey FROM media WHERE status='SYNCED' AND albumKey NOT LIKE 'saf:%' AND albumKey NOT LIKE 'cloud:%'")
    fun savedPhoneFolders(): Flow<List<String>>

    @Query("SELECT `key` FROM albums WHERE enabled = 1")
    suspend fun enabledAlbums(): List<String>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addAlbum(album: Album)

    @Query("UPDATE albums SET enabled = :enabled WHERE `key` = :key")
    suspend fun enableAlbum(key: String, enabled: Boolean)

    @Query("UPDATE albums SET starred = :starred WHERE `key` = :key")
    suspend fun starAlbum(key: String, starred: Boolean)

    @Query("""
        DELETE FROM albums WHERE `key` = :key AND enabled = 0 AND starred = 0
        AND `key` NOT LIKE 'saf:%'
        AND NOT EXISTS (SELECT 1 FROM media WHERE albumKey = :key AND status != 'SKIPPED')
    """)
    suspend fun pruneUnusedAlbum(key: String)

    @Query("SELECT * FROM scan_checkpoint WHERE collection = :collection")
    suspend fun checkpoint(collection: String): ScanCheckpoint?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveCheckpoint(checkpoint: ScanCheckpoint)

    // Size only narrows the candidates. The indexed hash lookup below decides identity.
    @Query("""SELECT DISTINCT m.size FROM media m
        JOIN remote_copies c ON c.mediaId=m.id JOIN destination d ON d.chatId=c.chatId
        WHERE m.status='SYNCED' AND m.albumKey NOT LIKE 'saf:%' AND m.sha256 IS NOT NULL
        AND c.state='CONFIRMED' AND c.messageId IS NOT NULL""")
    suspend fun backedMediaSizes(): List<Long>

    @Query("""SELECT m.* FROM media m
        JOIN remote_copies c ON c.mediaId=m.id JOIN destination d ON d.chatId=c.chatId
        WHERE m.sha256=:hash AND m.size=:size AND m.status='SYNCED' AND m.albumKey NOT LIKE 'saf:%'
        AND c.state='CONFIRMED' AND c.messageId IS NOT NULL
        ORDER BY CASE WHEN m.sourceUri=:uri THEN 0 WHEN m.sourceUri IS NULL THEN 1 ELSE 2 END,
            (m.albumKey=:folder) DESC, (m.filename=:filename) DESC, m.id LIMIT 1""")
    suspend fun confirmedMedia(hash: String, size: Long, uri: String?, folder: String, filename: String): MediaItem?

    @Query("""DELETE FROM media WHERE id=:id AND status='PENDING' AND manualBackup=0 AND attempts=0
        AND sourceUri=:uri AND revision=:revision AND temporaryMessageId IS NULL AND messageId IS NULL
        AND stagedPath IS NULL AND NOT EXISTS (SELECT 1 FROM trip_items WHERE mediaId=:id)
        AND NOT EXISTS (SELECT 1 FROM remote_copies WHERE mediaId=:id)""")
    suspend fun removeUnsentDuplicate(id: String, uri: String, revision: String): Int

    @Query("DELETE FROM scan_checkpoint")
    suspend fun resetScanAfterRestore()

    @Query("""UPDATE OR IGNORE media SET albumKey=:folder, albumLabel=:label, sourceUri=:uri, revision=:revision
        WHERE id=:id AND status='SYNCED' AND sourceUri IS :previousUri AND revision IS :previousRevision
        AND sha256=:hash AND EXISTS (SELECT 1 FROM remote_copies c JOIN destination d ON d.chatId=c.chatId
            WHERE c.mediaId=media.id AND c.state='CONFIRMED' AND c.messageId IS NOT NULL)""")
    suspend fun linkRestored(id: String, previousUri: String?, previousRevision: String?, hash: String,
        folder: String, label: String, uri: String, revision: String): Int

    @Query("""
        SELECT * FROM media WHERE status = 'SYNCED' AND (sourceUri IS NULL OR sourceUri = :uri)
        AND sha256 = :hash AND size = :size AND albumKey = :album AND filename = :filename
        AND capturedAt IS :capturedAt LIMIT 1
    """)
    suspend fun matchingBackup(
        hash: String, size: Long, album: String, filename: String, capturedAt: Long?, uri: String?,
    ): MediaItem?

    @Query("DELETE FROM media WHERE id = :id")
    suspend fun remove(id: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun add(item: MediaItem): Long

    @Update
    suspend fun update(item: MediaItem)

    @Query("SELECT * FROM media WHERE id = :id")
    suspend fun item(id: String): MediaItem?

    @Query("SELECT * FROM media WHERE id = :id")
    fun watchItem(id: String): Flow<MediaItem?>

    @Query("SELECT * FROM media WHERE sourceUri = :uri AND revision = :revision LIMIT 1")
    suspend fun source(uri: String, revision: String): MediaItem?

    @Query("SELECT * FROM media WHERE status IN ('UPLOADING', 'RECONCILING') LIMIT 1")
    suspend fun active(): MediaItem?

    @Query("SELECT * FROM media WHERE status IN ('UPLOADING', 'RECONCILING') ORDER BY captureOrder, id LIMIT 1")
    fun watchActive(): Flow<MediaItem?>

    @Query("""
        SELECT m.* FROM media m JOIN albums a ON a.`key` = m.albumKey
        WHERE m.status = 'PENDING' AND (a.enabled = 1 OR m.manualBackup = 1)
        ORDER BY m.captureOrder ASC, m.id ASC LIMIT 1
    """)
    suspend fun oldest(): MediaItem?

    @Query("SELECT EXISTS(SELECT 1 FROM media WHERE manualBackup = 1 AND status = 'PENDING')")
    fun hasManualBacklog(): Flow<Boolean>

    @Query("""
        UPDATE media SET manualBackup = 1, status = 'PENDING', retryAt = 0, error = NULL, attempts = 0
        WHERE id = :id AND (status IN ('FAILED', 'SKIPPED') OR (status = 'PENDING' AND manualBackup = 0))
    """)
    suspend fun queueManual(id: String): Int

    @Query("""
        UPDATE media SET status = 'SKIPPED', manualBackup = 0, retryAt = 0
        WHERE id = :id AND status = 'PENDING'
          AND NOT EXISTS (SELECT 1 FROM remote_copies WHERE mediaId = :id AND state = 'CONFIRMED')
          AND NOT EXISTS (SELECT 1 FROM trip_items WHERE mediaId = :id AND removed = 0 AND state = 'QUEUED')
    """)
    suspend fun cancelQueue(id: String): Int

    @Query("""
        SELECT media.*, EXISTS(SELECT 1 FROM remote_copies c WHERE c.mediaId=media.id
          AND c.chatId=:primaryChat AND c.state='CONFIRMED' AND c.messageId IS NOT NULL) AS primaryConfirmed
        FROM media WHERE status != 'SKIPPED' AND albumKey NOT LIKE 'saf:%'
        AND (:allFolders OR albumKey IN (:folders))
        ORDER BY capturedAt DESC, id DESC
    """)
    fun timeline(folders: List<String>, primaryChat: Long, allFolders: Boolean = folders.isEmpty()): PagingSource<Int, TimelineRecord>

    @Query("""
        SELECT id FROM media WHERE status != 'SKIPPED' AND albumKey NOT LIKE 'saf:%'
        AND (:allFolders OR albumKey IN (:folders))
        ORDER BY capturedAt DESC, id DESC
    """)
    suspend fun timelineIds(folders: List<String>, allFolders: Boolean = folders.isEmpty()): List<String>

    @Query("""
        SELECT * FROM media WHERE status != 'SKIPPED' AND albumKey LIKE 'saf:%'
        AND instr(lower(filename), lower(:search)) > 0
        ORDER BY albumLabel COLLATE NOCASE, filename COLLATE NOCASE, id
    """)
    fun files(search: String): PagingSource<Int, MediaItem>

    @Query("SELECT * FROM media WHERE status = 'SYNCED' AND (:album IS NULL OR albumKey = :album) ORDER BY id")
    suspend fun exportable(album: String?): List<MediaItem>

    @Query("""SELECT m.albumKey, COALESCE(a.label, m.albumLabel) AS label,
        CASE WHEN a.`key` IS NOT NULL AND (a.enabled = 1 OR m.manualBackup = 1)
            THEN 1 ELSE 0 END AS eligible, COUNT(*) AS total
        FROM media m LEFT JOIN albums a ON a.`key` = m.albumKey
        WHERE m.status = 'PENDING'
        GROUP BY m.albumKey, eligible ORDER BY eligible DESC, total DESC, m.albumKey""")
    fun pendingFolders(): Flow<List<PendingFolder>>

    @Query("SELECT status, COUNT(*) AS total FROM media WHERE status IN ('FAILED','RECONCILING','UNCONFIRMED','SKIPPED') GROUP BY status")
    fun counts(): Flow<List<StatusCount>>

    @Query("SELECT * FROM media WHERE status IN ('FAILED', 'RECONCILING', 'UNCONFIRMED') ORDER BY captureOrder, id")
    fun problems(): Flow<List<MediaItem>>

    @Query("SELECT id FROM media WHERE status IN ('FAILED', 'RECONCILING', 'UNCONFIRMED') ORDER BY captureOrder, id")
    suspend fun problemIds(): List<String>

    @Query("""
        UPDATE media SET status = 'RECONCILING', attempts = 0, retryAt = 0
        WHERE id = :id AND status = 'UNCONFIRMED'
          AND NOT EXISTS (SELECT 1 FROM media WHERE status IN ('UPLOADING', 'RECONCILING'))
    """)
    suspend fun recheckUnconfirmed(id: String): Int

    @Query("""
        UPDATE media SET messageId = NULL, fileId = NULL, temporaryMessageId = NULL, attempts = 0,
            retryAt = 0, error = NULL,
            status = CASE WHEN status IN ('UPLOADING','RECONCILING') THEN 'PENDING' ELSE status END
    """)
    suspend fun detachPrimary()

    @Query("""
        UPDATE media SET messageId = (SELECT c.messageId FROM remote_copies c
            WHERE c.mediaId = media.id AND c.chatId = :chatId AND c.state = 'CONFIRMED')
        WHERE status = 'SYNCED'
    """)
    suspend fun attachPrimary(chatId: Long)

    @Query("UPDATE media SET status = 'PENDING', confirmedAt = NULL WHERE id = :id AND status = 'SYNCED'")
    suspend fun requeueOriginal(id: String)

    @Query("UPDATE media SET status = 'PENDING', retryAt = 0, error = NULL, attempts = 0 WHERE id = :id AND status IN ('FAILED', 'SKIPPED')")
    suspend fun retry(id: String)

    @Query("""
        UPDATE media SET status = 'SKIPPED', retryAt = 0
        WHERE id = :id AND status = 'FAILED'
          AND NOT EXISTS (SELECT 1 FROM remote_copies WHERE mediaId = :id AND state = 'CONFIRMED')
    """)
    suspend fun skipFailed(id: String): Int

    @Query("SELECT DISTINCT thumbnail FROM media WHERE status = 'SKIPPED' AND thumbnail IS NOT NULL")
    suspend fun skippedThumbnails(): List<String>

    @Query("SELECT * FROM media WHERE id > :cursor AND status='SYNCED' AND (mime LIKE 'image/%' OR mime LIKE 'video/%') ORDER BY id LIMIT 256")
    suspend fun previewBatch(cursor: String): List<MediaItem>

    @Query("UPDATE media SET thumbnail=:path WHERE id=:id AND status='SYNCED'")
    suspend fun setPreview(id: String, path: String): Int

    @Query("UPDATE albums SET label=:name WHERE `key`=:key")
    suspend fun relabelFolder(key: String, name: String)

    @Query("UPDATE media SET albumLabel=:name WHERE albumKey=:key")
    suspend fun relabelItems(key: String, name: String)

    @Query("SELECT thumbnail FROM media WHERE thumbnail IS NOT NULL")
    suspend fun referencedThumbnails(): List<String>

    @Query("SELECT id FROM media WHERE stagedPath IS NOT NULL")
    suspend fun stagedItems(): List<String>

    @Query("""
        SELECT EXISTS(SELECT 1 FROM media WHERE thumbnail = :path AND status != 'SKIPPED')
    """)
    suspend fun thumbnailInUse(path: String): Boolean

    @Query("UPDATE media SET thumbnail = NULL WHERE status = 'SKIPPED' AND thumbnail = :path")
    suspend fun clearSkippedThumbnail(path: String)
}

class SeedCopies : AutoMigrationSpec {
    override fun onPostMigrate(connection: SQLiteConnection) {
        connection.execSQL("""
            INSERT INTO remote_copies (mediaId, chatId, messageId, state, problem)
            SELECT media.id, destination.chatId, media.messageId, 'CONFIRMED', NULL
            FROM media CROSS JOIN destination WHERE media.status = 'SYNCED' AND media.messageId IS NOT NULL
        """.trimIndent())
        connection.execSQL("""
            UPDATE export_entries SET mediaId = (
                SELECT c.mediaId FROM remote_copies c JOIN export_jobs j ON j.id = export_entries.jobId
                WHERE c.chatId = j.chatId AND c.messageId = export_entries.messageId
            )
        """.trimIndent())
    }
}

class CleanStaleAlbumsAndAddStar : AutoMigrationSpec {
    override fun onPostMigrate(connection: SQLiteConnection) {
        connection.execSQL(
            """
            DELETE FROM albums
            WHERE label = '2026-01-20 11-24'
              AND NOT EXISTS (
                  SELECT 1 FROM media WHERE albumKey = albums.`key` AND status != 'SKIPPED'
              )
            """.trimIndent(),
        )
    }
}

@Database(
    entities = [Destination::class, Album::class, MediaItem::class, ScanCheckpoint::class,
        ExportJob::class, ExportEntry::class, RemoteCopy::class, ProtectionSettings::class,
        Trip::class, TripItem::class],
    version = 8,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3, spec = SeedCopies::class),
        AutoMigration(from = 3, to = 4), AutoMigration(from = 4, to = 5), AutoMigration(from = 5, to = 6),
        AutoMigration(from = 6, to = 7), AutoMigration(from = 7, to = 8, spec = CleanStaleAlbumsAndAddStar::class)],
)
abstract class BackupDatabase : RoomDatabase() {
    abstract fun catalog(): Catalog
    abstract fun exports(): ExportDao
    abstract fun protection(): ProtectionDao
    abstract fun trips(): TripDao
}
