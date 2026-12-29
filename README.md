<p align="center">
  <img src="docs/icon.png" width="180" alt="Recall app icon">
</p>

<p align="center">
  <b>English</b> · <a href="README.zh-CN.md">简体中文</a>
</p>

# Recall

An offline Android flashcard app for vocabulary, with a Chinese UI. It uses Compose and Material 3 and an FSRS-6 scheduler.

## Built-in vocabulary

CET-4 and CET-6 are available offline on first launch. CET-6 covers the additional level-six vocabulary. In daily study, the home screen selection controls which decks supply new senses. Multiple decks take turns introducing new senses. Previously studied senses from all decks remain on their review schedule. Switching decks preserves completed work and the shared daily allowance. This applies to built-in, imported and custom decks.

The [vocabulary datasets](recall/app/src/main/assets/cet/NOTICE.txt) are licensed separately under CC BY-NC-SA 4.0. The MIT license applies to the app code.

## Updates and backups

You can install [Recall 1.0.1](https://github.com/Mustayot/Recall/releases/tag/v1.0.1) (code 3) directly over the signed 1.0.0 release. Open the APK and choose **Update** to keep your decks and study progress. If Android reports a signature conflict, keep the existing app installed and check which build you have.

Version 1.0.0 (code 1) is the first signed release. Before uninstalling a debug build, export a complete ZIP outside the app and verify its preview. Install the release, restore the ZIP and restart. The CSV cannot restore scheduling state.

Android schedules local backups after the app goes into the background. Settings lets you turn them off or restore a verified daily snapshot. Up to seven days are kept in app-private storage. Uninstalling or clearing app data removes them. Future upgrades apply [catalog revisions](docs/catalog-updates.md) in order while preserving study records and user edits.

## Documentation

- [User guide (Chinese)](recall/docs/USER_GUIDE.md)
- [Deck import schema](recall/docs/import_v1.schema.json) · [Flashdeck format](recall/docs/flashdeck_manifest.md) · [Backup format](recall/docs/backup-format.md)
- [Catalog revisions (Chinese)](docs/catalog-updates.md) · [Pronunciation status](docs/pronunciation.md)

## Directory structure

```text
recall/
  app/       Android app and Room schema exports
  core/      Scheduling, queue planning and input validation
  docs/      User guide, import and backup formats, examples and credits
  gradle/    Wrapper, version catalog and dependency verification
docs/        Catalog updates, verification and pronunciation status
tools/       Local environment and CI helper scripts
```

## Third-Party & Credits

The Kotlin scheduler is a minimal port of [Py-FSRS 6.3.3](https://github.com/open-spaced-repetition/py-fsrs). See the [third-party notices](recall/docs/THIRD_PARTY_LICENSES.md) for attribution and the separate vocabulary licenses.

## License

[MIT](LICENSE) © 2026 Mustayot

## Engineering

[Engineering setup and CI](CONTRIBUTING.md) · [Verification guide](docs/verification.md) · [Agent instructions](AGENTS.md) · [Historical documents](https://github.com/Mustayot/Recall/tree/3bdf2e5851ad6152345ac7462f47d8a1d483e6dc/docs)
