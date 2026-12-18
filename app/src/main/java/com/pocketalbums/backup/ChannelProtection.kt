package com.pocketalbums.backup

import android.content.Context
import androidx.room.*
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.drinkless.tdlib.TdApi

@Entity(tableName = "remote_copies", primaryKeys = ["mediaId", "chatId"],
    indices = [Index(value = ["chatId", "messageId"])],
    foreignKeys = [ForeignKey(entity = MediaItem::class, parentColumns = ["id"],
        childColumns = ["mediaId"], onDelete = ForeignKey.CASCADE)])
data class RemoteCopy(
    val mediaId: String,
    val chatId: Long,
    val messageId: Long?,
    val state: String,
    val problem: String? = null,
)

@Entity(tableName = "protection_settings")
data class ProtectionSettings(
    @PrimaryKey val slot: Int = 1,
    val mirrorId: Long? = null,
    val mirrorTitle: String? = null,
    val verifiedAt: Long? = null,
    val verifiedFilename: String? = null,
    val mirrorCursor: Long? = null,
)

data class CopyHealth(val primary: Int, val mirror: Int, val total: Int, val waiting: Int, val blocked: Int)

@Dao
interface ProtectionDao {
    @Query("SELECT * FROM protection_settings WHERE slot = 1")
    fun watchSettings(): Flow<ProtectionSettings?>

    @Query("SELECT * FROM protection_settings WHERE slot = 1")
    suspend fun settings(): ProtectionSettings?

    @Upsert
    suspend fun save(settings: ProtectionSettings)

    @Query("UPDATE protection_settings SET mirrorCursor = :cursor WHERE mirrorId = :mirrorId")
    suspend fun mirrorCursor(mirrorId: Long, cursor: Long?)

    @Upsert
    suspend fun put(copy: RemoteCopy)

    @Query("SELECT * FROM remote_copies WHERE mediaId = :id AND state = 'CONFIRMED'")
    suspend fun confirmed(id: String): List<RemoteCopy>

    @Query("SELECT chatId FROM remote_copies WHERE mediaId = :id AND state = 'CONFIRMED'")
    fun watchConfirmedChannels(id: String): Flow<List<Long>>

    @Query("SELECT mediaId FROM remote_copies WHERE chatId = :chatId AND messageId = :messageId LIMIT 1")
    suspend fun mediaId(chatId: Long, messageId: Long): String?

    @Query("""
        SELECT m.* FROM media m WHERE m.status = 'SYNCED'
        AND NOT EXISTS (SELECT 1 FROM remote_copies r WHERE r.mediaId = m.id AND r.chatId = :target)
        ORDER BY m.captureOrder, m.id LIMIT 1
    """)
    suspend fun next(target: Long): MediaItem?

    @Query("SELECT * FROM remote_copies WHERE chatId = :target AND state = 'CHECKING' LIMIT 12")
    suspend fun checking(target: Long): List<RemoteCopy>

    @Query("SELECT COUNT(*) FROM remote_copies WHERE chatId = :target AND state = 'CHECKING'")
    suspend fun checkingCount(target: Long): Int

    @Query("SELECT EXISTS(SELECT 1 FROM remote_copies WHERE chatId = :target AND state = 'CHECKING')")
    suspend fun hasChecking(target: Long): Boolean

    @Query("""
        SELECT * FROM remote_copies
        WHERE chatId = :target AND state = 'CHECKING' AND mediaId > :afterMediaId
        ORDER BY mediaId LIMIT :limit
    """)
    suspend fun checkingAfter(target: Long, afterMediaId: String = "", limit: Int = 100): List<RemoteCopy>

    @Query("""
        SELECT m.filename FROM remote_copies r JOIN media m ON m.id = r.mediaId
        JOIN protection_settings s ON s.mirrorId = r.chatId
        WHERE r.state = 'CHECKING' ORDER BY m.captureOrder, m.id LIMIT 1
    """)
    fun watchMirrorConfirmation(): Flow<String?>

    @Query("""
        UPDATE remote_copies SET state = 'BLOCKED', problem = 'The original could not be accessed.'
        WHERE mediaId = :id AND chatId = :chat AND messageId = :message AND state = 'CONFIRMED'
    """)
    suspend fun inaccessible(id: String, chat: Long, message: Long)

    @Query("""
        UPDATE remote_copies SET state = 'BLOCKED', problem = 'Telegram reported that this copy was deleted.'
        WHERE chatId = :chat AND messageId IN (:messages) AND state = 'CONFIRMED'
    """)
    suspend fun deleted(chat: Long, messages: List<Long>)

    @Query("DELETE FROM remote_copies WHERE chatId = :target AND state = 'BLOCKED'")
    suspend fun retryBlocked(target: Long)

    @Query("DELETE FROM remote_copies WHERE mediaId = :id AND chatId = :target AND state != 'CONFIRMED'")
    suspend fun clearAttempt(id: String, target: Long)

    @Query("""
        SELECT
            (SELECT COUNT(*) FROM remote_copies c JOIN destination d ON c.chatId=d.chatId JOIN media m ON m.id=c.mediaId WHERE c.state='CONFIRMED' AND c.messageId IS NOT NULL AND m.status='SYNCED') AS `primary`,
            (SELECT COUNT(*) FROM remote_copies c JOIN protection_settings s ON c.chatId=s.mirrorId WHERE c.state='CONFIRMED') AS mirror,
            (SELECT COUNT(*) FROM media WHERE status='SYNCED') AS total,
            (SELECT COUNT(*) FROM remote_copies c LEFT JOIN protection_settings s ON s.slot=1
             JOIN destination d ON d.slot=1
             WHERE (c.chatId=d.chatId OR c.chatId=s.mirrorId) AND c.state='CHECKING') AS waiting,
            (SELECT COUNT(*) FROM remote_copies c LEFT JOIN protection_settings s ON s.slot=1
             JOIN destination d ON d.slot=1
             WHERE (c.chatId=d.chatId OR c.chatId=s.mirrorId) AND c.state='BLOCKED') AS blocked
    """)
    fun health(): Flow<CopyHealth>

    @Query("""
        SELECT m.* FROM media m
        WHERE m.sha256 IS NOT NULL AND m.size <= 20971520
        AND EXISTS (SELECT 1 FROM remote_copies c WHERE c.mediaId=m.id AND c.chatId=:primary AND c.state='CONFIRMED')
        AND (:mirror IS NULL OR EXISTS (SELECT 1 FROM remote_copies c
            WHERE c.mediaId=m.id AND c.chatId=:mirror AND c.state='CONFIRMED'))
        ORDER BY m.size, m.id LIMIT 1
    """)
    suspend fun verificationSample(primary: Long, mirror: Long?): MediaItem?
}

class ChannelProtection(private val app: BackupApplication) {
    private val dao get() = app.database.protection()
    private val preferences = app.getSharedPreferences("backup-preferences", Context.MODE_PRIVATE)
    private val paused = MutableStateFlow(preferences.getBoolean("second_backup_paused", false))
    val mirrorPaused = paused.asStateFlow()
    val settings get() = dao.watchSettings()
    val health get() = dao.health()

    suspend fun setMirrorPaused(value: Boolean) {
        val destination = app.catalog.destination() ?: throw ItemProblem("Connect a backup channel first.")
        if (dao.settings()?.mirrorId == null) throw ItemProblem("Link a second channel first.")
        preferences.edit().putBoolean("second_backup_paused", value).apply()
        paused.value = value
        if (!value) ReplicaWorker.resume(app, destination.wifiOnly)
        BackupWork.drain(app, destination.wifiOnly)
    }

    suspend fun link(chat: TdApi.Chat) = app.transferLock.withLock {
        val current = requireAccount()
        if (chat.id == current.chatId) throw ItemProblem("Pick a different channel for your second backup.")
        val validated = app.telegram.validatedChat(chat.id)
        dao.save(ProtectionSettings(mirrorId = validated.id, mirrorTitle = validated.title, mirrorCursor = 0))
        ReplicaWorker.schedule(app, current.wifiOnly)
    }

    suspend fun unlink() = app.transferLock.withLock {
        requireAccount()
        dao.save(ProtectionSettings())
    }

    suspend fun switch(chat: TdApi.Chat?) = app.transferLock.withLock {
        val current = requireAccount()
        if (chat?.id == current.chatId) throw ItemProblem("This channel is already your primary.")
        val next = app.telegram.validatedChat(chat?.id ?: app.telegram.createChannel().id)
        val settings = dao.settings() ?: ProtectionSettings()
        app.database.withTransaction {
            app.catalog.detachPrimary()
            app.catalog.changeDestination(current.copy(chatId = next.id, title = next.title,
                nextSendAt = 0, issue = null, restoreCursor = if (chat != null) 0 else null))
            app.catalog.attachPrimary(next.id)
            dao.save(if (settings.mirrorId == next.id) ProtectionSettings()
                else settings.copy(verifiedAt = null, verifiedFilename = null))
        }
        BackupWork.scan(app)
    }

    internal suspend fun prepareMirrorRecovery(mirrorId: Long) {
        val alreadyRecovered = preferences.getBoolean("mirror_checking_reindexed_v1", false)
        val settings = dao.settings()
        if (shouldResetMirrorCursorForRecovery(settings?.mirrorId, settings?.mirrorCursor,
                if (alreadyRecovered) 0 else dao.checkingCount(mirrorId), alreadyRecovered)) {
            dao.mirrorCursor(mirrorId, 0L)
        }
        if (!alreadyRecovered) preferences.edit().putBoolean("mirror_checking_reindexed_v1", true).apply()
    }

    suspend fun retry() = app.transferLock.withLock {
        val destination = requireAccount()
        dao.retryBlocked(destination.chatId)
        dao.settings()?.mirrorId?.let { mirrorId ->
            dao.retryBlocked(mirrorId)
            if (dao.checkingCount(mirrorId) > 0) dao.mirrorCursor(mirrorId, 0L)
        }
        ReplicaWorker.schedule(app, destination.wifiOnly)
    }

    suspend fun requireAccount(): Destination {
        val current = app.catalog.destination() ?: throw ItemProblem("Connect a backup channel first.")
        if (!app.telegram.requireReady() || app.telegram.account().id != current.accountId) {
            throw ItemProblem("Reconnect the Telegram account that owns this backup.")
        }
        return current
    }

    suspend fun readableCopy(item: MediaItem, preferred: Long, excluding: Long? = null): RemoteCopy? {
        val locations = dao.confirmed(item.id).sortedBy { it.chatId != preferred }
        return locations.firstOrNull { it.chatId != excluding && document(item, it, retryUnknown = true) != null }
    }

    suspend fun <T> withOriginal(
        item: MediaItem, preferred: Long, onProgress: ((Float?) -> Unit)? = null, use: suspend (java.io.File) -> T,
    ): T {
        var lastTransferFailure: Exception? = null
        val locations = dao.confirmed(item.id).sortedBy { it.chatId != preferred }
        for (copy in locations) {
            val doc = document(item, copy) ?: continue
            var consuming = false
            try {
                return app.telegram.withTemporaryDocument(copy.chatId, doc.document.id, onProgress) {
                    consuming = true
                    use(it)
                }
            } catch (error: TelegramError) {
                if (consuming || error.rateLimited) throw error
                lastTransferFailure = error
            } catch (error: TimeoutCancellationException) {
                if (consuming) throw error
                lastTransferFailure = error
            } catch (error: ItemProblem) {
                if (consuming) throw error
                lastTransferFailure = error
            }
        }
        throw lastTransferFailure ?: ItemProblem("We couldn’t open a copy of this file in Telegram.")
    }

    suspend fun document(item: MediaItem, copy: RemoteCopy, retryUnknown: Boolean = false): TdApi.Document? {
        val id = copy.messageId ?: return null
        val message = try {
            app.telegram.message(copy.chatId, id)
        } catch (error: TelegramError) {
            if (retryUnknown || error.code !in listOf(400, 403, 404) || error.rateLimited) throw error
            // A chat lookup can fail before Telegram has loaded the channel.
            // Try the other copy without invalidating a confirmed backup.
            return null
        }
        val doc = matchingDocument(item, message)
        if (doc == null) dao.inaccessible(item.id, copy.chatId, id)
        return doc
    }

    suspend fun checkForTrash(item: MediaItem, destination: Destination): Boolean {
        val required = setOfNotNull(destination.chatId, dao.settings()?.mirrorId)
        val copies = dao.confirmed(item.id).associateBy { it.chatId }
        for (chatId in required) {
            app.telegram.validatedChat(chatId)
            val copy = copies[chatId] ?: return false
            if (document(item, copy) == null) return false
        }
        return true
    }

    suspend fun verifySample(): String = withContext(Dispatchers.IO) {
        val current = requireAccount()
        val settings = dao.settings() ?: ProtectionSettings()
        val sample = dao.verificationSample(current.chatId, settings.mirrorId)
            ?: throw ItemProblem("To run the test, save the same small file (20 MB or less) in each backup.")
        val copies = dao.confirmed(sample.id).associateBy { it.chatId }
        for (chatId in setOfNotNull(current.chatId, settings.mirrorId)) {
            app.telegram.validatedChat(chatId)
            val doc = document(sample, checkNotNull(copies[chatId]))
                ?: throw ItemProblem("We couldn’t get the test file from Telegram.")
            app.telegram.withTemporaryDocument(chatId, doc.document.id) { file ->
                val digest = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                if (hash != sample.sha256) throw ItemProblem("The test file doesn’t match the original. Keep your phone’s copy.")
            }
        }
        app.transferLock.withLock {
            if (app.catalog.destination()?.chatId == current.chatId && dao.settings()?.mirrorId == settings.mirrorId) {
                val live = dao.settings() ?: ProtectionSettings()
                dao.save(live.copy(verifiedAt = System.currentTimeMillis(), verifiedFilename = sample.filename))
            }
        }
        sample.filename
    }
}

internal fun matchingDocument(item: MediaItem, message: TdApi.Message?): TdApi.Document? {
    if (message == null || message.sendingState != null) return null
    val doc = (message.content as? TdApi.MessageDocument)?.document ?: return null
    val metadata = backupMetadata(message) ?: return null
    if (metadata.id != item.id || (item.sha256 != null && metadata.sha256 != item.sha256) ||
        doc.document.size != item.size) return null
    return doc
}
