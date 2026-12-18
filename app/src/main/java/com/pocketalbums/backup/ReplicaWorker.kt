package com.pocketalbums.backup

import android.content.Context
import androidx.room.withTransaction
import androidx.work.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.TdApi

private val confirmationDelays = longArrayOf(5_000, 15_000, 30_000)
internal const val MIRROR_YIELD_MS = 5_000L
private const val MAX_CHECKING = 12
private const val MAX_SEARCHES_PER_RUN = 12
internal data class ActiveChannelCopy(val chatId: Long, val filename: String)

internal fun replicaContinuationDelay(hasBacklog: Boolean, hasUnconfirmed: Boolean, confirmationRound: Int): Long? =
    when {
        hasBacklog -> 0
        hasUnconfirmed -> confirmationDelays.getOrNull(confirmationRound)
        else -> null
    }

internal fun replicaScheduleDelay(
    hasBacklog: Boolean,
    hasUnconfirmed: Boolean,
    confirmationRound: Int,
    mainHasPendingWork: Boolean,
    pacingWaitMs: Long = 0L,
): Long? {
    val base = replicaContinuationDelay(hasBacklog, hasUnconfirmed, confirmationRound) ?: return null
    val yieldAdjusted = if (base == 0L && mainHasPendingWork) MIRROR_YIELD_MS else base
    return maxOf(yieldAdjusted, pacingWaitMs)
}

internal fun shouldResetMirrorCursorForRecovery(
    mirrorId: Long?,
    mirrorCursor: Long?,
    checkingCount: Int,
    alreadyRecovered: Boolean,
): Boolean = !alreadyRecovered && mirrorId != null && mirrorCursor == null && checkingCount > 24

class ReplicaWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    private val app get() = applicationContext as BackupApplication
    private val dao get() = app.database.protection()
    private val td get() = app.telegram

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        app.transferLock.withLock {
            val destination = app.catalog.destination() ?: return@withLock Result.success()
            val confirmationRound = inputData.getInt("confirmationRound", 0)
            if (destination.restoreCursor != null) return@withLock Result.success()
            val mirror = dao.settings()?.mirrorId?.takeUnless { app.protection.mirrorPaused.value }
            if (mirror == null && dao.next(destination.chatId) == null && !dao.hasChecking(destination.chatId)) {
                return@withLock Result.success()
            }
            val targets = setOfNotNull(destination.chatId, mirror)
            try {
                if (!td.requireReady() || td.account().id != destination.accountId) return@withLock Result.success()
                if (mirror != null) app.protection.prepareMirrorRecovery(mirror)
                var hasBacklog = false
                var hasUnconfirmed = false
                var pacingWait = 0L
                for (target in targets) {
                    val cursor = dao.settings()?.takeIf { it.mirrorId == target }?.mirrorCursor
                    if (cursor == null && dao.next(target) == null && !dao.hasChecking(target)) continue
                    try {
                        td.validatedChat(target)
                    } catch (_: ItemProblem) {
                        continue
                    } catch (error: TelegramError) {
                        if (!error.rateLimited && error.code in listOf(400, 403, 404)) continue
                        throw error
                    }
                    var justFinishedFullIndex = false
                    if (cursor != null) {
                        if (!indexExisting(target, cursor, destination.chatId)) {
                            hasBacklog = true
                            continue
                        }
                        justFinishedFullIndex = true
                    }
                    if (reconcile(target, destination.chatId, skipSearch = justFinishedFullIndex)) {
                        hasBacklog = true
                    }
                    val wait = (app.catalog.destination()?.nextSendAt ?: 0L) - System.currentTimeMillis()
                    if (wait > COPY_GAP_MS) {
                        pacingWait = maxOf(pacingWait, wait)
                    } else if (target != mirror || canCopyToMirror()) {
                        var copied = false
                        for (position in 1..6) {
                            if (target == mirror && !canCopyToMirror()) break
                            if (dao.checkingCount(target) >= MAX_CHECKING) break
                            val item = dao.next(target) ?: break
                            copy(item, destination, target)
                            copied = true
                        }
                        if (copied && dao.hasChecking(target)) {
                            if (reconcile(target, destination.chatId, skipSearch = false)) {
                                hasBacklog = true
                            }
                        }
                    }
                    hasBacklog = hasBacklog || dao.next(target) != null
                    hasUnconfirmed = hasUnconfirmed || dao.hasChecking(target)
                }
                val mainHasPendingWork = app.catalog.active() != null || app.catalog.oldest() != null
                val delay = replicaScheduleDelay(hasBacklog, hasUnconfirmed, confirmationRound,
                    mainHasPendingWork, pacingWait)
                if (delay == null) Result.success()
                else continueWork(destination, delay, if (hasBacklog) 0 else confirmationRound + 1)
            } catch (_: TimeoutCancellationException) {
                Result.retry()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: TelegramError) {
                if (!error.rateLimited) return@withLock Result.retry()
                val now = System.currentTimeMillis()
                val deadline = now + error.waitMillis.coerceAtMost(Long.MAX_VALUE - now)
                app.catalog.pace(maxOf(app.catalog.destination()?.nextSendAt ?: 0, deadline))
                continueWork(destination, deadline - now, confirmationRound)
            }
        }
    }

    private suspend fun canCopyToMirror(): Boolean =
        !app.protection.mirrorPaused.value && app.catalog.active() == null

    private fun continueWork(destination: Destination, delay: Long, confirmationRound: Int): Result {
        enqueue(applicationContext, destination.wifiOnly, ExistingWorkPolicy.APPEND_OR_REPLACE,
            delay, confirmationRound).result.get()
        return Result.success()
    }

    private suspend fun indexExisting(target: Long, start: Long, primary: Long): Boolean {
        var cursor = start
        repeat(15) {
            val raw = td.history(target, before = cursor, limit = 100)
                .filter { cursor == 0L || it.id < cursor }
            if (raw.isEmpty()) {
                dao.mirrorCursor(target, null)
                return true
            }
            for (message in raw) {
                if (message.sendingState != null) continue
                val metadata = backupMetadata(message) ?: continue
                val item = app.catalog.item(metadata.id) ?: continue
                confirm(item, target, primary, message)
            }
            cursor = raw.minOf { it.id }
            dao.mirrorCursor(target, cursor)
        }
        return false
    }

    private suspend fun copy(item: MediaItem, destination: Destination, target: Long) {
        val sources = dao.confirmed(item.id).filter { it.chatId != target }
            .sortedBy { it.chatId != destination.chatId }
        var problem = "No accessible source copy."
        for (source in sources) {
            val sourceId = source.messageId ?: continue
            if (app.protection.document(item, source) == null) continue
            val wait = (app.catalog.destination()?.nextSendAt ?: 0) - System.currentTimeMillis()
            if (wait > 0) delay(wait)
            val pending = RemoteCopy(item.id, target, null, "CHECKING")
            dao.put(pending)
            val message = try {
                copyWithPacing(target, source.chatId, sourceId, item.filename)
            } catch (error: TelegramError) {
                if (error.rateLimited) {
                    dao.clearAttempt(item.id, target)
                    throw error
                }
                if (error.code in 400..499) {
                    dao.clearAttempt(item.id, target)
                    problem = "Telegram rejected the copy (${error.code})."
                    continue
                }
                throw error
            }
            if (message == null) {
                dao.clearAttempt(item.id, target)
                problem = "Telegram could not copy the document."
                continue
            }
            if (!confirm(item, target, destination.chatId, message)) {
                val state = if (message.sendingState != null) "CHECKING" else "BLOCKED"
                dao.put(pending.copy(messageId = message.id, state = state,
                    problem = if (state == "BLOCKED") "The copied document did not match the original." else null))
            }
            return
        }
        if (target == destination.chatId && item.sourceUri != null && originalIsReadable(item)) {
            app.database.withTransaction {
                dao.clearAttempt(item.id, target)
                app.catalog.requeueOriginal(item.id)
            }
            BackupWork.drain(app, destination.wifiOnly)
        } else {
            dao.put(RemoteCopy(item.id, target, null, "BLOCKED", problem))
        }
    }

    private suspend fun copyWithPacing(target: Long, source: Long, messageId: Long, filename: String): TdApi.Message? {
        app.catalog.pace(System.currentTimeMillis() + COPY_GAP_MS)
        app.activeChannelCopy.value = ActiveChannelCopy(target, filename)
        try {
            return td.copyDocument(target, source, messageId)
        } finally {
            app.activeChannelCopy.value = null
            app.catalog.pace(System.currentTimeMillis() + COPY_GAP_MS)
        }
    }

    private fun originalIsReadable(item: MediaItem): Boolean =
        app.mediaLibrary.currentRevision(item) == item.revision && item.revision != null

    private suspend fun reconcile(target: Long, primary: Long, skipSearch: Boolean): Boolean {
        if (!dao.hasChecking(target)) return false
        val recent = td.history(target, limit = 100).mapNotNull { message ->
            backupMetadata(message)?.id?.let { it to message }
        }.groupBy({ it.first }, { it.second })
        val local = td.cachedHistory(target, limit = 100).mapNotNull { message ->
            backupMetadata(message)?.id?.let { it to message }
        }.groupBy({ it.first }, { it.second })

        var afterMediaId = ""
        var processed = 0
        var searches = 0
        var moreWork = false
        val limit = if (skipSearch) 1_500 else 200

        while (processed < limit) {
            val page = dao.checkingAfter(target, afterMediaId, 100)
            if (page.isEmpty()) break
            for (attempt in page) {
                afterMediaId = attempt.mediaId
                processed++
                val item = app.catalog.item(attempt.mediaId)
                if (item == null) {
                    dao.clearAttempt(attempt.mediaId, target)
                    continue
                }
                val recentCopy = recent[item.id]?.firstOrNull { matchingDocument(item, it) != null }
                if (recentCopy != null && confirm(item, target, primary, recentCopy)) continue

                val localMsg = local[item.id]?.firstOrNull() ?: recent[item.id]?.firstOrNull { it.sendingState != null }
                if (localMsg != null && localMsg.sendingState == null && matchingDocument(item, localMsg) != null &&
                    confirm(item, target, primary, localMsg)) {
                    continue
                }
                if (localMsg?.sendingState is TdApi.MessageSendingStateFailed) {
                    val state = localMsg.sendingState as TdApi.MessageSendingStateFailed
                    val err = TelegramError(state.error.code, state.error.message, state.retryAfter,
                        confirmedSendFailure = true)
                    if (err.rateLimited || err.code < 0 || err.code >= 500) {
                        dao.clearAttempt(item.id, target)
                        throw err
                    }
                    dao.put(attempt.copy(state = "BLOCKED", problem = "Telegram rejected the copy (${err.code})."))
                    continue
                }

                val pending = attempt.messageId
                    ?: recent[item.id]?.firstOrNull { it.sendingState != null }?.id
                    ?: localMsg?.takeIf { it.sendingState != null }?.id

                if (pending == null) {
                    if (skipSearch) {
                        dao.clearAttempt(item.id, target)
                    } else if (searches < MAX_SEARCHES_PER_RUN) {
                        searches++
                        val found = td.findDocumentCopies(target, item.id)
                            .firstOrNull { matchingDocument(item, it) != null }
                        if (found != null) confirm(item, target, primary, found)
                        else dao.clearAttempt(item.id, target)
                    } else {
                        moreWork = true
                    }
                    continue
                }

                val message = try {
                    td.sendResult(target, pending)
                } catch (error: TelegramError) {
                    // A failed lookup alone does not tell us whether Telegram accepted the copy.
                    if (!error.confirmedSendFailure) throw error
                    if (error.rateLimited || error.code < 0 || error.code >= 500) {
                        dao.clearAttempt(item.id, target)
                        throw error
                    }
                    dao.put(attempt.copy(state = "BLOCKED", problem = "Telegram rejected the copy (${error.code})."))
                    continue
                }

                if (message == null) {
                    if (skipSearch) {
                        dao.clearAttempt(item.id, target)
                    } else if (searches < MAX_SEARCHES_PER_RUN) {
                        searches++
                        val found = td.findDocumentCopies(target, item.id)
                            .firstOrNull { matchingDocument(item, it) != null }
                        if (found != null) confirm(item, target, primary, found)
                        else dao.clearAttempt(item.id, target)
                    } else {
                        moreWork = true
                    }
                } else if (message.sendingState != null) {
                    if (attempt.messageId == null) dao.put(attempt.copy(messageId = message.id))
                } else if (!confirm(item, target, primary, message)) {
                    dao.put(attempt.copy(messageId = message.id, state = "BLOCKED",
                        problem = "The copied document did not match the original."))
                }
            }
            if (processed >= limit && dao.checkingAfter(target, afterMediaId, 1).isNotEmpty()) {
                moreWork = true
                break
            }
        }
        return moreWork
    }

    private suspend fun confirm(item: MediaItem, target: Long, primary: Long, message: TdApi.Message): Boolean {
        if (message.chatId != target) return false
        val doc = matchingDocument(item, message) ?: return false
        app.database.withTransaction {
            dao.put(RemoteCopy(item.id, target, message.id, "CONFIRMED"))
            if (target == primary) {
                app.catalog.update(item.copy(messageId = message.id, fileId = doc.document.id,
                    confirmedAt = System.currentTimeMillis()))
            }
        }
        return true
    }

    companion object {
        private const val WORK_NAME = "cloud-replication-v2"
        private const val OLD_WORK_NAME = "cloud-replication"
        private const val COPY_GAP_MS = 1_300L

        fun cancelForNetworkChange(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(OLD_WORK_NAME)
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }

        fun schedule(context: Context, wifiOnly: Boolean) {
            WorkManager.getInstance(context).cancelUniqueWork(OLD_WORK_NAME)
            enqueue(context, wifiOnly, ExistingWorkPolicy.KEEP)
        }

        fun resume(context: Context, wifiOnly: Boolean) {
            enqueue(context, wifiOnly, ExistingWorkPolicy.APPEND_OR_REPLACE)
        }

        private fun enqueue(
            context: Context, wifiOnly: Boolean, policy: ExistingWorkPolicy,
            delay: Long = 0, confirmationRound: Int = 0,
        ): Operation {
            val work = OneTimeWorkRequestBuilder<ReplicaWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(
                    if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED,
                ).build())
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setInputData(workDataOf("confirmationRound" to confirmationRound))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()
            return WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, policy, work)
        }
    }
}
