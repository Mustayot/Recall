package com.mustayot.recall.data.backup

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.mustayot.recall.AppContainer
import com.mustayot.recall.RecallApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.TimeUnit

/** One immutable file per preview. Publish first, then retire superseded snapshots. */
internal class AutoBackupStore(private val root: File) {
    private val pattern = Regex("""\d{4}-\d{2}-\d{2}-[a-f0-9-]{36}\.zip""")

    fun list(): List<File> = root.listFiles().orEmpty()
        .filter { it.isFile && pattern.matches(it.name) }
        .sortedWith(compareByDescending<File> { it.name.take(10) }.thenByDescending { it.lastModified() })

    suspend fun publish(day: LocalDate, writeVerified: suspend (File) -> Unit) {
        check(root.isDirectory || root.mkdirs())
        val partial = root.resolve("pending.part")
        try {
            writeVerified(partial)
            currentCoroutineContext().ensureActive()
            val target = root.resolve("$day-${UUID.randomUUID()}.zip")
            Files.move(partial.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            val keep = list().filterNot { it.name.startsWith("$day-") }.distinctBy { it.name.take(10) }.take(6)
            list().filter { it != target && it !in keep }.forEach { it.delete() }
        } finally {
            partial.delete()
        }
    }
}

internal class AutoBackups(private val context: Context) {
    private val prefs = context.getSharedPreferences("automatic-backups", Context.MODE_PRIVATE)
    private val store = AutoBackupStore(File(context.noBackupFilesDir, "daily"))
    val lock = Mutex()
    val enabled = MutableStateFlow(prefs.getBoolean("enabled", true))
    val files = MutableStateFlow(store.list())
    val failed = MutableStateFlow(prefs.getBoolean("failed", false))

    fun toggle() {
        enabled.value = !enabled.value
        prefs.edit().putBoolean("enabled", enabled.value).apply()
        if (enabled.value) schedule()
    }

    fun schedule() {
        if (!enabled.value) return
        try {
            val request = OneTimeWorkRequestBuilder<AutoBackupWorker>()
                .setConstraints(Constraints.Builder().setRequiresStorageNotLow(true).build())
                .setInitialDelay(10, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("recall-daily-backup", ExistingWorkPolicy.KEEP, request)
        } catch (e: IllegalStateException) {
            recordFailure(true)
        }
    }

    fun recordFailure(value: Boolean) {
        failed.value = value
        prefs.edit().putBoolean("failed", value).apply()
    }

    suspend fun save(container: AppContainer) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!enabled.value) return@withLock
            val repo = container.backup
            val zone = ZoneId.systemDefault()
            store.publish(LocalDate.now(zone)) { file ->
                file.outputStream().buffered().use { repo.export(it, zone.id) }
                currentCoroutineContext().ensureActive()
                check(repo.verify { file.inputStream() } is RestoreResult.Verified)
                if (!enabled.value) throw CancellationException("Automatic backup disabled")
            }
            files.value = store.list()
            recordFailure(false)
        }
    }
}

class AutoBackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val container = (applicationContext as RecallApplication).container
        val backups = container.autoBackups
        if (!backups.enabled.value) return Result.success()
        return try {
            container.awaitDatabaseReady()
            backups.save(container)
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            backups.recordFailure(true)
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }
}
