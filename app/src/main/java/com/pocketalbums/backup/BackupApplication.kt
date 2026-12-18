package com.pocketalbums.backup

import android.app.Application
import android.content.Context
import android.content.ContentResolver
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Size
import androidx.room.Room
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.key.Keyer
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.Options
import java.security.KeyStore
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Dispatchers

class BackupApplication : Application() {
    val database by lazy { Room.databaseBuilder(this, BackupDatabase::class.java, "pocket-albums.db").build() }
    val catalog by lazy { database.catalog() }
    val secrets by lazy { DeviceSecrets(this) }
    val telegram by lazy { TelegramStorage(this, secrets) }
    val mediaLibrary by lazy { MediaLibrary(this, database) }
    internal val folderThumbnails by lazy {
        ImageLoader.Builder(this)
            .memoryCache { MemoryCache.Builder().maxSizeBytes(minOf(24L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 16)).build() }
            .memoryCachePolicy(CachePolicy.ENABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .networkCachePolicy(CachePolicy.DISABLED)
            .fetcherCoroutineContext(Dispatchers.IO)
            .decoderCoroutineContext(Dispatchers.IO)
            .components {
                add(FolderThumbnailFetcher.Factory(contentResolver))
                add(object : Keyer<FolderPreviewEntry> {
                    override fun key(data: FolderPreviewEntry, options: Options) = data.dateModified?.let { "${data.uri}:$it" }
                })
            }.build()
    }
    val transferLock = Mutex()
    internal val activeChannelCopy = MutableStateFlow<ActiveChannelCopy?>(null)
    internal val scanIssue = MutableStateFlow<String?>(null)
    val exportLock = Mutex()
    val exports by lazy { ExportQueue(this) }
    val protection by lazy { ChannelProtection(this) }
}

private class FolderThumbnailFetcher(private val resolver: ContentResolver, private val uri: Uri) : Fetcher {
    override suspend fun fetch() = ImageFetchResult(
        image = resolver.loadThumbnail(uri, Size(256, 256), null).asImage(),
        isSampled = true, dataSource = DataSource.DISK,
    )

    class Factory(private val resolver: ContentResolver) : Fetcher.Factory<FolderPreviewEntry> {
        override fun create(data: FolderPreviewEntry, options: Options, imageLoader: ImageLoader) =
            FolderThumbnailFetcher(resolver, data.uri)
    }
}

internal fun publisherCredentials(): ApiCredentials? =
    if (BuildConfig.TELEGRAM_API_ID > 0 && BuildConfig.TELEGRAM_API_HASH.isNotEmpty())
        ApiCredentials(BuildConfig.TELEGRAM_API_ID, BuildConfig.TELEGRAM_API_HASH) else null

data class ApiCredentials(val id: Int, val hash: String)

class DeviceSecrets(private val context: Context) {
    private val storage = context.getSharedPreferences("device-key-material", Context.MODE_PRIVATE)
    private val keyStore by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    private val switching = MutableStateFlow(storage.getBoolean("changing-api", false))
    internal val changingApi: kotlinx.coroutines.flow.StateFlow<Boolean> get() = switching

    @Synchronized
    internal fun changingApi(value: Boolean) {
        check(storage.edit().putBoolean("changing-api", value).commit())
        switching.value = value
    }

    @Synchronized
    fun credentials(): ApiCredentials? {
        if (storage.getBoolean("publisher", !storage.contains("telegram-api") && java.io.File(context.noBackupFilesDir, "telegram/db").exists())) return publisherCredentials()
        val stored = try {
            read("telegram-api")?.decodeToString()?.split(':', limit = 2)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null
        val id = stored.firstOrNull()?.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val hash = stored.getOrNull(1)?.takeIf { it.matches(Regex("[0-9a-fA-F]{32}")) } ?: return null
        return ApiCredentials(id, hash)
    }

    @Synchronized
    fun saveCredentials(credentials: ApiCredentials?) {
        if (credentials == null) {
            check(publisherCredentials() != null)
            check(storage.edit().remove("telegram-api").putBoolean("publisher", true).commit())
            return
        }
        check(credentials.id > 0 && credentials.hash.matches(Regex("[a-fA-F0-9]{32}")))
        write("telegram-api", "${credentials.id}:${credentials.hash}".encodeToByteArray())
    }

    @Synchronized
    fun databaseKey(): ByteArray {
        val saved = try {
            read("telegram-db")
        } catch (_: GeneralSecurityException) {
            throw ItemProblem("StillRoom could not unlock the Telegram session on this device.")
        } catch (_: IllegalArgumentException) {
            throw ItemProblem("StillRoom could not unlock the Telegram session on this device.")
        }
        if (saved != null && saved.size != 32) throw ItemProblem("StillRoom could not unlock the Telegram session on this device.")
        return saved ?: ByteArray(32).also {
            SecureRandom().nextBytes(it)
            write("telegram-db", it)
        }
    }

    private fun key(): SecretKey {
        val alias = "pocket-albums-v1"
        (keyStore.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }

    private fun write(name: String, bytes: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val data = cipher.iv + cipher.doFinal(bytes)
        val editor = storage.edit().putString(name, Base64.encodeToString(data, Base64.NO_WRAP))
        if (name == "telegram-api") editor.putBoolean("publisher", false)
        check(editor.commit()) {
            "Could not save the encrypted device settings"
        }
    }

    private fun read(name: String): ByteArray? {
        val text = storage.getString(name, null) ?: return null
        val data = Base64.decode(text, Base64.NO_WRAP)
        require(data.size >= 28)
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOfRange(0, 12)))
            doFinal(data.copyOfRange(12, data.size))
        }
    }
}
