# Snacks (snackbars)

| Caller | Use |
| --- | --- |
| Domain or data code (savers, engines, sync, receiver) | Publish an `AppEvent` to `AppEventBus` (`data/events/`). Never build a `SnackConf` there. |
| ViewModels and app services | Inject `SnackDispatcher` and call `showOrUpdateSnack` / `removeSnack`. |
| Feedback local to one screen | `LocalSnackContext.current` and `SnackState.displaySnack`, or `runWithSnack` around an operation. |

`AppEventUiBridge` handles each `AppEvent` by showing, updating or removing a snack through
`SnackDispatcher`. Add a case there for each new `AppEvent` type.

For completed WorkManager sync runs, `SyncWorkUiBridge` emits a `SnackEvent`.
`MainActivity` resolves the message, builds a `SnackConf` and calls `SnackDispatcher`.

- Events say what happened, not how to show it.
- Showing a snack with an existing `id` updates it in place. Use one `id` for progress
  (`progress` 0..1) of a long operation.
- In loops, emit compact events, not one per item.
