# WebDAV sync protocol

For setup and everyday use, see the [user guide](webdav-sync-user.md).
For a compatibility change, start with the [wire format](#4-data-format).
For missing or conflicting edits, check the [sync decision](#5-conflict-resolution)
and the [last committed state](#510-per-notebook-and-per-page-sync-state).

## 1. What a successful sync means

A **page** is the smallest transfer unit. A **notebook** is the unit of commit.
A full run can commit some notebooks and fail on others. Only a successful full
run advances `SyncSettings.lastSyncTime`.

Before transferring notebooks, flush pending edits with `PageSaver.saveAll()` and
stop on failure. Sync reads both content and timestamps from Room. A delayed
save could otherwise overwrite a page just downloaded.

The manifest lists the notebook's pages in order and marks a completed upload.
Publish it **after** the pages. On download, commit the notebook row and
sync state **after** replacing the pages.
Neither side has an atomic snapshot of the whole notebook.

For example, if page A uploads and page B fails, the old manifest still points
to A by ID. Another device can already see the new A. On retry the original
writer may get HTTP 412 because its stored ETag (the server's file version tag)
predates the successful write to A. This is why [page updates compare bytes](#32-upload).

## 2. Which operations can overlap

[SyncOrchestrator](../app/src/main/java/com/ethran/notable/sync/SyncOrchestrator.kt)
shares one mutex across the process. Other devices can still write at any time.

| Operation | Execution and contention |
| --- | --- |
| Manual, app-start or periodic full sync | WorkManager. A busy mutex returns `SyncInProgress`. |
| Force upload or download | WorkManager. Uses the same mutex as full sync. |
| Sync on editor close | Application scope. Skips quietly if busy or the network constraint is unmet. No worker retry. |
| Check on open | Read-only conditional manifest GET outside the mutex. Uncertain results show no hint. **Sync now** closes the editor before syncing that notebook. |
| Targeted deletion | WorkManager, outside the mutex. |
| Resolve a conflict | Waits for the mutex and holds it through the follow-up transfer. |
| Export of a notebook | [SyncGate](../app/src/main/java/com/ethran/notable/sync/SyncGate.kt): the export screen holds sync from reading the notebook's pages until the export ends, because pages are chosen by number. Every sync above waits for the hold to end instead of being skipped; the screen waits for a running sync before reading the pages. |

**Cancel** covers all WorkManager jobs tagged `sync-work`, including the periodic
schedule. App startup restores the schedule. An in-flight synchronous HTTP call
can finish after cancellation.

## 3. Sync protocol

### 3.1 Discovery and ordering

Normal sync requires credentials and an enabled configuration. Wi-Fi-only means
an unmetered network. Reject clock skew greater than 30 seconds. Full sync uses
the root `PROPFIND` response's `Date` header, falling back to `HEAD`. A single
notebook check on close uses `HEAD` for clock skew and manifest existence.

Full sync creates missing root collections and lists `notebooks/` once for IDs
and directory ETags. The order of operations protects local changes.

1. Merge folders before notebooks so parent foreign keys resolve.
2. Apply remote [tombstones](#57-deletions-and-resurrection) unless upload-only.
3. Reconcile local notebooks. A failed transfer leaves other notebooks eligible.
4. Discover remote-only notebooks unless upload-only. Exclude tombstoned IDs.
   In two-way mode also exclude IDs with surviving sync rows, or a local deletion
   would be undone before it reached the server.
5. Detect local deletions using the local IDs captured **before** downloads.
   Download-only devices restore missing local notebooks and skip this step.

### 3.2 Upload

[NotebookSyncService](../app/src/main/java/com/ethran/notable/sync/NotebookSyncService.kt)
streams compact page JSON to disk so a large page need not fit in a second
in-memory buffer. The upload set combines two independent checks.

- **Local edits.** A page is dirty when it has no committed sync row or its
  `updatedAt` exceeds `syncedLocalUpdatedAt`. Use strict `>` here. Both values
  come from the same clock, so the notebook's one-second tolerance would lose edits.
- **Missing files.** Also upload pages absent from a successful `pages/` listing.

**Known gap.** If the listing fails, only locally dirty pages upload. The
manifest can still refer to a missing file for an unchanged page. Repair
requires a later upload that detects the missing file. A missing Room row
can also leave a manifest reference without a page.

Stage each file with `PUT` to its [temporary path](#41-server-directory-structure),
then `MOVE` it into place. When `MOVE` is unavailable or fails transiently, a
direct `PUT` retains the precondition but loses atomic replacement.

| Write | Precondition | Response to HTTP 412 |
| --- | --- | --- |
| Recreate a page known to be absent | `Overwrite: F` on MOVE or `If-None-Match: *` on PUT | Another writer created it. Stop and re-plan. |
| Update a page | Stored strong ETag, or the listed tag when no sync row exists | Fetch the remote bytes. Adopt the remote ETag only for identical content. Different or unreadable content means conflict. |
| Replace the manifest | Strong destination ETag when available | Propagate a guarded conflict. An unguarded MOVE can fall back to PUT. |

A failed page transfer prevents manifest publication. After a successful manifest
write, recover missing page ETags with one listing and [commit the sync rows](#510-per-notebook-and-per-page-sync-state).
Prune unreferenced remote pages, staging files and media only after a **guarded**
manifest commit. Otherwise cleanup could delete files a concurrent writer needs.

### 3.3 Download

A new local notebook starts at `updatedAt = 0` so an interrupted download still
looks stale. Skip a page only if it exists locally, has a committed row, and its
listed ETag matches the stored one. Missing validators or a failed listing cause
a fetch. A failed listing therefore downloads every page.

Replace each page, its strokes and image rows in one Room transaction. Already
replaced pages can be visible after a later failure. Leave the notebook timestamp
and committed page anchors unchanged until all required transfers succeed.
Commit the manifest fields and sync state together, then prune local pages
that left the manifest. Preserve [device-local fields](#43-page-json-pagesuuidjson).

### 3.4 Replacement operations

Force upload writes local notebooks before deleting server-only notebooks.
Those deletions also need tombstones for other devices. Force download refuses
to wipe local data from an absent or empty server listing. It skips confirmed
mirrors and clears page anchors for locally edited notebooks to force replacement.

Reconcile folders in place. Deleting folders first would cascade to notebooks.
Prune extra local notebooks before extra folders, and keep the folder tree if
the server supplied no usable `folders.json`.

### 3.5 WebDAV validators

Store ETags in the server's spelling. Compare with
[`ETag.matches`](../app/src/main/java/com/ethran/notable/sync/ETag.kt).
`W/"abc"` and `"abc"` match for reads. A missing tag never matches, even
another missing tag. Conditional reads use `If-None-Match`.

Only strong tags can guard an update with `If-Match` on PUT or a destination
`If` header on MOVE. With weak or missing tags, the last writer can overwrite
a concurrent update. Request `getetag`, `getlastmodified` and `resourcetype`
explicitly in PROPFIND because Nextcloud can omit ETags from `allprop`.
The client also accepts `OC-ETag` on responses.

### 3.6 Capability probe and bulk change detection

Only **Test Connection** probes ETag behavior. After checking credentials and
clock skew, it creates a temporary tree under `.capability-probe/` at the same
depth as real notebooks. Probe failure disables the optimizations. Use the
stored `SYNC_SERVER_CAPABILITIES` only for the matching `serverKey`, a SHA-256
digest derived from the server URL and username.

- `collectionEtagPropagates` requires the collection ETag to change on each
  manifest overwrite, publication via MOVE, nested page creation and nested
  page overwrite tested by the probe.
- `movePreservesEtag` permits reuse of the staging file's ETag for a moved
  manifest. Otherwise read the destination with a depth-zero PROPFIND.
  `issuesEtagOnPut` and `issuesStrongEtags` are diagnostic only.

With **Fast change detection** enabled and propagation verified, full sync can
skip a manifest request for a `SYNCED` row if the notebook directory ETag matches
its baseline on this server. Local edits still count.

Save the listed directory ETag only after convergence without a remote write,
such as a skip, download or merge that only pulled changes. An upload makes
the listing stale. Reading it back immediately could capture a concurrent edit
and hide it on the next sync. A later conditional GET returning 304 can safely
restore the baseline. State rewrites clear it. Failure to save it only costs
another manifest request.

## 4. Data format

### 4.1 Server directory structure

All paths are relative to the user-entered WebDAV base URL. `WebDAVClient` trims the base URL's
trailing slash and appends the path, percent-encoding each path segment.

```
/notable/
├── folders.json
├── .capability-probe/           # temporary Test Connection files
├── deletions/
│   └── {notebook-uuid}          # empty tombstone
└── notebooks/
    └── {notebook-uuid}/
        ├── manifest.json
        ├── manifest.json.tmp    # staged manifest
        ├── pages/{page-uuid}.json
        ├── pages/{page-uuid}.json.{uuid}.tmp   # staged page
        ├── images/{basename}
        └── backgrounds/{basename}
```

### 4.2 manifest.json

```json
{
  "version": 1,
  "notebookId": "550e8400-e29b-41d4-a716-446655440000",
  "title": "Example",
  "pageIds": ["89a61d25-f4ea-4a68-b52b-8b85504a16d4"],
  "parentFolderId": null,
  "defaultBackground": "blank",
  "defaultBackgroundType": "native",
  "defaultSheet": { "width": 1860, "height": 2632 },
  "linkedExternalUri": null,
  "createdAt": "2026-07-27T10:00:00Z",
  "updatedAt": "2026-07-27T10:05:00.123Z",
  "serverTimestamp": "2026-07-27T10:05:01.456Z"
}
```

- `pageIds` defines page order. Compare `updatedAt` for changes. Despite its name,
  `serverTimestamp` comes from the uploading device at serialization time.
- `openPageId` stays local. Ignore it in older manifests. `defaultSheet` is the
  size for new pages and follows the sheet compatibility rules below.

### 4.3 Page JSON (`pages/{uuid}.json`)

Version 1 includes `id`, nullable `notebookId` and `parentFolderId`, `background`,
`backgroundType`, `scroll`, optional `sheet`, `createdAt`, `updatedAt`, `strokes`
and `images`. Standalone quick pages have no notebook and do not sync.

**Sheets.** Omit `sheet` for an infinite page. Otherwise send `width` and `height`
in page pixels, each from 1 to 20,000. A missing or invalid `sheet` or
`defaultSheet` preserves the local value. Older clients can drop these fields
on upload. An existing device keeps its sheet, but a fresh download gets an
infinite page until a newer client edits and uploads the page again.

**View position.** Always write the vertical position under `scroll`, even at
zero. Older clients require the key. Treat it as optional on read and ignore
its value. Keep both local coordinates, defaulting to zero on a new device.

**Ink and images.** A stroke carries `id`, `size`, `pen`, `color`, `maxPressure`,
bounds, timestamps and Base64 `pointsData` in the [stroke binary format](database-structure.md#3-stroke-binary-format).
Write SB2 and normalize SB1 pressure on import. An image carries its ID, bounds,
timestamps and nullable `uri` (`parentDirectory/basename`).
[NotebookSerializer](../app/src/main/java/com/ethran/notable/sync/serializers/NotebookSerializer.kt)
skips individual records that fail conversion after JSON parsing. A malformed
page can still fail as a whole. A stroke of a pen this version doesn't know is
kept as a ballpoint, not skipped: skipping it would delete it at the next upload.

### 4.4 folders.json

```json
{
  "version": 1,
  "folders": [
    {
      "id": "b27341a8-07ac-41fb-b334-87bd41780d6d",
      "title": "My Folder",
      "parentFolderId": null,
      "createdAt": "2026-06-15T10:30:00Z",
      "updatedAt": "2026-07-20T14:22:33Z"
    }
  ],
  "serverTimestamp": "2026-07-27T08:00:00Z"
}
```

`parentFolderId` is null at the root. Compare each folder's `updatedAt`,
ignoring `serverTimestamp`.

### 4.5 Tombstone files (`deletions/{uuid}`)

A deletion writes one empty file per notebook. This lets two devices publish
different deletions independently. The server's `lastModified` supplies the
[deletion time](#57-deletions-and-resurrection).

### 4.6 JSON configuration

Readers ignore unknown keys. When extending sync or persisted settings, give
new fields defaults, preserve local values for missing fields and provide a
fallback for unknown enum or type values. Keep old names with `@SerialName`.
Keep zoom and fit local. Preserve the [legacy scroll key](#43-page-json-pagesuuidjson).

Keep the streamed page header compatible with the fields the reader expects.
Page JSON is compact, while manifests and folder files are pretty-printed. The
[serializer tests](../app/src/test/java/com/ethran/notable/sync/serializers/)
check old readers as well as old files.

## 5. Conflict resolution

### 5.1 What counts as a change

[NotebookSyncPlanner](../app/src/main/java/com/ethran/notable/sync/NotebookSyncPlanner.kt)
compares notebook timestamps. [PageSyncSelector](../app/src/main/java/com/ethran/notable/sync/PageSyncSelector.kt)
compares local page revisions. Both rely on the [edit and save timestamps](database-structure.md#1-what-the-rows-mean).
The local anchor is the value of `updatedAt` recorded when that item last synced.

### 5.2 Timestamp comparison

| Remote observation | Two-way decision |
| --- | --- |
| Missing notebook or interrupted upload with no manifest | Upload the local notebook. |
| Manifest unchanged (304 or matching directory baseline) | Upload if there is no local anchor or the notebook is more than 1,000 ms past it. Otherwise skip. |
| Changed manifest, local timestamp more than 1,000 ms later | Upload. |
| Changed manifest, remote timestamp more than 1,000 ms later | Download. |
| Changed manifest, timestamps within 1,000 ms inclusive | Reconcile. |

A tie cannot establish equality. Recording a new ETag without checking pages
could leave a stale copy receiving 304 forever.

### 5.3 Concurrent edits

Before merging, test for both kinds of conflict.

- **Structure.** Compare page membership and order, title, parent, default
  background and type, linked URI and creation time. An unreadable structure
  during reconciliation counts as a conflict. Exclude `openPageId` and
  `defaultSheet` for [compatibility](#43-page-json-pagesuuidjson).
- **Page.** A local page with a sync row was edited past its anchor and its
  listed remote ETag differs from the stored tag. Absence of a remote tag
  alone cannot prove a concurrent edit.

Either conflict marks the notebook `CONFLICT` and leaves both copies untouched.
Otherwise pull remote page changes, then upload any remaining local edits.
Avoid republishing an unchanged manifest because that changes its ETag and can
keep two devices triggering reconciliation.

### 5.4 Choosing a copy

`ASK` is the only implemented strategy. `SERVER_WINS` and `LOCAL_WINS` are
placeholders. For conflicting ink, choose one copy of the page. A conflict
in page order or other notebook metadata requires choosing a whole notebook.

| Choice | Effect |
| --- | --- |
| `REPLACE_WITH_SERVER` | Clear the page ETag and advance its anchor to the local edit so the remote page downloads. |
| `UPLOAD_DB` | Adopt the current server page ETag while keeping local edits dirty for a guarded upload. |
| `SKIP` | Leave the page flagged for the next sync. |
| `KEEP_LOCAL` | Adopt current manifest and page ETags without advancing edit anchors. |
| `TAKE_SERVER` | Download the notebook immediately. |

### 5.5 Applying a resolution

After changing the stored ETags or anchors, reconcile the whole notebook
under the same lock. If the transfer fails, the new anchors remain pending.
The badge clears once the last conflict is resolved and the transfer commits.

### 5.6 One-way sync

- **Upload-only** skips incoming changes and ties, recording `REMOTE_AHEAD`.
  It skips remote tombstones and discovery of new remote notebooks.
- **Download-only** skips outgoing changes, leaving local edits `NOT_SYNCED`.
  It downloads on a tie. Tombstone cleanup can still write to the server.

Only two-way sync runs concurrent reconciliation. Resolving a conflict in
either one-way mode returns `SyncDirectionalConflict` and leaves the badge.

### 5.7 Deletions and resurrection

A local edit strictly **after** a remote tombstone wins. Keep the notebook
and remove the tombstone after a successful upload. Otherwise delete the
local notebook and its sync rows. For an undated tombstone, preserve a
notebook with no anchor or unsynced local edits. Suppress rediscovery of
tombstoned IDs for the rest of the run.

For a local deletion, compare tracked IDs with the pre-download local set.
Delete the remote directory if present. Publish a tombstone even if the
existence check failed. In normal sync, drop sync rows only after the
tombstone PUT succeeds.

**Mass deletion guard.** Stop if the proposed deletions include at least
10 notebooks **and** more than half the reference set. Normal sync counts
tracked notebooks. Force upload counts listed server notebooks. Missing local
data could otherwise erase an entire server.

Prune dated tombstones older than 90 days on a best-effort basis. Only
two-way sync prunes remote notebook directories with no local copy, no
manifest and a modification time older than seven days.

### 5.8 Folder merge

Merge by ID, keeping all folders read from the server. Local wins only when
its timestamp is later. Apply locally unless upload-only and write back
unless download-only. Without folder tombstones, deleted folders can reappear.

Use a strong ETag to guard the `folders.json` write when available. A weak or
missing tag drops the precondition so folder sync can proceed. The union
preserves the folders in the GET response, but an unguarded PUT can overwrite
changes another device made after that GET.

### 5.9 Reading a sync badge

Badges describe the last known state. They do not query the server.
`ERROR` and `CONFLICT` take precedence. A missing row or a notebook more
than one second past its anchor shows `NOT_SYNCED`. Otherwise an upload-only
skip can show `REMOTE_AHEAD`. During full sync the current item shows
`SYNCING` and pending items can show `SCHEDULED`.

### 5.10 Per-notebook and per-page sync state

Both [Room tables](database-structure.md) survive local deletion. At commit,
mark the notebook `SYNCED`, update transferred page rows, retain skipped
ones and remove departed ones in a single transaction. Earlier notebook
commits survive a later failure.

| Field | `notebook_sync_state` | `page_sync_state` |
| --- | --- | --- |
| `syncedLocalUpdatedAt` | Notebook timestamp at commit | Page revision at commit |
| `remoteEtag` | Manifest validator | Page file validator |
| `lastSyncedAt` | Last state write, including errors and conflicts | Time of the page commit, for information only |

The notebook row also records the manifest's `remoteUpdatedAt` and the optional
[directory baseline](#36-capability-probe-and-bulk-change-detection) in
`remoteDirEtag` and `remoteDirServerKey`.

### 5.11 Media handling

Transfer missing files by basename. Downloaded images get local absolute
paths. Only relative backgrounds under `notabledb/backgrounds` transfer.
Absolute paths from the background picker or PDF import can still appear in
page JSON but their files stay on the original device. Native templates
require no file.

A missing local file or a media GET returning 404 is logged without blocking
the notebook commit. Other media transfer errors block it. A committed page
can therefore refer to missing media. If the file appears later, restoring
it requires a fresh transfer of that page. An unchanged page can be skipped.

## 6. Security

`KvProxy` stores the sync password encrypted with an AndroidKeyStore-backed
AES-GCM key. A failed decrypt returns a blank password. The settings ViewModel
keeps the password draft in memory, outside Android saved state. Save and Test
Connection read the field directly when pressed. A blank draft uses the stored
password for testing and passes `null` to `updateSyncSettings` to preserve it.
Passing an empty string explicitly clears it.

Use HTTPS. The client accepts HTTP and uses system certificate validation
for TLS. Notable provides no end-to-end encryption of remote notebook data.
Keep credentials out of `SyncLogger`, a memory-only buffer of 50 entries.

## 7. Error handling and recovery

- [SyncWorker](../app/src/main/java/com/ethran/notable/sync/SyncWorker.kt)
  requests a retry when offline. Disabled sync, missing credentials or an
  unmet unmetered constraint at the initial check count as skips.
- A manual sync can overlap a periodic run. For `SyncInProgress`, WorkManager
  marks the job complete and the output reports that this run did not sync.
- A direct authentication, configuration, clock skew, Wi-Fi or write conflict
  error ends the run without retry. Network failures, recoverable errors and
  unexpected exceptions retry while `runAttemptCount < 3`. A group of errors
  qualifies only if every member is marked recoverable.

The [JVM tests](../app/src/test/java/com/ethran/notable/sync/) cover decisions,
formats, request handling and deletion guards. They do not exercise the
services that transfer notebooks, reconcile edits, merge folders or replace
data. To check recovery, interrupt a transfer between the page write and
manifest publication on a test server.
