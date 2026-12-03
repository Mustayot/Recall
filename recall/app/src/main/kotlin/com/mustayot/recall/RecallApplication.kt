package com.mustayot.recall

import android.app.Application
import android.util.Log
import com.mustayot.recall.notification.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 应用入口。
 *
 * R2-01 起，启动顺序被**强制**成：
 *  1. 构造容器（此时还没有任何数据库读）；
 *  2. 跑启动恢复（`ensureRecovered()`，幂等单飞），结果落成闸门；
 *  3. 只有闸门放行（`Ready`）才允许：通知渠道与提醒调度、下载任务续跑、以及 UI 读库
 *     （UI 由 `RecallStartupGate` 挡在闸门后面）。
 *
 * 闸门被阻断（`Blocked`）时**什么都不做**：不排提醒、不续跑下载、不写库，只留日志与界面提示。
 */
class RecallApplication : Application() {
    lateinit var container: AppContainer
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        NotificationHelper.ensureChannel(this)
        scope.launch {
            val gate = runCatching { container.ensureRecovered() }
                .onFailure { Log.e(TAG, "启动恢复失败：${it.message}", it) }
                .getOrElse {
                    AppContainer.RecoveryGate.Blocked(
                        com.mustayot.recall.data.backup.RecoveryOutcome.None,
                        "启动恢复异常：${it.message}",
                    )
                }
            Log.i(TAG, "启动恢复闸门：$gate")
            when (gate) {
                is AppContainer.RecoveryGate.Ready -> {
                    if (AudioFeatureGate.pronunciationEnabled) {
                        // 只有恢复完成才允许触碰数据库/媒体：续跑被意外中断的下载任务。
                        runCatching { container.audioCache.resumePendingDownloads() }
                            .onFailure { Log.w(TAG, "续跑下载任务失败：${it.message}", it) }
                        // F4：挂上「网络恢复 → 续跑 PENDING/DOWNLOADING」的真实入口（唯一工作，KEEP 去重）。
                        runCatching { container.networkResume.enqueue() }
                            .onFailure { Log.w(TAG, "注册网络恢复续跑失败：${it.message}", it) }
                    }
                    // Captures the device IANA time zone on first install only (contract §1).
                    runCatching { container.settings.current() }
                }
                is AppContainer.RecoveryGate.Blocked -> {
                    Log.e(TAG, "恢复被阻断，禁止写入：${gate.reason}")
                }
                AppContainer.RecoveryGate.Pending -> Unit
            }
        }
    }

    private companion object {
        const val TAG = "RecallApplication"
    }
}
