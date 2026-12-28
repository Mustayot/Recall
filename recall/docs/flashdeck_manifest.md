# `.flashdeck` 包格式与读音关联（v1）

> 实现见 [Core Flashdeck 模块](../core/src/main/kotlin/com/mustayot/recall/core/flashdeck)和 [`ImportRepository.kt`](../app/src/main/kotlin/com/mustayot/recall/data/ImportRepository.kt)（`importFlashdeck` / `exportFlashdeck`）。
> 与本文件配套的 JSON 协议见[导入 schema](import_v1.schema.json)。

## 1. 这是什么

`.flashdeck` 是一个 ZIP 包：`manifest.json` + `deck.json`（就是 `import_v1` 协议那份文档）+
可选 `audio/` 素材。它的存在理由只有一个：**音频必须和「哪个词条的第几个读音」精确绑定**。

## 2. 目录结构

```
manifest.json
deck.json
audio/<sha256>.<ogg|mp3|wav|m4a>
```

- `audio/` 下的文件名必须是该文件内容的 SHA-256（小写 hex64），导入时逐个重算并比对；
- 不允许目录项、符号链接、加密条目、重复路径（含大小写/分隔符归一后重复）；
- 每个条目解压前后都受字节上限约束（见第 5 节）。

## 3. `manifest.json`

```jsonc
{
  "schemaVersion": 1,
  "generatedBy": "string（可选，写清生成器与版本）",
  "files": [
    { "path": "deck.json", "sha256": "<hex64>", "bytes": 1234 },
    { "path": "audio/ab12….ogg", "sha256": "ab12….", "bytes": 8123 }
  ],
  "pronunciations": [
    {
      "entryIndex": 0,                        // 必填：deck.json entries 数组下标
      "pronunciationIndex": 0,                // 必填：该条目 pronunciations 数组下标
      "audioPath": "audio/ab12….ogg",         // 必填：必须出现在 files 里
      "sourcePage": "https://…",              // 可选：来源页
      "author": "string",                     // 可选：作者
      "license": "string",                    // 可选：许可证名
      "licenseUrl": "https://…",              // 可选：许可证 URL
      "spokenForm": "read-past",              // 可选：该音频实际朗读的词形
      "matchReason": "string",                // 可选：关联依据（缺省填 manifest.pronunciations）
      "apiSource": "commons|freedictionary|wiktionary|kaikki|import", // 可选
      "durationMs": 0,                        // 可选：实测时长，没有实测就不要写
      "sampleRateHz": 0,                      // 可选
      "channels": 0                           // 可选
    }
  ]
}
```

### 3.1 硬规则（导入时强制，不满足就整包拒绝 `BAD_PACKAGE`）

1. **同一词条的两个读音各占一条 `pronunciations[]`**，`audioPath` 必须不同，落到
   `pronunciation_media(pronunciationId, mediaAssetId)` 时是**一行一条**。
   禁止把多读音音频压成 `Map<entryIndex, audio>` —— 那会让第二个读音覆盖第一个。
2. `pronunciations[]` 没登记关联的音频文件 → 拒绝。不许按文件名顺序或拼写去猜读音。
3. `entryIndex` / `pronunciationIndex` 必须真实存在；越界即拒绝。
4. `files[]` 必须覆盖包里所有条目（`deck.json` + 每个 `audio/*`），缺一条、多一条、`sha256`/`bytes`
   不符都拒绝。
5. 音频必须是真实音频（`OggS` / `ID3` / `0xFFFB` / `RIFF….WAVE` 魔数校验），HTML 错误页冒充音频一律拒绝。
6. 授权字段（`author` / `license` / `licenseUrl` / `sourcePage`）任一存在 →
   `media_assets.verificationStatus = source_checked`；全部缺失 → `unverified`。
   **`humanAudited` 永远为 false**：自动校验不得冒充人工审听。

## 4. 导入后落库的字段映射

| manifest 字段 | 落库位置 |
|---|---|
| `entryIndex` | `pronunciation_media.entryIndex` |
| `pronunciationIndex` | `pronunciation_media.pronunciationIndex` |
| `audioPath` | `media_assets.relativePath`（内容寻址） |
| `spokenForm` | `pronunciation_media.matchedSpokenForm` |
| `matchReason` | `pronunciation_media.matchReason` |
| `author` / `license` / `licenseUrl` / `sourcePage` | `media_assets.author` / `license` / `licenseUrl` / `sourcePage` |
| `apiSource` | `media_assets.apiSource` |
| `durationMs` / `sampleRateHz` / `channels` | `media_assets` 同名列（只有实测过才写） |

导出（`exportFlashdeck`）和导入使用上述字段映射。[`FlashdeckImportTest.kt`](../app/src/test/kotlin/com/mustayot/recall/importing/FlashdeckImportTest.kt) 的往返用例会把导出包导入新库，核对读音关联、授权信息和音频哈希。

## 5. 资源上限（R03）

常量见 [`ImportLimits.kt`](../core/src/main/kotlin/com/mustayot/recall/core/importing/ImportLimits.kt)（改代码时应同步更新本表）：

| 项 | 上限 | 理由 |
|---|---|---|
| JSON 文档（`deck.json` / 粘贴文本） | 64 MiB | 10,000 词义的合理上界 |
| 单字段（UTF-8） | 16 KiB | 防止单条超长文本把内存吃光 |
| 单次导入词义数 | 10,000 | 单次处理规模上限 |
| 单条目最多读音 | 4 | 单词义读音数上限 |
| 单个列表字段 | 50 项 | 限制列表处理规模 |
| 词库名 | 256 字节 | 展示与索引成本 |
| JSON 嵌套深度 | 8 | 防深递归解析 |
| 单次读取块 | 32 KiB | 流式读取的计数粒度 |
| `.flashdeck` 包体（压缩态） | 512 MiB | 防超大包 |
| 解压累计 | 512 MiB | 防 zip bomb（200×4 MiB 的包会先撞这条） |
| 单个音频条目 | 8 MiB | 与在线下载上限一致 |
| 包内条目总数 | 10,064 | 10,000 音频 + manifest + deck + 余量 |
| 条目名（UTF-8） | 255 字节 | 文件系统与 ZIP 兼容 |
| `manifest.json` | 4 MiB | 10,000 条关联的合理上界 |
| 中央目录（含 EOCD） | 4 MiB | 只缓存包尾这一段，不整包读入 |

读取过程中逐块计数并立刻抛 `EntryTooLarge`，**不允许先整体读入内存再判断大小**。

## 6. 与听音卡的关系

音频存在 ≠ 听音卡可用。是否允许进入正式听音队列由
`core/.../core/pronunciation/PronunciationPolicy.kt` 统一判定（R04）：
来源核验 + 格式实测 + 美式口音 + 目标读音已确认，四者同时满足才放行；
异音同形词还要求 `pronunciations.readingConfirmed = true`，且有歧义时不许用合成语音替代。
