# Database and stroke storage

Room stores notebooks and ink in `Documents/notabledb/app_database`. For exact columns,
defaults, indexes and foreign keys, open the [Room schema snapshot](../app/schemas/com.ethran.notable.data.db.AppDatabase/)
matching the version in [Db.kt](../app/src/main/java/com/ethran/notable/data/db/Db.kt).
The database schema and the binary format inside each stroke have separate versions.

## 1. What the rows mean

- **Ownership and order.** A notebook's `pageIds` is a JSON array of UUIDs in display
  order. `Page.notebookId` records membership. A null notebook ID identifies a standalone
  quick page, which can belong to a folder. WebDAV only syncs notebooks.
- **Deletion.** Foreign keys cascade from folders to their contents, notebooks to pages,
  and pages to strokes and images. The [sync tables](webdav-sync-technical.md#510-per-notebook-and-per-page-sync-state)
  deliberately have no foreign keys to those rows. A local deletion must remain
  detectable until it reaches the server.
- **Geometry.** Strokes, images and sheet dimensions use page pixels at zoom 1.
  A null `sheet` means an infinite canvas. `defaultSheet` applies to new pages.
  Changing the default leaves existing pages alone, so one notebook can mix sizes
  and infinite pages.
- **View state.** `openPageId` and the page point at the top left of the view
  (`positionX`, `positionY`) belong to this device. Older clients still need
  [`scroll` in page JSON](webdav-sync-technical.md#43-page-json-pagesuuidjson).
- **Tiles.** `Tile` rows divide a page into regions whose strokes load together, and
  `StrokeTile` assigns each stroke to one. Both are derived from the strokes, cascade
  with their page and strokes, and are never synced. A stroke without a `StrokeTile`
  row, or a page without tiles, loads with the page. See [tile loading](tile-loading.md).
- **Time.** Room stores dates as epoch milliseconds. For stroke and image edits,
  `PageSaver` sets `Page.updatedAt` to `MAX(editedAtMs, updatedAt + 1)` and
  `Notebook.updatedAt` to the save time. Even two edits in the same millisecond
  must produce distinct page revisions for sync and thumbnails. Scrolling alone
  leaves the revision unchanged.

### Files and settings

Rows reference files under `dbDirPath()`. Use relative paths for new managed files.
Inserted images live in `images/`, copied backgrounds and PDFs in `backgrounds/<type>/`,
and PDFs from the receiver in `Received/`. Native backgrounds use template names.
Inserted and copied files have a hash of their bytes in their name
(`scan-1a2b3c4d5e6f.pdf`), so files that share a name never replace each other.
A linked file can live outside the database directory. Check the
[media transfer rules](webdav-sync-technical.md#511-media-handling) before changing paths.

`Kv` stores settings as JSON. Preserve missing fields when reading older data and
keep the [sync password handling](webdav-sync-technical.md#6-security) in `KvProxy`.

## 2.0 Version and migrations

For a schema change, coordinate the next version with other open PRs.

1. Bump the version in the `@Database` annotation in `Db.kt`. Declare an `AutoMigration` there or add a
   manual migration in [Migrations.kt](../app/src/main/java/com/ethran/notable/data/db/Migrations.kt).
2. Commit the generated Room snapshot and add an instrumented
   [MigrationTest](../app/src/androidTest/java/com/ethran/notable/db/MigrationTest.kt) case.
3. Check `sync/serializers/` for fields that also need a wire representation or a
   [compatibility default](webdav-sync-technical.md#46-json-configuration).

Two upgrades have consequences beyond the schema itself.

- **32 → 33** keeps JSON points in `stroke_old`. After startup,
  [StrokeReencoding.kt](../app/src/main/java/com/ethran/notable/data/db/StrokeReencoding.kt)
  converts them in resumable batches, normalizes pressure and drops the table once empty.
- **37 → 38** renames `Page.scroll` to `positionY`. Existing pages stay infinite.
  Preserve this distinction when reading files produced before sheets existed.
- **38 → 39** adds the empty `Tile` and `StrokeTile` tables. Pages load whole until
  tiled. At the next start the app tiles every page once, behind the init screen
  ([TileOptimizer.tileUntiledPages](../app/src/main/java/com/ethran/notable/data/tiles/TileOptimizer.kt)).

## 3. Stroke binary format

Room stores the entire point list in `Stroke.points` as one BLOB. WebDAV uses the
same bytes in Base64 `pointsData`. In memory,
[StrokePoints](../app/src/main/java/com/ethran/notable/data/db/StrokePoints.kt) keeps
one array for each field. The row carries the pen name, ARGB color, size, bounding
box and pressure denominator. The points in old JSON also have a `timestamp` and a
`size`, which are ignored.

[StrokePointConverter.kt](../app/src/main/java/com/ethran/notable/data/db/StrokePointConverter.kt)
writes SB2 and reads SB1 and SB2. All multibyte values are little-endian.
Only the pressure encoding differs between these versions.

### 3.1 Header

| Byte offset | Size | Value |
| --- | --- | --- |
| 0 | 2 | ASCII `SB` (`53 42` hex) |
| 2 | 1 | Version (`2` for new strokes) |
| 3 | 1 | Optional field mask |
| 4 | 4 | Point count, signed int32 |
| 8 | 1 | Compression flag, `0` for raw or `1` for LZ4 |

### 3.2 Optional fields

Each mask bit applies to the whole stroke. An optional field is present on every
point or absent from every point. `StrokePoints` can't hold a mix.

| Bit | Field | Per-point storage |
| --- | --- | --- |
| 0 | Pressure | uint16 in SB2, int16 in SB1 |
| 1 | Tilt X | int8 |
| 2 | Tilt Y | int8 |
| 3 | `dt` | uint16 |

### 3.3 Body layout

After the nine-byte header comes either the raw body or an int32 raw byte length
followed by one LZ4 block. The uncompressed body stores each channel contiguously,
in this order.

```text
int32 X byte length, X bytes
int32 Y byte length, Y bytes
pressure[count]    if bit 0
tiltX[count]       if bit 1
tiltY[count]       if bit 2
dt[count]          if bit 3
```

### 3.4 Field encodings

- **Coordinates.** [EncodePolyline.kt](../app/src/main/java/com/ethran/notable/data/db/EncodePolyline.kt)
  encodes X and Y independently as ASCII polylines. Round each coordinate times
  100 to an integer, then encode deltas starting from zero on each axis.
  The two lengths count bytes, even though the header counts points.
- **SB2 pressure.** Normalize to [0, 1] before encoding and store `maxPressure = 1`.
  The encoder logs out-of-range values and clamps before writing `round(p × 65535)`.
  The decoder divides by 65535.
- **SB1 pressure.** Decoding yields raw digitizer values. On load or sync import,
  `Stroke.withNormalizedPressure()` divides by the row's `maxPressure` (often 4096)
  and sets the denominator to 1. Re-encoding raw values as SB2 would clip them.
- **Time.** The writer caps `dt` at 65534. The reader treats reserved `0xFFFF` as
  65535, so it cannot yet represent a missing sample.

### 3.5 Size and compression

The raw body takes eight bytes for the two lengths, plus the coordinate bytes
and `count` times the sum of the enabled field widths. The writer tries LZ4 high
compression at 512 raw bytes or more and keeps the block only when it is at most
75% of the raw size. The four-byte raw length appears only with compression.

### 3.6 Validation

The encoder rejects empty strokes and a first Y above 10,000,000. The decoder
requires at least 17 bytes, valid magic, a nonnegative count and exactly that many
coordinates on each axis. A compressed body needs a positive raw length and a
payload. Truncated channels and trailing bytes in the raw body are invalid. An
unknown compression flag raises `IllegalStateException`. Bad magic and unsupported
versions raise `IllegalArgumentException`.

### 3.7 Forward compatibility

The decoder rejects versions newer than it supports. Builds that only read SB1
cannot load SB2 strokes from Room after a downgrade. Their WebDAV importer
skips those strokes, so uploading the page again from an older build can
overwrite the remote copy with an incomplete page.
