# Verification

Use the [canonical Gradle gate](../CONTRIBUTING.md#check-changes) and the matching [Android quality run](https://github.com/Mustayot/Recall/actions/workflows/quality.yml) to assess a change. The gate runs core and application host tests, Android lint, debug assembly and a Room schema check. It does not install an APK, exercise a physical device, or verify a signed upgrade.

| Area | Committed evidence |
| --- | --- |
| Scheduling | [`FsrsConformanceTest`](../recall/core/src/test/kotlin/com/mustayot/recall/core/fsrs/FsrsConformanceTest.kt) reads a checked-in independent [FSRS fixture](../recall/core/src/test/resources/fsrs/fixtures.jsonl). |
| Database and restore | [Room schema exports](../recall/app/schemas/com.mustayot.recall.data.db.RecallDatabase) and [`MigrationV2ToV3Test`](../recall/app/src/test/kotlin/com/mustayot/recall/data/MigrationV2ToV3Test.kt) cover the persisted schema and a synthetic upgrade. [Backup tests](../recall/app/src/test/kotlin/com/mustayot/recall/data/backup) cover restore, crash recovery and failure handling. |
| Import | [`SampleDeckPromptTest`](../recall/app/src/test/kotlin/com/mustayot/recall/data/study/SampleDeckPromptTest.kt) checks the [JSON example](../recall/docs/samples/sample_deck.json) and confirms that the [example package](../recall/docs/samples/sample.flashdeck) embeds the same JSON. [Core import tests](../recall/core/src/test/kotlin/com/mustayot/recall/core/importing) cover the executable validator and input limits. |
| Catalog | [`BuiltinCatalogTest`](../recall/app/src/test/kotlin/com/mustayot/recall/data/study/BuiltinCatalogTest.kt) verifies catalog installation and update behavior; see the [catalog revision rules](catalog-updates.md). |

## FSRS fixture provenance

The fixture was produced by running upstream [Py-FSRS 6.3.3](https://github.com/open-spaced-repetition/py-fsrs) independently of the Kotlin port. It contains 256 sequences and 2,488 ratings. Its SHA-256 is `333c41b3baa87104fc7a852c9c1d4d2959fe0a18152296ef5bab3713ea3514ae`. The checked-in fixture remains runnable; the historical generator and verifier are not part of the current tree. Do not regenerate expectations from Recall's Kotlin implementation or loosen the test's equivalence thresholds to accept a behavior change.

From `recall/`, run `./gradlew :core:test --tests '*FsrsConformanceTest'` to reproduce the comparison. For attribution, see the [third-party notices](../recall/docs/THIRD_PARTY_LICENSES.md).

The [original project documents](https://github.com/Mustayot/Recall/tree/3bdf2e5851ad6152345ac7462f47d8a1d483e6dc/docs) and [original Android documents](https://github.com/Mustayot/Recall/tree/3bdf2e5851ad6152345ac7462f47d8a1d483e6dc/recall/docs) remain available at their historical Git revision. Their counts, performance measurements and release status are not current test results.
