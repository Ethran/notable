# Notable contributor guide for coding agents

Notable is a Kotlin and Jetpack Compose note-taking app for Android 10 and up
(Hilt, Room, Onyx SDK raw drawing, MuPDF). BOOX e-ink tablets are the primary
target: preserve low pen latency and avoid unnecessary screen refreshes. Keep
other Android devices working.

## Build and test

Use JDK 21 as in CI. Check `JAVA_HOME` if Gradle cannot find the JDK.

```bash
./gradlew assembleDebug
./gradlew testDebugUnitTest
./gradlew testDebugUnitTest --tests '*OpenPageTest'  # focused example
./gradlew :app:detekt
./gradlew connectedDebugAndroidTest  # requires a device or emulator
```

- Prefer focused tests during development. Run the full suite when changes
  affect multiple components or when preparing a PR.
- CI runs unit tests and detekt on PRs to `main` or `dev`. If an edit exposes an
  existing finding, fix it without expanding `config/detekt/baseline.xml`.
- Instrumented tests run in CI only with the `run-android-tests` label. Prefer
  JVM tests for gesture and geometry logic. Compose test rules have stalled the
  suite on some devices; drive ViewModels via `Instrumentation.runOnMainSync`.
- For a regression, check that the test fails before the fix.
- Add dependencies through `gradle/libs.versions.toml` (stable versions) and check
  R8 keep rules in `app/proguard-rules.pro` for JNI and reflection.

## Rules for every change

- Follow [CONTRIBUTING.md](CONTRIBUTING.md): small, focused PRs. Leave the PR
  description to a human; put any generated summary in the template's AI section.
- Verify review findings against the code before applying them. Check that the
  reported scenario is reachable.
- Keep I/O, database work and large decodes off the main and canvas threads.
  Avoid allocations in per-point and per-frame loops.
- Use `DeviceCompat.isOnyxDevice` when initializing BOOX-only hardware features.
  Keep shared rendering available on all devices. For pen or refresh changes,
  report what you tested and what still needs a BOOX check.
- Return `AppResult` or `DomainError` across layers and report errors through
  `AppEventBus` ([snacks](docs/snacks.md)). Never log passwords, tokens or
  settings values.
- Keep data work out of composables; use Hilt ViewModels. Gesture thresholds
  are in dp in `GestureThresholds.kt`.
- Update docs affected by your change.

## Relevant documentation

Read only the sections that apply to your task. For small changes, skim the relevant files.

| Area | Read |
| --- | --- |
| Finding code | [file-structure.md](docs/file-structure.md) |
| Editor, page loading, saving | [editor-data-flow.md](docs/editor-data-flow.md), [editor-state-and-view.md](docs/editor-state-and-view.md) |
| Async work, timers, page switches | [editor-concurrency.md](docs/editor-concurrency.md) |
| Pen input, drawing surface, refresh | [raw-drawing.md](docs/raw-drawing.md) |
| Room entities, migrations | [Version and migrations](docs/database-structure.md#20-version-and-migrations) |
| Sync, settings, timestamps | [WebDAV sync](docs/webdav-sync-technical.md), [JSON compatibility](docs/webdav-sync-technical.md#46-json-configuration) |
| Export, import | [export-formats.md](docs/export-formats.md), [import-formats.md](docs/import-formats.md) |
| Toolbar | [toolbar-architecture.md](docs/toolbar-architecture.md) |
