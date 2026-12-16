# Copilot Instructions for Notable

Follow the [shared project rules](../AGENTS.md) when writing or reviewing changes.

## When reviewing, flag

- Onyx SDK or refresh changes that could cause flicker or extra full-screen refreshes.
- Room schema changes that skip a [migration step](../docs/database-structure.md#20-version-and-migrations).
- Sync or settings changes that [break older clients](../docs/webdav-sync-technical.md#46-json-configuration)
  or overwrite local view state on download.
- Absolute file paths stored in the database or sync.
- Exports that change when the device rotates or include editor-only guides.
- Export, sync or page duplication that reads pages from the database before
  [`pageSaver.saveAll()` succeeds](../docs/editor-data-flow.md#editing-and-saving).
