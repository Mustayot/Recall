# 内置词库修订

每个词库在 `recall/app/src/main/assets/cet/` 保存一份固定的 v1 基线（JSONL）和一份按版本追加的 `<词库名>.updates.json`。词库修订号独立于应用版本。不要重写已经发布的基线或修订。

## 词库来源与升级兼容

四级基线有 5,053 条词义，六级基线有 2,104 条增量词义。数据来源、修订说明及单独许可见[词库声明](../recall/app/src/main/assets/cet/NOTICE.txt)。音标和提示字段的文本校订不等于对录音做过人工审听。

旧安装的内置词库识别依赖可信的导入批次标识，不凭库名猜测。无法确认的冲突保留用户数据；旧安装缺库可从「词库」页手动启用。新词来源轮换不改变已学词的到期复习，也不重置全局每日额度。

## 发布新修订

在目标词库的数组末尾追加下一版。版本从 2 起连续递增。下面的示例仅说明格式，提交前应检查词义和提示是否重复。

```json
{
  "version": 3,
  "corrections": [{
    "word": "abandon",
    "pos": "verb",
    "promptEnToZh": "abandon the original plan",
    "before": {"exampleZh": "大雨迫使我们放弃了原定计划。"},
    "after": {"exampleZh": "大雨迫使我们放弃原定计划。"}
  }],
  "additions": [{
    "word": "sample", "pos": "noun", "meaningZh": "样本",
    "ipaUs": "/ˈsæmpəl/", "promptEnToZh": "a random sample",
    "promptZhToEn": "样本｜a random ____", "collocationsJson": "[\"a random sample\"]"
  }]
}
```

- 修订用词库 ID、旧词形、词性和旧英文提示定位唯一的活动词义。没有匹配或匹配不唯一时跳过。每个字段仍与旧值一致才更新。双语例句应成对给出原值和新值。已确认或多个词义共用的读音不会被替换。
- 新词义必须显式放进 additions。避免只根据缺少成员关系补词，以免撤销用户的删除。相同词形、词性且释义或提示相同的已有词义会跳过。新增词义使用现有建卡流程。
- 每个修订和完成标识在同一个数据库事务中写入。启动和恢复旧 ZIP 后会补齐缺失版本。用户创建的同名词库不会根据名称自动接管。
- 发布前运行 BuiltinCatalogTest、AutoBackupStoreTest 和 ReleaseMigrationTest。实际新增或修改词义数量后，同步调整全新安装的数量断言。迁移测试可以通过本机环境变量 RECALL_TEST_ARCHIVE 指定完整 ZIP，禁止把个人 ZIP 放进版本库。
