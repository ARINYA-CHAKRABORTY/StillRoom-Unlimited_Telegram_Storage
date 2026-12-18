package com.pocketalbums.backup

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ThumbnailUtils
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Size
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import org.drinkless.tdlib.TdApi

// Only the visible remote page subscribes. A completed download stays open offline.
internal fun BackupApplication.internetChanges(): Flow<Boolean> = callbackFlow {
    val manager = getSystemService(ConnectivityManager::class.java)
    fun report() {
        val caps = manager.getNetworkCapabilities(manager.activeNetwork)
        trySend(caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
    }
    val observer = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = report()
        override fun onLost(network: Network) = report()
    }
    manager.registerDefaultNetworkCallback(observer)
    report()
    awaitClose { manager.unregisterNetworkCallback(observer) }
}.distinctUntilChanged()

internal suspend fun TelegramStorage.previewBitmap(document: TdApi.Document, timeout: Long): Bitmap? {
    val id = document.thumbnail?.file?.id
    if (id != null) {
        try {
            readThumbnail(id, timeout)?.let { return it }
        } catch (_: TimeoutCancellationException) {
            // History indexing can continue while preview repair retries later.
        } catch (error: TelegramError) {
            if (error.rateLimited) throw error
        } catch (_: IOException) {
        } catch (_: ItemProblem) {
        }
    }
    // A tiny inline image is preferable to no offline preview. Don't fetch originals here.
    if (id != null && timeout < 10_000) return null
    val bytes = document.minithumbnail?.data ?: return null
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
}

// Called on IO only after the user has opened an original. No additional download.
internal suspend fun BackupApplication.rememberPreview(item: MediaItem, original: File) {
    if (item.status != "SYNCED" || item.thumbnail?.let { File(it).length() > 0 } == true) return
    try {
        val size = Size(256, 256)
        val bitmap = when {
            item.mime.startsWith("image/") -> ThumbnailUtils.createImageThumbnail(original, size, null)
            item.mime.startsWith("video/") -> ThumbnailUtils.createVideoThumbnail(original, size, null)
            else -> return
        }
        catalog.setPreview(item.id, mediaLibrary.thumbnail(item.id, bitmap))
    } catch (error: CancellationException) {
        throw error
    } catch (_: IOException) {
        // Viewing an original must still work when Android can't create a preview.
    } catch (_: RuntimeException) {
        // Some codecs and damaged media cannot provide a frame.
    }
}

internal fun recoveryCursor(previous: Long, pageIds: List<Long>): Long? =
    pageIds.filter { it > 0 && (previous == 0L || it < previous) }.minOrNull()

