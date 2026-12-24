# Editor state and coordinates

The editor keeps three decisions separate. `EditorViewModel` owns the user's
tool and menu choices. `PageView` owns what is visible. `RawDrawingController`
decides when the surface and pen can safely reflect those choices.

## Tools and gestures

[Toolbar actions](toolbar-architecture.md) update `ToolbarUiState` through
`EditorViewModel.onToolbarAction`. `CanvasCommand` carries drawing commands
and `EditorUiEvent` carries navigation. `SelectionState` owns selection activity.
Derive `isDrawing` from the current snapshot so a menu or selection blocks
drawing immediately. See [editor concurrency](editor-concurrency.md) for timer
and page-switch rules.

`EditorControlTower` handles finger gestures and coordinates selection,
clipboard operations and undo. Record each operation in the history of the
page it changed. [History](../app/src/main/java/com/ethran/notable/editor/state/History.kt)
groups strokes drawn less than 150 ms apart and retains the three most recently
edited or undone pages. Preserve the order of undo commands.

## PageView

Read `openPage` once when using several fields together. The visible page ID,
Room record and notebook position must come from the same snapshot. See
[showing a page](editor-data-flow.md#showing-a-page) for viewport restoration,
leases and the difference between displaying a page and accepting input.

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
defines the fit and bounds. An infinite page has no sheet. The scroll indicator
uses the bottom of the strokes and images as the content height.

## Panning and zooming

Queue each `ScreenTransform` for the page where the gesture began. After
waiting for drawing, check that page again and commit the viewport on the main
thread without suspending. Pan before scaling around the fingers' center so
the same page point stays between them. With a page cut open, pans move the cut.

During a pan, shift the bitmap and draw only exposed strips. Once a pinch
starts, scale a preview of the original screen. A pause allows a sharper render
to replace that preview. On release, snap near the fit or 100% and render the
final viewport. See [ScreenTransformTest](../app/src/test/java/com/ethran/notable/editor/ScreenTransformTest.kt)
for bounds and snapping.

One-finger scrolling and two-finger gestures hold the pen off through the
final post. Each gesture has a token so settling one cannot re-enable ink
during another. Tapping a scroll strip moves the page in one step
(`requestScroll`) without holding the pen off.

## A notebook as one strip

With the experimental `verticalNotebooks` setting, `PageView` shows a notebook
whose pages all have a sheet as one vertical strip. A notebook with an infinite
page or a cover, and a page outside a notebook, are still shown page by page.

One page of the strip has the focus. `openPage`, the viewport and page
coordinates are that page's, so edits and page commands work as on a single
page. [StripView](../app/src/main/java/com/ethran/notable/editor/notebook/StripView.kt)
places the other pages around it. `PageView.focusOn` moves the focus, and
nothing on the screen moves with it:

- before an edit, to the page under the pen's first point;
- once a pan or zoom rests, to the page at the middle of the view;
- for undo and redo, to the page of the next step. Steps go in the order of the
  edits, over all pages.

A selection keeps the focus until it ends, and its ink stays with its page
wherever it is put down. Otherwise the focus stays on a page that is on the
screen.

A stroke belongs to the page it began on, and `writeBesideSheet` decides how far
its ink goes:

- **Off:** ink stays on its page. The pen writes on the pages and not in the gaps
  between them, so a line drawn over a page break becomes one stroke on each page.
  A lasso or an eraser may still cross a gap.
- **On:** the pen writes anywhere, and a stroke over a page break stays whole. A
  page's ink shows over the pages next to it and no further.

A selection put down where its ink wouldn't show is moved back to where it does.
[StripRenderer](../app/src/main/java/com/ethran/notable/editor/notebook/StripRenderer.kt)
draws the paper of every page first and then the ink. Pages lie on whole screen
pixels, and the dots around them move with them. So after a pan only the exposed
part is drawn, and it has to look the same as in a drawing of the whole screen.

[VerticalNotebook](../app/src/main/java/com/ethran/notable/editor/notebook/VerticalNotebook.kt)
leases and loads the pages on the screen, those next to them and the page in
focus. It has their strokes recorded before they scroll into view
([StrokeRecordings](../app/src/main/java/com/ethran/notable/editor/drawing/StrokeRecordings.kt)),
so a pan plays them back and doesn't run the pens again. Until a page has loaded
it shows its thumbnail, if that is current
([PagePreviews](../app/src/main/java/com/ethran/notable/editor/notebook/PagePreviews.kt)).
Zoomed far out, only the pages nearest the middle are loaded and the others keep
their thumbnails. The pen stays off until every page on the screen has loaded. A
strip doesn't use the bitmap shelf.

Where a request for a page goes depends on its `PageMove`
([StripViews](../app/src/main/java/com/ethran/notable/editor/notebook/StripViews.kt)):

- a page turn shows the page from its top at the zoom there is;
- a page picked in QuickNav shows from its top too, fitted to the view unless it is
  already readable and whole across. QuickNav previews that same view, also for the
  page in focus;
- QuickNav's return button brings back the view the first page was picked from
  since QuickNav was opened, until the user moves the view.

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
