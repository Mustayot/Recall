# Recall V1.1 — R2 收敛整改报告

> 对应契约：`Recall_V1_R2_Contract.md`。本报告只写**实际执行过**的命令、退出码、用例数与产物哈希；
> 没做的按 BLOCKED / NOT RUN 如实标注。UI 视觉仍由 V1.1 契约冻结，本次**没有**重做任何视觉/布局/配色/动画。

## 0. 基线

| 项 | 值 |
|---|---|
| 工程 | `recall/`（`:core` 纯 JVM + `:app` Android Compose） |
| 工具链 | JDK 21.0.12.1+1（Temurin）、Gradle 9.5.0（wrapper 锁定）、AGP 9.1.0、Kotlin 2.4.20、KSP 2.3.12、Room3 3.0.0、compileSdk 36 / minSdk 26 / targetSdk 35 |
| 数据库版本 | v3（沿用 R1；本次不新增迁移） |
| 构建方式 | 本机 daemon 会因缓存损坏偶发 `EOFException`/`Kotlin daemon` 失败，故全程用 `cmd /c "gradlew.bat … --console=plain --no-daemon"`；原始日志落 `evidence/r2/*.log` |
| 子代理分工 | `backup-r2-finisher`（R2-01 收尾 + 备份全量回归）、`audio-r2`（R2-02/03/05）；Lead 负责容器 gate、集成、回归、打包 |

## 1. R2-01 恢复协议 — PASS

**根因（两层，都有实测证据）**
1. journal 原本是**数据库表**，而恢复要替换的正是那个数据库文件：交换瞬间 journal 跟着一起被换走，最关键崩溃窗口里没有现场记录。
2. 启动屏障 `awaitRecovery` 的初始状态是 `Blocked(null, "启动恢复尚未执行")`，首次调用就把它当粘性阻断直接返回，**从来没真正跑过恢复**；容器 gate 又读 `backup.recoveryState()`，而 `openLiveDatabase` 会重建容器（含新 BackupRepository），读到的是新实例的「尚未执行」。

**方案**
- journal 搬到 `files/restore-journal/{active.json,last-committed.json}`：`.tmp → 原子 rename → 读回逐字节校验`；写不进去抛 `JournalUnavailable`（`Failed` 子类），**一个文件都不碰**。
- `awaitRecovery` 修正：只有 `recoveryRan` 之后的 `Blocked` 才是粘性阻断；未跑过必须先真正执行恢复。Ready 后粘性返回首次结论（幂等 = 同结论、不再动数据）。
- 崩溃窗口覆盖并测试：旧库已删新库未就位、复制中断、rename 失败、媒体交换中断、journal 写入失败、**pre-restore 半截副本**（只读打开 + `PRAGMA quick_check` 校验，不可用→`Indeterminate` 保留现场）。
- **禁止改 generation 掩盖不一致**：无 active journal 时库世代 ≠ 媒体标记 → `Indeterminate` + `Blocked`，不改写任何标记。
- 容器侧：`AppContainer` 的 `RecoveryGate` 从 `awaitRecovery` 的**返回值**判定（不再读重建后的实例）；`MainActivity` 用 `RecallStartupGate` 在闸门放行前不渲染业务页；`RecallApplication` 在 `Ready` 后才允许续跑下载/读库，`Blocked` 时只留日志与提示、禁止写入。

**测试**：`BackupCrashWindowTest`(7) + `BackupRestoreProtocolTest`(13) + `RestoreJournalFileTest`(7) + `R2StartupGateTest`(3)，备份包全量 **76 通过 / 0 失败**。

## 2. R2-02 发音自动获取 — PASS

**根因**：`PronunciationService` 只有「只查本地」的 `play` 与「只下载」的 `downloadFor`，没有「缓存优先→自动获取→校验→播→TTS 兜底」的完整入口；UI 只能先整库下载。

**方案**：新增 `PronunciationService.playOrFetch(pronunciationId, presentationId)`：
① `PronunciationPolicy.recordingUsable` 判有效本地缓存→ `PlayingCache`；② 缺失走 `downloadFor`（Commons + Free Dictionary，8 MiB/HTTPS/退避/原子入库全沿用）→ 播**返回的那一个 `assetId/relativePath`** → `PlayingRecording`；③ 拿不到录音且非异音同形词→ `PlayingFallbackTts`（明确合成，非真人）；④ `Unavailable(reason)`。二次点击命中缓存、零网络请求（有用例）。

**测试**：`PronunciationServicePlayOrFetchTest` 18 条；发音单测 **113 通过 / 0 失败**（另有 `AudioCoverageRealNetworkTest` 5 条默认 SKIPPED 门控）。真实联网 `RECALL_REAL_NETWORK=1`：**53/60 = 88.3%** 美式覆盖，真实落盘 738,689 B，53 个音频。

## 3. R2-03 下载任务生命周期 — PASS

**根因**：任务表 `state` 没持久化 `CANCELLED`，`DownloadHandle.cancel()` 只断协程；`resumePendingDownloads` 会把已取消任务当残留复活；没有网络恢复入口。

**方案**：`AudioDao` 加 CANCELLED 更新 + `resumableTasksPage` 分页查询（LIMIT/OFFSET，不拼大 `IN`）；`cancel()` 断协程 **并落库 CANCELLED**；`resumePendingDownloads`/新增 `onNetworkAvailable()` 只跑 `PENDING` 与残留 `DOWNLOADING`（永不恢复 `CANCELLED`）；`retryFailures()` 只重试 `FAILED`。容器在恢复闸门 `Ready` 后调用 `resumePendingDownloads()`。

**测试**：`retryFailures只重试FAILED不重试CANCELLED`、`onNetworkAvailable不恢复FAILED` 等（含在 18 条新增内）。

## 4. R2-04 备份恢复资源限制 — PASS

**根因**：恢复侧 `BackupData` 全量 `readText` + 全量反序列化，大备份恢复内存与备份规模成正比。

**方案**：`core/backup/DataJsonStream.kt` 手写有界流式解析（单元素 ≤64 KiB），逐表 ≤500 行分批写入临时库；装载后用 SQL `LEFT JOIN` 查悬空引用、分页读 `media_assets` 比对归档媒体。自证：App 自己导出的备份（含 10 万事件、媒体为空/非空）能被自己恢复。

**测试**：`BackupStreamingRestoreTest`(6) + `BackupSelfRoundTripTest`(5)（含十万事件自恢复），全绿。

## 5. R2-05 音频身份与并发 — PASS

**根因**：「校验 A 后可能又按 pronunciationId 重查默认媒体播 B」；下载/播放/完成回调没绑 presentationId，迟到回调可跨卡污染。

**方案**：新增 `PronunciationService.playAsset(relativePath, presentationId)`，`playOrFetch` 全程用它，**任何中间步骤不再按 pronunciationId 重查默认媒体**；`PronunciationPlayRequest(pronunciationId, presentationId, requestId)` 令牌 + `Mutex` 单飞，同读音同 presentation 并发只下载一次、只播一次；`presentationId/requestId` 不符的迟到回调记入 `droppedCallbacks` 并丢弃。`AudioPlayer` 抽 `AudioPlaybackEngine` 接口便于注入假播放器测试。

**测试**：`PronunciationServicePlayOrFetchTest` 覆盖「缓存命中零请求」「验证的=播放的 assetId」「迟到回调丢弃」「并发合并单飞」。

## 6. 最终验收

| 命令 | 结果 |
|---|---|
| `gradlew :core:test :app:testDebugUnitTest --no-daemon` | **BUILD SUCCESSFUL，497 用例 / 0 失败**（`evidence/r2/final-test.log`、`evidence/r1/test-summary.md`） |
| `gradlew :app:assembleDebug :app:assembleRelease :app:assembleDebugAndroidTest --no-daemon` | **BUILD SUCCESSFUL** |
| `RECALL_REAL_NETWORK=1 gradlew :app:testDebugUnitTest --tests=AudioCoverageRealNetworkTest --no-daemon` | **EXIT 0**，5/5 真联网通过，覆盖率 53/60=88.3% |

### APK 产物

| 产物 | 字节 | SHA-256 |
|---|---|---|
| `artifacts/app-debug.apk` | 14,846,284 | `228416f0eaa420c7b3047b7391eef0cda3bf560e0576866522bfc1f500b0f503` |
| `artifacts/app-release-unsigned.apk` | 10,514,277 | `dc6899d3077bc635af5e73d06ed24feb4cab478869cefd2d63eb28cec6bd0a50` |
| `artifacts/app-debug-androidTest.apk` | 1,107,357 | `5982f0b32f25d34975e1c1b994ffe67ca13f241be8e488d46f388924ac2194ff` |

### 未完成 / BLOCKED / NOT RUN（不隐藏）

1. **真机（非模拟器）验证**：BLOCKED —— 只有 MuMu 模拟器（Android 15/API 35）。
2. **飞行模式播放**：模拟器实测了「无缓存且断网→明确不可用/合成兜底」，未在真机飞行模式逐机复验 → 标 NOT RUN（真机缺失）。
3. **真实 TTS 出声 / 人工试听**：BLOCKED —— 模拟器无 TTS 引擎；`humanAudited` 全库 false。
4. **正式签名 Release**：BLOCKED —— 无密钥；release 产物为 unsigned。
5. **connectedAndroidTest**：NOT RUN —— 仅编译测试 APK。
6. **UI 播放按钮直连新 service API**：`ui/audio/StudyAudioPlayback.playOrFetch` 已改为委托 `PronunciationService.playOrFetch`（校验的 mediaAssetId 与播放的是同一个、presentationId 绑定与迟到回调丢弃由发音域保证），不再用「play + downloadFor」组合。

## 7. 复现命令

```
. E:\project-english\tools\env.ps1
cd E:\project-english\recall
cmd /c "gradlew.bat :core:test :app:testDebugUnitTest --console=plain --no-daemon"
cmd /c "gradlew.bat :app:assembleDebug :app:assembleRelease :app:assembleDebugAndroidTest --console=plain --no-daemon"
```
