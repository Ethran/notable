# Loading, editing and saving pages

Leaving a page changes what the editor shows. It does not end the lifetime of
its edits. A stroke can still be waiting for a save after the user has turned
the page and the cache has evicted its contents.

| Responsibility | Owner | Lifetime |
| --- | --- | --- |
| Visible page, viewport and screen bitmap | [PageView](editor-state-and-view.md#pageview) | One editor view |
| Protection from eviction | `PageLeases` | Until the last view releases the page |
| Strokes, images and background references | [PageDataManager](../app/src/main/java/com/ethran/notable/data/PageDataManager.kt) | While cached, keyed by page ID |
| Pending edits | `PageChanges` in `PageDataManager` | Until saved or the page is deleted |
| Room writes for pending edits | [PageSaver](../app/src/main/java/com/ethran/notable/data/PageSaver.kt) | Process lifetime |

## Showing a page

**Prepare off the main thread.** Read the page record and choose the opening
[viewport](editor-state-and-view.md#pageview). Returning to a page in the same
editor restores its scroll and, if the view dimensions still match, its zoom.
Otherwise use the current fit and frame the sheet. Fall back to the saved
position when the editor has no prior view of this page.

A cached screen can be reused only when its viewport, dimensions and background
still match. Otherwise `FirstPaint` draws the available background and overlays
a thumbnail if present. A preview is enough to show the page while data loads.

**Swap on the main thread.** Under the page lock, take the new lease before
releasing the previous one. Install the `OpenPage` snapshot, viewport and bitmap
together. `onPageLeft` and `onPageShown` run under that lock, so hand off IDs
and defer slow work. See [how requests supersede each other](editor-concurrency.md#keep-a-page-and-its-work-together).

**Distinguish shown from ready.** `shownRequests` tracks the swap. `pageReady`
gates pan and zoom until the load ends, and so does `PageView.isReadOnly` the
edits: of the pen, selections and commands. `History` makes none then.
Failure must also release both if the page is still shown. The [drawing controller](raw-drawing.md)
additionally waits for a full surface post before enabling live ink.

Concurrent requests for the same page share one load. Cancelling a view's wait
does not cancel that load for another view. Once the shown page loads, prefetch
neighbors within the spare cache budget. On disposal, release the lease, stop
prefetching and reject late results.

## Editing and saving

Each edit names its page. For each stroke or image ID, pending changes keep the
latest value or a deletion marker. Keep these changes outside evictable data.

**A load can race a save.** Suppose a read starts before a stroke commits and
finishes afterward. The database result may lack the stroke, which has already
left the pending queue. To avoid losing it, merge changes over the rows in this
order, with later values winning.

1. Changes saved while the read was in progress.
2. Changes currently being saved.
3. Unsaved changes.

Only the load that still owns the cache entry may install the result. Keep
database reads, file I/O and other locks outside the cache monitor.

`PageSaver` serializes saves and takes pending changes only after acquiring its
mutex. Otherwise an older edit could commit after a newer one. It saves when
editing pauses, with a deadline from the first edit so continuous drawing
cannot postpone writes indefinitely.

If the batch transaction fails, retry the pages apart, so one bad page cannot
block the others. Pages that one edit changed stay in one transaction
(`PageChanges.editedWith`): ink moved between pages would be on neither if
only its removal was saved. Retain failed edits for retry and show a warning
until a save succeeds. Discard edits to pages deleted in the meantime.

| Situation | Required behavior |
| --- | --- |
| Editor closes or app goes into the background | `saveSoon()` starts a save without waiting. Process death can still interrupt it. |
| Export, sync or page duplication reads from Room | Await `saveAll()`. Stop and report the error if it fails. |
| Only the viewport changes | Save both scroll axes without advancing the [edit timestamp](database-structure.md#1-what-the-rows-mean). |

## Caching and memory

- **Page data.** [PageCache](../app/src/main/java/com/ethran/notable/data/PageCache.kt)
  estimates cost from the number of strokes and their stored size. Evict least recently used pages first,
  excluding held and loading pages. The visible page can exceed the budget.
  Hiding the app or receiving a low-memory signal releases unpinned pages.
- **Screen bitmaps.** Only one view may draw into a bitmap at a time. A page
  can lend a completed frame to the next view through a soft reference.
  Never cache a first paint as a finished page. A second view needs its own
  bitmap if the first is still using one.
- **Images.** Each editor view keeps the bitmaps of images, up to 1/8 of the
  heap limit ([ImageCache](../app/src/main/java/com/ethran/notable/editor/drawing/ImageCache.kt)),
  as large as they are shown, or smaller if those in view need more. Zooming in
  reads an image again. A draw never reads a file: it takes the best bitmaps
  there are, and is repeated when better ones come. So those in view are read
  before a page is drawn, when it opens and at another zoom, the others once it
  has loaded. A file that fails is tried again the next time. The picture of a
  selection is drawn the same way, and can't be shared or copied while its
  images are still being read, or if one can't be read.
- **Stroke recordings.** Each editor view keeps what slow pens drew, up to an
  estimated 1/8 of the heap limit ([StrokeRecorder](../app/src/main/java/com/ethran/notable/editor/drawing/StrokeRecorder.kt)).
  A texture takes one byte for each pixel of its stroke's area, a shape about 130 for each point,
  and a fifth of that once it is merged.
  Once full, it drops those not drawn for the longest time. Strokes in view are
  recorded before the page is drawn, when it opens and at another zoom, the
  others once it has loaded. A recording stays valid when its stroke is moved or
  its page is loaded again, unless rounding changes the stroke's hash. An edit
  that changes how the stroke looks makes the pen run again.
- **Backgrounds.** Pages sharing a file and PDF page share a separate bitmap
  budget. A draw never renders one: it takes the best there is, asks for a wider
  one if a PDF page needs that, and is repeated when it comes. So opening a page
  gets it ready first, as it does images. Zooming does too, but waits for both no
  longer than 200 ms, or until there is new input. A replacement from the PDF
  receiver or file watcher invalidates older renders and repaints held pages.
  After a failed render, a change in file size or modification time allows a retry.
- **Thumbnails.** `ThumbnailQueue` works from committed revisions, one page at
  a time. Reuse in-memory content only when it matches the saved revision.
  Otherwise read Room. After navigation settles, the queue admits neighbors
  and saved pages the user left. A save wakes pages waiting for a commit.
  A changed background also invalidates the thumbnail. See
  [ThumbnailKey](../app/src/main/java/com/ethran/notable/io/ThumbnailKey.kt) for cache identity.
