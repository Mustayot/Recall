<p align="center">
  <img src="docs/icon.png" width="180" alt="Recall 应用图标">
</p>

<p align="center">
  <a href="README.md">English</a> · <b>简体中文</b>
</p>

# Recall

一个中文界面的 Android 离线单词记忆应用。使用 FSRS-6 间隔重复调度与 Compose、Material 3。

## 内置词库与升级

首次启动即可离线学习 CET-4 和 CET-6。六级词库收录六级增量词汇。首页「新词范围」决定今日学习从哪些词库加入新词义，多选时各库轮流出新词。已学词义无论属于哪个词库，都会按原计划复习。切换时保留已完成的进度，所有词库共用每日新词义额度。内置、自建和导入的词库都遵循这套规则。

## 正式版更新与数据迁移

从 GitHub 下载的 1.0.0 正式版可以直接升级至 [Recall 1.0.1](https://github.com/Mustayot/Recall/releases/tag/v1.0.1)（内部版本 3）。打开新版 APK，选择「更新」即可保留词库和学习进度。如果系统提示签名冲突，请保留原应用，先核对安装来源。

1.0.0（内部版本 1）是首个正式签名版本。旧测试版使用不同签名，不能直接覆盖。请先在旧版「设置 → 备份与恢复 → 创建完整备份」保存 ZIP 到下载目录或电脑，再用「选择备份文件并校验」确认记录数。取消预览后再卸载测试版。安装正式版，选择该 ZIP 并确认恢复，按提示重启应用。CSV 只包含复习历史，无法恢复记忆状态。

默认开启本机自动备份。应用退到后台后由 Android 安排，时间取决于系统调度和剩余空间。每天保留最近一次通过校验的完整快照，最多 7 天。在「设置 → 备份与恢复」可关闭自动备份、查看记录或预览并确认恢复。卸载或清除应用数据会删除本机快照，换机或卸载前请另存完整 ZIP。

后续同签名版本覆盖升级时，内置词库按修订顺序更新。新增词义自动加入，已经修改的字段和学习记录保留。旧安装缺少某个词库时，可在「词库」页手动启用。详见[词库修订说明](docs/catalog-updates.md)。

应用代码采用 MIT 许可。[内置词库数据](recall/app/src/main/assets/cet/NOTICE.txt) 单独采用 CC BY-NC-SA 4.0 许可。

## 使用文档

- [使用指南](recall/docs/USER_GUIDE.md)
- [词库导入 schema](recall/docs/import_v1.schema.json) · [Flashdeck 格式](recall/docs/flashdeck_manifest.md) · [备份格式（英文）](recall/docs/backup-format.md)
- [词库修订](docs/catalog-updates.md) · [发音状态（英文）](docs/pronunciation.md)

## 目录结构

```text
recall/
  app/       Android 应用、Room schema
  core/      调度、队列与导入校验
  docs/      使用指南、导入与备份格式、示例和第三方声明
  gradle/    Wrapper、版本目录与依赖校验
docs/        词库修订、测试验证和发音状态
tools/       本地构建环境与 CI 辅助脚本
```

## 第三方与致谢

Recall 自行实现应用、学习队列和导入等逻辑，FSRS-6 调度器则是 [Py-FSRS 6.3.3](https://github.com/open-spaced-repetition/py-fsrs) 的 Kotlin 最小移植（MIT）。应用不链接上游 Python 包；署名及词库许可见[第三方声明](recall/docs/THIRD_PARTY_LICENSES.md)。

## 许可

[MIT](LICENSE) © 2026 Mustayot

## 工程开发

[工程规范与 CI](CONTRIBUTING.md) · [验证说明](docs/verification.md) · [Agent 指南](AGENTS.md) · [历史文档](https://github.com/Mustayot/Recall/tree/3bdf2e5851ad6152345ac7462f47d8a1d483e6dc/docs)
