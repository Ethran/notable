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
  Creation can fail even on BOOX, and the debug setting `androidPenOnBoox` turns it off. Then `AndroidPen`
  writes. The controller only opens and closes its session, and never turns it on: it may write while the page is
  posted. On a BOOX, opening also turns off a pen that the firmware kept from an app killed while writing.
- **Android pen.** `PenTouches` sees every touch of the editor and brings it to `AndroidPen`, also a pen that
  comes after a resting palm. No gesture is made of a touch in which the pen writes or puts a selection down. `LiveInk`, a view above the surface, shows the stroke until the page with it has been
  posted and 80 ms more, as the two reach the screen separately. It draws with the renderer of saved ink and only
  the end of a stroke anew for each frame. Points more than 4 px apart get others between them: the fountain pen
  smooths over a number of points, so a quick stroke would be pulled in at its corners. Those points are saved.
  On a BOOX it holds fast refresh while it writes and 1 s more.
- **Live width.** The firmware's fountain pen and charcoal draw about 3 screen pixels wider
  than asked, and the saved stroke is 3 page pixels wider than its size. `liveStroke`
  ([pen.kt](../app/src/main/java/com/ethran/notable/editor/utils/pen.kt)) sets a width that
  matches. Zoomed out so far that a fountain pen can't write as thin, the live ink is a ballpoint's.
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
- **Drawing area.** `PageView.penArea` says where the pen works: the sheet, or the whole view.
  The open session moves there each time the pen comes on (`PenDevice.updateArea`).
- Call `DrawCanvas.refreshUi(dirtyRect)` to show a changed area of the page
  bitmap. Pass the rectangle in [screen coordinates](editor-state-and-view.md#pageview)
  after scroll and zoom, or `null` for the whole page. `StrokeCommitter` reports
  strokes and commits erases after updating the page bitmap.
- For an explicit regional e-ink refresh in `ANIMATION_MONO` mode, pass a
  screen-space rectangle to [`refreshScreenRegion`](../app/src/main/java/com/ethran/notable/editor/utils/einkHelper.kt).
- **Fast refresh** (animation mode) is one state for the whole tablet. Hold it with an
  `EpdRefreshArbiter` handle. Lists need nothing: `autoEInkAnimationOnScroll` is around the
  whole app and around each `ScaledDialog`.
- The firmware's own fast refresh starts with every vertical swipe and ends ours with a flash.
  `disableFirmwareScrollRefresh` keeps it out of the main window and each `ScaledDialog` on BOOX
  with Android 12 and later. Because of it, long screenshots of the app show one screen only.
- **The firmware's own refreshes.** By itself, the firmware shows the first picture after a lift of the pen
  or a finger in a mode that lets all ink on the page fade and come back, and flashes after every 20th tap.
  `disableFirmwareTapRefresh()` switches that off each time the app comes to the front.

## Stroke points

- Convert touch points with `toScreenPoints`, and to the page with `PageViewport.toPage`. Store pressure in [0, 1] with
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
  (`PageView.pageReady`) and been posted whole, and 165 ms after its first post at the earliest:
  a pen touch before that loses the post (measured on a Note Air 4C). It is posted only after the
  pen went off, since the panel takes nothing but ink after a touch. A stroke, erase or selection
  counts for the page the pen came on for (`RawDrawingController.penShowing`), and is dropped once
  another is up.
- **The same page again.** `CanvasEventBus.refreshUiImmediately` posts a page only if it looks
  different (`SurfaceWriter.pagePicture`), as posting would turn the pen off for nothing.
  `refreshUi` always posts: a change in the toolbar may need the pen to go off.
- **Page moving.** During a scroll, pan or zoom (`pageMoving`) the pen stays off.
  Once the page settles it is posted whole, then the post settle applies.
- **Erase, undo and redo.** With the pen active, the controller blocks input and forces through
  a post covering the change and any firmware-only ink before clearing the
  firmware layer. Ink that goes in one normal picture leaves a ghost, so this post is
  rough: black and white, with no greys where something changed (`drawRough`). The page as it is
  follows 150 ms later, and the pen 200 ms after that. The erase settle, 500 ms after
  an eraser or scribble-to-erase, keeps it off longer.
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
