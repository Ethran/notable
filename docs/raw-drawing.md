# Raw drawing and the canvas surface

On Onyx, the app posts the editor's page bitmap to a `SurfaceView` and the
firmware draws live pen ink on a separate layer. The order matters. Measured on a BOOX
Note Air 4C:

- From the pen's first touch the panel takes nothing but ink: no page, no menu, no toolbar. That
  lasts until raw drawing ends or a post is forced through. A forced post shows itself and
  everything else that changed on the screen meanwhile, but blocks the thread for about 165 ms. Raw
  drawing can stay on for it.
- A pen that is on but has not touched the screen holds nothing up.
- A picture takes about 165 ms from its post to the panel. A touch in the first 120 ms loses it.
- Leaving input active while firmware rendering is off leaves strokes without live ink.

## Ownership

- [`RawDrawingController`](../app/src/main/java/com/ethran/notable/editor/canvas/RawDrawingController.kt)
  decides what to show and when to enable pen input and rendering. Its events only note what
  changed; one `pass()` after the main-thread task writes the surface and switches the pen. Start
  there for the order.
- Only `SurfaceWriter` may lock and post the editor surface. Only `PenDevice.kt`
  may switch raw drawing on or off or set the firmware's live pen style. Calls that tell the panel
  how to refresh (`EpdController`) belong in these two, `EpdRefreshArbiter` and `einkHelper.kt`.
  `RawDrawingOwnershipTest` enforces these boundaries.
- **Live ink.** `DeviceCompat.isOnyxDevice` gates `TouchHelper` creation.
  Creation can fail even on BOOX. When `inputHandler.pen` is null, the controller
  uses `NoPenDevice` and OpenGL provides live ink.
- **Saved strokes.** [`StrokeRenderers.current`](../app/src/main/java/com/ethran/notable/editor/drawing/StrokeRenderer.kt)
  uses `OnyxStrokeRenderer` on every device. Its Canvas drawing works without a live pen.
  The page on screen and the picture of a selection are drawn through a [`StrokeRecorder`](../app/src/main/java/com/ethran/notable/editor/drawing/StrokeRecorder.kt):
  a slow pen (`StrokeStyle.worthRecording`) runs once per stroke, and later redraws replay what it
  drew, as long as there is memory for it. While a stroke has no recording, its pen draws it directly.
  Shapes are recorded as shapes, the texture of a pencil or charcoal as one bitmap.
- **Tilted pens.** A tilted pencil or charcoal shades outside its stroke's bounds. Use
  [`inkBounds`](../app/src/main/java/com/ethran/notable/editor/drawing/InkBounds.kt) for the area to draw again, and the
  bounds only to find the stroke. The firmware's ink reaches as far: `penTrackArea` in `OnyxInputHandler`.
- **Showing a change.** Draw it through [`PageView`](editor-state-and-view.md#pageview). Each draw
  into its screen bitmap reports the area before and after it (`PageView.ScreenListener`), and the
  controller shows it. There is no refresh to ask for, and changes of one main-thread task make one
  post.
- **What a post shows** is a `Picture`: the page as it is, the page in black and white, or a preview.
  The controller chooses, `SurfaceWriter` draws.
- `OnyxInputHandler` tells the controller what the firmware shows: a stroke put into the page inside
  `drawnByPen` is not posted again, and `clearTrack` clears the track of an eraser, a lasso or a
  dropped stroke, which the page doesn't have.
- To show an area, post it. The SDK's `refreshScreenRegion` sends no picture to the panel, and the
  firmware ignores the update mode of a view, so neither helps. `refreshScreen()` cleans the whole
  screen of what earlier pictures left on it, without a flash.
- **The firmware's own refreshes.** By itself, the firmware redraws the whole screen after every tap
  and flashes after every 20th. `EpdRefreshArbiter.takeOver()` switches that off each time the app
  comes to the front.
- **Fast refresh** (animation mode) is one state for the whole tablet. Hold it with an
  `EpdRefreshArbiter` handle, or for a moment at each step of a drag (`holdForStep`), which cannot
  be left on, as while a selection moves. Lists need nothing: `autoEInkAnimationOnScroll` is around
  the whole app and around each `ScaledDialog`.
- The firmware's own fast refresh starts with every vertical swipe and ends ours with a flash.
  `disableFirmwareScrollRefresh` keeps it out of the main window and each `ScaledDialog` on BOOX
  with Android 12 and later. Because of it, long screenshots of the app show one screen only.
- **Ghosts.** A page that moves with fast refresh on leaves ghosts of everything black. Once it rests,
  thin black lines pass over the paper and take them away, in 0.8 s and without a flash (`GhostWiper`).
  A selection that moves leaves only a few, and doesn't start this.

## Stroke points

- Convert touch points with `toStrokePoint`. Store pressure in [0, 1] with
  `maxPressure = 1`, and pass `stroke.maxPressure` to the pen wrappers.
- Hit-test line segments. A stroke can consist of just two distant points.

## What gets shown

- **Part of the page changes** (an erased stroke, an undo). The pen stays on. As soon as it is off the
  screen, the controller forces through one post of the area that changed and of the strokes only the
  firmware shows. That also clears what the page doesn't have, such as an eraser's track. If the pen
  has touched nothing since the last forced post, the area is posted plainly.
  This first post is *rough*: only what is black or white, in the panel's direct mode, and the rest as
  it was (`OldPicture`). A grey there would come out black or white and stay so, as the panel draws
  only what changes. The area follows as it is 150 ms later, or once the pen rests. Shown only as
  it is, ink that the firmware has drawn and that is now gone leaves a ghost on a BOOX.
  A track alone (an eraser that hit nothing, a lasso) goes in one post, as it is. So does everything
  that is shown together with a track as dark as ink: the page never had it, and a rough picture would
  leave it wherever the page is grey.
- **Another tool or colour.** How the pen draws and where is one value, `PenSetup`. It is made anew
  for each pass from the tool, the zoom, the sheet and the toolbar. The pen gets another tool while
  it stays on, so a stroke right after the tap loses nothing. A stroke keeps the tool it began with.
  For another area the pen goes off and comes back. A session is opened again only for a new or
  resized surface: that takes over 50 ms and shows the whole page.
- **Menus and the toolbar.** The canvas has nothing to post for them. After writing, a forced post
  makes them show (`uiChanged`, sent for every change of `ToolbarUiState`); a menu turns the pen off
  as well.
- **The pen comes back**, with drawing still wanted, 300 ms after the last post and the last change
  of the toolbar or a menu. By then the picture is on the panel, and the pen that closed a menu is
  off the screen. A pen that comes near the screen comes back at once, or as soon as a page
  just posted is safe (`penNear`), so that a stroke keeps its beginning. A menu that has just closed is
  not waited for: if the pen's touch loses that picture, it is shown once the pen rests.
- **What nobody waits for** (a sharper background, a message, the scroll indicators going away) is
  shown once the pen has been off the screen for a second (`canWait`), or with whatever is shown
  first. So is a picture that was lost because the pen touched the screen too soon after its post.
- **New page.** A change of the whole page turns the pen off: nobody should write on a page that is
  not there yet. It comes on once the page has loaded (`PageView.pageReady`) and been posted, rough
  first and then as it is, for the same reason as above.
- **Page moving.** During a scroll, pan or zoom (`CanvasEventBus.pageMoving`) the pen stays off, and
  then until fast refresh ends (`EpdRefreshArbiter.isFast`). The page, rough until then, is posted
  once more, and the pen comes back 300 ms later. If the pen touches the screen earlier, the
  rough picture stays until the pen rests.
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
