package com.pocketalbums.backup

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.ui.unit.dp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.room.withTransaction
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun requireDifferentApi(current: ApiCredentials?, next: ApiCredentials?) {
    if (next == null || next.id <= 0 || !next.hash.matches(Regex("[a-fA-F0-9]{32}")))
        throw ItemProblem("Enter a valid API ID and 32-character API hash.")
    if (current?.id == next.id && current.hash.equals(next.hash, ignoreCase = true))
        throw ItemProblem("You’re already using these app keys.")
}

internal fun requireBackupOwner(expected: Long?, actual: Long) {
    if (expected == null || expected != actual)
        throw ItemProblem("Sign in with the original Telegram account to resume this backup.")
}

internal suspend fun BackupApplication.switchApi(next: ApiCredentials?) = withContext(Dispatchers.IO) {
    requireDifferentApi(secrets.credentials(), next ?: publisherCredentials())
    if (!transferLock.tryLock()) throw ItemProblem("Wait for the current transfer to finish, then try again.")
    try {
        if (database.exports().active() != null) throw ItemProblem("Finish or cancel your ZIP export first.")
        if (catalog.active() != null) throw ItemProblem("Wait for Telegram to confirm the current upload.")
        requireBackupOwner(catalog.destination()?.accountId, telegram.account().id)
        // Persist the gate before logout so process death cannot expose the library to another account.
        withContext(NonCancellable) {
            secrets.changingApi(true)
            try {
                telegram.logOut()
            } catch (error: Exception) {
                if (telegram.authorization.value is org.drinkless.tdlib.TdApi.AuthorizationStateReady)
                    secrets.changingApi(false)
                throw error
            }
            secrets.saveCredentials(next)
            telegram.start()
        }
    } finally {
        transferLock.unlock()
    }
}

internal suspend fun BackupApplication.finishApiSwitch() = withContext(Dispatchers.IO) {
    val owner = catalog.destination()?.accountId
    val actual = telegram.account().id
    if (owner != actual) {
        withContext(NonCancellable) {
            telegram.logOut()
            telegram.start()
        }
    }
    requireBackupOwner(owner, actual)
    secrets.changingApi(false)
    BackupWork.scan(this@finishApiSwitch)
}

internal suspend fun BackupApplication.disconnectAndClear() = withContext(Dispatchers.IO) {
    if (!transferLock.tryLock()) throw ItemProblem("Please wait for the current transfer to finish.")
    try {
        if (database.exports().active() != null) throw ItemProblem("Finish or cancel the ZIP export first.")
        if (catalog.active() != null) throw ItemProblem("Wait for the current upload to be confirmed.")
        withContext(NonCancellable) {
            telegram.logOut()
            if (!getSystemService(ActivityManager::class.java).clearApplicationUserData())
                throw ItemProblem("Signed out. Clear StillRoom storage in Android Settings to finish.")
        }
    } finally {
        transferLock.unlock()
    }
}

private const val NAMES = "recovered-folder-names"
private val cloudFolder = Regex("(saf:)?cloud:[0-9a-f-]{36}")

internal fun isGeneratedFolder(label: String) =
    label == "Restored media" || label == "Restored files" ||
        Regex("Restored (media|files) [0-9a-f]{8}").matches(label)

// Old captions deliberately omit the path. Give each anonymous folder a stable, local name.
internal fun Context.restoredFolderName(key: String, label: String): String {
    getSharedPreferences(NAMES, Context.MODE_PRIVATE).getString(key, null)?.let { return it }
    if (!cloudFolder.matches(key) || !isGeneratedFolder(label)) return label
    val aliases = getSharedPreferences("folder-aliases", Context.MODE_PRIVATE)
    return synchronized(aliases) {
        aliases.getString(key, null) ?: run {
            val prefix = if (key.startsWith("saf:")) "Saved files" else "Saved photos"
            val next = aliases.getInt(prefix, 0) + 1
            val name = "$prefix $next"
            aliases.edit().putInt(prefix, next).putString(key, name).apply()
            name
        }
    }
}

private suspend fun BackupApplication.saveNames(target: Uri) {
    val ids = getSharedPreferences("backup-album-identifiers", Context.MODE_PRIVATE)
    val names = JSONObject()
    for (album in catalog.albums().first()) {
        val key = if (cloudFolder.matches(album.key)) album.key else {
            val uuid = ids.getString(album.key, null) ?: continue
            (if (album.key.startsWith("saf:")) "saf:cloud:" else "cloud:") + uuid
        }
        names.put(key, album.label)
    }
    require(names.length() > 0)
    val data = JSONObject().put("stillroomFolders", 1).put("names", names).toString().encodeToByteArray()
    require(data.size <= 1024 * 1024)
    checkNotNull(contentResolver.openOutputStream(target, "wt")).use { it.write(data) }
}

private suspend fun BackupApplication.loadNames(source: Uri) {
    val bytes = ByteArray(1024 * 1024 + 1)
    var count = 0
    checkNotNull(contentResolver.openInputStream(source)).use { input ->
        while (count < bytes.size) {
            val read = input.read(bytes, count, bytes.size - count)
            if (read <= 0) break
            count += read
        }
    }
    require(count in 1 until bytes.size)
    val json = JSONObject(bytes.decodeToString(0, count))
    require(json.getInt("stillroomFolders") == 1)
    val names = json.getJSONObject("names")
    require(names.length() in 1..5000)
    val labels = names.keys().asSequence().associateWith { key ->
        require(cloudFolder.matches(key) && UUID.fromString(key.substringAfterLast(':')).toString() == key.substringAfterLast(':'))
        names.getString(key).also { require(it.isNotBlank() && it.length <= 512 && it.none(Char::isISOControl)) }
    }
    applyFolderNames(labels)
}

internal suspend fun BackupApplication.applyFolderNames(labels: Map<String, String>) = withContext(Dispatchers.IO) {
    require(labels.keys.all(cloudFolder::matches))
    transferLock.withLock {
        val prefs = getSharedPreferences(NAMES, Context.MODE_PRIVATE).edit()
        labels.forEach { (key, name) -> prefs.putString(key, name) }
        check(prefs.commit())
        database.withTransaction {
            labels.forEach { (key, name) ->
                catalog.relabelFolder(key, name)
                catalog.relabelItems(key, name)
            }
        }
    }
}

internal data class PreviewUsage(val bytes: Long, val count: Int) {
    fun estimates(): List<Pair<Int, Long>> {
        val average = if (count > 0 && bytes > 0) bytes.toDouble() / count else 10_000.0
        return listOf(10, 100, 500, 1_000, 10_000, 25_000).map { it to (average * it).toLong() }
    }
}

@Composable
internal fun AccountTools(app: BackupApplication, busy: Boolean, reset: () -> Unit) {
    val scope = rememberCoroutineScope()
    var confirm by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val prefs = remember { app.getSharedPreferences("previews", Context.MODE_PRIVATE) }
    var compact by remember { mutableStateOf(prefs.getBoolean("compact", false)) }
    var confirmSaver by remember { mutableStateOf(false) }
    val usage by produceState<PreviewUsage?>(null) {
        value = withContext(Dispatchers.IO) {
            var bytes = 0L
            var count = 0
            File(app.noBackupFilesDir, "thumbnails").listFiles()?.forEach { file ->
                if (file.extension == "webp") {
                    val size = file.length()
                    if (size > 0) { bytes += size; count++ }
                }
            }
            PreviewUsage(bytes, count)
        }
    }
    fun handle(uri: Uri?, importing: Boolean) {
        if (uri == null) return
        scope.launch {
            message = try {
                withContext(Dispatchers.IO) { if (importing) app.loadNames(uri) else app.saveNames(uri) }
                if (importing) "We put the saved names back on matching folders." else "Folder names saved. Keep this file private."
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { "Couldn’t read or save folder names. Check the file and try again." }
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { handle(it, false) }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { handle(it, true) }
    fun repair(showMessage: Boolean = true) {
        scope.launch {
            app.catalog.destination()?.let {
                PreviewRepair.schedule(app, it.wifiOnly, true)
                if (showMessage) message = if (it.wifiOnly) "We’ll look for missing previews on Wi-Fi." else "We’ll look for missing previews when you’re online."
            }
        }
    }
    val health = remember { app.getSharedPreferences("telegram-health", Context.MODE_PRIVATE) }
    health.getString("event", null)?.let {
        val date = java.text.DateFormat.getDateTimeInstance().format(java.util.Date(health.getLong("time", 0)))
        val reason = when (it) {
            "Rate limit" -> "Telegram asked us to wait."
            "API credentials rejected" -> "Telegram didn’t accept the app keys."
            else -> "Telegram couldn’t confirm your sign-in."
        }
        Text("Last problem · $date\n$reason", style = MaterialTheme.typography.bodySmall)
    }
    val destination by remember(app) { app.catalog.destinationFlow() }.collectAsState(null)
    Text("Offline previews", style = MaterialTheme.typography.titleMedium)
    val numbers = remember { java.text.NumberFormat.getIntegerInstance() }
    val stats = usage
    val estimates = remember(stats) { stats?.estimates().orEmpty() }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(when {
            stats == null -> "Checking space…"
            stats.count == 0 -> "Example based on 10 KB per preview."
            else -> "${numbers.format(stats.count)} previews use ${android.text.format.Formatter.formatShortFileSize(app, stats.bytes)} on this phone."
        }, style = MaterialTheme.typography.bodySmall)
        if (stats != null) {
            StorageDetails(app, stats.bytes)
            Surface(shape = PanelShape, color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Previews", style = MaterialTheme.typography.labelLarge)
                        Text("Estimated space", style = MaterialTheme.typography.labelLarge)
                    }
                    HairlineDivider()
                    estimates.forEach { (amount, bytes) ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(numbers.format(amount), style = MaterialTheme.typography.bodySmall)
                            Text(android.text.format.Formatter.formatFileSize(app, bytes),
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
    fun changeSaver(enabled: Boolean) {
        compact = enabled
        prefs.edit().putBoolean("compact", enabled).apply()
        repair(showMessage = false)
    }
    if (confirmSaver) StillRoomDialog(
        onDismissRequest = { confirmSaver = false },
        title = { Text("Turn on storage saver?") },
        text = { Text("Small pictures you see offline may look less sharp. Your original photos and videos stay the same.\n\nTurning this off later won’t sharpen previews that were already made smaller.") },
        dismissButton = { TextButton(onClick = { confirmSaver = false }) { Text("Cancel") } },
        confirmButton = { TextButton(enabled = !busy, onClick = {
            confirmSaver = false
            changeSaver(true)
        }) { Text("Turn on") } },
    )
    OutlinedButton(onClick = {
        if (compact) changeSaver(false) else confirmSaver = true
    }, enabled = !busy, shape = ButtonShape, modifier = Modifier.fillMaxWidth()) {
        Text(if (compact) "Turn off storage saver" else "Turn on storage saver")
    }
    TextButton(contentPadding = PaddingValues(0.dp), onClick = { repair() }, enabled = !busy) { Text("Get missing previews") }
    TextButton(contentPadding = PaddingValues(0.dp), enabled = !busy && destination != null && destination?.restoreCursor == null, onClick = {
        val current = destination ?: return@TextButton
        scope.launch {
            app.catalog.requestRecovery(current.chatId)
            BackupWork.drain(app, current.wifiOnly)
            message = "Looking for missing photos and files in Telegram. Your saved copies stay safe."
        }
    }) { Text(if (destination?.restoreCursor != null) "Getting your files back…" else "Find missing photos and files") }
    Text("Keep your folder names", style = MaterialTheme.typography.titleMedium)
    Text("Before you switch phones or clear app data, save this file somewhere safe. After you sign in again, open it here to get your folder names back. It has no photos.", style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { save.launch("StillRoom-folders.json") }, enabled = !busy, shape = ButtonShape) { Text("Save folder names") }
    TextButton(contentPadding = PaddingValues(0.dp), onClick = { load.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) }, enabled = !busy) { Text("Open saved folder names") }
    if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodySmall)
    TextButton(contentPadding = PaddingValues(0.dp), onClick = { confirm = true }, enabled = !busy) { Text("Sign out and clear app data", color = IosRed) }
    if (confirm) StillRoomDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Sign out of StillRoom?") },
        text = { Text("This removes your settings, sign-in details, previews and private trip lists from this phone. Unfinished backups stop and may be lost. Your phone’s photos and copies already in Telegram stay safe. Save your folder names first.") },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        confirmButton = { TextButton(onClick = { confirm = false; reset() }) { Text("Sign out and clear", color = IosRed) } }
    )
}

@Composable
private fun StorageDetails(app: BackupApplication, previews: Long) {
    var expanded by remember { mutableStateOf(false) }
    TextButton(contentPadding = PaddingValues(0.dp), onClick = { expanded = !expanded }) {
        Text(if (expanded) "Hide storage details" else "What else uses space?")
    }
    if (!expanded) return
    val sizes by produceState<Map<String, Long>?>(null, previews) {
        value = withContext(Dispatchers.IO) {
            val totals = runCatching {
                app.getSystemService(android.app.usage.StorageStatsManager::class.java)
                    .queryStatsForUid(android.os.storage.StorageManager.UUID_DEFAULT, android.os.Process.myUid())
            }.getOrNull()
            fun bytes(dir: File) = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val root = app.noBackupFilesDir
            val telegramDb = File(root, "telegram/db")
            val temporaryPreviews = File(telegramDb, "thumbnails")
            val records = telegramDb.walkTopDown().onEnter { it != temporaryPreviews }
                .filter { it.isFile }.sumOf { it.length() }
            val categories = linkedMapOf(
                "Offline previews" to previews,
                "Telegram database" to records,
                "Temporary Telegram previews" to bytes(temporaryPreviews),
                "Telegram files" to bytes(File(root, "telegram/files")),
                "Photo and folder lists" to bytes(app.getDatabasePath("catalog").parentFile!!),
                "Backups and ZIPs in progress" to (bytes(File(root, "staging")) + bytes(File(root, "export"))),
            )
            if (totals != null) {
                categories["Cache"] = totals.cacheBytes
                categories["Other data and disk space used"] = (totals.dataBytes - categories.values.sum()).coerceAtLeast(0)
                categories["App and libraries"] = totals.appBytes
                categories["Total on phone"] = totals.appBytes + totals.dataBytes
            } else categories["Cache"] = bytes(app.cacheDir)
            categories
        }
    }
    val details = sizes
    if (details == null) Text("Checking space…") else {
        details.forEach { (label, size) ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                Text(android.text.format.Formatter.formatShortFileSize(app, size), style = MaterialTheme.typography.bodySmall)
            }
        }
        Text("Approximate sizes. Android also counts space used to store each small file.",
            style = MaterialTheme.typography.bodySmall)
    }
}
