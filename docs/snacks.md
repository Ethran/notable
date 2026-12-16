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
- Show progress in `text` (e.g. `3/10`) or use custom `content` with `text = null`.
  `SnackItem` ignores `SnackConf.progress`.
- For long operations, reuse one `id` and set `duration = null`. Updating the text alone
  leaves the 60-second default timer running. Remove or replace the snack when the operation ends.
- In loops, emit compact events, not one per item.
