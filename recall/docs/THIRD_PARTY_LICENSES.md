# 第三方组件与许可证清单（Recall V1.0）

本文件记录 `com.mustayot.recall` v1.0.0 实际使用的运行时/构建期组件及其许可证。
版本全部锁定在 `gradle/libs.versions.toml`，无动态版本；构建期依赖的完整坐标见
`evidence/build/dependencies-*.txt`（`./gradlew :app:dependencies` 输出）。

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
| Py-FSRS (`open-spaced-repetition/py-fsrs`) | 6.3.3 | MIT (Copyright (c) 2022 Open Spaced Repetition) | `:core` 中的 `FsrsScheduler` 是它的最小可审计移植；`tools/oracle/generate_fixtures.py` 直接调用上游生成测试向量，Kotlin 侧不导入其代码。版权声明保留在 `core/src/main/kotlin/com/mustayot/recall/core/fsrs/FsrsScheduler.kt` 的文件注释中。 |

### 关于候选库 `yalexaner/fsrs-kt`
P0 按要求优先评估该候选，结论：**不合格，未采用**。证据：`git clone` 得到 HEAD
`a3e989403306eb0d1132c74e9d686e8d51287718`，仓库内**没有任何 LICENSE/COPYING 文件**（无法合规引用）、
**没有 tag/release/Packages**（无已发布构件，Maven Central 与 JitPack 均无法解析）、9 次提交且
只有数据类（`Rating`/`State`/`Card`/`ReviewLog`/`Parameters`），**调度器尚未实现**（`TODO.md` 仍列出
phase 3 计划）。因此按契约 §2.2 的第二条路径，改为在 `:core` 内实现 Py-FSRS 的最小移植。

## 素材与音频
APK 不内置任何第三方录音或词典数据；发音资源通过 `.flashdeck` 包由用户导入，授权元数据随包保存
（`MediaAsset.author/license/licenseUrl/sourcePage`）。示例词库 `docs/samples/sample_deck.json` 仅含
自撰文本，不含受限音频。

## 应用图标
`icon.png` 由项目所有者提供。Android 桌面图标复用项目内的 Recall 徽标，并提供独立的底色与单色层。
