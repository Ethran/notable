# Copilot Instructions for Notable

Follow the [shared project rules](../AGENTS.md) and the docs it lists when
writing or reviewing changes. Contribution rules are in `CONTRIBUTING.md`.

## When reviewing, flag

- I/O or database work on the main or canvas thread, and allocations in
  per-point or per-frame loops.
- Onyx SDK or refresh calls that could add full-screen refreshes or flicker.
  Changes to their order or timing need a BOOX device check.
- `@Entity` changes without a version bump, migration, `app/schemas/` snapshot
  and `MigrationTest` case.
- Sync or settings fields that break older versions: missing defaults, a missing
  incoming field clearing a local value, renames without `@SerialName`, unknown
  enum values that throw, or synced per-device view state.
- Absolute file paths stored in the database or sync.
- Export output that depends on screen size or draws editor-only guides.
- Pages read from the database without `pageSaver.saveAll()` first.
- Exceptions thrown across layers instead of `AppResult`/`DomainError`, and
  logs that include passwords, tokens or settings values.
- User-visible text outside `values/strings.xml`.
- Comments that describe history or point at plans or review findings.
