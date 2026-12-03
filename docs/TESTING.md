# 测试概况

> 归档快照。原始 JUnit XML（58 份）与全部构建日志、截图证据已在 2026-12 归档整理时移除，
> 本文件保留全部测试结论与用例分布。数据来自 R1 整改完成时的实际构建结果。

## 结论

| 项目 | 数值 |
|---|---|
| 测试类 | 58 |
| 用例总数 | **506** |
| 失败 | 0 |
| 错误 | 0 |
| 跳过 | 5 |
| 总耗时 | 306.2 秒（约 5 分钟） |

- `app` 模块：43 个测试类 / 331 用例
- `core` 模块：15 个测试类 / 175 用例

跳过的 5 个用例全部来自 `AudioCoverageRealNetworkTest` —— 真实联网发音覆盖测试，需要
`RECALL_REAL_NETWORK=1` 且网络可用才执行，平时跳过属预期行为。该功能在交付时已由
`AudioFeatureGate` 整体关闭。

## 用例分布

| 模块 | 测试类 | 用例 | 耗时 |
|---|---|---|---|
| app | R2StartupGateTest | 3 | 2.16s |
| app | data.ImportRepositoryTest | 9 | 27.83s |
| app | data.InfrastructureSmokeTest | 2 | 0.25s |
| app | data.MigrationMechanismTest | 3 | 0.23s |
| app | data.MigrationV2ToV3Test | 2 | 0.20s |
| app | data.PerfScaleTest | 1 | 77.20s |
| app | data.StudyRepositoryTest | 18 | 1.74s |
| app | data.TrashTest | 5 | 0.44s |
| app | data.backup.BackupArchiveSecurityTest | 28 | 3.06s |
| app | data.backup.BackupCrashWindowTest | 7 | 1.05s |
| app | data.backup.BackupRepositoryTest | 6 | 0.83s |
| app | data.backup.BackupRestoreProtocolTest | 13 | 3.04s |
| app | data.backup.BackupSelfRoundTripTest | 5 | 48.54s |
| app | data.backup.BackupSnapshotStreamingTest | 4 | 5.99s |
| app | data.backup.BackupStreamingRestoreTest | 6 | 113.80s |
| app | data.backup.RestoreJournalFileTest | 7 | 0.08s |
| app | data.backup.RollbackFailureTest | 2 | 0.33s |
| app | data.study.AudioAdmissionTest | 10 | 0.69s |
| app | data.study.ImportToQueueE2ETest | 4 | 0.39s |
| app | data.study.PromptSafetyQueueTest | 7 | 0.50s |
| app | data.study.RatingTransactionTest | 13 | 0.93s |
| app | data.study.SampleDeckPromptTest | 2 | 0.01s |
| app | importing.FlashdeckImportTest | 10 | 0.59s |
| app | notification.ReminderWorkerGateTest | 2 | 0.10s |
| app | pronunciation.AudioCacheNetworkResumeTest | 2 | 2.05s |
| app | pronunciation.AudioCacheRepositoryTest | 19 | 2.21s |
| app | pronunciation.AudioCandidateRankerTest | 11 | 0.01s |
| app | pronunciation.AudioCoverageRealNetworkTest | 5 | 0.09s |
| app | pronunciation.AudioFormatInspectorTest | 14 | 0.02s |
| app | pronunciation.DbPronunciationFactsProviderTest | 10 | 1.14s |
| app | pronunciation.HttpFetcherTest | 16 | 0.33s |
| app | pronunciation.PronunciationResolverTest | 8 | 0.25s |
| app | pronunciation.PronunciationServicePlayOrFetchTest | 20 | 2.26s |
| app | pronunciation.TtsManagerTest | 10 | 0.18s |
| app | pronunciation.WikimediaCommonsSourceTest | 7 | 0.01s |
| app | ui.components.RecallMotionTest | 5 | 1.33s |
| app | ui.imports.ImportScreenTest | 3 | 0.29s |
| app | ui.library.LibraryScreenTest | 4 | 0.59s |
| app | ui.library.TrashScreenTest | 4 | 0.48s |
| app | ui.settings.SettingsScreenTest | 4 | 0.51s |
| app | ui.stats.StatsScreenTest | 4 | 0.44s |
| app | ui.study.StudyAudioWiringTest | 7 | 0.32s |
| app | ui.study.StudyCardContentTest | 9 | 0.46s |
| core | export.CsvExporterTest | 13 | 0.05s |
| core | flashdeck.FlashdeckReaderTest | 17 | 0.14s |
| core | flashdeck.FlashdeckSecurityTest | 15 | 2.32s |
| core | fsrs.FsrsConformanceTest | 3 | 0.19s |
| core | fsrs.SmokeTest | 1 | 0.00s |
| core | importing.ImportPreviewTest | 8 | 0.02s |
| core | importing.ImportPromptGuardTest | 9 | 0.01s |
| core | importing.ImportValidatorTest | 23 | 0.28s |
| core | importing.LimitedStreamTest | 10 | 0.14s |
| core | pronunciation.PronunciationPolicyTest | 13 | 0.01s |
| core | queue.QueuePlannerTest | 19 | 0.04s |
| core | recall.PromptPolicyTest | 11 | 0.00s |
| core | stats.StatsMathTest | 10 | 0.01s |
| core | time.LearningCalendarTest | 11 | 0.01s |
| core | ui.IntervalFormatterTest | 12 | 0.02s |

> 类名前缀均为 `com.mustayot.recall.`（`core` 模块为 `com.mustayot.recall.core.`）。

## 测试覆盖了什么

从用例名可以看出的重点领域：

- **备份恢复的崩溃窗口**：新库 rename 失败回滚、媒体与数据库只换了一半、pre_restore 副本写了一半、
  journal 写入失败、并发 awaitRecovery 单飞。这部分是 `data.backup.*` 全套 9 个类 78 个用例。
- **FSRS-6 调度正确性**：`fsrs.FsrsConformanceTest` 与 `core/src/test/resources/fsrs/fixtures.jsonl`
  （1.2 MB 参考向量）对照，确保实现与 FSRS-6 规范一致。该向量由独立 oracle 生成，不是从
  Kotlin 移植代码反推的，因此能真正验证实现而非自证。

  > 注：`FsrsConformanceTest.kt` 的注释里仍引用 `evidence/p0/fsrs/fixtures.jsonl` 与
  > `tools/oracle/generate_fixtures.py`，这两处已在归档时移除。用于运行的向量副本仍在
  > `core/src/test/resources/fsrs/fixtures.jsonl`，测试不受影响；但若要重新生成该向量，
  > 需要重写 oracle 脚本。
- **词库导入的安全边界**，三层防线各有专门测试：
  - `flashdeck.FlashdeckSecurityTest`（15 用例）：打包格式的恶意构造——符号链接条目、加密条目、
    路径归一化后重复、NUL 名字、超长名字、非白名单扩展名、中央目录声明大小与实际不符。
  - `importing.LimitedStreamTest`（10 用例）：流式解析的资源上限——单字段超 16 KiB 即抛
    `EntryTooLarge`、总字节超限在读到上限那一刻中断而不读完整流、`skip` 不能用来绕过计数。
  - `importing.ImportPromptGuardTest`（9 用例）：导入提示文本的质量——提示含目标答案判为泄露、
    多义词缺消歧语境、占位提示过于笼统。
- **数据库迁移**：`MigrationMechanismTest`、`MigrationV2ToV3Test` 覆盖 Room v2 → v3 的
  `MIGRATION_2_3`，schema 快照见 `recall/app/schemas/`。
- **发音功能（已关闭）**：`pronunciation.*` 全套 11 个类 122 个用例，验证候选排序、
  格式嗅探、缓存续传、IPv4/IPv6、TTS 兜底。功能虽由 `AudioFeatureGate` 关闭，逻辑仍在。

## 如何复现

```powershell
. .\tools\env.ps1
cd .\recall
cmd /c "gradlew.bat :core:test :app:testDebugUnitTest --console=plain --no-daemon"
```

结果输出在 `recall/app/build/test-results/` 与 `recall/core/build/test-results/`。

上表 506 个用例全部是 JVM 单元测试，不依赖设备。仓库中没有 `androidTest`（真机仪器测试）。
