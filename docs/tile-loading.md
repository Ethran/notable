# Tile loading

A long page can hold tens of thousands of strokes. Loading them all costs seconds and hundreds of
megabytes. Instead, a page is split into tiles, and the editor loads only the tiles around the
view. PDF backgrounds are tiled too, separately, by what the screen shows.

| Part | Owner | Lifetime |
| --- | --- | --- |
| Tile layout, saved per page | `Tile` and `StrokeTile` tables ([Tile.kt](../app/src/main/java/com/ethran/notable/data/db/Tile.kt)) | Until the page's strokes change |
| Planning tiles from content | [TilePlanner.kt](../app/src/main/java/com/ethran/notable/data/tiles/TilePlanner.kt), [TileLayout.kt](../app/src/main/java/com/ethran/notable/data/tiles/TileLayout.kt) | Pure functions |
| The pass that writes tiles | [TileOptimizer](../app/src/main/java/com/ethran/notable/data/tiles/TileOptimizer.kt) | Process lifetime |
| Which tiles are loaded | [PageDataManager](../app/src/main/java/com/ethran/notable/data/PageDataManager.kt) | While the page is cached |
| Low-resolution previews of tiles | [TilePreviews](../app/src/main/java/com/ethran/notable/io/TilePreviews.kt) | `cacheDir/tiles/<pageId>/` |
| Full-quality parts of a PDF background | [PdfClipTiles](../app/src/main/java/com/ethran/notable/data/PdfClipTiles.kt) | The page on screen only |

## Tiles follow the content

A tile is a rectangle of a page whose strokes load together. Its size follows the ink, not a grid.

- **Cells.** The page is divided into cells the size of its sheet, or of the screen on an infinite
  page. A cell is the largest a tile can be. Cells are tiled independently, so writing in one never
  moves the tiles of another.
- **The cap is memory.** A tile holds at most 2 MiB of strokes, by the resident cost
  `PageMemoryModel` estimates from their stored size. A sparse sheet is one tile; a dense one splits
  at the cost median along its longer side, down to an eighth of the screen's short side. Ink too
  dense to split further stays in one tile over the cap.
- **A stroke belongs to the tile holding its centre.** A tile's ink bounds can reach beyond its
  rectangle; loading and previews use the ink bounds.
- **Stable by design.** A tile over the cap is split on its own. Two tiles that make a rectangle
  merge only when together they hold at most half the cap, so a tile doesn't flip between one and
  two. A cell is laid out afresh only when its tiles don't cover it exactly (its sheet changed
  size, or it has none yet), when a stroke is in none of them, or when one tile would do.
- **A tile keeps its id only while it holds the same strokes.** Any change to its strokes gives it
  a new id. So whatever is derived from a tile, such as its preview, is valid as long as its id.

## When tiles are written

Saving never re-tiles: it would run after almost every edit. Instead `StrokeRepository.upsert`
deletes the `StrokeTile` rows of the strokes it writes, so a stroke saved again belongs to no tile
and always loads with its page. A tile that lost strokes this way, or by a deletion, is **dirty**:
its row's `strokeCount` no longer matches its `StrokeTile` rows.

The pass, `TileOptimizer`, re-tiles pages:

- **When a document closes and before every sync**, for the pages shown or edited since the last
  pass. A page as the last pass left it (every stroke tiled, no tile dirty, each occupied cell still
  covered by its tiles) is skipped without being read.
- **In the background after sync downloads, imports, and page/notebook duplication** (without
  bulk-rendering previews), so newly added pages don't sit untiled until the next cold start.
- **Once at startup** for every page with strokes and no tiles, such as all of them after the
  migration that added tiles. It runs behind the init screen, which shows its progress and takes no
  input, and skips bulk preview rendering so opening the app afterwards doesn't churn in the
  background.

Reading and planning are the heavy part, so a planner per processor reads a page's stroke
footprints (bounds and stored size, not points) and plans it, outside any transaction. A single
writer commits each plan as it comes, one page per transaction. If the page changed since it was
read, the writer plans it again inside the transaction. SQLite has one writer, so writing in
parallel would only queue.

Tiles are derived data and are never synced. A page without tiles is always valid: it loads whole.

## Loading by tile

Opening a tiled page reads, in one transaction, its tiles, the strokes no tile holds, the strokes of
its dirty tiles, and the strokes of the tiles whose ink is near the view: half a screen to either
side and a screen above and below. A page without tiles loads whole, through the same path as before.

As the view moves, `PageView` reports what it shows to `PageDataManager.showArea`:

- Tiles coming near load in the background once the view settles (100 ms during continuous pan or
  pinch, immediately after a settled zoom or page open). Prefetch margins stay bounded to one
  screen, and non-dirty tiles for a viewport are capped at 32 MiB (closest to the centre first).
  `PageDataManager.tilesLoaded` reports the area they cover, and the view redraws only that.
- At or below 0.25× zoom (where ¼-scale previews are already pixel-sharp), non-dirty stroke tiles
  are dropped and not loaded, so zoomed-out overviews render from previews alone.
- Tiles more than about three screens away (or beyond a 64 MiB kept cap) drop their strokes.
- **Ink is never lost.** A stroke edited this session is never dropped, and its tile becomes dirty:
  it stays loaded and shows no preview. Saves that land while tiles are read are merged as during a
  [page load](editor-data-flow.md#editing-and-saving). If the page was re-tiled while open, the next
  read notices and loads from the new tiles.
- **Edits that touch ink the view doesn't show**, such as clearing the page or a page cut, run in
  `PageDataManager.withWholePage`, which loads every tile and keeps them until the edit ends. If the
  page can't be loaded whole, the edit doesn't run.

Code that reads from Room is unaffected. A partly loaded page is never handed out as the page's saved
content, so thumbnails, export and sync read Room. The content height counts the tiles not loaded.

## Previews of tiles not loaded

Where a tile's strokes aren't loaded, its preview stands in: a ¼-scale PNG of its ink, drawn between
the images and the strokes. Previews are kept in memory in two tiers: a 12 MiB ¼-scale cache for
visible and look-ahead tiles, and a 16 MiB ⅛-scale scrub cache decoded with `inSampleSize = 2` so
an entire long page stays warm in RAM for blank-free scroll-strip scrubbing.

Opening a tiled page warms its ⅛-scale scrub cache across `availableProcessors - 1` workers (nearest
tiles first) and runs a one-time background pass across `(availableProcessors / 2).coerceIn(1, 4)`
yielding workers (nearest tiles first) to generate any PNG previews missing on disk. Moving the view updates the prioritized queue: visible tiles decode to
¼-scale first, upcoming tiles in the scroll velocity direction prefetch ahead (up to three screens),
and stale foreground requests are dropped before starting. `tilesLoaded` reports visible previews as
they arrive. A dirty tile has no preview: it loads instead. The first pass of each process deletes
the previews of deleted pages.

## PDF backgrounds

A PDF background is rendered as one bitmap of the whole PDF page, at most 1× zoom (`PDF_BASE_SCALE`).
It is always ready, so a scroll never shows blank paper. Above 1×, once the view has been still for
150 ms, `PdfClipTiles` renders the part on screen in 512-pixel tiles at the zoom, up to 4×, and draws
them over that bitmap, under the template lines and the ink.

- With MuPDF, a batch opens the file once, parses the page into a display list once, and renders its
  tiles on a shared pool of up to four daemon threads (aborting via MuPDF cookies if the view moves
  before the batch finishes). Android's renderer renders them one after another.
- Tiles are drawn on white, so they cover the softer bitmap under them.
- Tiles that leave the view, or were rendered at another zoom, are dropped after the next render.
  Leaving the page drops them all. Only the page on screen has tiles.
- Tiles carry the background file's revision, so a replaced file never shows old tiles.

## Measurements

On a BOOX Note Air 5C with a real database (53 pages, 101,309 strokes), cold opens:

| Page | Without tiles | Tiled |
| --- | --- | --- |
| 12,561 strokes, 58,000 pixels tall | 3.7 s, 163 MB of strokes | 0.8 s, 20 MB |
| 10,182 strokes | 3.1 s, 130 MB | 0.7 s, 15–19 MB |
| A PDF page at 1.33× zoom | 512 MB app memory | 452 MB; the shown part rendered in 1.55 s |

Switching between the two long pages in one process: without tiles, going back to the first page
reads it again in 3.2 s while the app grows to 710 MB. Tiled, it comes from the cache, and the app
stays at 424 MB.

Tiling all 41 untiled pages at startup took 21.6 s on 8 cores. A pass over an unchanged page takes
about 0.1 s.
