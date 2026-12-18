package com.pocketalbums.backup

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "trips", indices = [Index(value = ["chatId"], unique = true)])
data class Trip(
    @PrimaryKey val id: String,
    val name: String,
    val createdAt: Long,
    val chatId: Long? = null,
    val joined: Boolean = false,
    val zipJobId: String? = null,
    @ColumnInfo(defaultValue = "0") val fileGroup: Boolean = false,
)

@Entity(tableName = "trip_items", primaryKeys = ["tripId", "mediaId"],
    indices = [Index("mediaId")], foreignKeys = [
        ForeignKey(entity = Trip::class, parentColumns = ["id"], childColumns = ["tripId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = MediaItem::class, parentColumns = ["id"], childColumns = ["mediaId"], onDelete = ForeignKey.CASCADE),
    ])
data class TripItem(
    val tripId: String,
    val mediaId: String,
    val state: String = "PRIVATE",
    val pendingId: Long? = null,
    val remoteKey: String? = null,
    val removed: Boolean = false,
    val sharedMessageId: Long? = null,
)

data class TripRow(
    val id: String, val filename: String, val mime: String, val thumbnail: String?,
    val status: String, val shareState: String, val capturedAt: Long?, val sharedMessageId: Long?,
)

@Dao
interface TripDao {
    @Query("SELECT * FROM trips ORDER BY createdAt DESC")
    fun watch(): Flow<List<Trip>>

    @Query("SELECT * FROM trips ORDER BY createdAt DESC")
    suspend fun allTrips(): List<Trip>

    @Query("SELECT * FROM trips WHERE id=:id")
    fun watchTrip(id: String): Flow<Trip?>

    @Query("SELECT * FROM trips WHERE id=:id")
    suspend fun trip(id: String): Trip?

    @Query("SELECT * FROM trips WHERE chatId=:chatId")
    suspend fun byChat(chatId: Long): Trip?

    @Query("UPDATE trips SET name = :name WHERE chatId = :chatId AND name != :name")
    suspend fun refreshName(chatId: Long, name: String)

    @Query("SELECT m.albumLabel FROM trips t JOIN trip_items i ON i.tripId=t.id JOIN media m ON m.id=i.mediaId WHERE t.chatId=:chat AND i.sharedMessageId=:message LIMIT 1")
    suspend fun sharedFolder(chat: Long, message: Long): String?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun create(trip: Trip)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun add(items: List<TripItem>)

    @Query("UPDATE trip_items SET removed=0 WHERE tripId=:trip AND mediaId IN (:ids)")
    suspend fun unhide(trip: String, ids: List<String>)

    @Transaction
    suspend fun addSelection(trip: String, ids: List<String>) {
        add(ids.map { TripItem(trip, it) })
        ids.chunked(500).forEach { unhide(trip, it) }
    }

    @Query("""
        INSERT OR IGNORE INTO trip_items (tripId, mediaId, state, pendingId, remoteKey, removed, sharedMessageId)
        SELECT tripId, :kept, state, pendingId, remoteKey, removed, sharedMessageId FROM trip_items WHERE mediaId=:duplicate
    """)
    suspend fun moveMembership(duplicate: String, kept: String)

    @Query("""
        UPDATE trip_items SET removed=0 WHERE mediaId=:kept AND tripId IN
            (SELECT tripId FROM trip_items WHERE mediaId=:duplicate AND removed=0)
    """)
    suspend fun keepVisibleMembership(duplicate: String, kept: String)

    @Query("UPDATE trip_items SET removed=1 WHERE tripId=:trip AND mediaId=:id AND state NOT IN ('QUEUED','CHECKING')")
    suspend fun hide(trip: String, id: String)

    @Query("""
        UPDATE trip_items SET removed = 1
        WHERE tripId = :trip AND (:id IS NULL OR mediaId = :id) AND state = 'QUEUED' AND removed = 0
    """)
    suspend fun cancelQueuedFiles(trip: String, id: String? = null): Int

    @Query("SELECT * FROM trip_items WHERE tripId=:trip AND mediaId=:id")
    suspend fun membership(trip: String, id: String): TripItem?

    @Query("SELECT * FROM trip_items WHERE tripId=:trip AND state='SHARED' AND (sharedMessageId=:messageId OR (sharedMessageId IS NULL AND remoteKey=:key))")
    suspend fun sharedMemberships(trip: String, messageId: Long, key: String?): List<TripItem>

    @Query("""
        SELECT m.id, m.filename, m.mime, m.thumbnail, m.status, i.state AS shareState, m.capturedAt, i.sharedMessageId
        FROM media m JOIN trip_items i ON i.mediaId=m.id
        WHERE i.tripId=:trip AND i.removed=0 ORDER BY m.capturedAt DESC, m.id
    """)
    fun watchItems(trip: String): Flow<List<TripRow>>

    @Query("""
        SELECT id, filename, mime, thumbnail, status, '' AS shareState, capturedAt, NULL AS sharedMessageId FROM media
        WHERE status != 'SKIPPED' AND (albumKey LIKE 'saf:%') = :files AND (:folder IS NULL OR albumKey = :folder) AND id NOT IN
            (SELECT mediaId FROM trip_items WHERE tripId=:trip AND removed=0)
        ORDER BY capturedAt DESC, id
    """)
    fun candidates(trip: String, folder: String?, files: Boolean): androidx.paging.PagingSource<Int, TripRow>

    @Query("""
        SELECT id FROM media WHERE status != 'SKIPPED' AND (albumKey LIKE 'saf:%') = :files
        AND (:folder IS NULL OR albumKey = :folder) AND id NOT IN
            (SELECT mediaId FROM trip_items WHERE tripId=:trip AND removed=0)
    """)
    suspend fun candidateIds(trip: String, folder: String?, files: Boolean): List<String>

    @Query("""
        SELECT albumKey AS `key`, MAX(albumLabel) AS label, 0 AS enabled, 0 AS starred FROM media
        WHERE status != 'SKIPPED' AND albumKey NOT LIKE 'saf:%' AND id NOT IN
            (SELECT mediaId FROM trip_items WHERE tripId=:trip AND removed=0)
        GROUP BY albumKey ORDER BY label COLLATE NOCASE, albumKey
    """)
    fun candidateFolders(trip: String): Flow<List<Album>>

    @Query("""
        SELECT m.* FROM media m JOIN trip_items i ON m.id=i.mediaId
        WHERE i.tripId=:trip AND i.removed=0 ORDER BY m.captureOrder, m.id
    """)
    suspend fun originals(trip: String): List<MediaItem>

    @Query("UPDATE trips SET chatId=:chatId WHERE id=:trip AND chatId IS NULL AND joined=0")
    suspend fun link(trip: String, chatId: Long)

    @Query("UPDATE trips SET zipJobId=:job WHERE id=:trip")
    suspend fun zipJob(trip: String, job: String)

    @Query("UPDATE trip_items SET state='QUEUED' WHERE tripId=:trip AND removed=0 AND state IN ('PRIVATE','FAILED')")
    suspend fun queue(trip: String): Int

    @Query("SELECT i.* FROM trip_items i JOIN media m ON m.id=i.mediaId WHERE i.tripId=:trip AND i.removed=0 AND i.state='QUEUED' AND m.status='SYNCED' ORDER BY m.captureOrder, m.id LIMIT 1")
    suspend fun next(trip: String): TripItem?

    @Query("SELECT * FROM trip_items WHERE tripId=:trip AND state='CHECKING'")
    suspend fun checking(trip: String): List<TripItem>

    @Query("""
        SELECT DISTINCT i.tripId FROM trip_items i JOIN media m ON m.id=i.mediaId
        WHERE i.removed=0 AND (i.state='CHECKING' OR (i.state='QUEUED' AND m.status='SYNCED'))
    """)
    suspend fun activeShares(): List<String>

    @Query("""
        SELECT i.tripId FROM trip_items i JOIN trips t ON t.id=i.tripId
        WHERE t.fileGroup=1 AND i.mediaId=:media AND i.state='QUEUED' AND i.removed=0
    """)
    suspend fun fileGroupsWaitingFor(media: String): List<String>

    @Query("""
        INSERT OR IGNORE INTO trip_items (tripId, mediaId, state, pendingId, remoteKey, removed)
        SELECT :groupId, id, 'QUEUED', NULL, NULL, 0 FROM media WHERE id IN (:ids) AND albumKey LIKE 'saf:%'
    """)
    suspend fun enqueueDocuments(groupId: String, ids: List<String>)

    @Transaction
    suspend fun addFilesToQueue(groupId: String, ids: List<String>) {
        val group = trip(groupId)?.takeIf { it.fileGroup && it.chatId != null && !it.joined }
            ?: throw ItemProblem("This file group is unavailable.")
        for (batch in ids.chunked(500)) {
            enqueueDocuments(group.id, batch)
            unhide(group.id, batch)
        }
    }

    @Update
    suspend fun update(item: TripItem)
}
