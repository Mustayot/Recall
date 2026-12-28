<p align="center">
  <img src="docs/icon.png" width="180" alt="Recall app icon">
</p>

<p align="center">
  <b>English</b> · <a href="README.zh-CN.md">简体中文</a>
</p>

# Recall

A fully offline Android flashcard app for vocabulary, with a Chinese UI. Built with Compose + Material3, it ships a from-scratch FSRS-6 spaced-repetition scheduler.

## Built-in vocabulary

CET-4 and CET-6 are available offline on first launch. CET-6 covers the additional level-six vocabulary. In daily study, the home screen selection controls which decks supply new senses. Multiple decks take turns introducing new senses. Previously studied senses from all decks remain on their review schedule. Switching decks preserves completed work and the shared daily allowance. This applies to built-in, imported and custom decks.

The [vocabulary datasets](recall/app/src/main/assets/cet/NOTICE.txt) are licensed separately under CC BY-NC-SA 4.0. The MIT license applies to the app code.

## Release baseline and backups

Version 1.0.0 (code 1) is the first signed release. Before uninstalling a debug build, export a complete ZIP outside the app and verify its preview. Install the release, restore the ZIP and restart. The CSV cannot restore scheduling state.

Android schedules local backups after the app goes into the background. Settings lets you turn them off or restore a verified daily snapshot. Up to seven days are kept in app-private storage. Uninstalling or clearing app data removes them. Future upgrades apply [catalog revisions](docs/catalog-updates.md) in order while preserving study records and user edits.

## Directory Structure

```
project-english\
├─ recall\                Android project
│  ├─ app\                  Compose UI layer + Room database + deck import + pronunciation
│  │  └─ schemas\            Room database v1~v3 schema exports
│  ├─ core\                 Pure JVM logic: FSRS-6 scheduling, queue planning, import validation
│  ├─ docs\                  Project docs: shared contracts, import schema, third-party licenses, user guide
│  ├─ gradle\               wrapper + version catalog + dependency verification
│  ├─ build.gradle.kts / settings.gradle.kts / gradle.properties
│  └─ gradlew / gradlew.bat
├─ docs\                   Project documentation
│  ├─ icon.png               App icon (transparent, 512×512)
│  ├─ HANDOFF.md             Dev handoff notes (environment, known issues, open items)
│  ├─ TESTING.md             Test summary: 506 cases, results and breakdown
│  ├─ Recall_V1_*_Contract.md   Per-phase implementation contracts
│  └─ *_REPORT.md            Per-phase delivery & remediation reports
├─ tools\env.ps1           Toolchain environment script
├─ LICENSE                 MIT
└─ README.md
```

## Third-Party & Credits

- **FSRS-6 algorithm**: The scheduler implementation references the Kotlin reference
  implementation and FSRS spec at [yalexaner/fsrs-kt](https://github.com/yalexaner/fsrs-kt).
  This project's `:core` module is self-written and does not bundle upstream code.

## License

[MIT](LICENSE) © 2026 Mustayot

## Engineering

[Engineering setup and CI](CONTRIBUTING.md) · [Agent instructions](AGENTS.md)
