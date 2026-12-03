# Recall 项目交接文档（给下一个 AI）

> **归档说明（2026-12）**：本文档写于开发期，是当时的原始工作手记，内容与路径**未做修订**。
> 归档整理后以下变化，阅读时自行换算：
>
> - `evidence\`（测试日志、JUnit XML、截图）与 `dist\`（交付 zip、APK）**已整体移除**。
>   测试结论集中在 `docs/TESTING.md`。
> - `ui-handoff\`、`ui-handoff-v11-full\`、`ui-r3\` **已移除**。
> - `HANDOFF.md` 与各阶段契约、报告**已移入 `docs\`**。
> - `tools\` 只保留 `env.ps1`，其余一次性脚本已删除。
> - `tools\env.ps1` 不再把 `GRADLE_USER_HOME` 指向项目内的 `.gradle-home`。
> - 文中「绝对路径 `E:\project-english\...`」按当前所在目录等价理解。
>
> ⚠️ **一处真实的信息损失**：§7 提到恢复发音功能需从 `dist\Recall_V1_R2_Delivery.zip`
> 里找回 `StudyScreen.kt` 的发音 UI 代码段——该 zip 连同 `dist\` 已被删除。
> 当前 `BackContent` 仍保留全部发音参数（`onPlay`、`audioState`、`audioAvailable` 等），
> 但按钮与状态的渲染部分确实已被移除（见 `StudyScreen.kt` 中「发音功能暂停」注释处），
> **恢复发音需要重写这段 UI**，无法从仓库内还原原始实现。

> 最后更新：2026-11-25。工程根目录 `E:\project-english`，Android 工程 `E:\project-english\recall`。
> 包名 `com.mustayot.recall`，纯离线记忆卡片 App，中文 UI。

## 1. 一句话现状

Recall 已完成 V1.0 → R1 整改 → V1.1 前端 → R2 整改 → R2 Final Patch → R3.2 Motion Editorial 前端 → 全局布局整改 → **发音功能暂停（默认关闭）**。当前发音整体通过 `AudioFeatureGate` 关闭，但代码、数据库结构、缓存、历史记录全部保留。当前可用 APK 见 §7。

## 2. 环境与工具（关键，先读）

- Windows，**没有 pwsh**（PowerShell 5.1）；shell 用 `cmd /c` 或 PowerShell 5.1。
- 构建前必须先 `. E:\project-english\tools\env.ps1`（设 JAVA_HOME=JDK21、ANDROID_HOME、GRADLE_USER_HOME=E:\project-english\.gradle-home）。
- **Gradle daemon 有缓存损坏问题**（`EOFException` / `Failed to compile with Kotlin daemon` / `NoSuchFileException: proto.tab.keystream.len`）。全程用 `--no-daemon`；必要时 `gradlew --stop` 并删 `app\build\kotlin`、`app\build\kspCaches`、`app\build\generated\ksp`、`recall\.gradle`。
- 构建命令模板：
  ```
  . E:\project-english\tools\env.ps1
  cd E:\project-english\recall
  cmd /c "gradlew.bat :app:assembleDebug --console=plain --no-daemon"
  cmd /c "gradlew.bat :core:test :app:testDebugUnitTest --console=plain --no-daemon"
  ```
- **改源码只用 `edit`/`write` 工具或 python 脚本**（`python E:\project-english\tools\_xxx.py`）。**禁用 PowerShell `Set-Content`/`Get-Content` 写源码**（UTF-8 中文会变 mojibake）。
- 模拟器：MuMu，adb 地址 `127.0.0.1:16384`（也可 `emulator-5554`），用 `-s` 指定。辅助脚本 `E:\project-english\tools\dev.ps1`（install/launch/tap/shot 子命令）。`svc wifi/data disable` 在这台 MuMu 上会挂起（R1 已知问题），恢复用 `E:\Program Files\MuMuPlayer\nx_main\MuMuManager.exe sh -v 0 "svc wifi enable"`。
- 网络：`HTTP_PROXY=http://127.0.0.1:9588`；App 内只允许 https。真实联网发音测试用 `RECALL_REAL_NETWORK=1` 门控，平时 SKIPPED。
- 打包脚本 `E:\project-english\tools\package_r1.py --zip-name <名字>.zip`，产出在 `E:\project-english\dist\`。源码快照 `tools\source_snapshot.py`，JUnit 汇总 `tools\collect_junit.py`（输出 `evidence\r1\test-summary.md`）。

## 3. 已交付 / 契约文档（按时间）

| 阶段 | 契约/报告 | 交付包 |
|---|---|---|
| V1.0 | `Recall_V1_0_*.md` | `dist\Recall_V1_0_*.zip` |
| R1 | `Recall_V1_R1_Remediation_Contract.md`、`recall\R1_REMEDIATION_REPORT.md` | `dist\Recall_V1_R1_Remediation.zip` |
| V1.1 前端 | `Recall_V1_1_Full_UI_Handoff.zip`、`recall\V1_1_UI_DELIVERY_REPORT.md` | `dist\Recall_V1_1_Full_Delivery.zip` |
| R2 | `Recall_V1_R2_Contract.md`、`recall\R2_REMEDIATION_REPORT.md` | `dist\Recall_V1_R2_Delivery.zip` |
| R2 Final Patch | `recall\R2_FINAL_PATCH_REPORT.md` | 并入 R2 交付包 |
| R3.2 前端 | `E:\downloads\Recall_R3_2_Motion_Editorial_Source.zip`、`ui-r3\Recall_R3_2_Delivery_Notes.md` | 前端已合入工程 |

## 4. 技术栈与关键版本

- Kotlin 2.4.20 / AGP 9.1.0 / Gradle 9.5.0（wrapper 锁定）/ KSP 2.3.12 / Compose BOM 2026.06.01 / Material3 / Room3（`androidx.room3`）
- compileSdk 36 / minSdk 26 / targetSdk 35；JDK 21（Temurin）
- 数据库版本 v3（`MIGRATION_2_3`）；FSRS-6 记忆调度；离线无 INTERNET 权限（https-only 发音为 R2 引入的例外，现被开关关闭）
- 测试：**当前 506 用例 / 0 失败**（`evidence\r1\test-summary.md`）

## 5. 发音功能暂停（当前最重要状态）

- 总开关：`app\src\main\kotlin\com\mustayot\recall\AudioFeatureGate.kt`
  - `const val PRONUNCIATION_ENABLED = false`（生产默认关闭）
  - `val pronunciationEnabled`：运行时判据，JVM 单测通过 `app\build.gradle.kts` 里 `systemProperty("recall.pronunciation.enabled","true")` 打开。
- 关闭时约束四层（**不是只藏入口**）：
  1. 音频服务：`PronunciationService.playOrFetch / availabilityForCard / availabilityForPronunciation` 返回不可用；`AudioCacheRepository.downloadFor / downloadDeck / resumePendingDownloads / onNetworkAvailable` 全部 no-op。
  2. 学习队列：`StudyRepository.planQueue` 与练习会话过滤 `AUDIO_TO_MEANING` 听音卡，不纳入队列/待复习/统计。
  3. 后台任务：`RecallApplication` 闸门 Ready 后不再续跑下载、不注册网络恢复任务。
  4. UI：设置页隐藏「发音」入口；词库详情隐藏「全局听音卡」开关；学习卡只留单词 + 美式 IPA（无扬声器/获取按钮/发音状态/核验状态/错误/排除数量）。
- **恢复发音**：把 `AudioFeatureGate.PRONUNCIATION_ENABLED` 改 `true` 即可（UI/队列/任务/服务四层会自动恢复）。学习卡背面的发音 UI 代码当时为“视觉上像从未包含”而删除，恢复时需从 `dist\Recall_V1_R2_Delivery.zip` 里的 `ui/study/StudyScreen.kt` 找回 BackContent 的发音 Row 代码段（`git` 无历史，源码在交付包/`ui-r3\recall\` 里）。

## 6. 未完成 / BLOCKED / NOT RUN（如实）

1. 真机（非模拟器）验证 —— BLOCKED（只有 MuMu）。
2. 缓存后断网播放的干净截图 —— 部分完成（`svc` 挂起），缓存落盘证据已有。
3. 真实 TTS 出声 / 人工试听 —— BLOCKED（模拟器无 TTS；`humanAudited` 全 false）。
4. 正式签名 Release —— BLOCKED（无密钥；release 为 unsigned）。
5. `connectedAndroidTest` —— NOT RUN（仅编译了 androidTest APK）。
6. 全局布局测试的 320/360/393/480dp 与字体缩放 1.0/1.3/1.5/2.0 矩阵 —— 未完整跑完，只做了 1.3 字体截图。**这是下一个 AI 应继续的重点。**
7. 词义详情页「音频管理」入口的隐藏 —— 本轮未改 `SenseEditorScreen`，需确认是否仍露出音频管理项（设置/词库/学习卡已确认隐藏）。

## 7. 当前可用 APK

**`E:\project-english\recall\app\build\outputs\apk\debug\app-debug.apk`**
- 15,872,002 字节，SHA-256 `A17D0590B021D4D791C359E1AC865DEE2C852F5A4340B660D0C99555D5977462`
- 支持覆盖安装，保留用户学习数据（已实测）。

## 8. 证据目录

- `E:\project-english\evidence\r1\` —— R1 测试汇总、截图
- `E:\project-english\evidence\r2\` —— R2 各域日志、音频真实抓取样本
- `E:\project-english\evidence\r2fp\` —— R2 Final Patch / 布局 / 发音暂停各日志
- `E:\project-english\evidence\v11\screens\` —— 模拟器截图（含 r3fp-settings-off.png、r3fp-study-back-off.png）

## 9. 团队

会话有 8 个 durable 子代理（backup-unit、import-unit、audio-unit、study-unit、ui-unit、ui-unit-2、backup-r2-finisher、audio-r2），多数已完成各自任务后 inactive；近期子代理可靠性一般，关键收口建议 Lead 亲自做。用 `list_agents` 查看，`send_message {target, message}` 唤醒。
