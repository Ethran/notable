# AppResult and DomainError

Return an [AppResult](../app/src/main/java/com/ethran/notable/utils/AppResult.kt) for
expected failures (network, missing files, database errors) instead of throwing.
It is `Success(data)` or `Error(error)`, where `error` is a `DomainError`.

`DomainError` is a sealed class (`NotFound`, `DatabaseError`, `FileError`, `DrawingError`,
the sync errors, …). Each carries a `userMessage` for the snack and a `recoverable` flag: whether
retrying can help. `DomainError` values combine with `+` into `MultipleErrors`, which is
recoverable only if every error in it is.

## Operations

| Type | Function | Usage |
| :--- | :--- | :--- |
| Chain | `map`, `flatMap`, `mapError` | Transform or sequence operations, or convert the error. |
| Side effect | `onSuccess`, `onError` | Log or trigger UI events without changing the result. |
| Terminal | `fold` | Handle both states. |
| Unwrap | `getOrNull`, `getOrElse` | Access the data. |
| Early exit | `onFailure` | Returns the data, or runs a block that must leave (`return`/`throw`) on error. |

## Unused results

The compiler warns when a result of the app's own functions is dropped
(`-Xreturn-value-checker=full` in `app/build.gradle`), so an `AppResult` can't be lost by
accident. Handle the error, or discard the result on purpose:

- `val _ = call()` at a call site whose result really doesn't matter; say why when it isn't plain.
- `@IgnorableReturnValue` on a function whose result is optional for every caller, such as
  `onError` (it returns the result for chaining) or a function that reports its own failures.
  `onSuccess` is not ignorable: a chain that ends in it would drop the error, so end it with
  `onError`.

A dropped result fails the build, also as the last expression of a lambda. Tests are not checked.

## Batches

When one failed item must not stop the rest, collect errors with
[ErrorAccumulator](../app/src/main/java/com/ethran/notable/utils/ErrorAccumulator.kt):
`add(error)` or `addFrom(result)` per item, then `asResult(value)` returns `Success(value)` if
nothing failed, otherwise an `Error` with every collected error. Use one instance per loop; it is
not thread-safe. See [SyncForceService](../app/src/main/java/com/ethran/notable/sync/SyncForceService.kt).

Report errors to the user through `AppEventBus`; see [snacks](snacks.md).
