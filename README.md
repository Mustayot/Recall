<p align="center">
  <img src="docs/icon.png" width="180" alt="Recall 应用图标">
</p>

> **已归档 / Archived**
>
> 本项目于 2026 年 12 月归档，不再主动维护，不提供 issue 支持或更新。
> 代码保持在可构建状态，仅供学习与参考。

# Recall

一个纯离线、中文界面的 Android 单词记忆应用。自研 FSRS-6 间隔重复调度，Compose + Material3 打造，定位「记忆卡片，而不是单词表」。

## 一句话

把生词做成卡片，按时复习，记住它。支持英译中 / 中译英 / 听音三种学习方向，多义词独立成卡，导入词库，统计与历史全离线可查。

## 核心特性

- **FSRS-6 记忆调度**：基于记忆状态的间隔重复算法，不靠固定间隔，与参考向量对照校验。
- **三种学习方向**：英译中、中译英、听音卡。
- **多义词独立学习**：一个词义的每个义项独立成卡、独立调度。
- **词库导入与管理**：导入词库文件，词库详情、待修正提示、回收站。
- **学习统计与历史**：每日学习量、记忆强度、历史记录。
- **备份与恢复**：自包含备份、流式恢复、崩溃窗口恢复协议（journal 文件级）。
- **发音（默认暂停）**：美式真人音频在线获取 + 本地缓存 + 离线 TTS 兜底。逻辑完整保留，
  由 `AudioFeatureGate` 整体关闭，学习卡只显示美式 IPA 音标。
- **动效与视觉**：R3.2 Motion Editorial 前端，呼吸动效、记忆晶片学习卡、书册页头，
  支持减少动画与深色主题。

## 目录结构

```
project-english\
├─ recall\                Android 工程
│  ├─ app\                  Compose UI 层 + Room 数据库 + 词库导入 + 发音
│  │  └─ schemas\            Room 数据库 v1~v3 schema 导出
│  ├─ core\                 FSRS-6 调度、队列规划、导入校验等纯 JVM 逻辑
│  ├─ docs\                 工程文档：共享契约、导入 schema、第三方许可、用户指南
│  ├─ gradle\               wrapper + 版本目录 + 依赖校验
│  ├─ build.gradle.kts / settings.gradle.kts / gradle.properties
│  └─ gradlew / gradlew.bat
├─ docs\                  项目文档
│  ├─ icon.png              应用图标（透明底，512×512）
│  ├─ HANDOFF.md            开发期交接手记（环境、已知问题、未完成事项）
│  ├─ TESTING.md            测试概况：506 用例的结论与分布
│  ├─ Recall_V1_*_Contract.md   各阶段实现契约
│  └─ *_REPORT.md           各阶段交付与整改报告
├─ tools\env.ps1          工具链环境变量脚本
├─ LICENSE                MIT
└─ README.md
```

## 构建

环境要求：JDK 21 + Android SDK（compileSdk 36）。

首次构建前，先设置 `JAVA_HOME` / `ANDROID_HOME`（或让 `tools\env.ps1` 自动探测），
并**自行创建 `recall\local.properties`** 指向本机 SDK：

```properties
sdk.dir=C\:\\path\\to\\your\\android-sdk
```

> `local.properties` 含本机绝对路径，已被 `.gitignore` 排除，需要自己建。

```powershell
. .\tools\env.ps1
cd .\recall
cmd /c "gradlew.bat :app:assembleDebug --console=plain --no-daemon"
cmd /c "gradlew.bat :core:test :app:testDebugUnitTest --console=plain --no-daemon"
```

> 开发机上 Gradle daemon 有缓存损坏历史，原开发者全程使用 `--no-daemon`。如果遇到
> `EOFException` / `NoSuchFileException: proto.tab.keystream.len`，执行 `gradlew --stop`
> 并删除 `app\build\kotlin`、`app\build\kspCaches`、`app\build\generated\ksp`、`.gradle` 后重试。

产物：

- 调试 APK：`recall\app\build\outputs\apk\debug\app-debug.apk`
- 未签名 Release：`recall\app\build\outputs\apk\release\app-release-unsigned.apk`

## 技术栈

Kotlin 2.4.20 · AGP 9.1.0 · Gradle 9.5.0 · Compose BOM 2026.06.01 · Material3 · Room3 · KSP · FSRS-6 · minSdk 26 / targetSdk 35。

## 测试

归档前状态：**58 个测试类 / 506 个用例 / 0 失败 / 0 错误 / 5 跳过**（纯 JVM，不依赖设备）。
结论与用例分布见 [`docs/TESTING.md`](docs/TESTING.md)。

## 第三方与致谢

- **FSRS-6 算法**：调度器实现参考 [yalexaner/fsrs-kt](https://github.com/yalexaner/fsrs-kt)
  的 Kotlin 参考实现与 FSRS 规范。本项目的 `:core` 模块为自行编写，未包含上游代码。
- 词库与图标等资源来源与许可，见 `recall\docs\THIRD_PARTY_LICENSES.md`。
- 开发期的真实音频缓存样本（Cambridge / Wiktionary / Wikimedia 来源）已从仓库移除，
  避免随仓库分发第三方音频。

## 归档说明

2026 年 12 月整理归档时做了以下处理：

- 删除 Gradle 缓存（`.gradle-home`，约 2.5 GB）、全部 `build/` 产物、`dist/` 交付包（zip + APK）。
- 删除 `evidence/`（779 个文件：构建日志、JUnit XML、截图、音频样本），
  测试结论浓缩为 `docs/TESTING.md`。
- 删除 UI 交付包 `ui-handoff/`、`ui-handoff-v11-full/`、`ui-r3/`。
- 删除 `tools/` 下除 `env.ps1` 外的全部一次性脚本与打包工具。
- 删除嵌套第三方仓库快照 `evidence/p0/upstream/`（含其 `.git` 目录）。
- 各阶段契约与报告移入 `docs/`。
- 补充 `.gitignore`、`.gitattributes`、`LICENSE`，`tools/env.ps1` 改为环境变量 + 自动探测。

## 许可

[MIT](LICENSE) © 2026 Mustayot

无账号、无统计、无广告；除（已暂停的）按需发音获取外不联网。
