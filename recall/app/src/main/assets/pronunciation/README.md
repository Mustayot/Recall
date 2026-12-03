# Recall 发音样本矩阵（pronunciation/sample_matrix.json）

本目录是 Recall 三向卡片（英译中 / 中译英 / 听音）的**发音样本与授权证据数据**。
数据文件由 `E:\project-english\evidence\p0\pronunciation\build_matrix.py` 生成，
证据文档由 `make_evidence.py` 从数据反推生成，避免文档里的数字和 JSON 对不上，
`verify_matrix.py` 按契约逐项断言（不过就退出码 1）。

配套文件（都在 `E:\project-english\evidence\p0\pronunciation\`）：

| 文件 | 作用 |
| --- | --- |
| `build_matrix.py` | 抓取 + 核验 + 生成 `sample_matrix.json`。`--refresh` 忽略缓存全量重抓 |
| `cache_extract.json` | 已抓到的 Cambridge/Wiktionary/Commons 结果缓存。网络抖动时重跑不必重抓 |
| `fetch.log` | 每次运行的真实请求记录（追加式，带 `# ---- run … ----` 分段） |
| `cmudict_extract.txt` | 本矩阵涉及词条的 CMUdict 原始行 |
| `make_evidence.py` | 生成本 README、`sources.md`、`audit_status.md` |
| `verify_matrix.py` | 契约自检（字段、状态、异音同形词、同音词、覆盖面、不许虚报） |
| `sources.md` | 逐条来源与授权清单 |
| `audit_status.md` | 待人工审听清单与「自动测试不能证明发音正确」声明 |

- 音标体系：**美式 IPA（en-US）**
- 条目数：**105**（common_word 56 / heteronym_reading 20 / phrase 17 / homophone 12）
- 核验状态：`source_checked` 99 条、`unverified` 6 条、`audio_audited` 0 条

---

## 1. 顶层结构

```json
{
  "version": 1,
  "generatedBy": "…构建脚本与来源说明…",
  "localeNote": "音标体系说明",
  "playbackPriority": ["commons_human_audited_en_us", "verified_offline_tts_en_us", "unavailable"],
  "items": [ /* … */ ]
}
```

`items` 是唯一的数据主体。App 读 `items` 即可，其余字段是给人和审听流程看的。

## 2. 字段语义

| 字段 | 类型 | 语义与约束 |
| --- | --- | --- |
| `id` | string | 稳定主键，一旦发布**不得修改**（改 id 等于换条目，历史 SRS 记录会失联）。命名规则：`cw_` 常用词、`het_` 异音同形词单个读音、`ph_` 短语、`hph_` 同音词。 |
| `group` | string | 四选一：`common_word` / `heteronym_reading` / `phrase` / `homophone`。 |
| `word` | string | 展示用拼写。异音同形词的两个读音**共用同一个 `word`**（拼写相同，靠 `id` 区分）。 |
| `ipaUs` | string | 美式 IPA，带重音符 `ˈ` / `ˌ`，首尾带 `/`。见第 3 节音标约定。 |
| `pos` | string | 词性缩写（`n.` `v.` `adj.` `adv.` `num.` `art.` `prep.` `conj.` `modal v.` `phrase` …）。 |
| `meaningZh` | string | **该读音**对应的中文词义。异音同形词的两个读音必须给出真正不同的词义（`read /riːd/` 读 vs `/red/` 读过）。 |
| `meaningEn` | string | 英文释义，便于审听者判断录音是否落在同一义项上。 |
| `sourceRefs` | array | 来源证据数组，见 2.1。**至少一条**。 |
| `verificationStatus` | string | 只允许 `unverified` / `source_checked` / `audio_audited`，见第 4 节。 |
| `audio` | object \| null | 见 2.2。`null` 表示没有合格音频，App 必须走离线 TTS 分支。 |
| `homophoneGroup` | string \| null | 同音词组 id（如 `hom_sea_see`）。非 null 表示该条属于一个**无法靠读音区分**的组，听音卡必须禁用。 |
| `disambiguationHintZh` | string \| null | 听音卡可用的语境提示，**不得泄露拼写、IPA、中文答案**。同音词一律为 `null`。 |

### 2.1 `sourceRefs[]` 元素

| 字段 | 语义 |
| --- | --- |
| `type` | `cambridge` / `wiktionary` / `cmudict` / `commons` |
| `url` | 可核验链接（Cambridge 词条页 / Wiktionary 条目 / CMUdict 文件链接 / Commons 文件页） |
| `checkedOn` | `YYYY-MM-DD`，实际抓取或对照的日期 |
| `note` | 本次核验的具体结论。**这是证据的核心**：写了「与 ipaUs 归一化后逐字符一致」就表示真的比对过；写了「未核验」就表示没比对过。 |

### 2.2 `audio` 对象

| 字段 | 语义 |
| --- | --- |
| `origin` | `commons`（真人录音）/ `tts`（合成）/ `none` |
| `fileName` | 文件名。**当前矩阵只登记元数据，音频文件未打包进 APK**（见第 6 节）。 |
| `pageUrl` | Commons 文件页 URL，用于复核作者与许可 |
| `author` | 作者署名（`Commons 推定作者` 表示 Commons 后台是推定归属） |
| `license` / `licenseUrl` | 许可名称与许可原文链接 |
| `spokenForm` | 该录音实际念的是什么（词 / 短语 / 某个屈折形式） |
| `audioAudited` | **是否有人真的听过并确认**。当前全部为 `false`。 |
| `sha256` | 本地音频文件的哈希。当前未下载音频，故**不写该字段**（不要写成 null 冒充已校验）。 |

## 3. 音标约定（重要）

本矩阵采用 **Cambridge 美式（US）注音体系**，因为它同时满足「美式」和「可核验」：

- 短元音 `/e/`（不是 `/ɛ/`）、`/ɑː/`（不是 `/ɑ/`）、`/ɔː/`
- 长元音一律带 `ː`：`/iː/ /uː/ /ɑː/ /ɔː/ /ɜːr/`
- r 化：`/ər/`（Cambridge 写作 `ɚ`）、`/ɜːr/`（Cambridge 写作 `ɝː`）
- 闪音 t 记作 `t̬`（Cambridge 写作 `t̬`，如 `computer /kəmˈpjuːt̬ər/`）
- **单音节词也标 `ˈ`**（Merriam-Webster 美式词典的写法，如 `think /ˈθɪŋk/`）。Cambridge 页面通常省略单音节词的重音符，
  这类条目在 `sourceRefs` 里记为「仅重音符标注不同」，`verificationStatus` 仍是 `source_checked`。
- **唯一例外是弱读条目**（`the a of to for and can`）：弱读音节本身没有重音，加 `ˈ` 反而是错的。
  这 7 条就写成 `/ðə/ /ə/ /əv/ /tə/ /fər/ /ənd/ /kən/`，`verify_matrix.py` 对它们单独断言「不许带重音符、必须含弱化元音」。
- 因此本数据里的 `/æ/–/e/`、`/ʌ/–/ɑː/`、`/iː/–/ɪ/`、`/ʊ/–/uː/` 四组对立，都是用 Cambridge 记法表达的**美国人实际发音对立**，不是把英式音标冒充美式。

新增条目时请沿用这套符号，否则脚本的自动比对会失败（比对逻辑见 `build_matrix.py` 的 `norm()` / `match_source()`）。

## 4. `verificationStatus` 三态（不得虚报）

| 值 | 含义 | 升级条件 |
| --- | --- | --- |
| `unverified` | 只有导入方/作者给的值，**没跟任何权威来源核对过** | 需要有人按第 5 节步骤对照 Cambridge 词条页 |
| `source_checked` | 已对照权威来源**文本**核对过 IPA 与词义（不等于听过音频） | 需要有人真的听音频 |
| `audio_audited` | 有人**真的听了该音频**并确认发音、词义、地区口音都正确 | 终态，不可自动产生 |

当前矩阵**没有任何一条**是 `audio_audited`：本次工作无法听音频，`audioAudited` 全部为 `false`，请勿在 UI 上把它当成本地真人发音已经可用。

## 5. 如何新增条目

1. 打开 `E:\project-english\evidence\p0\pronunciation\build_matrix.py`，在 `ITEMS` 里加一条：
   ```python
   dict(id="cw_example", word="example", ipaUs="/ɪɡˈzæmpəl/", pos="n.",
        meaningZh="例子", meaningEn="a thing that illustrates a rule",
        slug="example", wikt="example"),
   ```
   - `id` 必须唯一且稳定；`slug` 是 Cambridge 词条 URL 末段（`dictionary/english/<slug>`）；`wikt` 是 Wiktionary 条目名。
   - 短语类的 `word` 用空格分词，脚本会自动去抓各成分词条的转写做拼合说明。
   - 异音同形词要写两条记录，`word` 相同、`id` 不同、`meaningZh` 必须不同。
2. 跑 `python build_matrix.py`（优先用 `cache_extract.json` 里的缓存；要全量重抓就加 `--refresh`）。
   成功后 `fetch.log` 会追加一段本次真实请求记录；若某个目标彻底抓不到，脚本会打印「N 个抓取目标彻底失败」
   并以退出码 2 结束——**看到这行就别把结果当核验过的数据用**，网络恢复后重跑即可。
3. 看脚本打印的 `verificationStatus` 统计与 `[3/4] validate` 一段；若新条目掉进 `unverified`，**先人工对照 Cambridge 页面**再决定是改值还是保留降级状态。
4. 跑 `python make_evidence.py` 刷新 README / sources.md / audit_status.md。
5. 提交前跑 `python verify_matrix.py`：它会按契约逐项断言（字段齐全、id 唯一、状态只取三值、
   异音同形词两读音 IPA 与词义都不同、同音词 IPA 相同且 hint 为 null、提示不泄露答案、
   覆盖面到位、不许出现 `audio_audited`），任何一条不过就退出码 1。

**禁止**：为了让统计好看而把 `unverified` 改成 `source_checked`；把 TTS 标成 `commons`；把没听过的音频写成 `audioAudited: true`。

## 6. 播放与降级规则

### 6.1 播放优先级（写进实现，不许绕）

```
1. audio != null 且 audio.audioAudited == true 且 audio.origin == "commons"  → 播真人录音
2. 否则 → 本地离线 en-US TTS（engine 必须锁定 en-US 语音，且语音包已下载校验）
3. 都没有 → 明确提示「本条暂无发音」，不许静默失败、不许退回其它语言 TTS
```

第 1 级当前**恒不成立**（没有 `audioAudited: true` 的条目），所以现网一切发音都来自第 2 级 TTS。
`audio != null` 但 `audioAudited == false` 的条目**不得**当作第 1 级使用——它只是「待审听候选」，元数据齐了不等于能播。

### 6.2 异音同形词（heteronym）规则

- 同一 `word` 有两条 `heteronym_reading` 记录，`ipaUs` 与 `meaningZh` 必须不同（`read /riːd/` 读 vs `/red/` 读过）。
- **英译中/中译英卡**：正面只给拼写、背面给该读音对应的 `ipaUs` + `meaningZh` + 提示。
- **听音卡正面不得出现拼写、IPA、中文答案**，只放 `disambiguationHintZh`（形如「句中是动词，后面常跟 to」），否则就是直接把答案印在卡面上。
- 判定不了读音的听音卡不许出卡：`disambiguationHintZh == null` 的 `heteronym_reading` 条目一律跳过听音方向。
- 异音同形词的 `audio` 当前一律为 `null`：Commons 上同名文件（如 `En-us-read.ogg`）无法从文件名判断念的是哪个读音，**必须先审听再分配**，不许瞎配。

### 6.3 同音词（homophone）规则

- `homophoneGroup` 非 null 的条目属于无法靠读音区分的组（`flower/flour`、`pair/pear/pare`、`right/write/rite`、`sea/see`、`son/sun`）。
- **这些条目不得启用听音卡**（听音卡出题时排除 `homophoneGroup != null` 的条目）。原因：同一段音频对应两三个不同拼写与词义，选择题会变成猜谜。
- `disambiguationHintZh` 一律为 `null`，因为语境提示会直接暴露答案（「花」vs「面粉」的语境提示等于送分）。
- 英译中/中译英卡可以正常用，两面靠拼写和词义区分。

### 6.4 最小对立对（common_word 里的 think/sink、vest/west、sheep/ship 等）

这些是**教学用对比条目**，拼写本身在卡面上，所以听音卡可以出，但**必须成对出题**（听一个音，二选一），不许单独出成「听音写词」——否则用户会把 /θ/ 听成 /s/ 却因为拼写相似被判错。

## 7. 已知限制（当前版本）

- **36 条没有合格音频**（含全部 20 条异音同形词），只能走 TTS。
- **69 条的 Commons 录音只登记了元数据**：文件未下载、未打包进 APK、未审听，`sha256` 因此缺失。
- **6 条为 `unverified`**：都是「整短语没有权威转写」的短语条目，已在 `sourceRefs` 里写明各成分词条的转写与拼合方式，等人工核对。
- Cambridge 只做了**文本对照**，未抓取也未打包其受限音频（Cambridge 音频版权归 Cambridge University Press，不得打包）。
- 所有条目都**没有**经过真人听音，`audio_audited` 为 0 条。

> 自检脚本 `verify_matrix.py` 全部通过只能说明这份 JSON **结构合规、字段齐全、没有虚报状态**，
> 不能说明发音正确。发音是否正确只能靠人耳判断，见
> `E:\project-english\evidence\p0\pronunciation\audit_status.md`。
