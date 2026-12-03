# Recall V1.0 — R1 整改接口锁定（Lead 唯一维护）

> 本文件是 R01–R09 + R1-A 整改期间的**接口与所有权锁**。子代理只读本文件，不得修改。
> 任何跨模块签名变更必须先由 Lead 改本文件再改代码。

## 0. 铁律

1. 只改自己 scope 内的文件；scope 冲突先找 Lead，不要抢着改。
2. **禁止推倒重做**：保留现有架构、FSRS、UI 视觉、已有通过用例。
3. 不许删失败用例、不许降断言、不许把 mock 当端到端证据、不许把自动校验写成「已人工审听」。
4. 中文注释/文档；代码标识符英文。
5. **本机 PowerShell 读写 UTF-8 中文会把文件毁成乱码**：改文件只用 `edit`/`write` 工具或 python `io.open(...,encoding='utf-8')`，禁用 `Set-Content`/`Get-Content|Out-File`。
6. 跑 Gradle 一律用 `pwsh -File E:\project-english\tools\gw.ps1 <任务...>`（带全局锁，避免并发把 kotlin 缓存跑坏）。禁止直接调 `gradlew.bat`。
7. 新增测试必须能被 `:app:testDebugUnitTest` / `:core:test` 直接跑到（JUnit4 + `@Test`，Robolectric 只在需要 Android 时用）。

## 1. 所有权（文件级）

| 单元 | 独占可写路径 | 禁止触碰 |
|---|---|---|
| Lead | `core/.../core/pronunciation/**`、`core/.../core/domain/Model.kt`、`app/.../data/db/Entities.kt`、`RecallDatabase.kt`、`Mappers.kt`、`MediaStore.kt`、`AppContainer.kt`、`ui/**`、`notification/**`、root gradle/manifest、`docs/**`（除 samples）、`*.md` 报告、`tools/**` | — |
| 备份单元（R01/R02） | `core/.../core/backup/**`、`app/.../data/backup/**`、`app/.../data/db/BackupDao.kt`、`app/.../data/db/RestoreJournalDao.kt`、`app/src/test/**/data/backup/**`、`app/src/test/**/data/BackupRepositoryTest.kt` | Entities/RecallDatabase/MediaStore/StudyRepository |
| 导入单元（R03/R05） | `core/.../core/importing/**`、`core/.../core/flashdeck/**`、`app/.../data/ImportRepository.kt`、`app/.../data/db/ImportDao.kt`、`app/src/test/**`（导入相关）、`core/src/test/**/importing/**`、`core/src/test/**/flashdeck/**` | ImportRepository 以外 data/ 文件 |
| 发音单元（R08/R1-A） | `app/.../pronunciation/**`、`app/.../data/db/AudioDao.kt`、`app/src/test/**/pronunciation/**`、`evidence/r1/audio/**`、`evidence/p0/pronunciation/**`、`app/src/main/assets/pronunciation/**` | StudyRepository、Entities、UI、MediaStore |
| 学习单元（R04/R06/R07） | `app/.../data/StudyRepository.kt`、`app/.../data/db/StudyDao.kt`、`app/.../data/CatalogRepository.kt`、`app/src/test/**/data/StudyRepositoryTest.kt`、`docs/samples/**` | 发音模块内部实现、Entities、RecallDatabase |

共享文件（Entities、RecallDatabase、MediaStore、DAOs 骨架、AppContainer、UI）只有 Lead 改；需要新查询就向 Lead 提需求（写在 `evidence/r1/requests/<单元>.md`）。

## 2. 数据库 v3（Lead 已实现，直接编译依赖）

`RecallDatabase.VERSION = 3`，`MIGRATION_2_3` 已写好。新增/变更：

### `media_assets` 新增列
| 列 | 类型 | 默认 | 语义 |
|---|---|---|---|
| `remoteUrl` | TEXT? | null | 下载来源的最终 URL（HTTPS） |
| `cacheOrigin` | TEXT | `"imported"` | `imported` / `downloaded` |
| `fetchedAtUtcMillis` | INTEGER? | null | 下载完成时间 |
| `formatVerified` | INTEGER | 0 | 容器/编码/可解码性已实测通过 |
| `formatVerifiedAtUtcMillis` | INTEGER? | null | |
| `durationMs` | INTEGER? | null | 实测时长 |
| `sampleRateHz` | INTEGER? | null | |
| `channels` | INTEGER? | null | |
| `accent` | TEXT? | null | `en-US` / `en-GB` / `unknown` |
| `humanAudited` | INTEGER | 0 | **只有真人听过才可 true** |
| `auditedAtUtcMillis` | INTEGER? | null | |
| `apiSource` | TEXT? | null | `commons` / `freedictionary` / `wiktionary` / `kaikki` / `import` |

### `pronunciation_media` 新增列（R05）
| 列 | 类型 | 默认 | 语义 |
|---|---|---|---|
| `entryIndex` | INTEGER? | null | 该音频在导入条目里的条目下标 |
| `pronunciationIndex` | INTEGER? | null | 条目内读音下标 |
| `matchedSpokenForm` | TEXT? | null | 该音频实际朗读的词形（如 `read` / `read past`） |
| `matchReason` | TEXT? | null | 关联依据（文件名 / API 元数据 / 手工指定） |

**禁止**把多读音音频压成 `Map<entryIndex, audio>`：每个 (pronunciationId, mediaAssetId) 一行，且必须能与 `pronunciations.id` 双向追溯。

### `pronunciations` 新增列
| 列 | 类型 | 默认 | 说明 |
|---|---|---|---|
| `readingConfirmed` | INTEGER | 0 | 异音同形词的**具体读音**已被来源确认（非靠拼写猜） |
| `readingSource` | TEXT? | null | 读音确认依据 URL/说明 |

### 新表
- `data_generation(id INTEGER PK=1, generation INTEGER, mediaGeneration INTEGER, committedAtUtcMillis INTEGER)`
  —— 数据库与媒体目录必须同世代；`files/media/generation.txt` 存同一世代号。
- `restore_journal(id TEXT PK, phase TEXT, stagingDir TEXT?, preRestoreDbPath TEXT?, preRestoreMediaPath TEXT?, startedAtUtcMillis INTEGER, updatedAtUtcMillis INTEGER, errorMessage TEXT?, dbGeneration INTEGER, mediaGeneration INTEGER)`
  —— 恢复提交协议日志；`phase ∈ {STAGING, STAGED, SWAPPING, SWAPPED, FAILED}`；进程启动时按 phase 回滚或续做。
- `audio_download_tasks(id TEXT PK, pronunciationId TEXT, word TEXT, remoteUrl TEXT, apiSource TEXT, state TEXT, attempts INTEGER, lastError TEXT?, createdAtUtcMillis INTEGER, updatedAtUtcMillis INTEGER)`
  —— 批量下载/断点恢复；`state ∈ {PENDING, DOWNLOADING, DONE, FAILED, SKIPPED}`。
  索引：`pronunciationId`、`state`。

DAO 骨架（已存在，单元内扩展方法）：
- 备份：`app/.../data/db/BackupDao.kt` + `RestoreJournalDao`（同文件）
- 音频：`app/.../data/db/AudioDao.kt`
- 导入：`app/.../data/db/ImportDao.kt`
- 学习：`StudyDao.kt`（Lead 维护，需要新查询写请求文件）

## 3. 统一发音可用性策略（R04，Lead 已实现）

`core/src/main/kotlin/com/mustayot/recall/core/pronunciation/PronunciationPolicy.kt`

```kotlin
enum class AudioSourceKind { RECORDING, TTS, NONE }

data class PronunciationFacts(
    val isAmbiguousReading: Boolean,        // 异音同形词/同音词组/未确认读音短语
    val recordingPresent: Boolean,          // 文件存在
    val recordingFormatVerified: Boolean,   // 可解码且容器/编码合法
    val recordingSourceVerified: Boolean,   // 来源/授权核验过（sourceRefs + license）
    val recordingHumanAudited: Boolean,
    val recordingAccentAmerican: Boolean,
    val recordingReadingConfirmed: Boolean, // 该音频确实念的是目标读音
    val ttsEngineVerified: Boolean,         // 引擎+voice 实际回读校验通过
    val ttsVoiceName: String? = null,
    val homophoneGrouped: Boolean = false,  // 同音词组：听音卡不可用
)

data class AudioAvailability(
    val playable: Boolean,          // 卡片上「发音」按钮是否可用
    val listeningCardAllowed: Boolean, // 是否允许进入 audio_to_meaning 正式队列
    val kind: AudioSourceKind,
    val reason: String?,            // 面向用户的中文原因
)

object PronunciationPolicy {
    fun evaluate(facts: PronunciationFacts): AudioAvailability
}
```

规则（R1-A 口径）：
- 录音可用 = `recordingPresent && recordingFormatVerified && recordingSourceVerified && recordingAccentAmerican && recordingReadingConfirmed`（**不要求**人工审听；人工审听只作为 `humanAudited` 单独记录）。
- 普通词听音卡准入 = 录音可用；无录音时 TTS 可用（`ttsEngineVerified`）才准入。
- 异音同形词/同音词/不确定短语听音卡准入 = 录音可用（读音已确认）。
- 任何分支都不得静默降级到英式/未知口音：`accent != en-US` → 不可用。

调用点（必须全部走这里，不得各自判断）：
1. 队列快照（`StudyRepository.startSession/resumeSession`，R04）
2. 评分事务（R07 前置校验）
3. UI 播放按钮与听音卡（`StudyViewModel`/`StudyScreen`）

## 4. 证据路径

- 新增日志/证据：`E:\project-english\evidence\r1\<主题>\`
- JUnit XML：`E:\project-english\evidence\r1\junit\`
- 音频覆盖率报告：`evidence/r1/audio/coverage.md` + `coverage.json`
- 恢复故障注入：`evidence/r1/backup/fault-injection.md`
- 压测：`evidence/r1/perf/`
- 需要 Lead 加的东西：`evidence/r1/requests/<单元>.md`

## 5. 构建

```
pwsh -File E:\project-english\tools\gw.ps1 :core:test
pwsh -File E:\project-english\tools\gw.ps1 :app:testDebugUnitTest
pwsh -File E:\project-english\tools\gw.ps1 :app:lintDebug
pwsh -File E:\project-english\tools\gw.ps1 :app:assembleDebug
```
包装脚本会串行化（同一时间只允许一个 Gradle 进程），日志写到 `evidence/r1/logs/`。
