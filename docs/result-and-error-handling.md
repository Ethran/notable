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

## Batches

When one failed item must not stop the rest, collect errors with
[ErrorAccumulator](../app/src/main/java/com/ethran/notable/utils/ErrorAccumulator.kt):
`add(error)` or `addFrom(result)` per item, then `asResult(value)` returns `Success(value)` if
nothing failed, otherwise an `Error` with every collected error. Use one instance per loop; it is
not thread-safe. See [SyncForceService](../app/src/main/java/com/ethran/notable/sync/SyncForceService.kt).

Report errors to the user through `AppEventBus`; see [snacks](snacks.md).
