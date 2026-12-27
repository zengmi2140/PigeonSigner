# License Build Data

> **Audience**: People maintaining Android license packaging and release package checks.

This directory contains fixed inputs used by Android builds and package checks.

| Input | Purpose |
| --- | --- |
| [runtime-licenses.json](runtime-licenses.json) | Used by the `prepareLicenseAssets` task in the [Gradle build configuration](../../../app-android/build.gradle.kts) and [ci/prepare-licenses.py](../../prepare-licenses.py) to collect runtime dependency licenses. |
| [license-sources.json](license-sources.json) | Used by [ci/check-package.py](../../check-package.py) to verify upstream license texts and permitted package entries. |

When dependencies change, update the relevant manifests under the [approval process](../../../docs/en/05-development-principles.md#21-source-approval-for-dependencies-and-test-vectors). Generated license files are located in `app-android/build/generated/license-assets/`.
