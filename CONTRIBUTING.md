# Contributing to Recall

## Set up

Use JDK 21 (CI uses Temurin), Android SDK Command-line Tools, platform `android-36`, and Build Tools `36.0.0`. Point `JAVA_HOME` and `ANDROID_HOME` at your installations. Using the installed `sdkmanager`, accept Android SDK licenses and install:

```sh
sdkmanager "platforms;android-36" "build-tools;36.0.0"
```

The wrapper pins and verifies Gradle 9.5.0; no globally installed Gradle is needed. The JDK that runs Gradle is separate from the Java/Kotlin 17 compilation target. From the repository root, `. .\tools\env.ps1` can discover existing local Windows installations; check that it picked JDK 21. Official Google Maven, Maven Central, and the Gradle Plugin Portal are the defaults. If those endpoints are blocked on your network, the existing mirrors are available with `-PrecallUseMirrors=true`; checksum verification still applies. Machine-specific paths and proxy settings belong in your environment, `recall/local.properties`, or your user Gradle settings, never in commits.

## Check changes

Run the following from `recall/`; in PowerShell replace `./gradlew` with `.\gradlew.bat`.

| Scope | Command |
| --- | --- |
| Focused JVM change | `./gradlew :core:test --tests '*QueuePlannerTest'` |
| Focused app change | `./gradlew :app:testDebugUnitTest --tests '*StudyRepositoryTest'` |
| Canonical PR gate | `./gradlew --no-daemon --console=plain :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug` |

The [Android quality workflow](.github/workflows/quality.yml) runs the canonical gate on every PR and on pushes to `main`; it also checks for unexpected Room schema changes. Debug assembly uses a disposable debug key. The workflow does not upload APKs, use release signing, publish, install, or run the APK on a device. App host tests use Robolectric; the opt-in live pronunciation probes stay off by default. A cold run may still download Gradle, dependencies, and the Robolectric Android runtime. For Android lifecycle, upgrade, restore, or permission changes, record any additional emulator or device checks separately and say when they were not run.

If a gate fails, start with the first failed task, its JUnit report under `<module>/build/reports/tests/` or the lint report under `app/build/reports/`. Verify Java with `./gradlew --version`; check the SDK packages before modifying build files. For dependency verification failures, investigate the exact coordinate/checksum and trusted upstream; do not disable verification or accept every newly observed hash. Update the checked-in version catalog and reviewed verification metadata together when needed.

## Kotlin, Compose, and data

- Keep UI state in the ViewModel and pass state and event callbacks to composables. Keep I/O out of composition; test the visible state and user actions rather than internal recomposition counts.
- Keep FSRS and queue rules deterministic. In tests, use fixed clocks, explicit time zones, and JUnit assertions on the changed invariant. Use Room/Robolectric for persisted transactions, migrations, and app wiring; use pure JVM tests for core rules.
- Treat scheduler history, the first-rating quota ledger, imported sense IDs, and backup formats as persisted contracts. Do not perform destructive migrations; include rollback or failure coverage for persistence changes.

## Reviews and releases

Use a topic branch and one reviewable PR per change. Prefer short `type: summary` commits. Describe the user-visible effect, relevant invariants, commands and results, and anything not run. For migrations, include the starting version, what was preserved, and whether an actual signed upgrade was tested. Reproduce failures with synthetic data and do not attach private backups, credentials, or machine-specific logs. The evidence for a PR is its own checks, not the historical counts in [docs/TESTING.md](docs/TESTING.md). Before merging, require a passing Android quality gate on the integrated PR revision and an independent review of the diff. If the head or integration base changes, rerun the gate and review the changed diff before merging. This is a repository convention unless the maintainer explicitly configures required checks.

Release signing and publishing are separate from PR CI. Before tagging, check the version name and monotonically increasing version code, update the release notes, and validate the release build and the signed upgrade path. Sign only in the maintainer's approved environment with the existing release identity and verify the signed APK (for example `apksigner verify --print-certs`) before publishing it and its SHA-256 checksum. Do not commit signing material or use debug APKs as release artifacts.
