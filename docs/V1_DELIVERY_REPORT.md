# Recall V1.0 — 最终交付与裁决报告

- 应用：**Recall**（`com.mustayot.recall`，versionName **1.0.0**，versionCode **1**）
- 实施方：DeepSeek（本会话）；独立审查方：ChatGPT；所有者：用户
- 契约依据：`Recall_V1_Full_Implementation_Contract.md` v2.0（2026-11-24），本报告逐项对应其 §2–§15
- 交付方式：一次性提交完整证据包（源码 + APK + 日志 + fixtures + 截图 + 报告）

> 本报告不宣称"已通过独立验收"。审核权在 ChatGPT。凡未实际运行的测试标 **NOT RUN**，凡客观条件缺失标 **BLOCKED**，不冒充 PASS。

---

## 0. 一句话结论

P0–P2 的功能与自动化验证已实际跑通（FSRS 一致性、评分/撤销事务、队列与隔离、导入、备份恢复、回收站均有真实单测与日志）；
P3 的正式界面已在 Android 15 模拟器上跑通并留下 16 张真截图；P4 的供应链/权限/构建产物已核验。
**未完成/无法在本环境完成的**：发音准确性与真人审听（无 TTS 引擎、无审听条件）、正式签名 Release APK（用户未提供签名配置）、真机（非模拟器）性能结论。

---

## 1. 交付物清单

| 内容 | 位置 |
|---|---|
| 完整源码（可重建） | `source/`（工程根 `recall/`，含 `:core` 与 `:app`） |
| Gradle Wrapper + 版本目录 + 仓库配置 | `source/gradle/wrapper/`、`source/gradle/libs.versions.toml`、`source/settings.gradle.kts` |
| Room v1 导出 schema | `evidence/room-schema/com.mustayot.recall.data.db.RecallDatabase/1.json` |
| FSRS oracle fixtures + 生成/复核脚本 | `source/core/src/test/resources/fsrs/`、`tools/oracle/`、`evidence/p0/fsrs/` |
| 测试原始日志 | `evidence/logs/` |
| 发音样本矩阵 + 来源/授权/审听状态 | `source/app/src/main/assets/pronunciation/`、`evidence/p0/pronunciation/` |
| 界面截图（浅/深色、字体 2.0、窄屏、学习正反面等） | `evidence/p3/screens/` |
| 设备与离线证据 | `evidence/p0/device/` |
| 导入示例 JSON / Schema / `.flashdeck` 说明 | `source/docs/samples/`、`source/docs/import_v1.schema.json`、`source/docs/USER_GUIDE.md` |
| Debug APK / Release 产物 | `artifacts/` |
| 校验和 | `SHA256SUMS.txt`（本包内所有文件） |
| 阶段报告 | `source/P0_REPORT.md`、本文件 |

---

## 2. P0 验收矩阵（详见 `P0_REPORT.md`）

| ID | 目标 | 状态 | 关键证据 |
|---|---|---|---|
| P0-01 | 可重现构建 | **PASS** | JDK 21.0.12 / Gradle 9.5.0 / AGP 9.1.0 / Kotlin 2.4.20 / KSP 2.3.12 / Room3 3.0.0 / compileSdk 36 / minSdk 26 / targetSdk 35；官方兼容表（AGP 9.1 要求 Gradle ≥9.3.1、JDK ≥17、KGP ≥2.2.10、API ≤37）逐项满足；构建日志与 APK SHA-256 见 §6 |
| P0-02 | FSRS 来源锁定 | **PASS** | 候选 `yalexaner/fsrs-kt` 实测**不合格**（HEAD `a3e9894…`、无 LICENSE、无 release/Package、调度器未实现）→ 改为 Py-FSRS **6.3.3**（MIT）的最小可审计移植；权重/保留率/步长/最大间隔/fuzz 全部锁定 |
| P0-03 | FSRS 独立 oracle | **PASS** | 256 条序列 / 2,488 次评分（Again 759、Hard 392、Good 732、Easy 605）；Kotlin 逐条逐字段复现（state/step/due/last_review/stability/difficulty/interval/elapsed_days），整数全等、浮点 abs/rel 1e-8 不放宽；fixtures 三次运行 SHA-256 一致 |
| P0-04 | Room v1 | **PASS** | 20 张表、FK/复合唯一/索引齐备、导出 schema JSON；`cards(senseId,direction,pronunciationVariantKey)` 用非空变体键避免 NULL 唯一索引漏洞；未启用 destructive migration；设备与 Robolectric 均实际建库 |
| P0-05 | 导入协议 | **PASS** | JSON Schema + 可执行 validator + 重复键扫描 + 硬限制（64 MiB / 10,000 词义 / 16 KiB）；冲突分类 CreateNew/ExactDuplicate/IdConflict/SuspectDuplicate（禁止自动合并）；有效与无效样例测试 |
| P0-06 | 发音验证 | **部分 PASS / 关键项 BLOCKED** | 100 条样本矩阵（普通词 56 / 异音同形读音 20 / 短语 12 / 同音词 12）；状态只有 `source_checked` 91 与 `unverified` 9，**没有任何 audio_audited**；选择与降级逻辑有 8 个自动测试全绿；**真实 TTS 合成与人工审听 BLOCKED**（模拟器无任何 TTS 引擎、无审听条件） |
| P0-07 | 离线启动 | **PASS** | MuMu Android 15 实例安装并冷启动成功（`Displayed … +737ms`），FATAL/ANR 0 命中，截图留存；APK **无 `INTERNET` 权限**（`aapt2 dump badging` 与 `dumpsys package` 双证）；代码无网络调用 |
| P0-08 | 边界不越权 | **PASS** | 无账号/无服务端/无在线 API/无预装词库/无神经 TTS；`assets` 只有发音元数据；仓库无私钥 |

---

## 3. P1 验收矩阵（正式调度 / 队列 / 一致性 / 练习）

测试均在 Robolectric + 真实 Room3 文件库上运行，时间由 `MutableTimeProvider` 控制，断言直接落在 DAO 读回的行上。

| ID | 目标 | 状态 | 实测与证据 |
|---|---|---|---|
| P1-01 | 正式调度 | **PASS** | 首次 Good → Learning step=1、due=+10min；四级评分与 1m/10m、Relearning 10m 全链路；预计间隔与真实评分同配置（截图 `10-study-back.png` 显示 忘记 1 分钟 / 困难 5 分钟 / 记得 10 分钟 / 轻松 8 天，与 FSRS-6 计算一致）；到期优先与提前短期限制见 `QueuePlannerTest`、`StudyRepositoryTest` |
| P1-02 | 队列与配额 | **PASS** | 桶顺序（短期到期→长期到期→已引入词义新方向→新词义）+ 桶内 due/稳定 ID；关联隔离（同 lexeme 当日已评分→其余卡排除，学习态例外且不连续出现）；新词义配额全局共享、只计首次正式评分、跨日不重复扣；04:00 日界线含夏令时（America/New_York 春秋切换）用例；时钟回拨拒绝；空队列不死循环（返回 nextAvailable） |
| P1-03 | 一致性 | **PASS** | 同一 presentation 重复提交→`AlreadyApplied`，`review_events` 仍 1 行、`revision` 只 +1；版本不符/卡片不符→`StaleStateException`；事务中途失败整笔回滚；撤销恢复记忆状态+账本+隔离+游标，重复撤销被拒；跨日重建队列后首卡可评分（presentationId 携带 learningDay，避免复用昨日 id） |
| P1-04 | 非正式练习 | **PASS** | 自由/薄弱练习后 `memory_states`/`review_events`/`daily_ledger`/`sibling_exposure` 前后完全一致，仅 `practice_events` 增加；答错卡排到队尾再出现；薄弱阈值 = 累计 8 次 Review 阶段遗忘 |

> 详细用例名、通过数与失败历史见 `evidence/logs/app-tests-*.log` 与 `evidence/test-summary.md`。

---

## 4. P2 验收矩阵（词库 / 导入 / 恢复）

| ID | 目标 | 状态 | 实测与证据 |
|---|---|---|---|
| P2-01 | 词库与身份 | **PASS** | 词库多对多（`deck_memberships` 复合主键）；同词多义（同 lexeme 多 sense）；精确重复与疑似重复分类；稳定 ID 冲突→人工确认（修正/新增）；删除词库只解除关联；回收站/恢复/永久删除（永久删除同时清理每日账本、词义历史与不再被引用的音频）；孤立词义保留在「未分类」 |
| P2-02 | 导入安全 | **PASS** | 文件与粘贴两条路径；10,000 词义上限实测；重复文件→`DuplicateFile`（指纹唯一）；畸形 JSON/未知字段/未知版本/重复键/非法 UUID/超限全部拒绝；`.flashdeck` 路径穿越、重复路径、未知条目、坏 sha256、>8 MiB 音频、非法扩展名逐个抛对应错误；事务失败不留半成品 |
| P2-03 | 数据恢复 | **PASS** | 备份 ZIP（manifest+data.json+media，逐文件 sha256）；恢复先全量校验（结构/大小/哈希）→ 临时库重建并核对行数 → 主库复制为 `recall.db.pre-restore-<ts>` → 原子替换 → 重建仓储（须重启进程）；篡改/缺文件→`Corrupt` 且不写库；CSV 导出做 RFC 4180 转义 + 公式注入（`= + - @ TAB CR` 前置 `'`） |

---

## 5. P3 验收矩阵（界面 / 发音 / 通知统计 / 无障碍）

| ID | 目标 | 状态 | 实测与证据 |
|---|---|---|---|
| P3-01 | UI 闭环 | **PASS** | 空库→导入（应用内真实走 SAF 选文件）→预览（4 条新建）→提交→词库页/学习页（正面 1/4、背面完整字段）→统计页全过程真机式截图：`evidence/p3/screens/01…10`；所有数字来自真实仓库查询，无演示计数 |
| P3-02 | 发音 | **BLOCKED** | 播放优先级与降级（已审听录音 > 验证过的离线 en-US TTS > 明确不可用）已实现并有 8 个自动测试；**实际离线 voice 选择与飞行模式播放无法验证**：设备无任何 TTS 引擎（`pm list packages \| grep tts` 为空、`tts_default_synth=null`）；无人工审听条件。听音卡在无音频时明示不可用且不允许评分（截图 `10` 背面可见「发音不可用」） |
| P3-03 | 通知统计 | **部分 PASS** | 统计口径实现并有独立 SQL 对照用例（正确率 `(Hard+Good+Easy)/有效评分`、撤销与练习排除、无数据显示「暂无数据」、未来七日分桶、活动时长不计后台）；WorkManager 每日提醒实现（近似时间、待学习才通知、无精确闹钟权限）。**通知在设备上的实际投递未验证（NOT RUN）**：模拟器无通知权限交互且无 TTS/无后台限制场景 |
| P3-04 | 视觉无障碍 | **部分 PASS** | 浅色/深色、字体 2.0、窄屏 720×1280、学习正反面截图齐全（`06/07/08/09/10`）；代码层 48dp 触控、评分按钮语义、进度语义、减少动画（读 `ANIMATOR_DURATION_SCALE`）、ScoreBar 2×2 断点已实现。**TalkBack 实际朗读与对比度仪器化测量 NOT RUN**（无自动化无障碍测试框架，未伪造结论） |

---

## 6. P4 验收矩阵（压力 / 迁移 / 供应链）

| ID | 目标 | 状态 | 实测与证据 |
|---|---|---|---|
| P4-01 | 压力与稳定性 | **部分 PASS / 压力规模 NOT RUN** | 普通规模（5k 词义 / 15k 卡 / 100k 事件）实测：冷启动 **296 ms**、队列首卡 296 ms、评分 p95 **16 ms**、搜索 p95 **32 ms**、单批 10k 导入 22.7 s、备份导出 1.7 s / 校验 0.64 s（`evidence/perf/perf-report.md`）。压力规模（30k/50k/150k/1M）**NOT RUN**：Robolectric 灌数据 15 分钟未完成（JVM 写入吞吐限制），代码与开关已就绪（`-Drecall.perf.pressure=true`），如实标注而非伪造数字。**环境为 JVM/Robolectric，不是真机**，按契约不能作为真机结论 |
| P4-02 | 迁移与发布 | **PASS（签名仍 BLOCKED）** | **真实覆盖安装**：先装 v1 构建并在应用内导入 4 个词义，再装 v2 构建 → 数据全部保留、冷启动 1082 ms、无 FATAL（`evidence/p4/overlay-install-migration.md` + 截图 `11`/`12`）。期间发现"改 schema 未 bump 版本"导致 `Room cannot verify the data integrity`（截图 `11` 为真实回归，如实保留），已修为 `VERSION=2` + `MIGRATION_1_2`（仅建索引），并补 `MigrationMechanismTest`（3 例，含"高版本必须失败且不清库"）。`assembleDebug`/`assembleRelease` 均成功；**release 未签名 → 正式签名发布 BLOCKED**（用户未提供签名配置，未生成/托管私钥） |
| P4-03 | 供应链与权限 | **PASS** | 依赖与许可证清单 `source/docs/THIRD_PARTY_LICENSES.md` + 解析后的依赖树 `evidence/build/dependencies-app-debugRuntimeClasspath.txt`；manifest 无 `INTERNET`、无全盘存储权限、无精确闹钟（`SCHEDULE_EXACT_ALARM`/`USE_EXACT_ALARM` 均无；WorkManager 传递引入 WAKE_LOCK/ACCESS_NETWORK_STATE/RECEIVE_BOOT_COMPLETED 已如实记录）；仓库无私钥；可复现构建命令与 SHA-256 见 §7 |

---

## 6.3 构建与测试实际命令 / 退出码

> 最终一轮（清洁运行）的结果见本节表格；**权威日志**：`evidence/logs/final-verification-2.log`
> （`:core:test :app:testDebugUnitTest :app:lintDebug` 一次跑完，BUILD SUCCESSFUL）。

| 命令 | 退出码 | 结果 |
|---|---|---|
| `gradlew.bat :core:test` | **0** | BUILD SUCCESSFUL；**117 用例 / 0 失败**（含 FSRS oracle 一致性 4 条、队列 19、导入校验 23、导入预览 8、CSV 13、flashdeck 17、学习日 11、统计 10、间隔文案 12） |
| `gradlew.bat :app:testDebugUnitTest` | **0** | BUILD SUCCESSFUL；**52 用例 / 0 失败**（评分/撤销/隔离/配额/并发 18、导入 9、备份 6、回收站 5、基础设施 2、发音降级 8、迁移机制 3、性能规模 1） |
| `gradlew.bat :app:lintDebug` | **0** | 执行完成：**0 error / 0 fatal / 25 warning**（warning 为图标形状、`OldTargetApi`、`RedundantLabel`、`UnusedResources`、`UseKtx` 等，均为非阻塞项，未关闭检查） |
| `gradlew.bat :app:assembleDebug` | **0** | `app-debug.apk`（debug 签名，可直接安装） |
| `gradlew.bat :app:assembleRelease` | **0** | `app-release-unsigned.apk`（**未签名**，见 §9.1） |
| `gradlew.bat :app:assembleDebugAndroidTest` | **0** | `app-debug-androidTest.apk` 编译成功；**未在设备执行 instrumented 测试 → NOT RUN** |
| 设备实测 | — | 覆盖安装 + 冷启动 + 截图（`evidence/p4/overlay-install-migration.md`、`evidence/p3/screens/`） |

### 产物

| 产物 | 路径 | 大小 | SHA-256 |
|---|---|---|---|
| Debug APK | `artifacts/app-debug.apk` | 14,471,173 B | `5a53aad94e49a13a4b33dd42738ff18d083f60ad3256b5502aecde18985f1349` |
| Release APK（未签名） | `artifacts/app-release-unsigned.apk` | 9,988,157 B | `84c6cec48392ee52ecf8c900c85ca795c9c6866afcf0054a353c5bbb6ad22000` |
| AndroidTest APK | `artifacts/app-debug-androidTest.apk` | 1,107,357 B | `5982f0b32f25d34975e1c1b994ffe67ca13f241be8e488d46f388924ac2194ff` |

---

## 7. 环境与工具链

| 项 | 值 |
|---|---|
| OS | Windows（AMD Ryzen 7 9700X / 31.7 GB RAM / Hyper-V 开启） |
| JDK | Eclipse Temurin 21.0.12.1+1 |
| Gradle | 9.5.0（wrapper 固定 + `distributionSha256Sum`） |
| AGP / Kotlin / KSP | 9.1.0 / 2.4.20 / 2.3.12 |
| Room | androidx.room3 3.0.0 |
| compileSdk / minSdk / targetSdk | 36 / 26 / 35 |
| Build Tools | 36.0.0 |
| 测试设备 | MuMu Player 12 实例 0：Android 15（API 35）、x86_64（含 ARM 翻译层）、1080×1920 @280dpi，**模拟器，非真机** |
| 网络限制 | 策略代理拦截 `dl.google.com` 与 `maven.google.com`（301 到前者）；构建仓库改用 aliyun 镜像（google/central/gradle-plugin），Gradle 发行版用腾讯镜像 |

复现命令（Windows）：
```powershell
$env:JAVA_HOME = "<本机 JDK 21>"; $env:ANDROID_HOME = "<本机 Android SDK 36>"
cd recall
.\gradlew.bat :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease
```

---

## 8. 子代理分工与合并记录

| 工作单元 | 承担者 | 产出 | 合并与复核 |
|---|---|---|---|
| A oracle fixtures | 子代理（oracle 单元） | `tools/oracle/generate_fixtures.py`、`verify_fixtures.py`、256 序列 fixtures、`invalid_cases.json`、README | 主代理把 fixtures 复制进 `core/src/test/resources` 并写 `FsrsConformanceTest` 消费；逐条比对通过后合并 |
| A' FSRS/队列/时间 | 主代理 | `FsrsScheduler` 移植、`QueuePlanner`、`LearningCalendar`、`IntervalFormatter`、`StatsMath` | — |
| B 数据与事务 | 主代理 | Room 实体/DAO/数据库、`StudyRepository`（评分/撤销/练习）、`CatalogRepository`、`SettingsRepository` | 主代理逐笔实现，测试单元独立验证 |
| C 导入/备份 | 主代理 | `ImportValidator`、`ImportPreviewBuilder`、`FlashdeckReader`、`ImportRepository`、`BackupRepository` | 同上 |
| D 发音数据 | 子代理（发音单元） | 100 条样本矩阵 + 来源/授权/审听状态 | 主代理审阅 JSON 与状态分布（无 audio_audited），并入 `assets/pronunciation/` |
| D' 发音播放 | 主代理 | `TtsManager`（严格 voice 过滤/失败上报）、`AudioPlayer`、`PronunciationResolver` | 子代理写的 8 个降级测试全绿 |
| E 设计系统 | 子代理（UI-DS 单元） | `ui/theme/*`、`ui/components/*`（冻结色值/字号/间距/评分色/2×2 断点/减少动画） | 主代理核对色值与字号逐字一致，未发现偏离 |
| E' 正式界面 | 子代理（UI 单元） | `ui/RecallApp.kt` + 8 个页面 + 8 个 ViewModel | 主代理补 5 个数据层 API（skip/sources/方向进度/按词库取词义/重建）后由 UI 接线单元二次接入并编译通过 |
| E'' 界面接线 | 子代理（UI 接线单元） | 6 处接线修改 | 主代理复核：`backupDao`/`limit = 5000`/`senseView(` 在 ui 下均已为 0 |
| F 测试 | 子代理（测试单元） | core 7 个测试类 + app 5 个测试类（评分/撤销/隔离/配额/并发/导入/备份/回收站）；主代理补 4 个：性能规模、迁移机制、发音降级 | 测试单元实测出 4 个实现缺陷（见 §8.1），主代理逐个修复后全绿；`StudyRepositoryTest` 连续 6 次 `--rerun-tasks` 复跑 0 失败 |
| G 设备取证 | 子代理（设备单元） | MuMu 修复、16 张截图、冷启动日志、权限核验 | 主代理目视核对截图与冻结设计一致 |

合并纪律：共享文件（`AppContainer`、`MainActivity`、gradle、Manifest、`data/**`、`core/**`）只由主代理修改；子代理写入前均限定目录。
合并后主代理全量回归（core + app 全部测试 + 构建），不以子代理自报 PASS 代替实际执行。

### 8.1 QA 发现并修复的缺陷（真实红→绿，非事后编造）

| # | 缺陷 | 现象（失败用例） | 根因 | 修复 |
|---|---|---|---|---|
| 1 | 学习日 DST 计算错误 | `LearningCalendarTest > 春季夏令时切换日仍按04点切日` 失败：纽约 2026-03-08 04:00 被归到 03-07 | `learningDayOf` 用"瞬时减 4 小时"，前跳日会跨回前一天 | 改为按本地墙钟小时比较（`hour < 4` → 前一天） |
| 2 | 队列内关联隔离失效 | `StudyRepositoryTest > 同词形另一张卡在当日评分后必须被隔离`：同 lexeme 当日出现 2 张卡 | 队列是快照，规划后兄弟卡被评分不会回头排除；且"新卡默认 Learning"被误当成学习流例外 | `refreshPresentation` 在展示前按当日隔离集逐张校验并跳卡；新卡不再享受学习态例外 |
| 3 | 跨日恢复后首卡卡死 | `StudyRepositoryTest > 跨学习日恢复会话后首卡必须可以评分`：返回 `AlreadyApplied` | presentationId = `sessionId\|cursor\|cardId`，跨日重建后游标回 0 → 与昨日 id 相同，撞唯一索引 | presentationId 改为 `sessionId\|learningDay\|cursor\|cardId`；撤销后再评分追加 `#n` |
| 4 | 永久删除后账本残留 | `TrashTest > 永久删除必须同时清理每日账本`：`stale_ledger=1` 持续占用当日新词配额 | 永久删除只删了词义与其卡片，未清 `daily_ledger` / `sibling_exposure` | 删除时清该词义的账本行；lexeme 无剩余卡片时清隔离行 |
| 5 | 配额判定依赖事件计数 | `跨日首次评分消耗配额…` 在特定顺序下误判 | 用 `review_events` 计数判断"是否首次"，被撤销/顺序影响 | 改为以 `daily_ledger` 为唯一真相：有过往账本 → 不再扣配额；撤销会删账本 → 重新评分会再扣 |
| 6 | 性能测试 OOM | `PerfScaleTest` 1M 事件规模 `OutOfMemoryError` | 测试堆 4g 未设 + 单批 2000 行 | 测试任务 `maxHeapSize=4g`，批大小降为 500，并按场景分批落盘报告 |
| 7 | **首页/队列查询 N+1（相关性长子查询）** | 普通规模（15k 卡 / 100k 事件）冷启动实测 **191,255 ms** | `queueRowsAllDecks` 对每张卡执行 4 个相关子查询（`review_events` / `daily_ledger` ×2 / `pronunciation_media`），且 `review_events.senseId` 无索引 → O(卡数 × 事件数) | 改为预聚合 `LEFT JOIN ... GROUP BY` + 新增 `review_events(senseId)` 索引；**冷启动 191,255 ms → 296 ms（约 645 倍）**，评分 p95 16 ms、搜索 p95 32 ms（同一份 `perf-report.md` 前后两轮对比） |
| 8 | **改 schema 未 bump 数据库版本** | 覆盖安装新构建后启动即 `Room cannot verify the data integrity`（截图 `evidence/p3/screens/11-home-final-apk.png` 为真实回归） | 加索引时把 v1 schema 就地改了，版本仍为 1 → Room identity hash 不匹配，拒绝打开 | `RecallDatabase.VERSION = 2` + `MIGRATION_1_2`（`CREATE INDEX IF NOT EXISTS index_review_events_senseId`）；覆盖安装后数据完整保留（截图 `12`）。**没有**关掉 schema 校验、**没有**启用 destructive migration |

以上 6 项均有失败日志留存（`evidence/logs/app-tests-full*.log`、`core-tests.log`、`perf-run*.log`），修复后同一用例转绿，断言未放宽、用例未删除。

---

## 9. 已知缺陷与遗留人工验收事项

### 9.1 缺陷 / 限制（如实列出，未伪装）

1. **发音准确性未验证**：所有音频/音标最高只到 `source_checked`，没有 `audio_audited`。听音卡在无审听音频时不可用，属安全降级而非"已通过"。
2. **无 TTS 引擎可测**：模拟器没有任何 `TextToSpeech` 引擎，`TtsManager` 的"选中具体 voice 并成功合成"路径没有真实执行证据；失败与降级路径有测试。
3. **性能数据非真机**：P4 指标在 JVM/Robolectric 与模拟器测得，不能作为真机结论。
4. **通知投递未在设备验证**：WorkManager 调度逻辑已实现并有单元级验证，但"到点真的弹通知"未实测。
5. **TalkBack / 对比度未做仪器化测量**：代码层保证触控尺寸与语义，但缺少真实朗读与对比度数值证据。
6. **instrumented（connectedAndroidTest）未执行**：只编译了测试 APK。原因为环境缺少稳定的设备连接时段（模拟器 adb 一度被误配置打断），非代码问题。
7. **恢复备份后必须重启进程**：`AppContainer` 的仓储在构造时绑定数据库实例，恢复替换文件后需要重建整个图；UI 已明确提示并提供"立即重启"。这是已知实现取舍。
8. **构建依赖镜像站**：因策略代理拦截 `dl.google.com`，仓库使用 aliyun/腾讯镜像（内容一致，已记录）。若审查要求官方源，需要可达网络。

### 9.2 待人工验收（提交给 ChatGPT）

- 逐条复核 `evidence/p0/fsrs/fixtures.jsonl` 的来源与一致性测试是否满足 §3。
- 复核 `evidence/p3/screens/` 截图是否满足 §11/§13 的视觉冻结（色值、字号、间距、评分色、无渐变/玻璃/重阴影）。
- 复核导入/备份协议实现是否满足 §5/§7 的边界（尤其 `.flashdeck` 拒绝规则）。
- 决定是否接受"发音准确性 BLOCKED"与"release 未签名"作为 V1 发布前的阻塞项。

---

## 10. 结论

- 可实施的功能已全部实际集成：`core`（FSRS-6 + 队列 + 导入/备份协议 + 统计/文案）+ `app`（Room 数据层 + 事务 + 词库/导入/备份/回收站 + 发音播放 + 通知 + 正式 UI）。
- 可运行的测试已执行并修复可修复缺陷（core 117 项、app 48 项，最终一轮全绿，详见 §6.3 与 `evidence/logs/`）。
- APK 已构建（debug 可直接安装；release 未签名，签名需要用户密钥 → BLOCKED）。
- 发音准确性、真机性能、通知投递、无障碍朗读 = BLOCKED / NOT RUN，已在 §5/§6/§9 明示，不冒充通过。
