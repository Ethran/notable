# Editor toolbar

Users choose the buttons, their order and which ones stay pinned. The same saved
layout drives the editor and the Settings preview. Adding a regular button should
leave the toolbar render loop unchanged.

## Three concepts, kept separate

| Concept | Question | Owner |
| --- | --- | --- |
| Toolbar element | Which button appears and when? | [ToolbarElements](../app/src/main/java/com/ethran/notable/editor/ui/toolbar/model/ToolbarElements.kt) |
| Tool | What does the next gesture do? | `Mode` and `ToolbarAction` in the [editor](editor-state-and-view.md) |
| Stroke style | How does an existing stroke look? | [StrokeStyleRegistry](../app/src/main/java/com/ethran/notable/editor/drawing/StrokeStyleRegistry.kt) |

For example, red and blue ballpens are two presets of the same `Pen.BALLPEN`.
Selection uses the preset ID. A saved stroke carries its own pen, color and size,
so changing or deleting a preset cannot change old ink. Keep legacy
`REDBALLPEN`, `BLUEBALLPEN` and `GREENBALLPEN` readable for old rows and imports.

## Adding a tool

- **Button or action.** Add a stable `ToolbarElementId`, register the element in
  `ToolbarElements.all` and add its `elementNameRes` label in `ToolbarSettings`.
  Use `visibleWhen` for conditions such as requiring a sheet or clipboard content.
  Pass settings into the predicate so it can run in a JVM test.
- **Pen type.** Add the `Pen` value, dry stroke style in `StrokeStyleRegistry`,
  live pen mapping in `penToStroke`, icon in `ToolbarElements.penIcon` and
  entries in `ToolbarPen.BASE_TYPES` and `penNameRes`.
- **Shape.** Extend `Shape` and `ShapeElement.shapes`. The button currently
  toggles Draw and Line. A second shape needs a way to choose between them.

Send actions to `EditorViewModel.onToolbarAction`. Keep popup visibility in
`ToolbarUiState` so [opening a menu blocks drawing](editor-concurrency.md#give-each-fact-one-writer).
The image picker uses `onPickImage` because Compose owns the activity result launcher.

`ToolbarElementsTest` checks registry coverage and `StrokeStyleRegistryTest`
checks that every stroke-producing pen has a style.

## Saved layouts

[ToolbarLayout](../app/src/main/java/com/ethran/notable/editor/ui/toolbar/model/ToolbarLayout.kt)
stores two ordered lists, `scrollable` and `pinned`. Static buttons use stable
names. Presets use `PEN:<id>`. Never reuse a preset ID or renumber a layout by
enum position. Preserve the seed IDs referenced by `ToolbarLayout.DEFAULT`.

On load and import, `validated(pens)` drops unknown names, missing presets,
bare `PEN` and the structural `TOGGLE`. The first occurrence across both lists
wins, except that `DIVIDER` may repeat. If `MENU` is missing, validation appends
it to `pinned` so the user can always reach the menu.

[ToolbarSettings](../app/src/main/java/com/ethran/notable/ui/components/ToolbarSettings.kt)
saves a concrete validated layout with its presets on the first edit. This keeps
buttons from silently disappearing when the user edits the default presets.
Reset restores a null layout and `DEFAULT_PENS`. Hiding a pen keeps the preset.
Hiding a divider removes it. `MENU` cannot be hidden.

The list owns the drag gesture. A detector on each row would restart when
reordering changes the row's index. Keep headers and rows at the same height
so whole-row swaps work across sections without continuous e-ink redraws.

Settings chooses which sizes and colors a preset offers. Tapping the active
pen opens its stroke menu to change the current values. Apply changes to the
preset and editor state synchronously to keep rapid edits in order, then
persist asynchronously. If the active preset disappears, select the first
surviving preset when available.

## Layout files

[ToolbarLayoutFile](../app/src/main/java/com/ethran/notable/editor/ui/toolbar/model/ToolbarLayoutFile.kt)
exports a JSON object with `type: "notable-toolbar-layout"`, `version: 1`,
`layout` and `pens`. Import replaces both layout and presets after confirmation.

Reject malformed JSON, a wrong type or a newer format version. Ignore unknown
keys, keep the first preset for each ID and discard unsupported menu options.
Empty option lists revert to defaults. Report dropped layout entries and
duplicate pens in `droppedCount`. An automatically restored `MENU` must not
offset that count. See `ToolbarLayoutTest` and `ToolbarLayoutFileTest`.
