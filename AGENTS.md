# Notable contributor guide for coding agents

Notable is a Kotlin and Jetpack Compose note-taking app for Android 10 and up
(Hilt, Room, Onyx SDK raw drawing). BOOX e-ink tablets are the primary
target: preserve low pen latency and avoid unnecessary screen refreshes. Keep
other Android devices working.

## Build and test

Use JDK 21 as in CI. Check `JAVA_HOME` if Gradle cannot find the JDK.

```bash
./gradlew assembleDebug
./gradlew testDebugUnitTest
./gradlew testDebugUnitTest --tests '*OpenPageTest'  # focused example
./gradlew :app:detekt
./gradlew :app:desktopTest  # most Android tests, on the computer; takes --tests too
./gradlew connectedDebugAndroidTest  # requires a device or emulator
```

- Keep tests concise. Each new test should catch a plausible regression
  that existing tests would miss.
- Don't expand the detekt baseline to silence findings.
- Compose test rules have stalled instrumented tests on some devices.
  Prefer driving ViewModels via `Instrumentation.runOnMainSync`.

## Rules for every change

- Follow [CONTRIBUTING.md](CONTRIBUTING.md): small, focused PRs.
- Verify review findings against the code before applying them. Check that the
  reported scenario is reachable.
- Avoid new uses of deprecated APIs. Check `./gradlew :app:compileDebugKotlin`
  for deprecation warnings.
- Keep I/O, database work and large decodes off the main and canvas threads.
  Avoid allocations in per-point and per-frame loops. Avoid introducing heavy calculations.
- Use `DeviceCompat.isOnyxDevice` when initializing BOOX-only hardware features.
  Keep shared rendering available on all devices. For pen or refresh changes,
  report what you tested and what still needs a BOOX check.
- Return `AppResult` or `DomainError` across layers and report errors through
  `AppEventBus` ([snacks](docs/snacks.md)). Never log passwords, tokens and secrets.
- Keep data work out of composables; use Hilt ViewModels.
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
