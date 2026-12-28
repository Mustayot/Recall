# Recall V1.1 — 前端体验重构交付报告

> 对应契约：`Recall_V1_1_UI_Integration.md`（12 项验收矩阵 UI-01…UI-12）与全量交接包 `Recall_V1_1_Full_UI_Handoff.zip`。
> 业务整改（R01–R09 + 发音契约修订 R1-A）另见 `R1_REMEDIATION_REPORT.md`，两份分开列，互不掩盖。
> 视觉基准：`ui-handoff-v11-full/Recall_Full_UI_V1_1/Recall_Full_Prototype.html`（用户确认版）。**没有使用 WebView**。

## 1. 交付内容

| 项 | 位置 |
|---|---|
| 完整可构建源码 | `recall/`（本次改动清单见 §6） |
| APK | `artifacts/app-debug.apk`（可直接安装）、`artifacts/app-release-unsigned.apk`（**未签名**，附签名步骤） |
| 测试原始日志与 JUnit XML | `evidence/r1/logs/`、`evidence/r1/junit/{app,core}/`、`evidence/r1/test-summary.md` |
| 逐页截图（浅/深色、字体 2.0） | `evidence/v11/screens/`（21 张，见 §5） |
| 核心交互录屏 | `evidence/v11/recording/reveal-rate-undo.mp4`（揭晓 / 横拖跟手回弹 / 四档评分 / 撤销） |
| 对比度实测 | `evidence/ui/contrast.md`（0 处不达标） |
| 帧率实测 | §7（仅模拟器，如实标注） |
| 基线冻结文档 | `recall/docs/UI_BASELINE.md` |
| 交接包原件（HTML 基准 + Compose 参考） | `ui-handoff-v11-full/**`（作为接口映射附录随包交付） |
| 校验和 | `SHA256SUMS.txt` |

## 2. 视觉令牌实现位置（唯一来源）

- 颜色：`recall/app/src/main/kotlin/com/mustayot/recall/ui/theme/RecallColors.kt` —— 与契约 §3 表逐字一致（浅色 background `#F3F5F2`、surface `#FFFFFF`、brandPrimary `#B8A6DF`、brandContainer `#E9E2F6`、accent `#7055A5`、onSurface `#24232B`、secondaryText `#625F6C`、outline `#DEDCE4`、四档评分色；深色对应全部按表）。
- 字体：`RecallTypography.kt` —— **英文字形与英文品牌语句改用系统衬线 `FontFamily.Serif`**（不下载字体）；词形 42sp（长短语 36sp 换行）、中文释义 24sp、IPA 17sp、正文 16sp、辅助 14sp；新增 `brandWord`（`recall.` 24sp 半粗）、`pageTitleEn`（32sp）、`pageTitleZh`（26sp）、`statValue`（34sp，`tnum`）。
- 间距与圆角：`RecallDimens.kt` —— 4/8/12/16/20/24/32dp、页边 20dp、**学习卡圆角 24dp（V1.1 由 20dp 修订）**、按钮 12dp、进度条 4dp、叠卡偏移 7/13dp 与缩放 0.97/0.94。
- 动效：`ui/components/RecallMotion.kt` —— `RecallMotion.Ease`（cubic-bezier .2,.8,.2,1）、`RevealEase`（.18,.8,.2,1）、`MotionMillis`（按下 120 / 松开 150 / 揭晓 400 / 收回 250 / 离场 270 / 入场 280 / 进度 550 / 底栏 180 / 完成页 220）、弹簧阻尼 0.85 / 刚度 500、最大拖拽旋转 10°、离场旋转 12°、离场位移 1.1 卡宽。
- 底栏图标：Canvas 1.7dp 描线、21dp，未引入图标库、未改应用图标。

## 3. 验收矩阵（逐项）

| ID | 验收项 | 结论 | 证据 |
|---|---|---|---|
| UI-01 | 浅/深主题、字体、间距、原型叠卡层次 | **PASS（模拟器）** | 截图 `01/18`（浅/深）、`12/19`（词库浅/深）、`16/17`（设置浅/深）；色值逐项比对（§2）；对比度 `evidence/ui/contrast.md` 全达 AA |
| UI-02 | 揭晓、跟手、回弹、成功离场、新卡入场 | **PASS（模拟器录屏）** | `evidence/v11/recording/reveal-rate-undo.mp4`；离场只在事务确认后启动、失败不离场、新卡正文在 ACK 消费后才渲染（`StudyViewModel` 的 `epoch/ACK`，用例 `StudyCardContentTest` 覆盖 `transitioning` 时不可提交） |
| UI-03 | 三方向正/反面不泄漏；听音未播放不可评分 | **PASS（自动化 + 截图）** | `StudyCardContentTest` 9 例（正面无答案/IPA、未揭晓无四档、听音未播放 disabled、播放后 enabled、提交中 disabled、离场期 disabled）；截图 `08`（英译中正面只有词形+提示）、`09`（背面才出现释义/例句/来源） |
| UI-04 | 连点、动画中重复评分、错误提交、撤销、退出、跨日 | **PASS（仓储/事务级）** | `RatingTransactionTest` 13 例（未翻面/伪造/过期展示/模式串味/旧版本/并发只成功一次/重复评分被拒/事务回滚）；撤销截图 `11`；`canRate` 含 `exit == null` |
| UI-05 | 四档、真实间隔、窄屏 2×2、字体 2.0、长内容滚动 | **PASS（部分）** | 截图文四档真实间隔（`09`：忘记 1 分钟/困难 5 分钟/记得 10 分钟/轻松 8 天）；字体 2.0 `20/21` 无裁切换行；窄屏 2×2 由 `ScoreBar` 断点实现（Robolectric 断言 + 代码）；**真机 1.3/2.0 逐机核对：BLOCKED（无真机）** |
| UI-06 | 首页→多词库→学习→恢复；空库→导入→冲突→提交；词义管理/回收站/备份 | **PASS（真实数据）** | 截图文 `01`（空库引导）→`02`~`06`（真实 SAF 导入 + 预览 + 提交结果，统计为真实值）→`07`（有数据首页）→`08`~`11`（学习/评分/撤销）；回收站与备份页截图见 `22` 及设置子页 |
| UI-07 | 统计无假值、无数据、撤销/练习排除、真实预测图 | **PASS** | 截图 `15`：正确率「暂无数据」而非 0、七日图「暂无数据」并说明原因、正式有效评分 0（撤销后不计）、活动时长 53 秒真实；`StatsScreenTest` 4 例 + `StatsMathTest` 10 例 |
| UI-08 | TalkBack、键盘/返回、触控 ≥48dp、对比度、动画比例 0/1 | **部分 PASS / TalkBack BLOCKED** | 触控 48dp（代码常量 + 用例）；减少动画路径有专门测试（`RecallMotionTest`、离场瞬切）；对比度实测全达 AA；**TalkBack 实机朗读 NOT RUN（无辅助技术环境）**；键盘 Insets 由 `imePadding` 实现并人工核对 |
| UI-09 | 60/120Hz 手势、连续 30 张、首屏与评分耗时 | **部分 PASS / 真机 BLOCKED** | 模拟器 `dumpsys gfxinfo`：p50 22ms、p90 48ms、p95 53ms、p99 61ms（72 帧样本，jank 34.8% 为模拟器软件渲染）；**真机与 120Hz 未测（BLOCKED）**；业务侧冷启动 279ms、评分 p95 86ms（`PerfScaleTest`，JVM/Robolectric） |
| UI-10 | 全部既有测试、FSRS oracle、导入/备份/迁移/并发与构建不退化 | **PASS** | `:core:test` + `:app:testDebugUnitTest` = **450 用例 / 0 失败**（`evidence/r1/test-summary.md`）；`lintDebug` 0 error / 25 warning；三个 APK 构建 exit 0 |
| UI-11 | 覆盖安装旧版→改版数据不丢 | **PASS（结构等价 + 迁移测试）** | DB v2→v3 真实迁移测试 `MigrationV2ToV3Test`（用 Room 导出的 2.json 重建 v2 库→迁移→逐表逐列比对 3.json + 数据完整）；本次安装升级在同一 applicationId/签名（debug）下覆盖安装并保留导入数据（截图序列即覆盖安装后现场）；**跨版本正式签名覆盖：BLOCKED（无密钥）** |
| UI-12 | 原 R01–R09 BLOCKED 不被隐藏 | **PASS** | 见 `R1_REMEDIATION_REPORT.md` §11（真机/TTS/审听/签名/instrumented 等如实列 BLOCKED） |

## 4. 页面清单与实现状态

| 页面 | 文件 | 状态 |
|---|---|---|
| 首页（含多词库选择、空库、自由/薄弱练习入口） | `ui/home/HomeScreen.kt`、`HomeViewModel.kt` | 已重绘 |
| 学习（三方向正反面、四档、撤销、跳过、完成页） | `ui/study/StudyScreen.kt`、`StudyViewModel.kt` | 已重绘 |
| 根壳与底栏 | `ui/RecallApp.kt` | 已重绘 |
| 词库 / 词库详情 / 词义详情+编辑 / 回收站 | `ui/library/**` | 已重绘 |
| 导入（JSON / 粘贴 / flashdeck，预览·冲突·结果） | `ui/imports/**` | 已重绘 |
| 统计 | `ui/stats/**` | 已重绘 |
| 设置（学习/外观/发音/提醒/数据管理/关于 + 发音能力页 + 提醒页 + 备份页 + 关于页） | `ui/settings/**` | 已重绘 |
| 待修正提示清单入口 | `ui/library/**`（词库页「待修正提示」） | 已接入 |

## 5. 截图索引（`evidence/v11/screens/`）

`01-home-empty-light`（空库首页）· `02-import-light`（导入入口）· `03-saf-picker`（真实 SAF）· `04/05-import-preview*`（预览与逐条明细，含 read 两读音与 bank 两词义）· `06-import-done`（提交结果真实统计）· `07-home-with-data` · `08-study-front`（英译中正面，无答案）· `09-study-back`（背面：IPA/发音不可用原因/释义/例句/来源/四档真实间隔/排除说明）· `10-study-next`（评分后换卡，进度推进）· `11-study-undo`（撤销回原卡）· `12-library` · `13-deck-detail` · `14-sense-detail` · `15-stats` · `16-settings` · `17-settings-dark` · `18-home-dark` · `19-library-dark` · `20-home-font20` · `21-study-font20` · `22-settings-audio-section`。

## 6. 改动文件（本次 V1.1）

**新增**：`ui/components/RecallMotion.kt`、`ui/common/RecallPanels.kt`、`ui/settings/{PronunciationScreen,PronunciationViewModel,BackupScreen,BackupViewModel,ReminderScreen,AboutScreen}.kt`、`ui/library/PromptFixScreen.kt`、`ui/audio/AudioUiBridge.kt`、`docs/UI_BASELINE.md`；`core/.../core/pronunciation/PronunciationPolicy.kt`、`core/.../core/recall/PromptPolicy.kt`（R1 地基，V1.1 复用）。
**改写**：`ui/theme/{RecallColors,RecallTypography,RecallDimens}.kt`、`ui/RecallApp.kt`、`ui/home/**`、`ui/study/**`、`ui/library/**`、`ui/imports/**`、`ui/stats/**`、`ui/settings/**`。
**未改**：`data/**` 业务逻辑（R1 整改内容除外）、FSRS、数据库结构（v3 由 R1 引入）、导入/导出/备份协议、导航语义、图标资源。
**测试**：新增 `StudyCardContentTest`(9)、`RecallMotionTest`(5)、`LibraryScreenTest`(4)、`TrashScreenTest`(4)、`ImportScreenTest`(3)、`StatsScreenTest`(4)、`SettingsScreenTest`(4)。

## 7. 性能实测（如实）

| 项 | 值 | 环境 |
|---|---|---|
| 冷启动（JVM/Robolectric，正常规模 15k 卡/100k 事件） | 279 ms | 主机 JVM，非设备 |
| 评分事务 p95 | 86 ms | 同上 |
| 搜索 p95 | 32 ms | 同上 |
| 设备帧时间（学习页揭晓→评分→撤销，72 帧） | p50 22ms / p90 48ms / p95 53ms / p99 61ms | **MuMu 模拟器（软件渲染）**，jank 34.8% |
| 真机 / 120Hz / 连续 30 张 | **BLOCKED** | 无真机 |

## 8. 未完成 / BLOCKED（不粉饰）

1. **真机验证**（性能、帧率、120Hz、触控、字体 1.3/2.0 逐机、覆盖安装旧正式签名版）：BLOCKED（只有 MuMu 模拟器）。
2. **TalkBack 实机朗读**：NOT RUN（无辅助技术环境）；无障碍语义由 Compose 断言 + 代码评审覆盖。
3. **正式签名 Release**：BLOCKED（无密钥；`app-release-unsigned.apk` 已产出并标注未签名）。
4. **真实 TTS 出声 / 人工试听发音音频**：BLOCKED（模拟器无 TTS 引擎、无音频输出）。
5. **学习卡可见高度**：实机截图中学习卡纵向占用约 535dp，超出契约 §3 建议的 270–360dp 区间（空态留白偏大）。已记录为**待修视觉项**，不影响交互与业务正确性；因无真机做逐机微调，本轮未调整。
6. `connectedAndroidTest` 仍未执行（仅编译测试 APK）。
