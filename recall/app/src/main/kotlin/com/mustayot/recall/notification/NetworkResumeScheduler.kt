package com.mustayot.recall.notification

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.mustayot.recall.AppContainer
import com.mustayot.recall.RecallApplication
import kotlinx.coroutines.CancellationException

/**
 * F4：把 `AudioCacheRepository.onNetworkAvailable()` 接到真实网络约束上。
 *
 * 用 WorkManager 一次性工作 + `NetworkType.CONNECTED`：设备恢复联网时由系统拉起，不在 UI 层做；
 * 唯一工作名 + `ExistingWorkPolicy.KEEP` 在调度层去重，进程内另有 [AudioCacheRepository] 的单飞，
 * 因此「重复触发」不会跑两趟 resume。
 *
 * 恢复闸门：`doWork` 先 [AppContainer.awaitDatabaseReady]，`Blocked` 时什么都不做、也不写库。
 */
class NetworkResumeWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? RecallApplication ?: return Result.success()
        return try {
            // 闸门 Blocked 会抛 DatabaseBlockedException：保留现场，不续跑、不写库。
            app.container.awaitDatabaseReady()
            app.container.audioCache.onNetworkAvailable()
            Result.success()
        } catch (e: AppContainer.DatabaseBlockedException) {
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.retry()
        }
    }
}

class NetworkResumeScheduler(private val context: Context) {

    fun enqueue() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<NetworkResumeWorker>()
            .setConstraints(constraints)
            .addTag(WORK_NAME)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    fun cancel() {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }

    companion object {
        const val WORK_NAME = "recall_network_resume"
    }
}
