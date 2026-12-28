package com.mustayot.recall.data.backup

import com.mustayot.recall.core.backup.ArchiveValidation
import com.mustayot.recall.core.backup.BackupManifest
import com.mustayot.recall.core.backup.BackupPaths
import com.mustayot.recall.core.backup.BackupRejectReason
import com.mustayot.recall.core.backup.BackupRejection
import com.mustayot.recall.data.db.BackupDao

/**
 * 「归档 ↔ 数据库实体」一致性检查（R02 的最后一块，也是唯一必须在解析 `data.json` 之后才能做的检查）。
 *
 * 前面 `BackupArchiveValidator` 只能保证「归档自身自洽」（有 manifest、哈希对、条目数对），
 * 但一份自洽的归档仍然可以描述一个**不自洽的数据库**：
 *  - `media_assets` 里有一条指向 `media/ab/xx.mp3`，归档里却没这个文件 → 恢复后「库里有实体、磁盘没文件」；
 *  - 归档里带了一堆 `media/…` 文件，但没有任何 `media_assets` 引用 → 恢复后就是永久孤儿文件；
 *  - `pronunciation_media` 指向不存在的音频或读音 → 播放时崩，或者悄悄退化成「没有发音」。
 *
 * 这三种情况一律判 `Corrupt` 并且**不写任何数据**。
 */
internal object BackupConsistency {

    fun checkEntities(data: BackupData, validated: ArchiveValidation.Ok): BackupRejection? {
        val archiveMedia = validated.media.associateBy { it.archivePath }
        val referenced = HashSet<String>()
        for (asset in data.mediaAssets) {
            val archivePath = BackupPaths.mediaArchivePath(asset.relativePath)
            val staged = archiveMedia[archivePath]
                ?: return BackupRejection(
                    BackupRejectReason.MEDIA_REF_MISSING,
                    "媒体引用缺失：media_assets.relativePath=${asset.relativePath} 在归档内没有 $archivePath",
                )
            if (!staged.sha256.equals(asset.sha256, ignoreCase = true)) {
                return BackupRejection(
                    BackupRejectReason.MEDIA_HASH_MISMATCH,
                    "媒体内容与实体声明不符：${asset.relativePath} 实体=${asset.sha256} 归档=${staged.sha256}",
                )
            }
            if (staged.bytes != asset.bytes) {
                return BackupRejection(
                    BackupRejectReason.MEDIA_HASH_MISMATCH,
                    "媒体字节数与实体声明不符：${asset.relativePath} 实体=${asset.bytes} 归档=${staged.bytes}",
                )
            }
            referenced += archivePath
        }
        for (archivePath in archiveMedia.keys) {
            if (archivePath !in referenced) {
                return BackupRejection(
                    BackupRejectReason.MEDIA_ORPHAN,
                    "归档里的媒体没有对应的 media_assets 实体（孤儿文件）：$archivePath",
                )
            }
        }

        val assetIds = data.mediaAssets.mapTo(HashSet()) { it.id }
        val pronunciationIds = data.pronunciations.mapTo(HashSet()) { it.id }
        for (link in data.pronunciationMedia) {
            if (link.mediaAssetId !in assetIds) {
                return BackupRejection(
                    BackupRejectReason.DB_REF_MISSING,
                    "pronunciation_media.mediaAssetId=${link.mediaAssetId} 在 media_assets 中不存在",
                )
            }
            if (link.pronunciationId !in pronunciationIds) {
                return BackupRejection(
                    BackupRejectReason.DB_REF_MISSING,
                    "pronunciation_media.pronunciationId=${link.pronunciationId} 在 pronunciations 中不存在",
                )
            }
        }
        val senseIds = data.senses.mapTo(HashSet()) { it.id }
        for (link in data.sensePronunciations) {
            if (link.senseId !in senseIds) {
                return BackupRejection(
                    BackupRejectReason.DB_REF_MISSING,
                    "sense_pronunciations.senseId=${link.senseId} 在 senses 中不存在",
                )
            }
            if (link.pronunciationId !in pronunciationIds) {
                return BackupRejection(
                    BackupRejectReason.DB_REF_MISSING,
                    "sense_pronunciations.pronunciationId=${link.pronunciationId} 在 pronunciations 中不存在",
                )
            }
        }
        return null
    }

    /** manifest 声明的行数与 `data.json` 实际行数逐表核对。 */
    fun checkManifestCounts(manifest: BackupManifest, data: BackupData): BackupRejection? {
        val counts = manifest.counts
        val pairs = listOf(
            Triple("lexemes", counts.lexemes, data.lexemes.size),
            Triple("senses", counts.senses, data.senses.size),
            Triple("pronunciations", counts.pronunciations, data.pronunciations.size),
            Triple("mediaAssets", counts.mediaAssets, data.mediaAssets.size),
            Triple("decks", counts.decks, data.decks.size),
            Triple("cards", counts.cards, data.cards.size),
            Triple("memoryStates", counts.memoryStates, data.memoryStates.size),
            Triple("reviewEvents", counts.reviewEvents, data.reviewEvents.size),
            Triple("undoEvents", counts.undoEvents, data.undoEvents.size),
            Triple("practiceEvents", counts.practiceEvents, data.practiceEvents.size),
            Triple("dailyLedger", counts.dailyLedger, data.dailyLedger.size),
            Triple("siblingExposure", counts.siblingExposures, data.siblingExposure.size),
            Triple("importBatches", counts.importBatches, data.importBatches.size),
            Triple("sessions", counts.sessions, data.sessions.size),
        )
        for ((table, declared, actual) in pairs) {
            if (declared != actual) {
                return BackupRejection(
                    BackupRejectReason.DATA_COUNT_MISMATCH,
                    "manifest 声明的 $table 行数 $declared 与 data.json 实际 $actual 不符",
                )
            }
        }
        return null
    }

    /** 临时库写入之后再从库里数一遍：证明插入真的发生了，而不是只有内存里的清单正确。 */
    suspend fun checkDatabaseCounts(dao: BackupDao, manifest: BackupManifest): BackupRejection? {
        val counts = manifest.counts
        val pairs = listOf(
            Triple("lexemes", counts.lexemes, dao.countLexemes()),
            Triple("senses", counts.senses, dao.countSenses()),
            Triple("pronunciations", counts.pronunciations, dao.countPronunciations()),
            Triple("mediaAssets", counts.mediaAssets, dao.countMediaAssets()),
            Triple("decks", counts.decks, dao.countDecks()),
            Triple("cards", counts.cards, dao.countCards()),
            Triple("memoryStates", counts.memoryStates, dao.countMemoryStates()),
            Triple("reviewEvents", counts.reviewEvents, dao.countReviewEvents()),
            Triple("undoEvents", counts.undoEvents, dao.countUndoEvents()),
            Triple("practiceEvents", counts.practiceEvents, dao.countPracticeEvents()),
            Triple("dailyLedger", counts.dailyLedger, dao.countDailyLedger()),
            Triple("siblingExposure", counts.siblingExposures, dao.countSiblingExposure()),
            Triple("importBatches", counts.importBatches, dao.countImportBatches()),
            Triple("sessions", counts.sessions, dao.countSessions()),
        )
        for ((table, declared, actual) in pairs) {
            if (declared != actual) {
                return BackupRejection(
                    BackupRejectReason.DATA_COUNT_MISMATCH,
                    "临时库 $table 实际 $actual 行与 manifest 声明的 $declared 不符",
                )
            }
        }
        return null
    }

    /**
     * 流式装载时逐表累计的行数 vs manifest 声明（R2-04：不物化整包也能核对）。
     *
     * 键是 `data.json` 的字段名（`BackupData.FIELD_*`），与导出端表清单同源。
     */
    fun checkLoadedCounts(manifest: BackupManifest, rowCounts: Map<String, Int>): BackupRejection? {
        val counts = manifest.counts
        val pairs = listOf(
            Triple("lexemes", counts.lexemes, rowCounts[BackupData.FIELD_LEXEMES] ?: 0),
            Triple("senses", counts.senses, rowCounts[BackupData.FIELD_SENSES] ?: 0),
            Triple("pronunciations", counts.pronunciations, rowCounts[BackupData.FIELD_PRONUNCIATIONS] ?: 0),
            Triple("mediaAssets", counts.mediaAssets, rowCounts[BackupData.FIELD_MEDIA_ASSETS] ?: 0),
            Triple("decks", counts.decks, rowCounts[BackupData.FIELD_DECKS] ?: 0),
            Triple("cards", counts.cards, rowCounts[BackupData.FIELD_CARDS] ?: 0),
            Triple("memoryStates", counts.memoryStates, rowCounts[BackupData.FIELD_MEMORY_STATES] ?: 0),
            Triple("reviewEvents", counts.reviewEvents, rowCounts[BackupData.FIELD_REVIEW_EVENTS] ?: 0),
            Triple("undoEvents", counts.undoEvents, rowCounts[BackupData.FIELD_UNDO_EVENTS] ?: 0),
            Triple("practiceEvents", counts.practiceEvents, rowCounts[BackupData.FIELD_PRACTICE_EVENTS] ?: 0),
            Triple("dailyLedger", counts.dailyLedger, rowCounts[BackupData.FIELD_DAILY_LEDGER] ?: 0),
            Triple("siblingExposure", counts.siblingExposures, rowCounts[BackupData.FIELD_SIBLING_EXPOSURE] ?: 0),
            Triple("importBatches", counts.importBatches, rowCounts[BackupData.FIELD_IMPORT_BATCHES] ?: 0),
            Triple("sessions", counts.sessions, rowCounts[BackupData.FIELD_SESSIONS] ?: 0),
        )
        for ((table, declared, actual) in pairs) {
            if (declared != actual) {
                return BackupRejection(
                    BackupRejectReason.DATA_COUNT_MISMATCH,
                    "data.json 里 $table 实际 $actual 行与 manifest 声明的 $declared 不符",
                )
            }
        }
        return null
    }

    /**
     * 流式装载后的**库内**一致性检查（R2-04：不物化整包也能查引用完整性）。
     *
     * 用 SQL 的 `LEFT JOIN ... IS NULL` 找悬空引用，用分页读 `media_assets` 对比归档内媒体清单：
     * 内存占用只与「媒体条目数」有关（上限 20 000），与事件规模无关。
     */
    suspend fun checkLoadedIntegrity(
        dao: BackupDao,
        validated: ArchiveValidation.Ok,
    ): BackupRejection? {
        val dangling = listOf(
            "senses.lexemeId" to dao.danglingSenseLexeme(),
            "pronunciations.lexemeId" to dao.danglingPronunciationLexeme(),
            "cards.senseId" to dao.danglingCardSense(),
            "memory_states.cardId" to dao.danglingMemoryStateCard(),
            "review_events.cardId" to dao.danglingReviewEventCard(),
            "deck_memberships.deckId" to dao.danglingDeckMembershipDeck(),
            "deck_memberships.senseId" to dao.danglingDeckMembershipSense(),
            "pronunciation_media.mediaAssetId" to dao.danglingPronunciationMediaAsset(),
            "pronunciation_media.pronunciationId" to dao.danglingPronunciationMediaPronunciation(),
            "sense_pronunciations.senseId" to dao.danglingSensePronunciationSense(),
            "sense_pronunciations.pronunciationId" to dao.danglingSensePronunciationPronunciation(),
        )
        for ((what, count) in dangling) {
            if (count > 0) {
                return BackupRejection(
                    BackupRejectReason.DB_REF_MISSING,
                    "恢复后的临时库里 $what 有 $count 条悬空引用",
                )
            }
        }

        // 媒体：data.json 里的 relativePath 必须在归档里，归档里的媒体也必须被引用（不收孤儿）
        val archivePaths = validated.media.mapTo(HashSet()) { it.archivePath }
        val referenced = HashSet<String>()
        var cursor = ""
        while (true) {
            val page = dao.pageMediaAssets(cursor, 500)
            if (page.isEmpty()) break
            for (asset in page) {
                val path = BackupPaths.mediaArchivePath(asset.relativePath)
                if (path !in archivePaths) {
                    return BackupRejection(
                        BackupRejectReason.MEDIA_REF_MISSING,
                        "媒体引用缺失：media_assets.relativePath=${asset.relativePath} 在归档内没有 $path",
                    )
                }
                referenced += path
            }
            cursor = page.last().id
            if (page.size < 500) break
        }
        for (path in archivePaths) {
            if (path !in referenced) {
                return BackupRejection(
                    BackupRejectReason.MEDIA_ORPHAN,
                    "归档里的媒体没有对应的 media_assets 实体（孤儿文件）：$path",
                )
            }
        }
        return null
    }
}
