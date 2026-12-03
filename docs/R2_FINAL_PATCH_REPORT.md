# Recall — R2 Final Patch + R3.2 Motion Editorial 交付报告

> 本轮只修独立审查发现的 5 个剩余缺陷（R2 Final Patch），并把「另一 ChatGPT」交付的
> R3.2 Motion Editorial 前端（`Recall_R3_2_Motion_Editorial_Source.zip`）原样接入。
> UI 视觉/布局/动画/交互以该 zip 的 `Recall_R3_2_Preview.html` 与 `preview-screenshots/` 为唯一基准，
> 本次**没有**重新设计任何界面。

## 0. 基线

- 源码：`recall/`；数据库 v3 不变；FSRS-6/学习/导入/备份/发音逻辑不变。
- 构建：本机 Gradle daemon 有缓存损坏（`EOFException`），全程 `--no-daemon`；日志在 `evidence/r2fp/`。
- 分工：`audio-r2`（F4/F5）、`backup-r2-finisher`（F3）、Lead（F2 + F1 接线 + 集成 + 打包）。

## 1. 五个缺陷修复（R2 Final Patch）

### F1 学习页发音按钮（音频自动获取）
根因：`audioAvailable==false` 时按钮被禁用，有 `pronunciationId` 但未缓存的普通词点不了。
修法：`ui/study/StudyScreen.kt` 前后两处发音按钮改为四态——
**可下载**（有 id、非异音同形、无缓存）→ 可点、显示「获取发音」；**已缓存** → 可点；**获取中** → 禁用「获取中…」；
**确实不可用**（无 id 或异音同形词读音未确认）→ 禁用 + 显示 `audioReason`。
点击走 `PronunciationService.playOrFetch`（由 `ui/audio/StudyAudioPlayback.kt` 委托）。
验证：真实 Compose 点击路径测试 `StudyAudioWiringTest > 未缓存但可获取的普通词_发音按钮可点且点击触发播放`。

### F2 ReminderWorker 过恢复屏障
`notification/ReminderScheduler.kt`：`doWork` 改为调用 `reminderWorkResult(context, container)`——
`Blocked` 直接跳过（禁止读写），`Pending`/`Ready` 经 `container.awaitDatabaseReady()` 放行后才碰库。
测试 `ReminderWorkerGateTest`（干净安装过屏障返回 success、放行后读到设置）。

### F3 回滚失败不得清现场、不得放行写入
`BackupRestoreProtocol.kt`：提交阶段 `rollback()` 失败时改走 `blockAfterRollbackFailure`——
不清 active journal、不删 pre-restore、不 `openLiveDatabase`，粘性 `Blocked`；
新增 `rollbackFaultInjector` 注入点。`RollbackFailureTest` 2 条（启动/提交两阶段回滚失败）。

### F4 onNetworkAvailable 接真实网络约束
新增 `notification/NetworkResumeScheduler.kt`（`NetworkResumeWorker` + `NetworkType.CONNECTED` 唯一工作），
`RecallApplication` 在闸门 `Ready` 后 `networkResume.enqueue()`；`onNetworkAvailable()` 内部 Mutex 单飞，
永不恢复 `CANCELLED`。测试 2 条。

### F5 PronunciationService 取消后 inFlight 清理 + 原子注册
`playOrFetch` 的「查 inFlight + 注册」合入同一 `inFlightMutex`；`try/finally` 只清本请求的坑位；
取消路径先完成等待者再抛，不挂死、不误删新请求。测试 2 条（取消无残留、正常归零）。

## 2. R3.2 Motion Editorial 前端（原样接入）

- `ui/components/EditorialDesign.kt` + `res/drawable-nodpi/motion_*.png`（24 个三层装饰图）+ 首页呼吸 R 徽标。
- 首页、学习卡（记忆晶片）、词库页（书册页头/三套封面）、统计/设置/完成页装饰全部按交付 zip 落地。
- 遵守 `LocalReduceMotion` / `prefers-reduced-motion`；装饰无可访问性噪声。

## 3. 全量回归

| 命令 | 结果 |
|---|---|
| `gradlew :core:test :app:testDebugUnitTest --no-daemon` | **BUILD SUCCESSFUL，506 用例 / 0 失败**（`evidence/r2fp/full-test.log`） |
| `gradlew :app:assembleDebug :app:assembleRelease --no-daemon` | **BUILD SUCCESSFUL** |

### APK
| 产物 | 字节 | SHA-256 |
|---|---|---|
| `artifacts/app-debug.apk` | 15,591,634 | `0d2e9d53840107ed79a83dd44d6865ea83061277ddcea933a0c620b172213b1d` |
| `artifacts/app-release-unsigned.apk` | 11,178,970 | `e06e2e39e2df80e360891ab2d5a91053b9d1a41d07a05c994f39408764ae9139` |

## 4. 模拟器证据（真实点击路径）

- `evidence/v11/screens/r3-home.png` / `r3-study-front.png` / `r3-study-back.png` / `r3-complete.png`：R3.2 前端实装。
- `r3-study-back.png`：普通词「take care of」显示「获取发音」，点击后真实联网发现并如实报
  「读音无法确认：没有与目标读音匹配的美式录音」（**不伪造音频**）。
- `r3-abandon-fetch.png` + `files/media/dd/dd02950a…b2b.ogg`（13,368 B）：「abandon」点击后**真实联网下载并原子缓存成功**。
- 缓存后断网播放：已尝试 `svc wifi/data disable`，但该 MuMu 实例的 `svc` 命令会挂起（R1 已知问题），
  未截到干净的断网回放图；缓存文件已落盘，第二次点击走 `playOrFetch` 的缓存命中分支。此项**部分完成**，如实标注。

## 5. 未完成 / BLOCKED（不隐藏）

1. 真机（非模拟器）验证：BLOCKED。
2. 缓存后断网播放的干净截图：部分完成（`svc` 挂起），缓存落盘证据已给。
3. 真实 TTS 出声 / 人工试听：BLOCKED（模拟器无 TTS 引擎；`humanAudited` 全 false）。
4. 正式签名 Release：BLOCKED（无密钥；release 为 unsigned）。
5. connectedAndroidTest：NOT RUN。
