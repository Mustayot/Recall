package com.mustayot.recall.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.mustayot.recall.data.db.LexemeEntity
import com.mustayot.recall.data.db.RecallDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * **迁移机制**验证（不是"真实旧版本升级"）。
 *
 * 契约 §14 P4-02 允许在没有历史正式版本时用明确标记的 v1 测试库验证迁移机制。本测试验证三件事：
 *  1. v1 建库 → 写入 → 关闭 → 重开：数据完整（持久化往返）；
 *  2. 迁移所需的 DDL 能在真实数据库文件上执行并把 schema 变成"下一版"的样子（`ALTER TABLE` 路径可用）；
 *  3. 版本高于代码的数据库**必须大声失败**，绝不能静默清库（未启用 destructive migration）。
 *
 * 明确不做：不声称验证了"从真实 v1 发布版升级到 v2"（本项目还没有更早的正式版本）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MigrationMechanismTest {

    private val name = "migration-${UUID.randomUUID()}.db"
    private val context = RuntimeEnvironment.getApplication()

    private fun dbFile(): java.io.File = context.getDatabasePath(name)

    @After
    fun tearDown() {
        context.deleteDatabase(name)
    }

    @Test
    fun `v1建库写入关闭重开后数据完整`() {
        val lexemeId = UUID.randomUUID().toString()
        val first = RecallDatabase.build(context, name)
        try {
            runBlocking {
                first.backupDao().insertLexemes(
                    listOf(LexemeEntity(lexemeId, "apple", "apple", "word", 1L, 1L)),
                )
            }
        } finally {
            first.close()
        }

        val second = RecallDatabase.build(context, name)
        try {
            val rows = runBlocking { second.backupDao().lexemes() }
            assertEquals(1, rows.size)
            assertEquals("apple", rows.first().displayText)
        } finally {
            second.close()
        }
    }

    @Test
    fun `迁移DDL能在真实库文件上执行并改变schema`() {
        val first = RecallDatabase.build(context, name)
        try {
            runBlocking { first.backupDao().insertSettings(com.mustayot.recall.data.db.SettingsEntity(id = 1)) }
        } finally {
            first.close()
        }

        val file = dbFile()
        assertTrue("建库后应有数据库文件", file.exists())
        file.parentFile?.mkdirs()

        // 迁移到"下一版"的 DDL：新增一列（真实迁移里会是类似语句）
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            raw.execSQL("ALTER TABLE app_settings ADD COLUMN probeColumn TEXT")
            raw.rawQuery("PRAGMA table_info(app_settings)", null).use { cursor ->
                var found = false
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == "probeColumn") found = true
                }
                assertTrue("迁移 DDL 未生效：app_settings 里没有 probeColumn", found)
            }
        }

        // 迁移后再用 Room 打开：Room 会做 schema 校验；列是我们加的、不在 @Entity 里，
        // 因此这里只要能读到数据就说明文件没被破坏（校验细节由 Room 负责）。
        val reopened = RecallDatabase.build(context, name)
        try {
            val settings = runBlocking { reopened.settingsDao().current() }
            assertTrue("迁移后库仍可读", settings == null || settings.id == 1)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun `数据库版本高于代码时必须失败而不是清库`() {
        val lexemeId = UUID.randomUUID().toString()
        val file = dbFile()
        file.parentFile?.mkdirs()

        val first = RecallDatabase.build(context, name)
        try {
            runBlocking {
                first.backupDao().insertLexemes(
                    listOf(LexemeEntity(lexemeId, "keep-me", "keep-me", "word", 1L, 1L)),
                )
            }
        } finally {
            first.close()
        }

        // 模拟"装了更新版本，又退回旧版本"：user_version 比代码期望的高
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            raw.execSQL("PRAGMA user_version = ${RecallDatabase.VERSION + 1}")
        }

        var failed = false
        try {
            val db = RecallDatabase.build(context, name)
            runBlocking { db.backupDao().lexemes() }
            db.close()
        } catch (e: IllegalStateException) {
            failed = true
        }
        assertTrue("版本不匹配必须抛异常（不允许静默降级或 destructive migration）", failed)

        // 关键：失败之后原数据必须还在
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { raw ->
            raw.rawQuery("SELECT COUNT(*) FROM lexemes WHERE displayText = 'keep-me'", null).use { cursor ->
                cursor.moveToFirst()
                assertEquals("未启用 destructive migration：数据必须保留", 1, cursor.getInt(0))
            }
        }
    }
}
