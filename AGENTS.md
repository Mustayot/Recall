# Recall engineering instructions

Read [CONTRIBUTING.md](CONTRIBUTING.md) before changing build, data, or release code. The Android Gradle root is `recall/`, not the repository root. Use its checked-in wrapper.

- Keep pure scheduling, queue, import validation, and similar platform-independent logic in `recall/core`. The Android app, Room, Compose, and system integrations belong in `recall/app`.
- Preserve existing install, migration, and restore paths. Review generated Room schema diffs and test upgrades from the previous supported schema when changing persisted data. Use synthetic fixtures; never commit real decks, study histories, backups, signing material, or local configuration.
- Use focused tests while iterating, then run the canonical PR gate from `recall/`: `./gradlew --no-daemon --console=plain :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` (Windows: `.\gradlew.bat`).
- Use English for new engineering docs, commits, and pull requests; retain the Chinese product UI and translations. Keep changes focused. Record exact commands, outcomes, and untested paths; host tests do not prove emulator/device behavior or release signing.
- Do not bump versions for routine PRs. Use the [release versioning policy](CONTRIBUTING.md#release-versioning) when preparing a release.
