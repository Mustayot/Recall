# Recall V1 — 内部共享契约（工作单元边界与接口）

本文件是实施内部冻结的接口契约，供并行工作单元（子代理）使用。产品/视觉/算法/协议规范仍以
`Recall_V1_Full_Implementation_Contract.md` 为唯一依据；本文件只记录**已经落地的代码结构和签名**，
避免各工作单元互相猜测。

## 工程结构

```
E:\project-english\recall\
  settings.gradle.kts            根构建（模块 :core 纯 JVM、:app Android）
  gradle\libs.versions.toml      版本目录（无动态版本）
  core\src\main\kotlin\com\mustayot\recall\core\
    domain\        Model.kt, QueueModel.kt           领域模型（无 Android 依赖）
    fsrs\          FsrsParameters.kt, FsrsModel.kt, FsrsScheduler.kt, FsrsConfig.kt
    queue\         QueuePlanner.kt                   队列排序/隔离/配额（纯函数）
    importing\     ImportProtocol.kt, ImportValidator.kt, ImportPreview.kt, DuplicateKeyDetector.kt
    flashdeck\     FlashdeckFormat.kt, FlashdeckReader.kt
    backup\        BackupManifest.kt
    export\        CsvExporter.kt
    stats\         StatsMath.kt
    time\          LearningCalendar.kt（04:00 日界线）, TimeProvider
    text\          TextNormalization.kt
    ui\            IntervalFormatter.kt（中文间隔文案）
  app\src\main\kotlin\com\mustayot\recall\
    AppContainer.kt                 手工依赖容器（全部仓库/tTS/通知入口）
    MainActivity.kt                 唯一 Activity，setContent { RecallApp(...) }
    RecallApplication.kt            container 单例
    data\db\                        Room3 实体、DAO、RecallDatabase、BackupDao
    data\                           Settings/Catalog/Study/Stats/Import 仓库、MediaStore、JsonCodec、Mappers
    data\backup\BackupRepository.kt 全量备份/恢复
    pronunciation\                  TtsManager、AudioPlayer、PronunciationResolver
    notification\                   ReminderWorker + ReminderScheduler + NotificationHelper
    ui\theme\ ui\components\        设计系统（已冻结，勿改色值/字号）
    ui\RecallApp.kt                 应用外壳（UI 工作单元负责替换为完整界面）
```

## 关键 API（app 模块）

```kotlin
class AppContainer(context: Context) {
    val timeProvider: TimeProvider
    var database: RecallDatabase          // volatile；恢复后由 reopenDatabase() 换新实例
    val baseDir: File                     // filesDir
    val settings: SettingsRepository
    val catalog: CatalogRepository
    val media: MediaStore
    val study: StudyRepository
    val stats: StatsRepository
    val imports: ImportRepository
    val tts: TtsManager
    val audioPlayer: AudioPlayer
    val pronunciation: PronunciationResolver
    val reminders: ReminderScheduler
    val backup: BackupRepository
    fun reopenDatabase()
    fun databaseFile(): File
}
```

### SettingsRepository
```kotlin
suspend fun current(): SettingsEntity
fun observe(): Flow<SettingsEntity>
suspend fun update(transform: (SettingsEntity) -> SettingsEntity): SettingsEntity
suspend fun scheduler(): FsrsScheduler
suspend fun calendar(): LearningCalendar
suspend fun addActiveStudyMillis(delta: Long)
```
`SettingsEntity` 字段：`desiredRetention(0.70–0.99)`、`dailyNewSenseQuota(0–200)`、`dayBoundaryHour`、
`zoneId`、`zoneCaptured`、`themeMode("system"/"light"/"dark")`、`ttsAutoPlay`、`preferredVoiceName`、
`reminderEnabled`、`reminderMinuteOfDay`、`audioCardsEnabled`、`activeStudyMillis`。

### StudyRepository（正式学习）
```kotlin
suspend fun startSession(mode: StudyMode, deckIds: Set<String>, allowEarlyLearningReview: Boolean = false): SessionStart
suspend fun resumeSession(): SessionStart?
suspend fun endSession(sessionId: String)
suspend fun sessionSnapshot(sessionId: String): SessionEntity?
suspend fun currentPresentation(sessionId: String): Presentation?
suspend fun reveal(sessionId: String, expectedVersion: Long): Presentation?
suspend fun rate(sessionId: String, presentationId: String, cardId: String, rating: Rating, expectedVersion: Long): RateResult
suspend fun undoLastRating(sessionId: String, expectedVersion: Long): UndoResult
/** 跳过当前卡：只挪会话游标，不写事件、不改记忆状态、不消耗配额（听音失败时用）。 */
suspend fun skipCurrentCard(sessionId: String, expectedVersion: Long): Presentation?
suspend fun startPracticeSession(mode: StudyMode, deckIds: Set<String>): SessionStart
suspend fun ratePractice(sessionId: String, presentationId: String, cardId: String, rating: Rating, expectedVersion: Long): RateResult
suspend fun homeMetrics(deckIds: Set<String> = emptySet()): HomeMetrics
fun observeDeckStats(): Flow<List<DeckStatsRow>>
companion object { const val WEAK_LAPSE_THRESHOLD = 8 }
```
`presentationId` 是**不透明字符串**，形状为 `sessionId|learningDay|cursor|cardId`（撤销后追加 `#n`）。
UI 只需原样回传，**不得**解析它。

`Presentation`：`presentationId, sessionId, cardId, senseId, direction(CardDirection), content(CardContent),
revealed, sessionVersion, cursor, queueSize, siblingException`。
`CardContent` 含 `sources: List<SourceRef>` 与 `requiresAuditedRecording: Boolean`（传给
`PronunciationResolver.resolve` 的第 4 个参数）。
`RateResult` = `Applied(outcome, next)` | `AlreadyApplied(next)`；`UndoResult` = `Undone(restored)` |
`NothingToUndo` | `Rejected(reason)`；异常：`StaleStateException`、`ClockRollbackException`。
UI 必须把 `presentation.sessionVersion` 连同 `presentationId`/`cardId` 回传，版本不一致即提示刷新。

### CatalogRepository（词库/词义）
```kotlin
suspend fun decks(): List<Deck>
suspend fun deckBreakdown(): List<Pair<Deck, Int>>
suspend fun createDeck(name: String): Deck
suspend fun renameDeck(deckId: String, name: String)
suspend fun deleteDeck(deckId: String)            // 只解除关联
suspend fun addSenseToDeck(deckId: String, senseId: String)
suspend fun removeSenseFromDeck(deckId: String, senseId: String)
suspend fun decksForSense(senseId: String): List<String>
suspend fun lexemes(query: String = "", limit: Int = 200): List<LexemeWithSenses>
suspend fun sensesMatching(query: String, limit: Int = 100): List<SenseView>
suspend fun senseView(senseId: String): SenseView?
suspend fun createSense(draft: SenseDraft, deckIds: Set<String> = emptySet(), stableSenseId: String? = null): String
suspend fun updateSense(senseId: String, draft: SenseDraft, intent: EditIntent): String
suspend fun moveSenseToTrash(senseId: String)
suspend fun restoreSense(senseId: String)
suspend fun deleteSensePermanently(senseId: String): List<String>
suspend fun trashSenses(): List<SenseView>
suspend fun pauseCard(cardId: String, paused: Boolean)
suspend fun senseCards(senseId: String): List<CardEntity>
suspend fun countVisibleSenses(): Int
```
`SenseDraft` 为表单模型；`EditIntent.CORRECTION`（保留进度）/`NEW_SENSE`（新建、不继承进度）。

### StatsRepository
```kotlin
suspend fun today(): DayStats
data class DayStats(newSenses, reviewedCards, ratings: ReviewCounts, accuracyPercent: Double?,
                    accuracyText: String, activeStudyMillis, weakCount, futureSevenDays: List<Int>,
                    deckProgress: List<DeckProgress>, totalSenses, introducedSenses)
```

### ImportRepository
```kotlin
suspend fun previewJson(rawText: String, byteSize: Long = ...): ImportResult
fun readFlashdeck(openStream: () -> InputStream): FlashdeckReader.Result
suspend fun commit(document, preview, fingerprint, resolutions: Map<Int, ConflictResolution> = emptyMap(),
                   sourceName: String? = null, audio: Map<Int, ByteArray> = emptyMap()): ImportResult
suspend fun batches(): List<ImportBatchEntity>
```
`ImportResult` = `NeedsPreview(document, preview, fingerprint)` | `Rejected(errors)` |
`DuplicateFile(previousReportJson)` | `Committed(report)`。

### BackupRepository、MediaStore、发音
```kotlin
suspend fun backup.export(output: OutputStream, deviceTimezone: String): BackupManifest
fun backup.verify(openInput: () -> InputStream): RestoreResult     // 只读校验，不写库
suspend fun backup.restoreIntoScratch(verified, scratchDbProvider, scratchFile): RestoreReport
fun backup.swapDatabases(scratchFile: File): String?
fun backup.writeMedia(verified)
suspend fun media.save(bytes, mime, extension, ...): MediaAssetEntity
fun media.fileFor(relativePath: String): File
suspend fun tts.availability(): TtsManager.Availability
suspend fun tts.offlineUsVoices(): List<TtsManager.VoiceInfo>
suspend fun audioPlayer.playFile(relativePath): PlaybackResult
suspend fun audioPlayer.speakWord(text): PlaybackResult
pronunciation.resolve(audioRelativePath, audioVerification, ttsAvailable, requiresAuditedRecording): Source
```

## 时间与精度
- 所有持久化时间戳是 UTC epoch 毫秒（`Long`）。学习日由 `LearningCalendar(zone, 04:00)` 决定。
- FSRS 浮点比较门槛 abs/rel `1e-8`；间隔用 Python `round()`（half-to-even），已由 oracle fixtures 校验。

## 冻结的 UI 令牌（摘要）
浅色 brandPrimary `#B8A6DF`、brandContainer `#E9E2F6`、background `#F3F5F2`、surface `#FFFFFF`、
accent `#7055A5`、onPrimary `#302044`、onSurface `#24232B`、onSurfaceSecondary `#625F6C`、边线 `#DEDCE4`；
深色 background `#141419`、surface `#202027`、brandContainer `#352B49`、accent `#D3C2FA`、
onSurface `#F3F1F7`、onSurfaceSecondary `#BBB6C6`、边线 `#45424E`。评分文字色与字号见契约 §13.1，
已实现在 `ui/theme/RecallColors.kt`、`RecallTypography.kt`、`RecallDimens.kt`（唯一来源，禁止硬编码新色值）。

## 工作单元目录所有权

| 单元 | 拥有目录 | 不得修改 |
|---|---|---|
| 主代理（Lead） | `core/**`（除 fsrs 测试）、`data/**`、`pronunciation/**`、`notification/**`、`AppContainer.kt`、`MainActivity.kt`、`RecallApplication.kt`、`app/build.gradle.kts`、根构建文件、`docs/**` | — |
| UI 单元 | `app/src/main/kotlin/.../ui/**`（含 `RecallApp.kt`） | `data/**`、`core/**`、gradle、Manifest |
| 测试单元 | `app/src/test/**`、`core/src/test/**`（`fsrs/**` 除外）、`evidence/logs/**` | `app/src/main/**`、`core/src/main/**` |
| oracle 单元（已完成） | `tools/oracle/**`、`evidence/p0/fsrs/**` | 其余全部 |
| 发音数据单元（进行中） | `app/src/main/assets/pronunciation/**`、`evidence/p0/pronunciation/**` | 其余全部 |
