# Editor state and coordinates

The editor keeps three decisions separate. `EditorViewModel` owns the user's
tool and menu choices. `PageView` owns what is visible. `RawDrawingController`
decides when the surface and pen can safely reflect those choices.

## Tools and gestures

[Toolbar actions](toolbar-architecture.md) update `ToolbarUiState` through
`EditorViewModel.onToolbarAction`. `CanvasCommand` carries drawing commands
and `EditorUiEvent` carries navigation. `SelectionState` owns selection activity.
`SelectionController` opens a selection, changes it (`SelectionAction`) and writes it back to the page.
Derive `isDrawing` from the current snapshot so a menu or selection blocks
drawing immediately. See [editor concurrency](editor-concurrency.md) for timer
and page-switch rules.

`EditorControlTower` handles finger gestures and undo. Every change of a page's
strokes and images is an [PageEdit](../app/src/main/java/com/ethran/notable/data/PageContent.kt):
what goes and what comes. Give it to
[History](../app/src/main/java/com/ethran/notable/editor/state/History.kt), which
makes it, draws it and keeps it as one undo step of that page. Then post the
area it returns, once for each gesture. Strokes drawn less than 150 ms apart are
one step. Only the three pages last edited or undone on keep their steps.
Preserve the order of undo commands.

## PageView

Read `openPage` once when using several fields together. The visible page ID,
Room record and notebook position must come from the same snapshot. See
[showing a page](editor-data-flow.md#showing-a-page) for viewport restoration,
leases and the difference between displaying a page and accepting input.

`PageView` decides which page is shown, and moves, draws and loads it in the right
order. Where the view is, the bitmaps behind the screen, the drawing and what has
to be ready for it are `ViewportController`, `ScreenBuffers`, `PageRenderer` and
`PagePreparer`. They don't know `PageView`.

**Page coordinates** are pixels at zoom 1, measured from the page origin.
Strokes, images, sheet dimensions and the saved scroll use these units.
**Screen coordinates** start at the drawing surface's top left. They describe
touch input, the screen bitmap, the raw pen area and surface refresh rectangles.

[PageViewport](../app/src/main/java/com/ethran/notable/editor/PageViewport.kt)
stores `scroll` as the page point at the top left of the view.

```text
screen = (page - scroll) × zoom
page   = screen / zoom + scroll
```

For example, with scroll (100, 50) and zoom 2, a stroke at page point
(120, 80) appears at screen point (40, 60). Use the same viewport for both
ends of a conversion. [SheetLayout](../app/src/main/java/com/ethran/notable/editor/SheetLayout.kt)
defines the fit and bounds, and [ViewportController](../app/src/main/java/com/ethran/notable/editor/ViewportController.kt)
holds where the view is: only `PageView` moves it. An infinite page has no sheet. The scroll indicator
uses the bottom of the strokes and images as the content height.

## Panning and zooming

Queue each `ScreenTransform` for the page where the gesture began. After
waiting for drawing, check that page again and commit the viewport on the main
thread without suspending. Pan before scaling around the fingers' center so
the same page point stays between them. With a page cut open, pans move the cut.

During a pan, shift the bitmap and draw only exposed strips. Once a pinch
starts, each step draws the page as drawn last, scaled, straight to the surface
(`PageView.drawScreen`), while another thread draws it where the fingers have
taken it by then (`PageView.drawPreview`), or further out while zooming out. The
next step shows that drawing; it is posted by itself only once the fingers rest.
A change of the page, or a background or image that is ready, asks for another.
The page's bitmap stays as it was before the zoom, and so do the scroll
indicators. On release, snap near the fit or 100% and render the
final viewport. That render, and a return to the fit, first wait for the
recordings of the strokes in view, and up to 200 ms for the background and the
images at the new zoom. If those are ready by then, the page is drawn once. New
input ends the wait for them. Another page, a resize or closing the editor drops
a render that still waits, so it doesn't hold the pen off there. See [ScreenTransformTest](../app/src/test/java/com/ethran/notable/editor/ScreenTransformTest.kt)
for bounds and snapping.

One-finger scrolling and two-finger gestures hold the pen off through the
final post. Each gesture has a token so settling one cannot re-enable ink
during another. Tapping a scroll strip moves the page in one step
(`requestScroll`) without holding the pen off.

## A notebook as one strip

With the experimental `verticalNotebooks` setting, `PageView` shows a notebook whose
pages all have a sheet as one vertical strip. Any other notebook,
or one with a cover, is shown page by page.

- **Focus.** One page has it: the one at the middle of the view, once the view rests
  (`PageView.focusCentrePage`). `openPage`, the viewport and page commands are that
  page's. Nothing on the screen moves with the focus.
- **Tools.** Erasers, lasso and selection take what is drawn on the screen and ask `PageView.shownPages` for the pages
  under it. A stroke belongs to the page it begins on, an image to the page its top is on; `History` puts each there.
- **Undo.** All pages of a strip share their steps (`PageView.undoScope`). An undo off the screen scrolls there. A step
  on a page deleted since is passed over.
- **Changes to the notebook.** The strip follows pages that are added, deleted, moved or changed elsewhere, by QuickNav or a
  sync (`StripSession.changes`). The view stays where it is; if the page in focus is gone, it goes to the nearest one.
  The button under the last page (`AddPageButton`) is the only way to add one at the end.
- **Editing.** The pen is off and nothing can be edited until all pages in view and those next to them are loaded, and
  while zoomed out so far that more are in view than are kept. `PageView.readOnlyReason` is the message for whoever
  tries. Nothing can be written below the last page.
- **Loading.** [NearbyPages](../app/src/main/java/com/ethran/notable/editor/notebook/NearbyPages.kt)
  holds and loads the pages on the screen and those next to them. Until a page is in, its
  thumbnail stands in for it, or its paper if it has none. What opens on the screen has
  the thumbnails from the start.
- **Drawing.** All paper first, then all ink, so a stroke over a page's edge shows whole.
  Everything lies on whole screen pixels and moves with the pages, so after a pan only the
  exposed part is drawn. A strip's bitmap never goes on the shelf.
- **Fit.** To the width of the widest page.

## Drawing and closing the editor

`DrawCanvas` consumes stylus and eraser events before they reach Compose.
`OnyxInputHandler` handles raw input, and `StrokeCommitter` puts it into the page. On other devices, or if
`TouchHelper` fails to start, the pen doesn't write. For surface writes,
pen timing and refreshes, see [raw drawing](raw-drawing.md).

On close, finish any selection move and release its refresh handle so the next
screen does not inherit fast refresh. `EditorViewModel.onDispose` also requests
linked export, disposes the view and requests a save. Sync on close runs in
application scope so it survives editor teardown. Both export and sync must
[wait for pending edits](editor-data-flow.md#editing-and-saving).
