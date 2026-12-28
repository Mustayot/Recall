# 第三方组件与许可证清单（Recall V1.0）

本文件记录 `com.mustayot.recall` v1.0.0 实际使用的运行时/构建期组件及其许可证。
直接依赖版本见[版本目录](../gradle/libs.versions.toml)。从 `recall/` 运行
`./gradlew :app:dependencies --configuration debugRuntimeClasspath` 可查看解析后的调试版运行时依赖。

## 运行时依赖（打包进 APK）

| 组件 | 版本 | 许可证 | 用途 |
|---|---|---|---|
| Kotlin 标准库 `org.jetbrains.kotlin:kotlin-stdlib` | 2.4.20 | Apache-2.0 | 语言运行时 |
| kotlinx-coroutines (`core` / `android`) | 1.11.0 | Apache-2.0 | 协程/Flow |
| kotlinx-serialization-json | 1.11.0 | Apache-2.0 | JSON 协议、备份/导入 |
| AndroidX Core KTX | 1.18.0 | Apache-2.0 | 基础扩展 |
| AndroidX Activity Compose | 1.13.0 | Apache-2.0 | Compose 宿主 |
| AndroidX Lifecycle (runtime/viewmodel-compose) | 2.9.4 | Apache-2.0 | ViewModel/UDF |
| AndroidX Navigation Compose | 2.9.8 | Apache-2.0 | 页面栈 |
| Compose BOM | 2026.06.01 | Apache-2.0 | 声明式 UI |
| Compose Material 3 | 1.4.0 | Apache-2.0 | 组件与主题 |
| Room3 (`androidx.room3:room3-runtime` / `room3-compiler`) | 3.0.0 | Apache-2.0 | 本地数据库 |
| AndroidX SQLite (`sqlite` / `sqlite-android`) | 2.7.0 | Apache-2.0 | Room 驱动 |
| AndroidX WorkManager (`work-runtime-ktx`) | 2.10.0 | Apache-2.0 | 每日提醒 |
| AndroidX DocumentFile | 1.0.0 | Apache-2.0 | SAF 文件读写 |
| Kotlin Reactivity / annotations（传递依赖） | 见依赖报告 | Apache-2.0 | 传递依赖 |

## 构建期依赖（不打包）

| 组件 | 版本 | 许可证 |
|---|---|---|
| Android Gradle Plugin | 9.1.0 | Apache-2.0 |
| Kotlin Gradle Plugin / Compose 编译插件 | 2.4.20 | Apache-2.0 |
| KSP (`com.google.devtools.ksp`) | 2.3.12 | Apache-2.0 |
| Gradle Wrapper / Gradle | 9.5.0 | Apache-2.0 |
| JUnit 4 | 4.13.2 | EPL-1.0 |
| Robolectric | 4.14.1 | MIT |
| AndroidX Test (core/ext-junit/rules/runner) | 1.7.0 / 1.3.0 / 1.6.1 / 1.7.0 | Apache-2.0 |

## 算法参考实现（仅论文/代码对照，未链接进 APK）

| 组件 | 版本 | 许可证 | 说明 |
|---|---|---|---|
| Py-FSRS (`open-spaced-repetition/py-fsrs`) | 6.3.3 | MIT (Copyright (c) 2022 Open Spaced Repetition) | `:core` 中的 `FsrsScheduler` 是它的最小可审计移植；独立测试向量由上游 Python 实现生成，应用不链接此 Python 包；重现边界见[验证说明](../../docs/verification.md)。版权声明保留在 [`FsrsScheduler.kt`](../core/src/main/kotlin/com/mustayot/recall/core/fsrs/FsrsScheduler.kt) 中。 |

### 关于候选库 `yalexaner/fsrs-kt`
P0 按要求优先评估该候选，结论：**不合格，未采用**。证据：`git clone` 得到 HEAD
`a3e989403306eb0d1132c74e9d686e8d51287718`，仓库内**没有任何 LICENSE/COPYING 文件**（无法合规引用）、
**没有 tag/release/Packages**（无已发布构件，Maven Central 与 JitPack 均无法解析）、9 次提交且
只有数据类（`Rating`/`State`/`Card`/`ReviewLog`/`Parameters`），**调度器尚未实现**（`TODO.md` 仍列出
phase 3 计划）。因此实际采用的是 `:core` 中的 Py-FSRS 最小移植。

## 素材与音频
APK 内含 CET-4 和 CET-6 词库；词库来源、署名和单独许可见 [CET 数据声明](../app/src/main/assets/cet/NOTICE.txt)。发音样本矩阵仅含元数据，不打包第三方录音。通过 `.flashdeck` 导入的音频保留来源和许可字段（`MediaAsset.author/license/licenseUrl/sourcePage`）。[示例词库](samples/sample_deck.json)只包含自撰文本。

## 应用图标
[项目图标](../../docs/icon.png)由项目所有者提供。Android 桌面图标复用项目内的 Recall 徽标，并提供独立的底色与单色层。
