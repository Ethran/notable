# Raw drawing and the canvas surface

On Onyx, the app posts the editor's page bitmap to a `SurfaceView` and the
firmware draws live pen ink on a separate layer. The order matters. On a BOOX
Note Air 4C, restarting firmware rendering immediately after a plain post could
make the update invisible. Leaving input active while firmware rendering was frozen could
also leave strokes without live ink.

## Ownership

- [`RawDrawingController`](../app/src/main/java/com/ethran/notable/editor/canvas/RawDrawingController.kt)
  decides what to show and when to enable pen input and rendering. Its events and
  timer run on the main thread. Start at `applyState()` for the write and pen order.
- Only `SurfaceWriter` may lock and post the editor surface. Only `PenDevice.kt`
  may switch raw drawing on or off or set the firmware's live pen style.
  `RawDrawingOwnershipTest` enforces these boundaries.
- **Live ink.** `DeviceCompat.isOnyxDevice` gates `TouchHelper` creation.
  Creation can fail even on BOOX. When `inputHandler.pen` is null, the controller
  uses `NoPenDevice` and OpenGL provides live ink.
- **Saved strokes.** [`StrokeRenderers.current`](../app/src/main/java/com/ethran/notable/editor/drawing/StrokeRenderer.kt)
  uses `OnyxStrokeRenderer` on every device. Its Canvas drawing works without a live pen.
  The page on screen and the picture of a selection are drawn through a [`StrokeRecorder`](../app/src/main/java/com/ethran/notable/editor/drawing/StrokeRecorder.kt):
  a slow pen (`StrokeStyle.worthRecording`) runs once per stroke, and later redraws replay what it
  drew, as long as there is memory for it. While a stroke has no recording, its pen draws it directly.
  Shapes are recorded as shapes, the texture of a pencil or charcoal as one bitmap. Once the page is
  shown, the many shapes of a fountain pen stroke are merged into one in the background.
- **Tilted pens.** A tilted pencil or charcoal shades outside its stroke's bounds. Use
  [`inkBounds`](../app/src/main/java/com/ethran/notable/editor/drawing/InkBounds.kt) for the area to draw again, and the
  bounds only to find the stroke. The firmware's ink reaches as far: `penTrackArea` in `OnyxInputHandler`.
- Call `DrawCanvas.refreshUi(dirtyRect)` to show a changed area of the page
  bitmap. Pass the rectangle in [screen coordinates](editor-state-and-view.md#pageview)
  after scroll and zoom, or `null` for the whole page. `OnyxInputHandler` reports
  strokes and commits erases after updating the page bitmap.
- For an explicit regional e-ink refresh in `ANIMATION_MONO` mode, pass a
  screen-space rectangle to [`refreshScreenRegion`](../app/src/main/java/com/ethran/notable/editor/utils/einkHelper.kt).
- **Fast refresh** (animation mode) is one state for the whole tablet. Hold it with an
  `EpdRefreshArbiter` handle. Lists need nothing: `autoEInkAnimationOnScroll` is around the
  whole app and around each `ScaledDialog`.
- The firmware's own fast refresh starts with every vertical swipe and ends ours with a flash.
  `disableFirmwareScrollRefresh` keeps it out of the main window and each `ScaledDialog` on BOOX
  with Android 12 and later. Because of it, long screenshots of the app show one screen only.

## Stroke points

- Convert touch points with `toStrokePoint`. Store pressure in [0, 1] with
  `maxPressure = 1`, and pass `stroke.maxPressure` to the pen wrappers.
- Hit-test line segments. A stroke can consist of just two distant points.

## What gets shown

- **Page redraw.** If the pen is active, the controller freezes firmware rendering,
  posts the whole page to preserve live ink, then exits raw drawing. With drawing
  still wanted, it waits 300 ms on monochrome Onyx or 500 ms on colour Onyx before
  enabling the pen: the post needs that long to reach the panel, and turning raw
  drawing on sooner loses it (measured on a BOOX). A first-attempt post when the pen is already off, such as after a
  popup closes, allows immediate enable if there is no active settle and the panel showed this page already. A successful
  page post during a settle or after a failure holds the pen off for at least the
  post-settle interval.
- **New page.** The pen comes on only once the shown page has loaded
  (`PageView.pageReady`) and been posted whole, and 165 ms after its first post at the earliest: a
  post needs about that long to the panel, and a pen touch before that loses it (measured on a Note
  Air 4C), so the ink would go to a page nobody sees. A preview or a new surface counts as another
  page. What the load changes on the page isn't waited for.
- **The same page again.** `CanvasEventBus.refreshUiImmediately` asks for a page as it is
  shown, again once it has loaded, and at every step of a scroll. It is posted only if it looks
  different (`SurfaceWriter.pagePicture`), since the same picture again would turn the pen off
  for nothing. `refreshUi` always posts: a change in the toolbar may need the pen to go off.
- **After writing.** From the pen's first touch until it is off, only ink and forced posts reach
  the panel (measured on the same tablet). A page posted under the pen then waits for the next
  frame, so the controller posts it once more when the pen is off. A touch is handled in a task of
  its own, sometimes only after the pen went off: then the page is posted again as well.
- **Page moving.** During a scroll, pan or zoom (`pageMoving`) the pen stays off.
  Once the page settles it is posted whole, then the post settle applies.
- **Erase.** With the pen active, the controller blocks input and forces through
  a post covering the erase and any firmware-only ink before clearing the
  firmware layer. The erase settle is 150 ms for a stroke erase and 500 ms for
  an area erase or scribble-to-erase.
- **QuickNav.** A preview owns the surface for its scrub. Page redraws wait and
  the pen stays off. The preview shows what the page opens with. When the scrub
  ends on another page, the preview stays until that page is shown (at most
  3 s), then a full page redraw is requested. Ending a scrub also ends a
  preview an earlier scrub kept up.
- **Write failure.** The requested content stays pending. The idle canvas can
  retry up to five times at 500 ms intervals. If recovery gives up on a page
  write, drawing can resume when otherwise allowed. A surface rebuild requests
  a fresh post of the page or active preview.

## Checking changes

Use `RawDrawingControllerTest` to check call order and timing with a fake pen
and clock. `QuickNavScrubTest` checks preview ownership. These JVM tests run
without a BOOX.

For diagnosis, filter Notable's logs for `RawDrawing` (controller decisions)
and `DrawCanvas` (surface posts). A `submitted=true` entry confirms that the app
posted the bitmap. Only a device check can confirm the panel showed the
update and live ink resumed without flicker or missing strokes.
