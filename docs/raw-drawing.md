# Raw drawing and the canvas surface

On Onyx, the app posts the editor's page bitmap to a `SurfaceView` and the
firmware draws live pen ink on a separate layer. The order matters. On a BOOX
Note Air 4C, restarting firmware rendering immediately after a plain post could
make the update invisible. Leaving input active while firmware rendering was frozen could
also leave strokes without live ink.

## Ownership

- [`RawDrawingController`](../app/src/main/java/com/ethran/notable/editor/canvas/RawDrawingController.kt)
  decides what to show and when to enable pen input and rendering. Its events only note what
  changed; one `pass()` after the main-thread task writes the surface and switches the pen. Start
  there for the order.
- Only `SurfaceWriter` may lock and post the editor surface. Only `PenDevice.kt`
  may switch raw drawing on or off or set the firmware's live pen style.
  `RawDrawingOwnershipTest` enforces these boundaries.
- **Live ink.** `DeviceCompat.isOnyxDevice` gates `TouchHelper` creation.
  Creation can fail even on BOOX. When `inputHandler.pen` is null, the controller
  uses `NoPenDevice` and OpenGL provides live ink.
- **Saved strokes.** [`StrokeRenderers.current`](../app/src/main/java/com/ethran/notable/editor/drawing/StrokeRenderer.kt)
  uses `OnyxStrokeRenderer` on every device. Its Canvas drawing works without a live pen.
- **Showing a change.** Draw it through [`PageView`](editor-state-and-view.md#pageview). Each draw
  into its screen bitmap reports the area that changed (`onScreenChanged`), and the controller
  shows it. There is no refresh to ask for, and changes of one main-thread task make one post.
- `OnyxInputHandler` tells the controller what the firmware shows: a stroke put into the page inside
  `drawnByPen` is not posted again, and `clearTrack` clears the track of an eraser, a lasso or a
  dropped stroke, which the page doesn't have.
- To show an area, post it. The SDK's `refreshScreenRegion` sends no picture to the panel, and the
  firmware ignores the update mode of a view, so neither helps. `refreshScreen()` cleans the whole
  screen of what earlier pictures left on it, without a flash.
- **Fast refresh** (animation mode) is one state for the whole tablet. Hold it with an
  `EpdRefreshArbiter` handle. Lists need nothing: `autoEInkAnimationOnScroll` is around the
  whole app and around each dialog. The firmware's own fast refresh, which starts with every
  vertical swipe and ends with a flash, is kept out (`keepOutFirmwareScrollRefresh`).

## Stroke points

- Convert touch points with `toStrokePoint`. Store pressure in [0, 1] with
  `maxPressure = 1`, and pass `stroke.maxPressure` to the pen wrappers.
- Hit-test line segments. A stroke can consist of just two distant points.

## What gets shown

- **Page redraw.** If the pen is active, the controller blocks its input, forces through one post
  of the area that changed and of the strokes only the firmware shows, then exits raw drawing. That
  also clears what the page doesn't have, such as an eraser's track. With drawing still wanted, it
  waits 300 ms on monochrome Onyx or 500 ms on colour Onyx before enabling the pen: the post needs
  that long to reach the panel, and turning raw drawing on sooner loses it (measured on a BOOX).
  After an erased stroke 150 ms do. A first-attempt post when the pen is already off, such as after a
  popup closes, allows immediate enable if there is no active pause. A successful
  page post during a pause or after a failure holds the pen off for at least another one.
- **New page.** The pen comes on only once the shown page has loaded
  (`PageView.pageReady`) and been posted.
- **Page moving.** During a scroll, pan or zoom (`pageMoving`) the pen stays off.
  It comes back one such wait after the page has settled.
- **QuickNav.** A preview owns the surface for its scrub. Page redraws wait and
  the pen stays off. The preview shows what the page opens with. When the scrub
  ends on another page, the preview stays until that page is shown (at most
  3 s), then the screen is cleaned. Ending a scrub also ends a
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
