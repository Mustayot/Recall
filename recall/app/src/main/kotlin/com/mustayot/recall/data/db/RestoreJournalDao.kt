package com.mustayot.recall.data.db

import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Update

/**
 * 恢复提交协议 + 数据世代 DAO（R01）。
 *
 * 所有权：备份单元。方法可任意扩充；Lead 只保证 `RecallDatabase.restoreJournalDao()` 存在。
 *
 * 使用约定（见 `BackupRestoreProtocol`）：
 *  - 每次恢复先 `upsert` 一条 STAGING 记录，**再**创建暂存目录；
 *  - 每推进一个阶段先 `upsert` 新阶段再动作，`updatedAtUtcMillis` 跟着刷新；
 *  - 失败时保留一条 FAILED 记录（带 `errorMessage`），供 `recoverIfNeeded()` 忽略并留痕；
 *  - 成功收尾时删除本 id 的记录。
 */
@Dao
interface RestoreJournalDao {

    @Query("SELECT * FROM restore_journal WHERE id = :id")
    suspend fun byId(id: String): RestoreJournalEntity?

    @Query("SELECT * FROM restore_journal ORDER BY startedAtUtcMillis DESC")
    suspend fun all(): List<RestoreJournalEntity>

    /** 未完成的恢复（排除 FAILED，已失败并回滚的记录只作留痕）。 */
    @Query("SELECT * FROM restore_journal WHERE phase <> 'FAILED' ORDER BY startedAtUtcMillis ASC")
    suspend fun pending(): List<RestoreJournalEntity>

    @Query("SELECT COUNT(*) FROM restore_journal")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM restore_journal WHERE phase = :phase")
    suspend fun countByPhase(phase: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(journal: RestoreJournalEntity)

    @Update
    suspend fun update(journal: RestoreJournalEntity)

    @Query("DELETE FROM restore_journal WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM restore_journal")
    suspend fun clear()

    @Query("SELECT * FROM data_generation WHERE id = 1")
    suspend fun generation(): DataGenerationEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertGeneration(generation: DataGenerationEntity)
}
