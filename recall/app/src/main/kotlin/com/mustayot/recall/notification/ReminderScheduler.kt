package com.mustayot.recall.notification

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ListenableWorker
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.mustayot.recall.MainActivity
import com.mustayot.recall.R
import com.mustayot.recall.RecallApplication
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * Optional daily reminder. Deliberately approximate (WorkManager periodic work, no exact alarms, no
 * foreground service): the contract forbids exact-alarm permissions and guarantees nothing when the OS
 * forbids background work.
 */
class ReminderWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? RecallApplication ?: return Result.success()
        return reminderWorkResult(applicationContext, app.container)
    }
}

/**
 * R2 Final Patch F2：提醒任务必须在恢复屏障放行之后才能碰数据库。
 * Pending → 等 `awaitDatabaseReady()`；Blocked → 直接跳过本次（**禁止读写**），等下次进程/周期重来。
 */
internal suspend fun reminderWorkResult(
    context: Context,
    container: com.mustayot.recall.AppContainer,
): ListenableWorker.Result {
    val gate = container.gate
    if (gate is com.mustayot.recall.AppContainer.RecoveryGate.Blocked) {
        android.util.Log.w("ReminderWorker", "恢复被阻断，跳过提醒（禁止读写）：${gate.reason}")
        return ListenableWorker.Result.success()
    }
    // Pending 或 Ready：Pending 时这里会等待屏障放行；放行失败（Blocked）抛异常则跳过。
    val settings = try {
        container.awaitDatabaseReady()
        container.settings.current()
    } catch (e: Exception) {
        android.util.Log.w("ReminderWorker", "等待恢复屏障失败，跳过提醒：${e.message}")
        return ListenableWorker.Result.success()
    } ?: return ListenableWorker.Result.success()
    if (!settings.reminderEnabled) return ListenableWorker.Result.success()

    val metrics = runCatching { container.study.homeMetrics() }.getOrNull()
        ?: return ListenableWorker.Result.success()
    val due = metrics.dueReviews + metrics.dueLearning
    val total = due + metrics.newSensesAvailable
    if (total <= 0) return ListenableWorker.Result.success()

    NotificationHelper.show(context, due, metrics.newSensesAvailable)
    return ListenableWorker.Result.success()
}

object NotificationHelper {
    const val CHANNEL_ID = "recall_daily_reminder"
    private const val NOTIFICATION_ID = 1001

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "每日学习提醒",
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = "当今天还有需要学习的卡片时提醒一次"
        }
        manager.createNotificationChannel(channel)
    }

    fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    /**
     * Lint cannot see through [canPost] (it is a separate helper), but the permission is checked
     * immediately above and `notify` is additionally wrapped in runCatching, so a revoked permission
     * can never crash the app.
     */
    @android.annotation.SuppressLint("MissingPermission")
    fun show(context: Context, due: Int, newSenses: Int) {
        if (!canPost(context)) return
        ensureChannel(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = buildString {
            if (due > 0) append("待复习 $due 张")
            if (due > 0 && newSenses > 0) append(" · ")
            if (newSenses > 0) append("待学新词义 $newSenses 个")
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_recall)
            .setContentTitle("今天还有内容要复习")
            .setContentText(text)
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification) }
    }

    fun cancel(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID) }
    }
}

class ReminderScheduler(private val context: Context) {
    fun schedule(minuteOfDay: Int) {
        ensureChannel()
        val request = PeriodicWorkRequestBuilder<ReminderWorker>(1, TimeUnit.DAYS)
            .setInitialDelay(initialDelayMinutes(minuteOfDay), TimeUnit.MINUTES)
            .addTag(WORK_NAME)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }

    fun cancel() {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        NotificationHelper.cancel(context)
    }

    private fun ensureChannel() = NotificationHelper.ensureChannel(context)

    /** Minutes until the next occurrence of [minuteOfDay] in the device time zone. */
    internal fun initialDelayMinutes(minuteOfDay: Int, now: Calendar = Calendar.getInstance()): Long {
        val target = now.clone() as Calendar
        target.set(Calendar.HOUR_OF_DAY, minuteOfDay / 60)
        target.set(Calendar.MINUTE, minuteOfDay % 60)
        target.set(Calendar.SECOND, 0)
        target.set(Calendar.MILLISECOND, 0)
        if (!target.after(now)) target.add(Calendar.DAY_OF_YEAR, 1)
        return (target.timeInMillis - now.timeInMillis) / 60_000L
    }

    companion object {
        const val WORK_NAME = "recall_daily_reminder"
    }
}
