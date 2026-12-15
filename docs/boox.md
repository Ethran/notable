# Checking pen and gesture changes on BOOX

Record the device model, software version, display refresh setting and zoom
when reporting a problem. The [raw drawing guide](raw-drawing.md) describes
the controller's timing and observations on a Note Air 4C. The checks below
are ways to test a change on the device in front of you.

## Ink changes after lifting the pen

Compare the stroke while writing, after a page redraw and after reopening the
notebook. A difference at the first redraw points to a mismatch between live
ink and the page renderer. A difference only after reopening also warrants
checking the saved stroke and its conversion on load.

[OnyxInputHandler](../app/src/main/java/com/ethran/notable/editor/canvas/OnyxInputHandler.kt)
sets up the live pen using [penToStroke](../app/src/main/java/com/ethran/notable/editor/utils/pen.kt).
For redraws, [StrokeStyleRegistry](../app/src/main/java/com/ethran/notable/editor/drawing/StrokeStyleRegistry.kt)
looks up the pen stored on each stroke. The names can be surprising.

| Stored pen | Live style | Onyx redraw |
| --- | --- | --- |
| `BALLPEN` and legacy red, green and blue ballpens | `PENCIL` | Plain path with constant width |
| `PENCIL` | `CHARCOAL` | Classic charcoal with tilt |
| `CHARCOAL` | `CHARCOAL_V2` | Second charcoal texture with tilt |
| `FOUNTAIN` | `FOUNTAIN` | Pressure-sensitive fountain pen |
| `BRUSH` | `NEO_BRUSH` | Brush |
| `MARKER` | `MARKER` | Band that darkens the underlying content |
| `CALLIGRAPHY` | `SQUARE_PEN` | Chisel nib at 45 degrees |

Keep the legacy names readable. `DASHED` is eraser feedback and has no saved
ink style. Check `PenSerializerTest` and `StrokeStyleRegistryTest` when
changing this mapping.

### Separate width from pressure

1. Draw with a ballpen at two zoom levels. In draw and line modes the live
   width in screen pixels is the preset size multiplied by page zoom. A size
   of 3 at 2x zoom requests 6 pixels. Compare both strokes at the same final zoom.
2. Repeat with a fountain pen, varying pressure from light to firm.
   [toStrokePoint](../app/src/main/java/com/ethran/notable/editor/utils/GeometryExtensions.kt)
   divides raw pressure by the input maximum and clamps it to [0, 1].
   New strokes use `maxPressure = 1`. Pass the stroke's own maximum to the
   renderer so another device's input range cannot change the result.
3. For old notes, check `withNormalizedPressure`. A sample of 2048 with a
   stored maximum of 4096 becomes 0.5. Missing pressure stays absent.
   `StrokeNormalizationTest` covers both cases.

## Ink disappears during a redraw or erase

Live ink may still be visible only on the pen layer. In
[RawDrawingController](../app/src/main/java/com/ethran/notable/editor/canvas/RawDrawingController.kt),
a regular redraw with the pen active freezes rendering and posts the full
page before leaving raw drawing. An erase blocks input and pushes a region
covering both the erase and any ink still visible only on that layer.

Draw two strokes far apart and immediately erase one. Watch the other stroke
as the erase completes. Then open a menu during a redraw, close it and write
again. Check for missing ink, a flash or a pen that stays disabled. Compare
`RawDrawing` logs with `DrawCanvas` submissions. A successful surface post
alone cannot tell you when the panel displayed it.

## Scrolling leaves ghosting or interrupts writing

Two independent mechanisms matter here.

- [EditorControlTower](../app/src/main/java/com/ethran/notable/editor/EditorControlTower.kt)
  signals `pageMoving` across overlapping transforms. The drawing controller
  keeps the pen off during movement and posts the settled page before resuming.
- [EpdRefreshArbiter](../app/src/main/java/com/ethran/notable/editor/utils/EpdRefreshArbiter.kt)
  keeps fast refresh active while any handle is live. Pair each acquisition
  with a release, including cancellation and disposal. A delayed release still
  counts until it expires. For Compose lists, see `autoEInkAnimationOnScroll`
  in [einkHelper.kt](../app/src/main/java/com/ethran/notable/editor/utils/einkHelper.kt).

Start another drag while a fling settles, then stop and write. If the pen
stays off, inspect `pageMoving` and the controller's pending work. If fast
refresh persists after all interactions finish, check the live handle count
in `EpdRefreshArbiter` logs.

## Three-finger gestures fail only on BOOX

A system screenshot gesture can take the touch stream before the app sees
a complete swipe. Try the same configured swipe with the system shortcut
enabled and disabled before changing gesture thresholds.

With the shortcut enabled, try **Block system gestures while in Notable**
(`blockSystemGestures`, off by default). Also check side and bottom navigation
because the setting can affect edge gestures.
[MainActivity](../app/src/main/java/com/ethran/notable/MainActivity.kt)
applies the setting while resumed and releases it on pause. Switch to another
app and verify system gestures work there. Return to Notable and check again,
then restore the original settings.
