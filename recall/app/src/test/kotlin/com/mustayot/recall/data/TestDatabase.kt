package com.mustayot.recall.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mustayot.recall.data.db.RecallDatabase
import java.io.File
import java.util.UUID

/**
 * 每个用例一个独立命名的 Room 库文件，`@After` 关闭并删除，避免用例之间互相污染。
 *
 * 只在 app 单元测试内使用；不做任何生产代码假设（直接调用 `RecallDatabase.build`）。
 */
class TestDatabase private constructor(
    val db: RecallDatabase,
    val name: String,
    private val context: Context,
) {
    fun closeAndDelete() {
        runCatching { db.close() }
        val base = context.getDatabasePath(name)
        base.delete()
        File(base.path + "-wal").delete()
        File(base.path + "-shm").delete()
        File(base.path + "-journal").delete()
    }

    companion object {
        fun create(context: Context = context()): TestDatabase {
            val name = "test-${UUID.randomUUID()}.db"
            return TestDatabase(RecallDatabase.build(context, name), name, context)
        }

        fun context(): Context = ApplicationProvider.getApplicationContext()

        /** A scratch directory for media files / restore targets, cleaned by the caller. */
        fun tempDir(prefix: String): File {
            val dir = File(context().cacheDir, "$prefix-${UUID.randomUUID()}")
            dir.mkdirs()
            return dir
        }
    }
}
