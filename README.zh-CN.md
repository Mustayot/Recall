<p align="center">
  <img src="docs/icon.png" width="180" alt="Recall 应用图标">
</p>

<p align="center">
  <a href="README.md">English</a> · <b>简体中文</b>
</p>

# Recall

一个纯离线、中文界面的 Android 单词记忆应用。自研 FSRS-6 间隔重复调度，Compose + Material3 打造。

## 内置词库与升级

首次启动即可离线学习 CET-4 和 CET-6。六级词库收录六级增量词汇。首页「新词范围」决定今日学习从哪些词库加入新词义，多选时各库轮流出新词。已学词义无论属于哪个词库，都会按原计划复习。切换时保留已完成的进度，所有词库共用每日新词义额度。内置、自建和导入的词库都遵循这套规则。

## 1.0.0 正式版与数据迁移

1.0.0（内部版本 1）是首个正式签名版本。旧测试版使用不同签名，不能直接覆盖。请先在旧版「设置 → 备份与恢复 → 创建完整备份」保存 ZIP 到下载目录或电脑，再用「选择备份文件并校验」确认记录数。取消预览后再卸载测试版。安装正式版，选择该 ZIP 并确认恢复，按提示重启应用。CSV 只包含复习历史，无法恢复记忆状态。

默认开启本机自动备份。应用退到后台后由 Android 安排，时间取决于系统调度和剩余空间。每天保留最近一次通过校验的完整快照，最多 7 天。在「设置 → 备份与恢复」可关闭自动备份、查看记录或预览并确认恢复。卸载或清除应用数据会删除本机快照，换机或卸载前请另存完整 ZIP。

后续同签名版本覆盖升级时，内置词库按修订顺序更新。新增词义自动加入，已经修改的字段和学习记录保留。旧安装缺少某个词库时，可在「词库」页手动启用。详见[词库修订说明](docs/catalog-updates.md)。

应用代码采用 MIT 许可。[内置词库数据](recall/app/src/main/assets/cet/NOTICE.txt) 单独采用 CC BY-NC-SA 4.0 许可。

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

## 第三方与致谢

- **FSRS-6 算法**：调度器实现参考 [yalexaner/fsrs-kt](https://github.com/yalexaner/fsrs-kt)
  的 Kotlin 参考实现与 FSRS 规范。本项目的 `:core` 模块为自行编写，未包含上游代码。

## 许可

[MIT](LICENSE) © 2026 Mustayot

## 工程开发

[Engineering setup and CI](CONTRIBUTING.md) · [Agent instructions](AGENTS.md)
