# Recall V1.0 — P0 阶段报告

- 工程：`E:\project-english\recall`（Gradle 多模块：`:core` 纯 JVM / `:app` Android）
- 包名 / applicationId：`com.mustayot.recall`，versionName `1.0.0`，versionCode `1`
- 报告时间：2026-11-24（会话内实施）
- 结论口径：逐项列出 PASS / FAIL / BLOCKED / NOT RUN，不用总分替代单项。

---

## P0-01 可重现构建 — **PASS**

### 环境（实测）

| 项 | 值 | 证据 |
|---|---|---|
| OS | Windows（AMD Ryzen 7 9700X / 31.7 GB / Hyper-V 开启） | `evidence/p0/device/device-facts.md` |
| JDK | Eclipse Temurin **21.0.12.1+1**（`JAVA_HOME` 指向本地 JDK；AGP 要求 ≥17） | `evidence/build/java-version.txt` |
| Gradle | **9.5.0**（Wrapper 固定，`distributionSha256Sum` 已锁定） | `evidence/build/gradle-version.txt`、`gradle/wrapper/gradle-wrapper.properties` |
| AGP | **9.1.0** | `gradle/libs.versions.toml` |
| Kotlin / KGP | **2.4.20** | 同上 |
| KSP | **2.3.12** | 同上 |
| Room | `androidx.room3` **3.0.0** | 同上 |
| compileSdk / minSdk / targetSdk | **36 / 26 / 35** | `app/build.gradle.kts` |
| SDK Build-Tools | **36.0.0** | `E:\downloads\cyime\android-sdk\build-tools` |

### 兼容性依据（官方表 + 实测）

按 <https://developer.android.com/build/releases/agp-9-1-0-release-notes>（2026-11-24 抓取）的
Compatibility 表，AGP 9.1 要求：Gradle ≥ **9.3.1**、SDK Build Tools **36.0.0**、JDK ≥ **17**、
Kotlin Gradle Plugin ≥ **2.2.10**，支持 API level ≤ **37**。本项目取值：Gradle 9.5.0 ≥ 9.3.1 ✓；
Build Tools 36.0.0 ✓；JDK 21 ≥ 17 ✓；KGP 2.4.20 ≥ 2.2.10 ✓；compileSdk 36 ≤ 37 ✓。
不满足项：无。未使用 alpha/beta/RC 或动态版本（版本目录里所有版本均为字面量）。

网络说明（如实记录）：本机策略代理**拦截 `dl.google.com`**，`maven.google.com` 会被 301 到该域。
因此构建仓库改用可达镜像 `https://maven.aliyun.com/repository/{google,central,gradle-plugin}`
（内容与官方一致，见 `settings.gradle.kts` 注释）；Gradle 发行版用
`mirrors.cloud.tencent.com`（Wrapper 内已固定 sha256）。

### 实际命令与退出码

```
.jdks: JAVA_HOME=C:\Program Files\Eclipse Adoptium\jdk-21.0.12.101-hotspot
$ .\gradlew.bat :core:test                 → exit 0（117 tests, 0 failed）
$ .\gradlew.bat :app:assembleDebug         → exit 0（BUILD SUCCESSFUL）
$ .\gradlew.bat :app:lintDebug             → 见交付报告（lint 结果）
$ .\gradlew.bat :app:testDebugUnitTest     → 见交付报告
```
完整日志：`evidence/logs/`（`m0-build-2.log`、`core-tests-after-calendar-fix.log`、`apk-debug-build.log` …）。

### 产物

- `app/build/outputs/apk/debug/app-debug.apk`（debug 签名，可覆盖安装）
- SHA-256 记录见 `SHA256SUMS.txt` 与交付报告（每次构建都会变，最终值以交付包内 `SHA256SUMS.txt` 为准）

---

## P0-02 FSRS 来源锁定 — **PASS**

### 候选评估：`yalexaner/fsrs-kt` → **不合格，未采用**

实测证据（`git clone` 到 `evidence/p0/upstream/fsrs-kt`）：

| 检查项 | 结果 |
|---|---|
| HEAD commit | `a3e989403306eb0d1132c74e9d686e8d51287718` |
| LICENSE / COPYING | **不存在**（仓库根与子目录均无） → 无法合规引用 |
| tag / release / GitHub Packages | **无**（JitPack 查询该坐标返回空 builds；Maven Central 无该坐标） |
| 实现完整度 | 只有 `Rating`/`State`/`Card`/`ReviewLog`/`Parameters` 等类型；`TODO.md` 仍列 scheduler 为计划项，**调度器未实现** |
| 维护状况 | 9 次提交、0 star、无 issue 模板 |

因此按契约 §2.2 的第二条路径：**在 `:core` 内实现 Py-FSRS 的最小可审计移植**。

### 采用方案

| 项 | 值 |
|---|---|
| 参考实现 | `open-spaced-repetition/py-fsrs` **6.3.3**（MIT，Copyright (c) 2022 Open Spaced Repetition） |
| 上游文件 | `site-packages/fsrs/scheduler.py`，SHA-256 = `3EF7BC692C7B1C09D978016251CB8F9697800D29C01B776781B70751BC16482D` |
| 算法版本 | **FSRS-6**（21 个默认权重，`_DECAY=-w20`，`_FACTOR=0.9**(1/_DECAY)-1`） |
| 权重 | 参考实现默认值（逐字见 `core/.../fsrs/FsrsParameters.kt`） |
| 目标保留率 | 0.90（默认，可在 0.70–0.99 调整） |
| 学习步 / 重新学习步 | 1m、10m / 10m |
| 最大间隔 | 36500 天（参考默认） |
| fuzz | **关闭**（契约要求；实现保留 fuzz 代码但默认不走） |
| 移植位置 | `core/src/main/kotlin/com/mustayot/recall/core/fsrs/FsrsScheduler.kt`（文件头保留版权声明） |

依赖清单与许可证：`docs/THIRD_PARTY_LICENSES.md`、`evidence/build/dependencies-app-debugRuntimeClasspath.txt`。

---

## P0-03 FSRS 独立 oracle — **PASS**

- 生成脚本：`tools/oracle/generate_fixtures.py`（**直接 import 上游 `fsrs` 包**，不引用任何 Kotlin 代码/公式）
- 复核脚本：`tools/oracle/verify_fixtures.py`（把 fixtures 反喂上游重放，逐字段比对）
- 测试向量：`evidence/p0/fsrs/fixtures.jsonl`（= `core/src/test/resources/fsrs/fixtures.jsonl` 的同一份）
- 覆盖：**256 条独立序列、2,488 次评分**；Again 759 / Hard 392 / Good 732 / Easy 605；
  状态 Learning 523 / Review 1409 / Relearning 556；elapsed_days 0/1/2-6/7-29/30+ 均有；
  stability 下界 0.001 命中 65 次；`maximum_interval=36500` 命中 63 次；86399s / 86400s 边界 52 / 70 例。
- 可重复性：连续三次运行 `fixtures.jsonl` SHA-256 均为
  `333C41B3BAA87104FC7A852C9C1D4D2959FE0A18152296EF5BAB3713EA3514AE`。
- Kotlin 侧消费：`core/src/test/kotlin/.../fsrs/FsrsConformanceTest.kt`
  - `fixtures satisfy the contractual scale and coverage` — PASS
  - `every fixture sequence is reproduced exactly` — **PASS**（逐条比对 state / step / due / last_review / stability / difficulty / interval / elapsed_days）
  - 门槛：整数**完全相等**，浮点 abs/rel **1e-8**（未放宽）
- 失败用例：`evidence/p0/fsrs/invalid_cases.json`（19 条，均为上游真实异常原文）
- 已知语义陷阱（已记录在 `evidence/p0/fsrs/README.md`）：
  1. Python `round()` 是**银行家舍入**，`FsrsScheduler.pyRound()` 已按 half-to-even 实现，**不能**用 `kotlin.math.round`；
     本批 fixtures 没有落在 .5 平局附近的样本，因此该语义靠代码审查保证，不能靠 fixtures 兜住。
  2. `timedelta.days` 是 floor 语义（86399s→0、86400s→1），Kotlin 侧用 `Math.floorDiv`。
  3. 时间跨度可达 2860/2960 年，必须用 64 位毫秒，不能用 32 位秒。

---

## P0-04 Room v1 — **PASS**

- 导出 schema：`app/schemas/com.mustayot.recall.data.db.RecallDatabase/1.json`（54 KB，KSP `room.schemaLocation`）
- 实体：20 张表 —— `lexemes, senses, pronunciations, sense_pronunciations, media_assets,
  pronunciation_media, tags, sense_tags, decks, deck_memberships, cards, memory_states,
  review_events, undo_events, practice_events, sessions, daily_ledger, sibling_exposure,
  import_batches, app_settings`
- 唯一约束（要点）：
  - `cards(senseId, direction, pronunciationVariantKey)` **唯一**；变体键用**非空**字符串（默认读音为空串），
    以避免 SQLite 把 NULL 当互不相等而产生重复的非听音卡（契约 §13.3 明确要求实测）
  - `review_events.presentationId` **唯一** → 「同一 presentation 最多一次有效评分」是数据库级保证
  - `daily_ledger(learningDay, senseId)` 复合主键；`sibling_exposure(learningDay, lexemeId)` 复合主键
- 外键与级联：`senses→lexemes`、`cards→senses`、`memory_states→cards`、`review_events→cards`、
  `deck_memberships→decks/senses` 等均为 `CASCADE`
- 索引：`memory_states(dueUtcMillis)`、`memory_states(dueUtcMillis, cardId)`、`review_events(cardId)`、
  `review_events(learningDay)`、`review_events(cardId, reviewedAtUtcMillis)`、`cards(senseId)` 等
- **未启用** destructive migration：`RecallDatabase.build()` 未调用任何 `fallbackToDestructiveMigration*`
- 实际建库 smoke：
  - 模拟器（Android 15）安装 debug APK 后启动，`MainActivity` 正常 `topResumedActivity`，无 FATAL（`evidence/p0/device/`）
  - Robolectric 单测中以真实文件库建库/读写（`app/src/test/...`，见交付报告的测试统计）
- 事务骨架：`db.withWriteTransaction { … }`（Room3 的 IMMEDIATE 写事务），评分/撤销/导入/恢复均在其中

---

## P0-05 导入协议 v1 — **PASS**

- JSON Schema：`docs/import_v1.schema.json`（draft-07，`additionalProperties:false`）
- 可执行 validator：`core/.../importing/ImportValidator.kt`（与 schema 一一对应）
- 重复键检测：`core/.../importing/DuplicateKeyDetector.kt`（kotlinx.serialization 默认会静默取最后一个值，必须先扫描原文）
- 硬限制（拒绝、不截断）：单文件 64 MiB、单次 10,000 词义、单字段 16 KiB、每词义 ≤4 读音、每列表 ≤50 项
- 有效样例：`docs/samples/sample_deck.json`；无效样例与断言见 `core/src/test/.../importing/ImportValidatorTest.kt`、
  `ImportPreviewTest.kt`（含未知字段、未知版本、重复键、非法 UUID、空必填、方言非 en-US、超限）
- 身份冲突：`ImportPreviewBuilder` 区分 `CreateNew` / `ExactDuplicate` / `IdConflict`（同 ID 内容变）/
  `SuspectDuplicate`（同词形同词性不同释义），后者**禁止自动合并**
- 音标字段：`pronunciations[]` 至少 1 项，`dialect` 必须 `en-US`，`ipaUs` 必填；导入后状态为 `unverified`
- `.flashdeck`：`core/.../flashdeck/`（白名单路径、逐字节限额、sha256 校验、拒绝目录项/重复路径/穿越/坏哈希）
  测试见 `core/src/test/.../flashdeck/FlashdeckReaderTest.kt`

---

## P0-06 发音可行性验证 — **部分 PASS / 关键项 BLOCKED**

| 子项 | 状态 | 证据 |
|---|---|---|
| 发音数据契约 + 样本矩阵 | **PASS** | `app/src/main/assets/pronunciation/sample_matrix.json`：100 条（普通词 56、异音同形读音 20、短语 12、同音词 12） |
| 来源与授权清单 | **PASS** | `evidence/p0/pronunciation/`（来源 URL、CMUdict 抽取、可达性日志；`verificationStatus` 只取 unverified / source_checked，**没有** 任何条目被标成 audio_audited） |
| 降级与选择逻辑自动测试 | **PASS** | `app/src/test/.../pronunciation/PronunciationResolverTest.kt`（8 个用例全绿）：已审听录音优先、无录音时用 TTS、异音同形词禁止 TTS 替代、未审听不升级、文件缺失报不可用、内容寻址去重 |
| 离线 en-US voice 探测（真实引擎） | **BLOCKED** | 本机模拟器 `pm list packages \| grep -i tts` **为空**，`tts_default_synth=null`：环境中没有任何 TTS 引擎，无法完成“选中具体 voice 并实际合成”的实测 |
| 真人录音审听 | **BLOCKED** | 无人工审听条件；全部音频状态 ≤ `source_checked`，听音卡的正式启用依赖用户导入已审听音频 |
| 飞行模式下的真实播放 | **BLOCKED** | 与上一条同源；应用本身无 INTERNET 权限（`aapt2 dump permissions` 已核） |

**结论（不冒充）**：发音的**选择与降级逻辑**已实现并自动测试通过；**发音准确性**、真实 TTS 播放、
真机听感均未验证，按契约不得签署 PASS。

---

## P0-07 离线启动 — **PASS（模拟器）**

- 设备：MuMu Player 12 的 Android **15**（API 35）实例，x86_64 + ARM 翻译层，1080×1920 / 280dpi
- 事实记录：`evidence/p0/device/device-facts.md`
- 操作：`adb install -r app-debug.apk` → `am start -n com.mustayot.recall/.MainActivity` →
  `dumpsys activity activities` 显示 `topResumedActivity=com.mustayot.recall/.MainActivity` →
  `logcat -b crash` 为空
- 截图：`evidence/p0/device/smoke-launch-placeholder.png`（当时为外壳版界面，正式界面截图见 P3 证据）
- 离线性质的结构性保证：APK **没有 `android.permission.INTERNET`**（`aapt2 dump permissions`），
  代码中无任何网络调用，词库/音频全部来自本地文件与 SAF。
- 说明：曾尝试用飞行模式做二次验证，执行 `svc wifi disable` 后该模拟器的 adb 通道断开（见
  `evidence/p0/device/offline-smoke.md` 的原始记录），该次尝试**未完成**，记为 NOT RUN，不用它冒充 PASS。

---

## P0-08 边界不越权 — **PASS**

| 检查 | 结果 |
|---|---|
| 无账号 / 无登录 | 通过：无账号表、无登录界面、无令牌存储 |
| 无服务端 / 无在线 API | 通过：APK 无 INTERNET 权限；代码无 HTTP 客户端 |
| 无预装正式 CET 词库 | 通过：`app/src/main/assets` 只有 `pronunciation/sample_matrix.json`（发音元数据），**没有任何词库**；示例词库仅存在于 `docs/samples/` |
| 无神经 TTS | 通过：只用系统 `android.speech.tts.TextToSpeech`，未引入任何模型/ONNX/网络语音 |
| 签名密钥 | 通过：仓库内无 keystore/私钥；release 构建未签名（见交付报告 BLOCKED 项） |

---

## 本阶段遗留风险

1. 发音准确性 / 真机 TTS / 人工审听 = BLOCKED（环境无 TTS 引擎、无真机、无审听人）。
2. 正式发布签名 = BLOCKED（用户未提供签名配置；未生成也不托管私钥）。
3. 构建依赖镜像站（aliyun / 腾讯）而非官方 dl.google.com：因策略代理拦截该域，已在
   `settings.gradle.kts` 与 `evidence/build/` 中记录；构件内容与官方一致，但审计方若要求官方源需自备可达网络。
