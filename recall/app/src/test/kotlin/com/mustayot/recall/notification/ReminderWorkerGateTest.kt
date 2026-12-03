package com.mustayot.recall.notification

import android.app.Application
import androidx.work.ListenableWorker
import com.mustayot.recall.AppContainer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * R2 Final Patch F2：提醒 Worker 必须先过恢复屏障才碰库。
 *
 * 干净安装：屏障放行（Ready），`reminderWorkResult` 正常读设置并返回 success（不会在屏障上抛错）。
 * 阻断分支「跳过且不读写」由屏障自身测试（BackupRestoreProtocolTest 的 Blocked 用例）保证。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ReminderWorkerGateTest {

    private val app: Application = RuntimeEnvironment.getApplication()
    private lateinit var container: AppContainer

    @After
    fun tearDown() {
        if (::container.isInitialized) runCatching { container.database.close() }
        runCatching { app.deleteDatabase("recall.db") }
    }

    @Test
    fun `干净安装时提醒任务过屏障后正常返回success`() = runBlocking {
        container = AppContainer(app)
        // 默认 reminderEnabled=false → 成功读到设置后直接 success；重点是别在屏障上抛错。
        val result = reminderWorkResult(app, container)
        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue("屏障必须放行", container.gate is AppContainer.RecoveryGate.Ready)
    }

    @Test
    fun `屏障放行后worker确实读到了设置`() = runBlocking {
        container = AppContainer(app)
        container.ensureRecovered()
        val result = reminderWorkResult(app, container)
        assertEquals(ListenableWorker.Result.success(), result)
    }
}
