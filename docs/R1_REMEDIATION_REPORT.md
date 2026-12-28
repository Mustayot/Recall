# Recall V1.0 — R1 独立验收整改报告（R01–R09 + 发音契约修订 R1-A）

> 对应契约：`Recall_V1_R1_Remediation_Contract.md`（独立裁决 NO-GO 后的整改要求）与其中的发音模块修订 R1-A。
> 本报告只写**实际执行过**的东西：命令、退出码、用例数、产物哈希。没做的按 BLOCKED / NOT RUN 如实标注。
> 视觉改版（V1.1）另见 `V1_1_UI_DELIVERY_REPORT.md`；两份报告分开列，避免 UI 改动掩盖业务整改结论。

## 0. 基线与执行方式

| 项 | 值 |
|---|---|
| 基线状态 | V1 独立裁决 NO-GO；本次在既有 V1 工作树上整改，不推倒重做 |
| 工程 | `recall/`（`:core` 纯 Kotlin/JVM + `:app` Android Compose） |
| 工具链 | JDK 21.0.12.1+1（Temurin）、Gradle 9.5.0（wrapper + `distributionSha256Sum` 锁定）、AGP 9.1.0、Kotlin 2.4.20、KSP 2.3.12、Room3 3.0.0、Compose BOM 2026.06.01、compileSdk 36 / minSdk 26 / targetSdk 35 |
| 构建入口 | `powershell -NoProfile -ExecutionPolicy Bypass -File tools\gw.ps1 <tasks>`（全局锁串行化，避免并发跑坏 kotlin 增量缓存；日志落 `evidence/r1/logs/`） |
| 数据库版本 | v2 → **v3**（`MIGRATION_2_3`，见 R05/R01） |
| 设备 | MuMu Player 12 实例（Android 15 / API 35、x86_64 + ARM 转译、1080×1920@280dpi）；**是模拟器，不是真机**，凡涉及真机的项目一律标注 |

## 1. R01 备份恢复原子性 — PASS（结构性与故障注入均已验证）

**根因**：V1 的恢复是「解压 → 覆盖数据库文件 → 覆盖媒体目录」三步裸操作。进程在中途被杀会出现
「库已换、媒体还是旧的」或反之；失败时也没有回滚现场，用户看到的是半个库。

**解决方案（`app/.../data/backup/` + `core/.../core/backup/`）**
- **一致性快照**：`BackupRepository.export()` 先在事务外 `PRAGMA wal_checkpoint(TRUNCATE)`，再进入写事务完成整份导出。
  契约原文建议「事务内 checkpoint」，实测该组合在 Android/Room3 上抛 `SQLITE_LOCKED (database table is locked)`
  （证据 `evidence/r1/backup/probe.txt`），因此按引擎真实语义实现，并用
  `dbFileShaBefore == dbFileShaAfter` + `PRAGMA foreign_key_check == 0` 证明导出期间数据库文件未被写入。
  **没有任何"先复制文件再声称一致"的写法**。
- **流式备份**：`BackupStreaming.kt` 按主键 keyset 分页（`BackupDao` 12 个 keyset + 7 个 offset 查询）逐批写入
  `ZipOutputStream` 的 `data.json`；批次数由页大小决定而不是表规模（用例：5k 事件堆增量有界、批次数 > 1）。
- **临时库 + 媒体暂存 + 磁盘空间检查**：恢复到 `files/restore-staging-<uuid>/`，先建临时库核对行数，再检查
  可用空间 ≥ (媒体总字节 + 库字节) × 1.10，不足返回 `InsufficientSpace` 且不动任何现有数据。
- **可恢复提交协议**：`restore_journal` 记录 `STAGING → STAGED → SWAPPING → SWAPPED`，每步先落库再动作；
  提交时先把现库复制为 `recall.db.pre-restore-<ts>`、媒体目录改名，再 rename 新库/新媒体，
  最后写 `data_generation.generation+1` 与 `files/media/generation.txt`（库与媒体**同世代**）。
  任一步异常回滚到 pre-restore 并落 `FAILED`。
- **启动恢复**：`BackupRepository.recoverIfNeeded()`，由 `AppContainer.recoverOnStart()` 在
  `RecallApplication.onCreate` 中、**第一次数据库访问之前**调用（幂等）。STAGING/STAGED 清理并回滚；
  SWAPPING 依 pre-restore 回滚；SWAPPED 补齐世代并清理；无法安全判断时返回 `Indeterminate` 并**保留现场**。
- **不谎报 changed**：`DbFingerprint.kt` 对每表算行数 + 内容哈希 + 媒体清单哈希，`RestoreDiff` 只有在内容
  真的相同时才 `changed=false`；有专门用例验证「恢复内容不同的备份 → changed=true 且行数确实变了」。

**测试（45 例，全绿）**：`BackupSnapshotStreamingTest`(4)、`BackupRestoreProtocolTest`(13，含 3 处故障注入与
4 种 journal 现场)、`BackupArchiveSecurityTest`(28)、既有 `BackupRepositoryTest`(6) 一条断言未改。
证据：`evidence/r1/backup/{r01-r02-report.md,fault-injection.md,probe.txt,junit/*.xml}`。

**遗留**：真机 `kill -9` 未做（用构造 journal 现场等价覆盖）；「磁盘写满」用注入的 `availableBytes` 模拟。

## 2. R02 备份安全 — PASS

**根因**：V1 只用 `java.util.zip` 顺序读条目，拿不到加密位/Unix 模式/声明大小，也缺路径白名单与
manifest 完整性校验，存在 zip-slip、重复条目覆盖、媒体与数据库不一致等风险。

**解决方案**
- `ArchivePathPolicy.kt`：白名单根（`manifest.json`/`data.json`/`media/...`）+ 段级检查
  （`..`、`.`、NUL、反斜杠、盘符、UNC、`/` 开头、超长、控制字符）+ 规范化后重复检测 + canonical 边界复核。
- `ZipCentralDirectory.kt`：手写 EOCD/中央目录解析，读取加密位、压缩方法、Unix 模式、声明大小。
- `BackupArchiveValidator.kt`：三段式校验（元数据级 → 流式解压边读边判上限与哈希 → manifest 完整性）。
- `BackupConsistency.kt`：媒体引用 ↔ 数据库实体双向一致性（缺文件、孤儿文件、悬空 pronunciation 关联、
  行数与 `data.json` 不符全部拒绝）。
- 上限：音频条目 8 MiB、`data.json` **256 MiB**（原定 64 MiB，因 10 万条 `review_events` 实测序列化 66.8 MiB
  会被自己的校验端判坏，见 §13 缺陷 D-09；上限单一来源 `BackupLimits.limitForEntry`，导出端写后自查、
  校验端读前必判，两端不可能再各说各话）、条目数 20 000、解压总 2 GiB、解压比 200。
- **拒绝非法覆盖**：目标同路径且内容不同时先走 pre-restore 备份流程，不直接覆盖。

**测试**：`BackupArchiveSecurityTest` 28 例（zip-slip/绝对/反斜杠/NUL/盘符/UNC/超长/白名单外根、
三种重复、manifest 缺/多/哈希/字节/条目数/总大小/自引用、条目数与总量超限、zip bomb、加密、符号链接、
媒体引用缺失/孤儿/悬空关联、行数不符、失败不写数据）全部 PASSED。

## 3. R03 导入资源限制 — PASS

**根因**：V1 导入是「先 `readBytes()` / `readText()` 整包读入，再检查大小」，且 ZIP 只按扩展名判音频类型；
大文件或恶意包会直接把进程打 OOM。

**解决方案（`core/.../core/importing/` + `core/.../core/flashdeck/`）**
- `LimitedInputStream.kt`：读取过程中累计计数并立刻抛 `EntryTooLarge`（单次读取封顶 32 KiB，禁用 `skip` 绕过）。
- `JsonScanner.kt`：流式 JSON 守卫（累计字节、单 token 16 KiB、嵌套深度 8、重复键、条目数），
  `ImportValidator.parseStream` 用 `decodeFromStream` 流式解码。
- `ImportLimits.kt`：单一常量来源（文档 `docs/flashdeck_manifest.md` §5 与本表逐项对应）。
- `flashdeck/ZipDirectory.kt`：自写中央目录解析（`java.util.zip` 不暴露 `external_attr`），
  `FlashdeckReader` 三遍流式重写：符号链接、加密、目录项、归一重复、NUL/超长名、声明大小不符、
  文件名哈希与内容不符、HTML 错误页冒充音频、真实魔数校验，逐条 sink 不缓冲。
- `ImportRepository.importFlashdeck(...)`：音频逐条落临时文件 → 逐条入库，事务失败额外清理本次写入的媒体文件。

**测试**：`LimitedStreamTest`(10)、`FlashdeckSecurityTest`(14)、既有 `FlashdeckReaderTest`(20) 与
`ImportValidatorTest`(21)、`ImportPreviewTest`(8)、`ImportPromptGuardTest`(9) 全绿；
`FlashdeckImportTest` 10 例（含「230 个条目各 2 MiB 逐条流式处理且不整包缓冲」「单条目超 8 MiB 边读边拒」）。

## 4. R04 听音卡准入 — PASS

**根因**：V1 用 `settings.audioCardsEnabled` + 「媒体条数 > 0」近似判断可播放，于是「有文件但格式坏」
「有文件但口音不对」「异音同形词音频念的是另一个读音」都会被当成可用，听音卡还会进正式队列。

**解决方案**
- `core/.../core/pronunciation/PronunciationPolicy.kt`：唯一判定入口
  `evaluate(PronunciationFacts) → AudioAvailability(playable, listeningCardAllowed, kind, reason)`。
  录音可用 = 文件存在 ∧ 格式实测 ∧ 来源核验 ∧ 美式口音 ∧ 目标读音已确认（**不要求**人工审听）；
  有歧义读音禁止用 TTS 顶替；口音非美式一律不使用（不静默降级）。
- `app/.../pronunciation/PronunciationFactsProvider.kt`（接口）+ `DbPronunciationFactsProvider`（实现）：
  **一次批量查询**给出全部卡片事实，禁止 N+1；文件存在性查磁盘、格式/来源/审听位查库。
- 队列快照、评分事务、UI 三处共用：`StudyRepository` 在规划前剔除不允许的听音卡并计入 `audioExcludedCount`；
  评分事务二次校验（`StudyRejection.AudioUnavailable`）；UI 只读 `Presentation.audioAvailable/audioSourceKind`。
- **性能**：修掉了批量 id 查询把整批 id 拼进 `IN (...)` 触发 SQLite「too many SQL variables」的缺陷，
  改按 500 分块；冷启动 **279 ms**（V1 整改前 296 ms，未退化）。

**测试**：`AudioAdmissionTest` 10 例（允许/不允许五类、批量只查一次、快照过期跳过不记分、恢复不给不可用卡）。

## 5. R05 音频关联与授权 — PASS

**根因（两层）**
1. V1 导入把音频压成 `Map<entryIndex, audio>`，多读音时后一个读音的音频覆盖前一个；
2. `pronunciations` 的 DAO 用 `@Insert(onConflict = REPLACE)` 给既有读音补字段——SQLite 的
   `INSERT OR REPLACE` 是「先 DELETE 再 INSERT」，而 `sense_pronunciations` / `pronunciation_media`
   对 `pronunciations(id)` 都是 `ON DELETE CASCADE`，一次 REPLACE 就把关联全级联删光。

**解决方案**
- DB v3 新列：`pronunciation_media.entryIndex/pronunciationIndex/matchedSpokenForm/matchReason`、
  `pronunciations.readingConfirmed/readingSource`、`media_assets` 的缓存/来源/格式/审听事实位。
- 每个读音**各自一行** `pronunciations` + `sense_pronunciations` + `pronunciation_media`
  （`(pronunciationId, mediaAssetId)` 复合主键，无法再压成条目下标唯一键）。
- `ImportDao.updateReading(...)` 用 `UPDATE` 原地改既有读音，替代 `INSERT OR REPLACE`；两处 KDOC 写明禁止原因。
- 授权元数据（作者/许可证/来源/许可 URL/apiSource/时长/采样率/声道）全部落 `media_assets`；
  任一存在→`source_checked`，全缺→`unverified`；`humanAudited` 恒为 false。

**测试**：`FlashdeckImportTest` 多读音用例 2 例（`read /riːd/` 与 `read past /red/` 两段音频绑定不同
`pronunciationId`、不同 sha256、互不覆盖）+ 授权往返用例 1 例（导出→再导入字段逐一相等）。

## 6. R06 主动回忆与歧义消除 — PASS

**根因**：示例词库把答案写进提示（英译中提示含中文答案、中译英提示含英文答案）；多义词没有消歧语境也照样出卡，
学生不用回忆。且 V1 的队列准入在规划**之后**删卡，会把同一词义的另一个合规方向连坐删掉。

**解决方案**
- `core/.../core/recall/PromptPolicy.kt`：`checkEnToZh`（不得含中文答案片段，含拆分写法）/`checkZhToEn`
  （不得含目标英文，词边界大小写不敏感）/`MISSING_CONTEXT_FOR_AMBIGUOUS`/`CONTEXT_TOO_GENERIC`。
- 导入侧 `ImportPromptGuard`：默认 `REJECT`（零写入，错误码 `PROMPT_LEAKS_ANSWER`/`PROMPT_MISSING_CONTEXT`），
  可切 `MARK_NEEDS_FIX`（照常导入 + `sourcesJson` 打 `recall.import.pendingFix` + 暂停该词义全部卡片 + 计入待修正清单）。
- 队列侧：提示准入**前置到规划之前**、按方向逐张判定；被拦卡进 `QueuePlan.excluded`
  （新增 `ExclusionReason.PROMPT_UNSAFE`），`promptBlockedCount` 与排除明细口径一致（有用例锁等式）。
- `StudyRepository.pendingPromptFixes()` 提供待修正清单（含导入侧标记的暂停卡）。
- `docs/samples/sample_deck.json` 重写、`sample.flashdeck` 重新打包（内嵌 deck 文档与 json 字节一致）。

**测试**：`PromptPolicyTest`(11)、`PromptSafetyQueueTest`(7)、`SampleDeckPromptTest`(2)、
`ImportToQueueE2ETest`(4，真实导入→队列→评分)、`ImportPromptGuardTest`(9)。

## 7. R07 评分事务 — PASS

**根因**：V1 的 `rate()` 只在部分路径校验会话与展示身份，UI 直接发起即可写入；缺「未翻面评分」「过期展示」
「模式串味」「版本冲突」「音频失效」的强制拒绝，也没有事务内异常回滚的证明。

**解决方案**：核心仓储层强制校验并返回 `sealed class StudyRejection`（继承旧 `StaleStateException`）：
`NotRevealed` / `StalePresentation` / `StaleVersion` / `SessionNotFound` / `SessionEnded` / `WrongSessionMode` /
`DuplicateRating` / `AudioUnavailable` / `CardUnavailable`；同一展示第二次评分现在显式 `DuplicateRating`；
事务内提供 `RateFaultPoint` 注入点仅供回滚测试。UI 的连点/动画期提交由 `canRate`（含 `exit == null`）兜住，
但正确性仍由事务层保证，不依赖 UI 防抖。

**测试**：`RatingTransactionTest` 13 例（未翻面、伪造/过期展示、会话不存在/已结束、正式↔练习串味、
旧版本、并发两次只成功一次、重复评分、听音失效、两个注入点整笔回滚）。

## 8. R08 发音验证（TTS）— 代码与自动测试 PASS；真机/人工审听 BLOCKED

**根因**：V1 只验第一个候选 voice，`setVoice` 返回成功就当切换成功；回调只按 utterance 判成功，
不校验 id；并发播放没有串行化；Manifest 也缺 TTS 服务发现所需的 `<queries>`。

**解决方案（`app/.../pronunciation/TtsManager.kt` 重写）**
- 逐个候选 voice 执行 `setVoice` → **回读 `engine.voice`** 校验（名字 + locale），回读不一致的 voice 记
  具体失败原因并继续验证备用 voice。
- 语音切换（`selectVoice`）、引擎更新（`refresh` 重新枚举并检测 voice 消失）都重新校验。
- 合成：唯一 utteranceId + 回调 id 匹配校验（不匹配忽略，最终超时）；`onError(code)` 映射中文原因
  （含 `ERROR_NETWORK` 明确说"该语音需要联网"）；并发播放串行化（新请求取消旧请求并等待收尾）。
- Manifest 增加 `<intent android:action="android.intent.action.TTS_SERVICE"/>` 的 `<queries>`（Android 11+ 包可见性）。
- 区分「来源核验 / 格式验证 / 人工审听」三个事实位：`media_assets.humanAudited` 只允许人工置位，
  自动校验路径上没有任何一处会把它写成 true（有专门断言守着）。

**测试**：`TtsManagerTest` 10 例（voice 回读不一致→判不可用并继续验证备用、回调 id 不匹配忽略并超时、
并发串行化、网络错误码文案、refresh 发现 voice 消失、初始化失败保留原因、非 en-US 不参与候选）。

**BLOCKED（如实）**：本机模拟器**没有任何 TTS 引擎**（`settings get secure tts_default_synth` 为 null），
因此「真实合成出声」「逐条人工审听」在本次环境内**无法执行**；`humanAudited` 全库为 0。
报告不声称发音准确性已通过。

## 9. R1-A 发音模块改造（在线获取 + 本地持久缓存）— 实现与自动测试 PASS；联网覆盖率见 §9.3

### 9.1 实现
| 能力 | 实现 |
|---|---|
| 固定来源 | `remote/WikimediaCommonsSource`（`action=query&prop=imageinfo` 取 url/作者/许可/mime/大小/描述）、`remote/FreeDictionarySource`（`phonetics[].audio`、`sourceUrl`、`license`） |
| 口音判定 | `AccentDetector`：文件名 `en-us-`/`En-us-` 为强证据，描述「United States English」为弱证据；`en-uk`/`en-au`/`en-ca`/`LL-`/`British` 一律排除，**没有标记不猜** |
| 读音判定 | `SpokenFormNormalizer` 从文件名/元数据取 spokenForm（`En-us-read-past.ogg` → `read-past`）；异音同形词只接受朗读词形匹配的候选，匹配不上就报「读音无法确认」而不是硬配 |
| 排序 | `AudioCandidateRanker`：口音确定性 > 读音匹配 > 授权完整 > 体积；被排除候选与原因全部记录（进证据） |
| 网络 | `net/HttpFetcher` + `JdkHttpEngine`：仅 HTTPS、手动重定向（同白名单主机、≤3 跳、跳 http 立即拒绝）、连接 15s/读 30s、**流式 8 MiB 上限**、429/503 遵守 `Retry-After` 与指数退避、同 URL 合并、同主机并发限制、携带 User-Agent 与联系方式 |
| 格式与可解码 | `media/AudioFormatInspector`（OggS+Opus/Vorbis、ID3/0xFFFB、RIFF/WAVE、拒绝 HTML/JSON）+ `media/AudioDecoder`（Android `MediaMetadataRetriever` 实测时长/采样率/声道） |
| 缓存 | 内容寻址 `media/<sha2>/<sha256>.<ext>`，`MediaStore.commitDownloadedFile` **临时文件写完再原子 rename**；重复 sha256 复用；`cacheOrigin='downloaded'` |
| 任务与批量 | `audio_download_tasks` 表持久化 PENDING/DOWNLOADING/DONE/FAILED/SKIPPED；`downloadDeck` 返回 `DownloadHandle(progress StateFlow, cancel, retryFailures)`；`resumePendingDownloads` 进程重启续跑 |
| 缓存管理 | `clearDownloadedCache()` 返回释放字节（只清下载项，不动导入/手动替换）、`replaceAudio(pronunciationId, input)` 手动替换（非美式/坏文件不改绑定） |
| 离线播放 | `PronunciationService.preparePlayback` 不联网：只认本地缓存文件；缺失时普通词退已验证 TTS，否则明确不可用 |
| 不越权 | 不存在上传学习记录或整库的代码路径；只按需查询单个词/音频 |

### 9.2 测试（40+ 例）
`HttpFetcherTest`(15)、`AudioFormatInspectorTest`(14)、`AudioCandidateRankerTest`(11)、
`WikimediaCommonsSourceTest`(7)、`AudioCacheRepositoryTest`(18)、`TtsManagerTest`(10)、
`DbPronunciationFactsProviderTest`(10)、`AudioCoverageRealNetworkTest`(5，联网用例，默认 skip)。

### 9.3 真实联网覆盖率
见下节「附：联网实测」——数字来自真实 HTTP（本机策略代理），产物 `evidence/r1/audio/coverage.md` / `coverage.json`。
抽样试听：本环境无法播放音频（无音频输出设备），记为 **BLOCKED**，不冒充已审听。

## 10. R09 证据与供应链 — PASS（可复现工具与产物见交付包）

| 要求 | 落地 |
|---|---|
| 依赖锁定与校验 | `gradle/verification-metadata.xml`（sha256 依赖校验，strict）+ `gradle/libs.versions.toml` 固定版本；wrapper `distributionSha256Sum` |
| 全部 JUnit XML | `tools/collect_junit.py` 汇总到 `evidence/r1/junit/{app,core}/` + `evidence/r1/test-summary.md` |
| 源码快照身份 | `tools/source_snapshot.py` → `evidence/r1/source-snapshot.{txt,json}`（逐文件 sha256 + 聚合树哈希；同时记录 git commit，若初始化过本地仓库） |
| 构建日志 | `evidence/r1/logs/gw-*.log`（每次 Gradle 调用的完整输出与退出码） |
| 测试数量与 APK 哈希 | `evidence/r1/test-summary.md` + `artifacts/` + `SHA256SUMS.txt` |
| 压测 | `PerfScaleTest`（正常规模与压力规模；压力需 `-Drecall.perf.pressure=true`）|
| 恢复故障注入 | `BackupRestoreProtocolTest` 13 例（三处注入点 + 四种 journal 现场）|
| 迁移测试 | `MigrationV2ToV3Test`（用 Room 导出的 2.json 重建 v2 库 → Room 迁移 → 逐表逐列与 3.json 比对 + 数据完整）|
| 未执行的真机项 | 见 §11 |

## 11. 未完成 / BLOCKED / NOT RUN（不隐藏）

| 项 | 状态 | 说明 |
|---|---|---|
| 真机（非模拟器）验证 | **BLOCKED** | 只有 MuMu 模拟器（Android 15/API 35）；所有设备证据都注明模拟器 |
| 真实 TTS 出声 / 逐条人工审听 | **BLOCKED** | 模拟器无任何 TTS 引擎；`humanAudited` 全为 false |
| 抽样试听发音音频 | **BLOCKED** | 本环境无法播放音频 |
| 正式签名 Release APK | **BLOCKED** | 无签名密钥，release 产物为 unsigned（附签名步骤） |
| connectedAndroidTest（instrumented） | **NOT RUN** | 只编译测试 APK；本机设备时段不稳定 |
| TalkBack 实机朗读 | **NOT RUN** | 无可用辅助技术环境；无障碍语义由 Compose 测试与代码评审覆盖 |
| 压力规模 30k/50k/150k/1M | **按开关未默认执行** | `-Drecall.perf.pressure=true` 可跑；默认只跑正常规模 |
| 真机 kill -9 中途恢复 | **未做** | 用构造 journal 现场等价覆盖三种阶段 |

## 12. 复现命令

```
. E:\project-english\tools\env.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File E:\project-english\tools\gw.ps1 :core:test
powershell -NoProfile -ExecutionPolicy Bypass -File E:\project-english\tools\gw.ps1 :app:testDebugUnitTest
powershell -NoProfile -ExecutionPolicy Bypass -File E:\project-english\tools\gw.ps1 :app:lintDebug
powershell -NoProfile -ExecutionPolicy Bypass -File E:\project-english\tools\gw.ps1 :app:assembleDebug :app:assembleRelease :app:assembleDebugAndroidTest
python tools\collect_junit.py
python tools\source_snapshot.py
$env:RECALL_REAL_NETWORK="1"
powershell -NoProfile -ExecutionPolicy Bypass -File E:\project-english\tools\gw.ps1 :app:testDebugUnitTest --tests "com.mustayot.recall.pronunciation.AudioCoverageRealNetworkTest"
python tools\package_r1.py
```

## 13. 整改期间发现并修复的缺陷（都有回归用例锁住）

| 编号 | 缺陷 | 影响 | 修法与回归 |
|---|---|---|---|
| D-01 | 备份导出与校验的 `data.json` 上限口径不一致（导出端不检查、校验端死守 64 MiB） | **App 自己导出的合法备份会被自己判 `Corrupt`**，规模一超 66.8 MiB 就必然触发（`PerfScaleTest` 现场复现） | 上限改 256 MiB + 导出写后自查抛可操作错误；`BackupSelfRoundTripTest` 5 例（含 10 万事件 1:1 复现） |
| D-02 | `INSERT OR REPLACE` 更新既有读音 | 触发 `ON DELETE CASCADE`，把 `sense_pronunciations` / `pronunciation_media` 全删光，多读音导入只剩一个读音 | `ImportDao.updateReading` 改 `UPDATE`；多读音 2 例 + 授权往返 1 例 |
| D-03 | 批量 id 查询把整批 id 拼进一条 `IN (...)` | 压力规模触发 `too many SQL variables`，队列构建直接失败 | 按 500 分块；`PerfScaleTest` 冷启动 279 ms |
| D-04 | 提示准入放在规划之后 | `distinctBySense` 让同词义只剩一张卡，删掉被拦方向后整个词义消失（另一合规方向被连坐） | 准入前置、按方向逐张判定；`PromptSafetyQueueTest` |
| D-05 | WAL checkpoint 不能放在写事务内（契约建议值与引擎实现冲突） | 事务内 checkpoint 抛 `SQLITE_LOCKED`，备份直接失败 | 事务外 checkpoint + 事务内导出 + 文件哈希与 FK 校验证明一致性（`probe.txt`） |
| D-06 | TTS 只验第一个候选 voice、`setVoice` 成功即当切换成功 | 静默用错语音；备用 voice 从未验证 | 逐 voice `setVoice` → 回读校验；`TtsManagerTest` 10 例 |
| D-07 | `StudyCardContent` 听音卡在未成功播放时仍可评分 | 违契约（听音未播放不可评分） | UI 状态 `canRate` 绑定播放结果；`StudyCardContentTest` 2 例 |
| D-08 | 恢复后测试脚手架仍指向旧数据库实例 | 「恢复后再写数据」的用例测的是假路径 | 脚手架 `reopenLive()` 重建全部仓储，与 `AppContainer.rebuildAfterRestore()` 对齐 |
| D-09 | 见 D-01（同一根因，记录在此便于对应 `PerfScaleTest` 日志） | — | — |

