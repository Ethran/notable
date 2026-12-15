# Notable contributor guide for coding agents

Notable is a Kotlin and Jetpack Compose note-taking app for Android 10 and up.
BOOX e-ink tablets are the primary target. Preserve low pen latency and avoid
unnecessary screen refreshes. Keep other Android devices working.

## Start here

- Read [CONTRIBUTING.md](CONTRIBUTING.md). Keep PRs small and focused. Leave the
  PR description to a human. Put any generated summary in the template's
  collapsible AI section and disclose AI use.
- Use the [source map](docs/file-structure.md) to find the relevant package
  under `app/src/main/java/com/ethran/notable/`. Update outdated docs alongside changes.
- Before editor work, read [data flow](docs/editor-data-flow.md),
  [state and views](docs/editor-state-and-view.md) and
  [concurrency](docs/editor-concurrency.md). For pen or surface work also read
  [raw drawing](docs/raw-drawing.md) and the [BOOX guide](docs/boox.md).

## Build and test

Use JDK 21 as in CI. Check `JAVA_HOME` if Gradle cannot find the JDK.

```bash
./gradlew assembleDebug
./gradlew testDebugUnitTest
./gradlew testDebugUnitTest --tests '*PageSaver*'
./gradlew :app:detekt
./gradlew connectedDebugAndroidTest  # requires a device or emulator
```

- CI runs unit tests and detekt on PRs to `main` or `dev`. Editing a baselined line
  can expose an existing finding. Fix it without expanding the baseline.
- CI only builds and runs instrumented tests with the `run-android-tests` label.
  Prefer JVM tests for gesture and geometry logic. In instrumented tests, drive
  ViewModels via `Instrumentation.runOnMainSync` where possible. Compose test
  rules have stalled the suite on some devices.
- For a regression, check that the test fails before the fix. Exercise rapid
  undo, page changes, interrupted saves or malformed input where relevant.
- Put stable dependency versions in `gradle/libs.versions.toml` and use `libs.*`
  in `app/build.gradle`. Check R8 keep rules in `app/proguard-rules.pro` for JNI
  and reflection.

## Editor and hardware

- Keep I/O, database work and large decodes off the main and canvas threads.
  Avoid allocations in per-point and per-frame loops. Mark main-thread-only
  functions with `@MainThread` and call `checkMainThread` at each entry point.
- Route raw drawing through `RawDrawingController` and live pen styles through
  `PenDevice.kt`. Only `SurfaceWriter` locks and posts the drawing surface.
  Use `EpdRefreshArbiter` handles for animation mode.
- Guard Onyx-specific code with `DeviceCompat.isOnyxDevice`. Changes to hardware
  call order or timing need a BOOX check. Report what you could verify.
- Convert touch points with `toStrokePoint`. Store pressure in [0, 1] with
  `maxPressure = 1`. Pass `stroke.maxPressure` to pen wrappers. Hit-test line
  segments as a stroke may contain just two distant points.
- Keep export independent of screen size and orientation. Omit editor-only guides
  such as margins and pagination lines. See [export formats](docs/export-formats.md).

## Persistence and sync

- Address pages by ID. `PageDataManager` holds loaded pages and `PageSaver` writes
  edits. Flush with `pageSaver.saveAll()` before export, duplication or sync
  reads pages from the database.
- For Room schema changes, bump the version in `data/db/Db.kt`, add an
  `AutoMigration` there or a migration in `data/db/Migrations.kt`, commit the
  generated `app/schemas/` snapshot and add a `MigrationTest` case. Check
  `sync/serializers/` for new fields. Coordinate version numbers across PRs.
- Read [WebDAV sync](docs/webdav-sync-technical.md) before changing timestamps.
  `Page.updatedAt` tracks edits with `MAX(now, updatedAt + 1)`.
  `Notebook.updatedAt` tracks saves. Sync depends on these timestamps advancing.
- Keep settings and sync readable across versions. Default new fields, preserve
  local values for missing fields and handle unknown types and enums. Preserve
  old keys with `@SerialName` on renames. Keep scroll, zoom and fit local.
- Store paths relative to the Notable folder (`dbDirPath()`).

## Code and UI

- Prefer simple changes, named constants and explicit imports. Keep comments
  short, ASCII and focused on current guarantees. Avoid unrelated formatting.
- Keep data work out of composables. Use Hilt ViewModels and inject
  `@ApplicationContext` if needed. Keep gesture thresholds in dp in `GestureThresholds.kt`.
- Return `AppResult` or `DomainError` across layers. Report errors through
  `AppEventBus` and [snacks](docs/snacks.md). Use `ShipBook.getLogger(tag)`
  and keep passwords, tokens and settings values out of logs.
- Put UI strings in `res/values/strings.xml`. Add Polish translations in
  `values-pl/` when possible and match the placeholders.
