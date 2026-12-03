package com.mustayot.recall

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/**
 * R2-01：启动恢复屏障的容器级回归。
 *
 * 锁四件事：
 *  1. 干净安装时 `ensureRecovered()` 一定给出 `Ready`，`writesBlocked == false`；
 *  2. `ensureRecovered()` **幂等**（重复调用不重复跑、不换库实例）；
 *  3. `awaitDatabaseReady()` 在 Ready 后返回真实库，且可以正常读；
 *  4. 恢复 journal 的落点**不在**数据库文件、也不在媒体目录里（否则交换数据库时会被一起换走）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class R2StartupGateTest {

    private val app: Application = RuntimeEnvironment.getApplication()
    private lateinit var container: AppContainer

    @After
    fun tearDown() {
        if (::container.isInitialized) runCatching { container.database.close() }
        runCatching { app.deleteDatabase("recall.db") }
    }

    @Test
    fun `干净安装时闸门放行且允许写入`() = runBlocking {
        container = AppContainer(app)
        val gate = container.ensureRecovered()
        assertTrue("干净安装必须是 Ready，实际 $gate", gate is AppContainer.RecoveryGate.Ready)
        assertFalse("放行后不应阻断写入", container.writesBlocked)

        val db = container.awaitDatabaseReady()
        assertEquals("awaitDatabaseReady 必须返回容器当前的活库", container.database, db)
        // 真读一次，证明屏障放行后库可用
        db.settingsDao().current()
        Unit
    }

    @Test
    fun `闸门是幂等的且不重复换库`() = runBlocking {
        container = AppContainer(app)
        val first = container.ensureRecovered()
        val dbAfterFirst = container.database

        val second = container.ensureRecovered()
        assertEquals("重复调用必须返回同一结论", first, second)
        assertEquals("重复调用不得重建数据库实例", dbAfterFirst, container.database)
        assertFalse(container.writesBlocked)
    }

    @Test
    fun `恢复journal落在数据库与媒体目录之外`() {
        container = AppContainer(app)
        val journalDir = container.backup.journalDirectory().canonicalPath
        val dbDir = container.databaseFile().parentFile!!.canonicalPath
        val mediaDir = File(container.baseDir, "media").canonicalPath
        assertFalse("journal 不得落在 databases/ 里（交换数据库会被一起换走）：$journalDir",
            journalDir == dbDir || journalDir.startsWith(dbDir + File.separator))
        assertFalse("journal 不得落在媒体目录里：$journalDir",
            journalDir == mediaDir || journalDir.startsWith(mediaDir + File.separator))
        assertTrue("journal 目录必须在应用私有 files 根下：$journalDir",
            journalDir.startsWith(container.baseDir.canonicalPath))
    }
}
