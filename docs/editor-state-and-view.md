# Editor state and coordinates

The editor keeps three decisions separate. `EditorViewModel` owns the user's
tool and menu choices. `PageView` owns what is visible. `RawDrawingController`
decides when the surface and pen can safely reflect those choices.

## Tools and gestures

[Toolbar actions](toolbar-architecture.md) update `ToolbarUiState` through
`EditorViewModel.onToolbarAction`. `CanvasCommand` carries drawing commands
and `EditorUiEvent` carries navigation. `SelectionState` owns selection activity.
`SelectionController` opens a selection, changes it (`SelectionAction`) and writes it back to its pages.
Derive `isDrawing` from the current snapshot so a menu or selection blocks
drawing immediately. See [editor concurrency](editor-concurrency.md) for timer
and page-switch rules.

`EditorControlTower` handles finger gestures and undo. Every change of strokes and
images is a [PageEdit](../app/src/main/java/com/ethran/notable/data/PageContent.kt): what
goes and what comes, on however many pages. Give it to
[History](../app/src/main/java/com/ethran/notable/editor/state/History.kt), which
makes it, draws it and keeps it as one undo step. Then post the area it returns,
once for each gesture. Strokes drawn less than 150 ms apart are one step. Only the
three pages (a strip counts as one) last edited or undone on keep their steps.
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

With the experimental `verticalNotebooks` setting, `PageView` shows a notebook
whose pages all have a sheet as one vertical strip. A notebook with an infinite
page or a cover, and a page outside a notebook, are still shown page by page.

One page of the strip has the focus: the one at the middle of the view, once a
pan, zoom or undo rests (`PageView.focusCentrePage`). `openPage`, the viewport and
page coordinates are that page's, and page commands act on it.
[StripViewport](../app/src/main/java/com/ethran/notable/editor/notebook/StripViewport.kt)
places the other pages around it. Nothing on the screen moves with the focus.

Writing, erasing, selecting and undoing don't go by the focus:

- **A stroke or image belongs to the page at the middle of its height**
  (`NotebookLayout.assignToPages`). `History.commit` puts it there each time it is written,
  moved or pasted. It is never cut, so it may run over the edge of its page. When it
  changes page it gets a new id, because rows are deleted by id alone.
- **A tool works on the ink it touches, on any page.** Ask
  [ShownPages](../app/src/main/java/com/ethran/notable/editor/notebook/ShownPages.kt)
  for the pages under an area (`PageView.shownPages.pagesUnder`). It answers the same way
  for a page by itself, so a tool doesn't need to know what is shown.
- **A selection names its page** (`Selection.pageId`): its coordinates are that
  page's, wherever its ink lies. The ink stays in the data of its pages while it is
  lifted, and `PageView` leaves it out of every drawing (`liftedIds`).
- **A gesture is one undo step,** on all the pages it touched. A strip has one line of
  steps, in the order of the edits. A step is undone at once, also on pages that
  aren't in memory, and the strip then scrolls to it. A step with ink on a page that
  was deleted ends the undoing, as the steps before it may be about the same ink.

The pages touch, and the line along a page's edge marks the break. A stroke over it
stays whole. `writeBesideSheet` only decides whether the pen also writes around the
strip, which is as wide as its widest page. A page's ink always shows: beside the pages,
and over the page above and below its own, no further.

[StripRenderer](../app/src/main/java/com/ethran/notable/editor/notebook/StripRenderer.kt)
draws the paper of every page first and then the ink. Pages lie on whole screen
pixels, and the dots around them move with them. So after a pan only the exposed
part is drawn, and it has to look the same as in a drawing of the whole screen.

[NearbyPages](../app/src/main/java/com/ethran/notable/editor/notebook/NearbyPages.kt)
leases and loads the pages on the screen, those next to them and the page in
focus. Until a page has loaded it shows its thumbnail, if that is current. The pen
stays off until every page on the screen has loaded. Zoomed out so far that four
pages fit on the screen (from three and a half on, `StripViewport.isOverview`), pages
that come near show only as their thumbnails, unless they have edits that aren't
saved yet, and the pen stays off. Pages at least half as wide as the screen can
always be written on, however many fit, as slides do. That goes by the zoom alone,
so a scroll doesn't change it. A touch of the pen then shows a snack that says to zoom
in, as one on a page still loading says that (`EditorViewModel.showNotReady`).

The strokes of loaded pages are recorded before they scroll into view, the nearest
first ([StrokeRecorder](../app/src/main/java/com/ethran/notable/editor/drawing/StrokeRecorder.kt)),
so a pan plays them back and doesn't run the pens again. All pages share the memory for
this, so pages drawn together also count it together (`StrokeRecorder.Room`). For the
same reason a page keeps its thumbnail until all that the view shows of it by then is
recorded. A strip doesn't use the bitmap shelf.
[VerticalNotebook](../app/src/main/java/com/ethran/notable/editor/notebook/VerticalNotebook.kt)
holds all this together for `PageView`.

The strip follows the notebook's list of pages (`PageView.followNotebook`). QuickNav can
delete a page that the strip shows, and a sync can add and delete pages. A first sync
lists every page before it brings them, so one joins the strip once it is here. Ink put on
a deleted page would be lost. Pages added at the end join the strip without disturbing a
stroke or a selection under way. After any other change the strip is shown anew, as by a
page turn: with the view where it was, or on the nearest page if the one in focus is
gone. A page that isn't in the database any more takes no ink, so the pen stays off if
no page is left.

Where a request for a page goes depends on its `PageMove`
([StripMoves](../app/src/main/java/com/ethran/notable/editor/notebook/StripMoves.kt)):

- a page turn shows the page from its top at the zoom there is;
- a page picked in QuickNav shows from its top too, fitted to the view. QuickNav
  previews that same view, also for the page in focus;
- QuickNav's return button brings back the view QuickNav was opened on.

## Drawing and closing the editor

`DrawCanvas` consumes stylus and eraser events before they reach Compose.
`OnyxInputHandler` handles raw input. Front-buffered OpenGL provides live ink
on other devices or if `TouchHelper` fails to start. For surface writes,
pen timing and refreshes, see [raw drawing](raw-drawing.md).

On close, finish any selection move and release its refresh handle so the next
screen does not inherit fast refresh. `EditorViewModel.onDispose` also requests
linked export, disposes the view and requests a save. Sync on close runs in
application scope so it survives editor teardown. Both export and sync must
[wait for pending edits](editor-data-flow.md#editing-and-saving).
