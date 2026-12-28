# Recall V1.1 — UI 基线冻结（契约 §7 A）

> 产出：UI 单元（ui-unit）。写入原因：Lead 明确指派（`docs/**` 平时归 Lead）。
> 本文档只记录**可核对的事实**；没跑过的东西一律写「未运行」，不补猜测。
> 冻结时间：2026-11-25 00:45（Asia/Shanghai）。

## 0. 一句话结论

R1 整改（R01–R09 + R1-A）的业务修复仍在并行进行中；UI 侧已完成 R04/R06/R08/R1-A 的界面接线，
本轮 V1.1 视觉重构**只动 `app/src/main/kotlin/com/mustayot/recall/ui/**`**（外加本文件与 `evidence/r1/ui/**`、
`evidence/r1/requests/ui.md`），没有触碰 `data/**`、`pronunciation/**`、`notification/**`、
`AppContainer.kt`、`MainActivity.kt`、Entities/DAO/Database、gradle、manifest。

## 1. 基线信息（构建与测试）

| 项 | 命令 | 结果 | 证据 |
|---|---|---|---|
| 主源码编译 | `powershell -File tools\gw.ps1 :app:compileDebugKotlin` | **SUCCESSFUL**，exit 0（最后一次实跑 01:41:18，task 真实执行，6s） | `evidence/r1/logs/gw-20261125-014118--app-compileDebugKotlin.log` |
| app 单元测试（data 包） | `... :app:testDebugUnitTest --tests "com.mustayot.recall.data.*"` | **124 PASSED / 4 FAILED**，exit 1（2026-11-25 00:39 快照，属学习单元在改的业务逻辑） | `evidence/r1/ui/test-log.txt` |
| UI 组件动效测试 | `--tests "com.mustayot.recall.ui.components.*"` | 5 PASSED（Lead 提供） | `app/src/test/.../ui/components/RecallMotionTest.kt` |
| 学习页卡面/评分区测试 | `--tests=com.mustayot.recall.ui.study.*` | **tests=9 skipped=0 failures=0 errors=0**，exit 0（17:41:42Z） | `evidence/r1/ui/junit-study-StudyCardContentTest.xml` |
| `:core:test` | — | **未运行**（由其他单元负责；我不改 core） | — |
| `:app:lintDebug` | — | **未运行** | — |
| `:app:assembleDebug` | — | **未运行**（等业务侧定稿后统一出 APK） | — |

4 个 data 用例失败**不属于 UI**，是学习单元仍在改的 `data/StudyRepository.kt` / `StudyDao.kt` 侧：

1. `PerfScaleTest > measureNormalAndPressureScale`：`SQLiteException … too many SQL variables`（批量 `IN (…)` 超过 SQLite 变量上限，压力规模下触发）；
2. `StudyRepositoryTest > 跨日后隔离按学习日重置`：NPE（`StudyRepositoryTest.kt:385`）；
3. `StudyRepositoryTest > 同词形另一张卡在当日评分后必须被隔离`：断言 `expected:<1> but was:<0>`；
4. `PromptSafetyQueueTest > 英译中提示泄露中文答案的卡不进队列并进入待修正清单`：断言「合规的中译英卡仍应出卡」失败。

以上如实列出，未做任何修改或跳过。

旧界面截图（基线视觉，改动前）：`evidence/p3/screens/`，共 **17 张 PNG** + `screens.md`
（`01-home-empty-light`、`01b-home-with-data`、`02-import-screen`、`02b-import-preview`、`02c-import-done`、
`03-settings`、`04-stats-empty`、`04b-stats-with-data`、`05-library`、`05a-library-empty`、`06-home-dark`、
`07-fontscale-2x`、`08-narrow`、`09-study-front`、`10-study-back`、`11-home-final-apk`、`12-home-after-upgrade`）。

## 2. 现状盘点：页面 × 文件 × 依赖

所有页面都在 `recall/app/src/main/kotlin/com/mustayot/recall/ui/` 下。

| 页面 | Screen | ViewModel | 依赖的仓储 / 服务 |
|---|---|---|---|
| 导航外壳 | `RecallApp.kt`（`RecallRoutes` + 底部四栏 + NavHost） | — | `SettingsRepository.observe()`（主题） |
| 首页 | `home/HomeScreen.kt` | `home/HomeViewModel.kt` | `study`、`catalog`、`settings`、`timeProvider` |
| 学习 | `study/StudyScreen.kt` | `study/StudyViewModel.kt` | `study`、`settings`、`database`（memoryStateDao/FsrsScheduler 试算间隔）、`audioPlayer` |
| 词库 | `library/LibraryScreen.kt` | `library/LibraryViewModel.kt` | `catalog`、`database`、`study` |
| 词库详情 | `library/DeckDetailScreen.kt` | `library/DeckDetailViewModel.kt` | `catalog`、`database`、`settings` |
| 词义编辑器 | `library/SenseEditorScreen.kt` | `library/SenseEditorViewModel.kt` | `catalog`、`database`、`AudioUiBridge`→`audioCache`（手动替换音频） |
| 回收站 | `library/TrashScreen.kt` | `library/TrashViewModel.kt` | `catalog`、`database` |
| 待修正提示（R06 新增） | `library/PromptFixScreen.kt` | `library/PromptFixViewModel.kt` | `study.pendingPromptFixes()` |
| 统计 | `stats/StatsScreen.kt` | `stats/StatsViewModel.kt` | `stats`、`settings`、`timeProvider` |
| 设置 | `settings/SettingsScreen.kt` | `settings/SettingsViewModel.kt` | `settings`、`backup`、`stats`、`catalog`、`database`、`tts`、`reminders`、`audioCache`（经 `AudioUiBridge`） |
| 导入 | `imports/ImportScreen.kt` | `imports/ImportViewModel.kt` | `imports`、`database`（完成页反查待修正词义） |

### 2.1 不动的接口清单（UI 只读调用，禁止 UI 自行实现业务）

- `StudyRepository`：`startSession` / `startPracticeSession` / `resumeSession` / `endSession` /
  `currentPresentation` / `reveal` / `rate` / `ratePractice` / `undoLastRating` / `skipCurrentCard` /
  `homeMetrics` / `pendingPromptFixes`。
- `ImportRepository`：`previewJson` / `previewStream` / `previewFlashdeck` / `importFlashdeck` /
  `commit`（纯 JSON 分支）/ `pendingFixSenseIds` / `batches` / `exportFlashdeck`。
- `BackupRepository`：`export` / `verify` / `restoreIntoScratch` / `swapDatabases` / `writeMedia` /
  `recoverIfNeeded` / `restore`。
- `SettingsRepository`、`StatsRepository`、`CatalogRepository`：现有方法签名全部保持。
- `PronunciationService` / `AudioCacheRepository` / `TtsManager`：UI 只调用
  `downloadDeck` / `cancel` / `retryFailures` / `clearDownloadedCache` / `replaceAudio` /
  `availability` / `refresh` / `voiceVerdicts` / `activeVoiceName` / `speak`。
- 发音可用性判定只有一处来源：`Presentation.audioAvailable / audioReason / audioSourceKind /
  listeningAllowed`（UI 不再自己拼条件，R04）。

## 3. 学习页调用链

```
StudyScreen (Compose, ui/study)
  └─ 只读 StudyUiState + 只发事件：startIfNeeded / reveal / rate / undo / skipCard / playAudio / exit
      └─ StudyViewModel（UDF 状态机）
          ├─ 会话：container.study.startSession|resumeSession|startPracticeSession
          ├─ 翻面：container.study.reveal(sessionId, expectedVersion)
          ├─ 评分：container.study.rate|ratePractice(presentationId, cardId, rating, expectedVersion)
          ├─ 撤销：container.study.undoLastRating(sessionId, expectedVersion)
          ├─ 跳过：container.study.skipCurrentCard(sessionId, expectedVersion)
          ├─ 播放：container.audioPlayer.playFile|speakWord（来源判定已由仓储给出）
          └─ 间隔预览：database.memoryStateDao().byCard + FsrsScheduler.review（只算不写）
              └─ StudyRepository（data/）
                  ├─ 队列快照：QueuePlanner + PronunciationPolicy + PromptPolicy（一次批量取事实）
                  ├─ 评分：db.withWriteTransaction { 校验会话/展示/未翻面/版本/重复/发音 + 写 memory_states / review_events / daily_ledger / sibling_exposure / session 版本 }
                  └─ Room：session_dao / memory_state_dao / review_event_dao / ledger_dao / sibling_dao / card_dao
```

UI 不写数据库、不推间隔、不维护影子队列：`Presentation` 是唯一权威，`sessionVersion` 是乐观锁。

## 4. 页面改动文件清单（UI 单元负责范围）

V1.1 第一阶段（C：学习页）已改：

| 文件 | 改动 |
|---|---|
| `ui/study/StudyScreen.kt` | 重写：顶栏（退出/真实进度/撤销）、4dp 真实进度、叠卡层次 + 横拖回弹（不评分）、
`CardFace`（三角色正面不泄答案、背面内部滚动、方向角标）、`BottomActions`（固定四档 + 真实间隔）、离场快照 `ExitCard`、完成页 `Well done.` /「本轮完成」 |
| `ui/study/StudyViewModel.kt` | 增加离场快照 `CardExitState` / `switchToken` / `animateEnter` / `onCardExitFinished()`；
R04 只读 `Presentation` 四个发音字段；R07 按 `StudyRejection` 分类给中文提示 |
| `ui/study/StudyCardContentTest.kt`（test 源集） | 新增 7 例：三方向正面不泄答案、未揭晓无四档、揭晓后有四档、听音未播放不可评分 |
| `ui/audio/AudioUiBridge.kt` | 桥接 `container.audioCache`（不再自建实例） |
| `ui/library/PromptFixScreen.kt` / `PromptFixViewModel.kt` | 新增 R06「待修正提示」清单页 |
| `ui/library/LibraryScreen.kt` | 新增「待修正提示」入口 |
| `ui/library/SenseEditorScreen.kt` / `SenseEditorViewModel.kt` | R1-A「替换发音音频」（SAF）+ 来源/作者/许可证/核验状态（`humanAudited=false` → 「未人工审听」） |
| `ui/settings/SettingsScreen.kt` / `SettingsViewModel.kt` | 「发音缓存」（条数/字节/按词库批量下载+进度+取消+重试失败+清理缓存）与「语音引擎」（逐个 voice 校验结果、回读校验、安装指引）、抽样试听统计（自动校验 N / 人工审听 M 分开） |
| `ui/imports/ImportScreen.kt` / `ImportViewModel.kt` | `.flashdeck` 改走 `previewFlashdeck` → 确认 → `importFlashdeck`；预览页展示条目/音频/多读音/提示问题清单；完成页展示 `audioLinks` / `needsFixSenses` / 待修正词义「去修正」 |
| `ui/RecallApp.kt` | 新增 `promptfix` 路由；导入页「去修正」跳编辑器 |

V1.1 待改（D 阶段，按契约顺序）：`ui/home/**`、`ui/library/**`（视觉重绘）、
`ui/stats/**`、`ui/settings/**`（视觉重绘，逻辑不动）、`ui/imports/**`（视觉重绘、会话完成页）。

## 5. 已知基线问题（不隐藏）

1. **没有真机**：所有验证在 JVM/Robolectric 上完成，没有截图/录屏证据；性能门槛（冷启动、首卡 p95）
   与 60/120Hz 手感均**未在设备上验证**。UI-02/UI-08/UI-09/UI-11 只能标 `BLOCKED`（无设备）。
2. **没有 TTS 引擎**（JVM 环境）：`TtsManager` 的语音枚举/回读校验只能在真机验证；设置页会如实显示
   「没有可用且校验通过的 en-US 语音」并给安装指引，**不伪造**为可用。
3. **没有人工审听**：`humanAudited` 目前恒为 0，UI 明确写「未人工审听」；抽样试听统计的两个数字分开显示。
4. **data 包有 4 个失败用例**（见 §1），属于学习单元在改的业务逻辑，UI 未掩盖、未放宽。
5. **`AppContainer` 的发音事实装配**已由 Lead 接上（`pronunciationFacts`、`audioCache`、
   `pronunciationService`）。若回退该装配，听音卡会一律判定不可用（安全但退化），
   界面会如实显示「发音不可用」而不是假装能播。
6. **无 `docs/UI_BASELINE.md` 之前的版本**：本文是首份基线，此前没有冻结记录。
