# Editor concurrency

A page can change while a stroke arrives, a database read finishes or a pen
timer fires. Before adding asynchronous work, decide who owns the result and
what must still be true when it arrives.

## Keep a page and its work together

Suppose a user starts a stroke on A, flips to B and then the points arrive.
Looking up the visible page at the end would put ink on B. In
[StrokeCommitter](../app/src/main/java/com/ethran/notable/editor/canvas/StrokeCommitter.kt),
the pen's track carries the showing of the page it was made on. `takesInput` checks that the same
page is still showing and not read-only before applying input.

Choose the check according to the work.

| Work | What to keep | What to check when applying it |
| --- | --- | --- |
| Save an accepted edit | Edited page ID | Save to that page even if the user has left it. |
| Read several properties of the visible page | One `PageView.openPage` snapshot | Use its ID, record and position together. `OpenPage.withLoaded` rejects a record for another page. |
| Pan or zoom | `PageView.currentShowing` at gesture start | After waiting for drawing, `commitViewport` checks it on the main thread. A page turn ends the gesture, also within a strip. |
| Redraw at another zoom | A job of its own, `redrawJob` in `PageView` | Nothing. Another page, a resize or closing the view cancels the job while it waits for a PDF, images or slow pens. |
| Change pages | Numbered `PageRequest` | A later request can supersede an earlier one, even if both target A. Use `shownRequests` to follow progress. |

[PageView](../app/src/main/java/com/ethran/notable/editor/PageView.kt) collects
requests serially. A sequence A, B, A can skip B. Use this pattern where only
the latest request matters. A sequence of undo commands needs every step.

Keep the check and the UI update together on the main thread. If the code
suspends between them, the page can change again. A check at the end isn't
enough for a long wait that holds something, as a zoom holds the pen off.
Make that wait a job and cancel it when its page or size is gone. See the
[page loading flow](editor-data-flow.md) for what runs off the main thread.

## Give each fact one writer

[ToolbarUiState](../app/src/main/java/com/ethran/notable/editor/EditorViewModel.kt)
derives `isDrawing` from focus, lifecycle, menus and selection in one snapshot.
When adding a popup that blocks drawing, update its visibility at the point
where it changes and include it in that getter. A separate collector copying
the result into a second flag can leave a caller reading the old value
immediately after the update.

The toolbar says whether the user wants to draw. The controller's `enabled`
records what has been applied to the pen. These can legitimately differ while
the page moves or a post settles.

## Recheck conditions when a timer fires

Consider a redraw followed by a menu opening before the panel settles.
An unconditional delayed enable would let the pen draw through the menu.
[RawDrawingController](../app/src/main/java/com/ethran/notable/editor/canvas/RawDrawingController.kt)
extends `penOffUntil` when needed. The timer calls `applyState` again, so the
open menu still blocks drawing. Keep deadlines, retries and pen transitions
in that controller. Cancel screen-specific observers when their owner goes away.

## Main-thread functions

Mark main-thread-only functions with `@MainThread` and call `checkMainThread`
at each entry point.

## Regression checks

- Use `OpenPageTest` for late page reads and `ToolbarUiStateDrawingTest` for
  combinations of drawing blockers.
- For ordering bugs, reproduce the sequence with the fake pen and clock in
  `RawDrawingControllerTest`. Check the intermediate state as well as the
  result after timers run. Include a second event during the wait.
- Run `RawDrawingOwnershipTest` when moving SDK calls or surface writes.
