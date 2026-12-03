# Recall V1.1 — R2 收敛整改契约

独立裁决：允许有限试用，暂不批准正式发布。

保留当前 V1.1 UI。该 UI 由另一 ChatGPT 独立指导并冻结，本次**无权**重新设计视觉、布局、配色、动画及交互风格。

允许使用子代理并行工作，不需要中途审批。

## R2-01：恢复协议

将恢复 journal 独立持久化于被替换数据库和媒体目录之外。

建立真正的启动恢复屏障，在恢复完成之前禁止 UI、通知、下载任务访问数据库。

覆盖旧库删除后新库尚未就位、复制中断、rename 失败、媒体交换中断、journal 写入失败等崩溃窗口。

不得通过简单修改 generation 标记掩盖数据世代不一致。无法恢复时保留现场并禁止正常写入。

## R2-02：发音自动获取

将现有网络音频下载接口接入学习页发音按钮。

点击发音时：

1. 优先播放有效本地缓存。
2. 缓存缺失时自动联网获取标准美式音频。
3. 校验、原子缓存、播放。
4. 获取失败时使用合规后备语音或提示失败。
5. 后续无需联网即可重复播放。

不得要求用户必须先进行整库下载。

保留 Wikimedia Commons 和 Free Dictionary API 音频来源。普通单词不要求逐条人工审听。

## R2-03：下载任务生命周期

真正接入 resumePendingDownloads，处理进程终止、重新启动、网络恢复、用户取消及重试。

区分用户主动取消与意外中断，禁止恢复已取消任务。

## R2-04：备份恢复资源限制

消除 BackupData 全量 readText 和全量反序列化。

采用有界流式解析与分批写入临时数据库，验证大规模备份恢复时的内存占用。

确保应用自身导出的备份能够被自身恢复。

## R2-05：音频身份与并发

统一音频准入、校验和播放所使用的具体 mediaAssetId。

不得验证 A 音频后实际播放 B 音频。

将下载、播放及完成回调与 pronunciationId 和 presentationId 绑定，防止跨卡片回调污染。

## 最终验收

保留全部现有功能和测试，新增针对上述缺陷的回归测试。

优先完成真实 Android 网络下载、缓存命中、飞行模式播放及恢复异常验证。

无需逐条人工审听，无需将不可用的 Android TTS 作为发布阻塞。

重新构建 APK，提交 `Recall_V1_R2_Delivery.zip`，附完整源码、最终 JUnit XML、原始日志、整改证据和 SHA256SUMS。

禁止重新设计 UI，禁止扩大需求，禁止推倒重做。直接完成实施。

---

## Lead 附加的接口与所有权约定（本次整改期间有效）

| 单元 | 独占可写路径 |
|---|---|
| 备份单元（R2-01 / R2-04） | `core/.../core/backup/**`、`app/.../data/backup/**`、`app/.../data/db/BackupDao.kt`、`app/.../data/db/RestoreJournalDao.kt`、`app/src/test/**/data/backup/**`、`app/src/test/**/data/BackupRepositoryTest.kt`、`evidence/r2/backup/**` |
| 发音单元（R2-02 / R2-03 / R2-05） | `app/.../pronunciation/**`、`app/.../data/db/AudioDao.kt`、`app/src/test/**/pronunciation/**`、`evidence/r2/audio/**` |
| UI 单元（学习页接线） | `app/.../ui/study/**`、`app/.../ui/audio/**`、`evidence/r2/ui/**` |
| Lead | `AppContainer.kt`、`RecallApplication.kt`、`MainActivity.kt`、`ui/**`（除上面两处）、`notification/**`、`data/**`（除 backup/ImportRepository）、`core/**`（除 backup/importing）、gradle/manifest、`docs/**`、报告与打包 |

纪律（沿用）：

1. 任何一处编译不过会卡住全体；**小步保持可编译**，跑测试只跑自己的 `--tests` 过滤，统一用 `powershell -NoProfile -ExecutionPolicy Bypass -File tools\gw.ps1 <tasks>`。
2. 改文件只用 `edit`/`write` 或 python 脚本；**禁用 Set-Content/Get-Content 改源码**（UTF-8 中文会毁）。
3. 不许删失败用例、不许降断言、不许把自动校验写成人工审听、不许用 mock 冒充端到端证据。
4. 新增测试必须能被 `:core:test` / `:app:testDebugUnitTest` 直接跑到。
