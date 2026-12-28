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

The [Android quality workflow](.github/workflows/quality.yml) runs the canonical gate on every PR and on pushes to `main`; it also checks for unexpected Room schema changes. Debug assembly uses a disposable debug key. The workflow does not upload APKs, use release signing, publish, install, or run the APK on a device. App host tests use Robolectric; the opt-in live pronunciation probes stay off by default. A cold run may still download Gradle, dependencies, and the Robolectric Android runtime. CI prefetches the API 34 and 35 instrumented jars from the [Google-hosted Maven Central mirror](https://docs.cloud.google.com/docs/buildpacks/java#google-cloud-hosted-maven-central-mirror), verifies their pinned SHA-256 on every run (including cache hits), and passes only the local SDK directory to Robolectric. This limits network dependence without disabling Gradle's dependency verification or filtering any tests. For Android lifecycle, upgrade, restore, or permission changes, record any additional emulator or device checks separately and say when they were not run.

If a gate fails, start with the first failed task, its JUnit report under `<module>/build/reports/tests/` or the lint report under `app/build/reports/`. Verify Java with `./gradlew --version`; check the SDK packages before modifying build files. For dependency verification failures, investigate the exact coordinate/checksum and trusted upstream; do not disable verification or accept every newly observed hash. Update the checked-in version catalog and reviewed verification metadata together when needed.

To use the same SDK preparation locally (Python 3 and curl 7.84+), run `python3 ../tools/prepare_robolectric_sdks.py <absolute-sdk-cache-dir>` from `recall/` and set `RECALL_ROBOLECTRIC_SDK_DIR` to that directory before the app host tests. The helper defaults to Maven Central; use `--source google-mirror` to select the documented mirror used in CI, or `--verify-only` to inspect an existing cache without downloads. Both endpoints must return the same pinned bytes. The helper uses only the selected source and honors its rate limits. Leave the environment variable unset to keep Robolectric's normal local behavior. If the SDK preflight fails, it reports the specific jar and fails before the host suite. When changing Robolectric, the target SDK, or test SDK selections, review both runtime SDK selection and the [compile-resource SDK](https://github.com/robolectric/robolectric/blob/robolectric-4.14.1/robolectric/src/main/java/org/robolectric/internal/SandboxManager.java#L65-L68) before updating pins against Maven Central.

## Kotlin, Compose, and data

- Keep UI state in the ViewModel and pass state and event callbacks to composables. Keep I/O out of composition; test the visible state and user actions rather than internal recomposition counts.
- Keep FSRS and queue rules deterministic. In tests, use fixed clocks, explicit time zones, and JUnit assertions on the changed invariant. Use Room/Robolectric for persisted transactions, migrations, and app wiring; use pure JVM tests for core rules.
- Treat scheduler history, the first-rating quota ledger, imported sense IDs, and backup formats as persisted contracts. Do not perform destructive migrations; include rollback or failure coverage for persistence changes.

## Reviews

Use a topic branch and one reviewable PR per change. Prefer short `type: summary` commits. Describe the user-visible effect, relevant invariants, commands and results, and anything not run. For migrations, include the starting version, what was preserved, and whether an actual signed upgrade was tested. Reproduce failures with synthetic data and do not attach private backups, credentials, or machine-specific logs. The evidence for a PR is its own checks. See the [verification guide](docs/verification.md) for the coverage map and historical evidence boundaries. Before merging, require a passing Android quality gate on the integrated PR revision and an independent review of the diff. If the head or integration base changes, rerun the gate and review the changed diff before merging. This is a repository convention unless the maintainer explicitly configures required checks.

## Release versioning

Use stable `MAJOR.MINOR.PATCH` as Android's user-facing `versionName`. Pick the bump for the changes included since the last stable release, not for each PR. If several kinds of change ship together, use the largest applicable bump.

| Bump | Use it for |
| --- | --- |
| PATCH | Bug, reliability, performance, or content fixes that do not add a user-facing capability or break compatibility. |
| MINOR | A backward-compatible user-facing capability or substantial improvement. A migration that preserves supported upgrades, user data, and documented backup/import compatibility does not itself require a major bump. |
| MAJOR | An intentional break in a supported contract, such as dropping supported Android versions, dropping restore/import support for a documented format, or an incompatible change to existing study data or upgrade behavior. Document the impact and provide a migration or export path where feasible. |

Use an independent integer `versionCode` for Android upgrade order. Before distributing a signed release or candidate, check all known distributed builds for `com.mustayot.recall` and allocate a code greater than the highest one, including withdrawn or preview builds. Never derive it from SemVer or reuse a code from an already distributed build. The public [Recall 1.0.0 release](https://github.com/Mustayot/Recall/releases/tag/v1.0.0) is code 1; also check the maintainer's distribution records before allocating the next code. Unreleased PR/debug builds do not require bumps. Room schema, [backup format](recall/docs/backup-format.md), and [catalog revision](docs/catalog-updates.md) numbers have their own compatibility and migration rules.

For stable `X.Y.Z`, use tag `vX.Y.Z`, title `Recall X.Y.Z`, and assets `Recall-X.Y.Z.apk` and `Recall-X.Y.Z.apk.sha256`. If a public release candidate is useful, append `-rc.N` consistently to the version, tag, title, and assets, mark it as a GitHub prerelease, and give it its own increasing code. Do not retag or replace a published APK; ship a new release with a higher code.

Release signing and publishing are separate from PR CI. Before tagging, review release notes and test the candidate's normal signed in-place upgrade from a supported signed version using disposable test data. Keep the same application ID and signing identity; verify the package's version, certificate (e.g. `apksigner verify --print-certs`), and SHA-256 before publication. Sign only in the approved maintainer environment. Never publish a debug APK or commit signing material.

References: [Android app versioning](https://developer.android.com/studio/publish/versioning), [Semantic Versioning 2.0.0](https://semver.org/spec/v2.0.0.html) (adapted for app compatibility), and [AnkiDroid's versioned APK releases](https://github.com/ankidroid/Anki-Android/releases).
