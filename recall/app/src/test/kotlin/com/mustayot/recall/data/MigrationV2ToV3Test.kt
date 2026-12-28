package com.mustayot.recall.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import com.mustayot.recall.data.db.RecallDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * **真实 2 → 3 迁移**验证（R1 整改，R09「迁移测试」）。
 *
 * 做法：用 `app/schemas/…/2.json`（Room 导出的 v2 结构）在真实数据库文件上重放建表语句，
 * 造出一个带数据、`user_version = 2`、且 `room_master_table` 里是 v2 identity hash 的旧库，
 * 然后交给 [RecallDatabase.build]（带 `MIGRATION_2_3`）打开。断言：
 *  1. 迁移后 `user_version = 3`，旧数据一行不少、字段值不变；
 *  2. 迁移后的实际 schema 与 `3.json`（Room 期望的 v3 结构）**逐表逐列一致**——列名、类型、
 *     NOT NULL、默认值全部比对，避免"迁移 SQL 写歪了但 Room 没报错"的隐性破坏；
 *  3. 新表 `data_generation` / `restore_journal` / `audio_download_tasks` 存在且可用；
 *  4. 旧的音频/读音数据在新列上取到合理默认值（`cacheOrigin = 'imported'`、`readingConfirmed = 0`）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MigrationV2ToV3Test {

    private val name = "migration-v2-${UUID.randomUUID()}.db"
    private val context = RuntimeEnvironment.getApplication()

    private fun schemaFile(version: Int): File =
        File("schemas/com.mustayot.recall.data.db.RecallDatabase/$version.json").also {
            assertTrue("缺少 Room 导出的 schema：${it.absolutePath}", it.isFile)
        }

    private fun dbFile(): File = context.getDatabasePath(name)

    @After
    fun tearDown() {
        context.deleteDatabase(name)
        dbFile().delete()
    }

    /** 用 v2 导出的 schema 重建一个真实的 v2 数据库，并写入覆盖各表的样本数据。 */
    private fun createV2Database() {
        val schema = Json.parseToJsonElement(schemaFile(2).readText()).jsonObject["database"]!!.jsonObject
        val db = SQLiteDatabase.openOrCreateDatabase(dbFile(), null)
        try {
            db.beginTransaction()
            schema["setupQueries"]?.jsonArray?.forEach { db.execSQL(it.jsonPrimitive.content) }
            val entities = schema["entities"]?.jsonArray ?: JsonArray(emptyList())
            entities.forEach { element ->
                val entity = element.jsonObject
                val tableName = entity["tableName"]!!.jsonPrimitive.content
                db.execSQL(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", tableName))
                entity["indices"]?.jsonArray?.forEach { index ->
                    val create = index.jsonObject["createSql"]?.jsonPrimitive?.content ?: return@forEach
                    db.execSQL(create.replace("\${TABLE_NAME}", tableName))
                }
            }
            // Room 用 room_master_table 记录 identity hash；同版本打开时会用它做完整性校验。
            db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)")
            db.execSQL(
                "INSERT OR REPLACE INTO room_master_table (id, identity_hash) VALUES (42, ?)",
                arrayOf(schema["identityHash"]!!.jsonPrimitive.content),
            )

            // 覆盖迁移受影响的表：词形 / 词义 / 读音 / 媒体 / 读音-媒体关联 / 复习事件
            val now = 1_700_000_000_000L
            db.execSQL(
                "INSERT INTO lexemes (id, displayText, normalizedKey, kind, createdAtUtcMillis, updatedAtUtcMillis) " +
                    "VALUES ('lex-1', 'read', 'read', 'word', $now, $now)",
            )
            db.execSQL(
                "INSERT INTO senses (id, lexemeId, pos, meaningZh, collocationsJson, synonymNotesJson, " +
                    "antonymsJson, commonErrorsJson, sourcesJson, createdAtUtcMillis, updatedAtUtcMillis) " +
                    "VALUES ('sense-1', 'lex-1', 'verb', '读；阅读', '[]', '[]', '[]', '[]', '[]', $now, $now)",
            )
            db.execSQL(
                "INSERT INTO pronunciations (id, lexemeId, ipaUs, dialect, sourceRefsJson, verificationStatus) " +
                    "VALUES ('pron-read', 'lex-1', '/ˈriːd/', 'en-US', '[]', 'source_checked')",
            )
            db.execSQL(
                "INSERT INTO pronunciations (id, lexemeId, ipaUs, dialect, sourceRefsJson, verificationStatus) " +
                    "VALUES ('pron-read-past', 'lex-1', '/ˈred/', 'en-US', '[]', 'source_checked')",
            )
            db.execSQL(
                "INSERT INTO media_assets (id, sha256, relativePath, mime, bytes, sourcePage, author, license, " +
                    "licenseUrl, provenance, verificationStatus) VALUES ('media-1', 'sha-read', " +
                    "'media/ab/sha-read.ogg', 'audio/ogg', 8192, 'https://commons.wikimedia.org/wiki/File:En-us-read.ogg'," +
                    "'Dvortygirl', 'Public domain', null, 'commons', 'source_checked')",
            )
            db.execSQL(
                "INSERT INTO pronunciation_media (pronunciationId, mediaAssetId, isDefault) " +
                    "VALUES ('pron-read', 'media-1', 1)",
            )
            db.execSQL(
                "INSERT INTO review_events (eventId, presentationId, cardId, senseId, sessionId, direction, rating, " +
                    "reviewedAtUtcMillis, learningDay, schedulerVersion, stateBefore, dueBeforeUtcMillis, " +
                    "revisionBefore, stateAfter, dueAfterUtcMillis, lastReviewAfterUtcMillis, revisionAfter, " +
                    "consumedNewQuota, intervalMillis, undone) VALUES " +
                    "('ev-1', 'p-1', 'card-1', 'sense-1', 'sess-1', 'en_to_zh', 3, $now, '2026-01-01', 'fsrs6-p1', " +
                    "1, $now, 0, 2, $now, $now, 0, 0, 86400000, 0)",
            )
            db.setVersion(2)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            db.close()
        }
    }

    @Test
    fun `v2数据迁移到v3后结构一致且数据完整`() {
        createV2Database()

        val db = RecallDatabase.build(context, name)
        try {
            // 1) 真正打开一次：Room 在这里执行 MIGRATION_2_3 并写入新的 identity hash
            runBlocking {
                db.settingsDao().current()
                Unit
            }
            val raw = SQLiteDatabase.openDatabase(dbFile().path, null, SQLiteDatabase.OPEN_READONLY)
            val version = raw.version
            raw.close()
            assertEquals("迁移后 user_version 必须是 3", 3, version)

            // 2) 数据完整（直接查真实文件，避免与备份 DAO 的签名绑定）
            val check = SQLiteDatabase.openDatabase(dbFile().path, null, SQLiteDatabase.OPEN_READONLY)
            try {
                check.rawQuery("SELECT displayText FROM lexemes WHERE id = 'lex-1'", null).use { c ->
                    assertTrue("lexemes 旧数据必须保留", c.moveToFirst())
                    assertEquals("read", c.getString(0))
                }
                check.rawQuery("SELECT meaningZh FROM senses WHERE id = 'sense-1'", null).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("读；阅读", c.getString(0))
                }
                check.rawQuery("SELECT COUNT(*) FROM pronunciations", null).use { c ->
                    c.moveToFirst()
                    assertEquals("两个读音都必须保留", 2, c.getInt(0))
                }
                check.rawQuery(
                    "SELECT readingConfirmed, readingSource FROM pronunciations WHERE id = 'pron-read'",
                    null,
                ).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("readingConfirmed 默认 0", 0, c.getInt(0))
                    assertTrue("readingSource 默认 null", c.isNull(1))
                }
                check.rawQuery(
                    "SELECT cacheOrigin, humanAudited, formatVerified, author, license " +
                        "FROM media_assets WHERE id = 'media-1'",
                    null,
                ).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("旧媒体按导入来源标记", "imported", c.getString(0))
                    assertEquals("未审听就必须是 0", 0, c.getInt(1))
                    assertEquals("未做格式校验就必须是 0", 0, c.getInt(2))
                    assertEquals("Dvortygirl", c.getString(3))
                    assertEquals("Public domain", c.getString(4))
                }
                check.rawQuery(
                    "SELECT pronunciationId, mediaAssetId, entryIndex FROM pronunciation_media",
                    null,
                ).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("pron-read", c.getString(0))
                    assertEquals("media-1", c.getString(1))
                    assertTrue("旧关联的新列默认 null", c.isNull(2))
                }
                check.rawQuery("SELECT eventId FROM review_events", null).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("ev-1", c.getString(0))
                }
            } finally {
                check.close()
            }

            // 3) schema 逐表逐列与 Room 期望的 v3 一致
            assertSchemaMatchesExpected()
        } finally {
            db.close()
        }
    }

    @Test
    fun `v3新表可用且世代与恢复日志能落库`() {
        createV2Database()
        val db = RecallDatabase.build(context, name)
        try {
            runBlocking {
                db.restoreJournalDao().upsertGeneration(
                    com.mustayot.recall.data.db.DataGenerationEntity(
                        id = 1,
                        generation = 7L,
                        mediaGeneration = 7L,
                        committedAtUtcMillis = 123L,
                    ),
                )
                val generation = db.restoreJournalDao().generation()
                assertEquals(7L, generation?.generation)
                assertEquals(7L, generation?.mediaGeneration)

                db.restoreJournalDao().upsert(
                    com.mustayot.recall.data.db.RestoreJournalEntity(
                        id = "active",
                        phase = "STAGED",
                        startedAtUtcMillis = 1L,
                        updatedAtUtcMillis = 2L,
                    ),
                )
                assertEquals("STAGED", db.restoreJournalDao().byId("active")?.phase)

                db.audioDao().upsertTask(
                    com.mustayot.recall.data.db.AudioDownloadTaskEntity(
                        id = "task-1",
                        pronunciationId = "pron-read",
                        word = "read",
                        remoteUrl = "https://upload.wikimedia.org/x.ogg",
                        state = "PENDING",
                        createdAtUtcMillis = 1L,
                        updatedAtUtcMillis = 1L,
                    ),
                )
                val pending = db.audioDao().pendingTasks()
                assertEquals(1, pending.size)
                assertEquals("read", pending.first().word)
            }
        } finally {
            db.close()
        }
    }

    /** 逐表逐列比对迁移后的真实 schema 与 Room 期望 schema（`3.json`）。 */
    private fun assertSchemaMatchesExpected() {
        val schema = Json.parseToJsonElement(schemaFile(3).readText()).jsonObject.getValue("database").jsonObject
        val expectedEntities = schema.getValue("entities").jsonArray
        val raw = SQLiteDatabase.openDatabase(dbFile().path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            expectedEntities.forEach { element ->
                val entity = element.jsonObject
                val tableName = entity.getValue("tableName").jsonPrimitive.content
                val expectedColumns = try {
                    entity.getValue("fields").jsonArray.map { field ->
                        val obj = field.jsonObject
                        val notNullElement = obj["notNull"]
                        ExpectedColumn(
                            name = obj.getValue("columnName").jsonPrimitive.content,
                            type = obj.getValue("affinity").jsonPrimitive.content.uppercase(),
                            notNull = (notNullElement as? JsonPrimitive)?.boolean ?: false,
                            defaultValue = (obj["defaultValue"] as? JsonPrimitive)?.contentOrNull,
                        )
                    }
                } catch (e: Exception) {
                    throw AssertionError("解析 3.json 的 $tableName 字段定义失败：${e.message}", e)
                }
                val actualColumns = readColumns(raw, tableName)
                assertTrue("表 $tableName 必须存在", actualColumns.isNotEmpty())
                assertEquals(
                    "表 $tableName 的列名集合必须与 v3 schema 一致",
                    expectedColumns.map { it.name }.sorted(),
                    actualColumns.keys.sorted(),
                )
                expectedColumns.forEach { expected ->
                    val actual = actualColumns.getValue(expected.name)
                    assertEquals(
                        "表 $tableName.${expected.name} 类型必须一致",
                        expected.type,
                        actual.type.uppercase(),
                    )
                    assertEquals(
                        "表 $tableName.${expected.name} NOT NULL 必须一致",
                        expected.notNull,
                        actual.notNull,
                    )
                    assertEquals(
                        "表 $tableName.${expected.name} 默认值必须一致",
                        normalizeDefault(expected.defaultValue),
                        normalizeDefault(actual.defaultValue),
                    )
                }
            }
        } finally {
            raw.close()
        }
    }

    private data class ExpectedColumn(
        val name: String,
        val type: String,
        val notNull: Boolean,
        val defaultValue: String?,
    )

    private data class ActualColumn(
        val type: String,
        val notNull: Boolean,
        val defaultValue: String?,
    )

    private fun readColumns(db: SQLiteDatabase, table: String): Map<String, ActualColumn> {
        val result = LinkedHashMap<String, ActualColumn>()
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(1)
                val type = cursor.getString(2).orEmpty()
                val notNull = cursor.getInt(3) == 1
                val defaultValue = if (cursor.isNull(4)) null else cursor.getString(4)
                result[name] = ActualColumn(type, notNull, defaultValue)
            }
        }
        return result
    }

    private fun normalizeDefault(value: String?): String? {
        if (value == null) return null
        return value.trim()
            .removeSurrounding("(", ")")
            .replace("'", "")
            .replace("\"", "")
            .uppercase()
    }
}
