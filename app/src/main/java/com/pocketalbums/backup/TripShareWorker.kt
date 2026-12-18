package com.pocketalbums.backup

import android.content.Context
import androidx.work.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.drinkless.tdlib.TdApi

class TripShareWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val app = applicationContext as BackupApplication
    private val dao get() = app.database.trips()
    private val td get() = app.telegram

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        app.transferLock.withLock {
            val tripId = inputData.getString("trip") ?: return@withLock Result.failure()
            val trip = dao.trip(tripId) ?: return@withLock Result.success()
            val chatId = trip.chatId ?: return@withLock Result.success()
            val destination = app.catalog.destination() ?: return@withLock Result.success()
            val round = inputData.getInt("round", 0)
            val cooldown = destination.nextSendAt - System.currentTimeMillis()
            if (cooldown > GAP) return@withLock followUp(tripId, destination, cooldown, round)
            try {
                if (!td.requireReady() || td.account().id != destination.accountId) return@withLock Result.success()
                td.validateAppGroup(chatId, requireOwner = !trip.joined, fileGroup = trip.fileGroup)
                td.trackTripCopies(chatId)
                reconcile(tripId, chatId)
                for (copy in 1..6) {
                    val item = dao.next(tripId) ?: break
                    send(item, chatId, destination.chatId)
                }
                if (dao.next(tripId) != null) followUp(tripId, destination, 0, 0)
                else if (dao.checking(tripId).isNotEmpty() && round < 3)
                    followUp(tripId, destination, 5_000L shl round, round + 1)
                else Result.success()
            } catch (_: TimeoutCancellationException) {
                Result.retry()
            } catch (_: ItemProblem) {
                // Membership or availability can change. Leave the share queue intact.
                Result.success()
            } catch (error: TelegramError) {
                if (!error.rateLimited) return@withLock Result.retry()
                val now = System.currentTimeMillis()
                val wait = error.waitMillis.coerceAtMost(Long.MAX_VALUE - now)
                app.catalog.pace(now + wait)
                followUp(tripId, destination, wait, round)
            }
        }
    }

    private suspend fun send(item: TripItem, chatId: Long, preferred: Long) {
        val media = app.catalog.item(item.mediaId)
        val source = media?.let { app.protection.readableCopy(it, preferred, excluding = chatId) }
        val key = if (media != null && source != null) app.protection.document(media, source)?.document?.remote?.uniqueId
            else null
        if (source?.messageId == null || key.isNullOrBlank()) {
            dao.update(item.copy(state = "FAILED"))
            return
        }
        val wait = (app.catalog.destination()?.nextSendAt ?: 0) - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        app.catalog.pace(System.currentTimeMillis() + GAP)
        val pending = item.copy(state = "CHECKING", remoteKey = key, pendingId = null)
        dao.update(pending)
        try {
            val result = td.copyDocument(chatId, source.chatId, source.messageId, removeCaption = true)
            dao.update(when {
                result == null -> pending.copy(state = "FAILED")
                confirmedDocument(result, chatId) != null -> confirmed(pending, result)
                else -> {
                    val copied = result.content as? TdApi.MessageDocument
                    val copiedKey = copied?.document?.document?.remote?.uniqueId?.takeIf { it.isNotBlank() }
                    pending.copy(pendingId = result.id, remoteKey = copiedKey ?: key)
                }
            })
        } catch (e: TelegramError) {
            if (e.rateLimited) {
                dao.update(pending.copy(state = "QUEUED"))
                throw e
            }
            if (e.code in 400..499) dao.update(pending.copy(state = "FAILED")) else throw e
        } finally {
            app.catalog.pace(System.currentTimeMillis() + GAP)
        }
    }

    private suspend fun reconcile(tripId: String, chatId: Long) {
        val pending = dao.checking(tripId)
        if (pending.isEmpty()) return
        val recent = td.history(chatId, limit = 100)
        for (item in pending) {
            val key = item.remoteKey ?: continue
            val existing = recent.filter { it.isOutgoing && confirmedDocument(it, chatId)?.remote?.uniqueId == key }.singleOrNull()
            if (existing != null) {
                dao.update(confirmed(item, existing))
                continue
            }
            val temp = item.pendingId ?: continue
            val result = try {
                td.sendResult(chatId, temp)
            } catch (error: TelegramError) {
                if (!error.confirmedSendFailure) throw error
                dao.update(item.copy(state = if (error.rateLimited || error.code >= 500 || error.code < 0)
                    "QUEUED" else "FAILED", pendingId = null))
                if (error.rateLimited || error.code >= 500 || error.code < 0) throw error
                continue
            }
            // sendResult correlates the temporary ID with TDLib's successful send, even
            // when the copy has different file identifiers than the channel document.
            if (result != null && confirmedDocument(result, chatId) != null) {
                dao.update(confirmed(item, result))
            }
        }
    }

    private fun confirmedDocument(message: TdApi.Message, chatId: Long): TdApi.File? {
        if (message.chatId != chatId || message.sendingState != null) return null
        return (message.content as? TdApi.MessageDocument)?.document?.document
    }

    private fun confirmed(item: TripItem, message: TdApi.Message): TripItem {
        val file = (message.content as TdApi.MessageDocument).document.document
        return item.copy(state = "SHARED", pendingId = null, sharedMessageId = message.id,
            remoteKey = file.remote.uniqueId.takeIf { it.isNotBlank() } ?: item.remoteKey)
    }

    private fun followUp(tripId: String, destination: Destination, delay: Long, round: Int): Result {
        enqueue(app, tripId, destination.wifiOnly, ExistingWorkPolicy.APPEND_OR_REPLACE, delay, round).result.get()
        return Result.success()
    }

    companion object {
        private const val GAP = 1_300L
        private const val WORK_TAG = "trip-sharing"

        fun cancelForNetworkChange(context: Context) {
            WorkManager.getInstance(context).cancelAllWorkByTag(WORK_TAG)
        }

        fun schedule(context: Context, tripId: String, wifiOnly: Boolean) {
            enqueue(context, tripId, wifiOnly, ExistingWorkPolicy.KEEP)
        }

        fun onFileReady(context: Context, groupId: String, wifiOnly: Boolean) {
            enqueue(context, groupId, wifiOnly, ExistingWorkPolicy.APPEND_OR_REPLACE)
        }

        private fun enqueue(context: Context, tripId: String, wifiOnly: Boolean, policy: ExistingWorkPolicy,
            delay: Long = 0, round: Int = 0): Operation {
            val request = OneTimeWorkRequestBuilder<TripShareWorker>()
                .addTag(WORK_TAG)
                .setInputData(workDataOf("trip" to tripId, "round" to round))
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(
                    if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED,
                ).build()).build()
            return WorkManager.getInstance(context).enqueueUniqueWork("share-trip-$tripId", policy, request)
        }
    }
}
