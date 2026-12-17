package com.ethran.notable.utils

/**
 * Lightweight functional result type.
 * Success carries data, Error carries a typed domain error.
 */
sealed interface AppResult<out D, out E : DomainError> {
    data class Success<out D>(val data: D) : AppResult<D, Nothing>
    data class Error<out E : DomainError>(val error: E) : AppResult<Nothing, E>
}

/**
 * Marker contract for typed domain errors handled by app layers.
 */
interface DomainErrorInterface {
    val userMessage: String
    val recoverable: Boolean
        get() = true

    val showErrorMessage: Boolean
        get() = true

    fun extendMessage(message: String): String {
        return if (message.isNotBlank())
            "$userMessage. $message"
        else
            userMessage
    }
}


sealed class DomainError(
    override val userMessage: String,
    override val recoverable: Boolean = true,
) : DomainErrorInterface {

    data class NotFound(val resource: String) : DomainError("$resource was not found.")

    data class UnexpectedState(
        val message: String,
        override val recoverable: Boolean = true
    ) : DomainError(message, recoverable)

    data class NetworkError(val message: String) : DomainError(message)

    data class DatabaseError(val message: String) : DomainError(message)

    data class FileError(val message: String) : DomainError(message)

    data class DrawingError(val message: String) : DomainError(message)

    // Sync Errors
    data object SyncAuthError : DomainError("Authentication failed. Please check your credentials.")
    data object SyncConfigError : DomainError("Sync is not configured correctly.")
    data class SyncClockSkew(val seconds: Long) :
        DomainError("Clock skew detected: ${seconds}s. Please check your device time.")

    data object SyncWifiRequired : DomainError("WiFi connection required for sync.")
    data object SyncInProgress : DomainError("Sync already in progress.")
    data object SyncConflict : DomainError("Conflict detected during sync.")

    /**
     * A conflict cannot be resolved while sync is restricted to one direction: resolving a conflict
     * has to move a version against that direction (e.g. "keep mine" uploads while download-only), so
     * we refuse instead of silently violating the mode. The notebook keeps its CONFLICT badge until
     * the user switches back to two-way sync and resolves it.
     */
    data object SyncDirectionalConflict :
        DomainError("Switch to two-way sync to resolve conflicts — upload-only and download-only can't move both versions.")

    /**
     * A resource was not found on the server (HTTP 404) — a *permanent* absence, as opposed to a
     * transient [NetworkError]. Lets callers treat missing media as skippable instead of retrying it
     * forever. Not recoverable (retrying a 404 won't help).
     */
    data class RemoteMissing(val path: String) :
        DomainError("Not found on server: $path", recoverable = false)

    data class SyncError(
        val message: String,
        override val recoverable: Boolean = true
    ) : DomainError(message, recoverable)


    data class MultipleErrors(val errors: List<DomainError>) : DomainError(
        userMessage = errors.joinToString(separator = "\n") { "• ${it.userMessage}" },
        // Recoverable only if every member is: a batch that contains a permanent failure (e.g. a
        // corrupt page that will never parse) can never fully succeed, so retrying it is pointless.
        recoverable = errors.all { it.recoverable }
    )
}

/**
 * Extension to cleanly combine two DomainErrors using the `+` operator.
 * Usage: val combined = error1 + error2
 */
operator fun DomainError.plus(other: DomainError): DomainError.MultipleErrors {
    val leftList = (this as? DomainError.MultipleErrors)?.errors ?: listOf(this)
    val rightList = (other as? DomainError.MultipleErrors)?.errors ?: listOf(other)
    return DomainError.MultipleErrors(leftList + rightList)
}

inline fun <D, E : DomainError, R> AppResult<D, E>.fold(
    onSuccess: (D) -> R, onError: (E) -> R
): R = when (this) {
    is AppResult.Success -> onSuccess(data)
    is AppResult.Error -> onError(error)
}

inline fun <D, E : DomainError, T> AppResult<D, E>.map(
    transform: (D) -> T
): AppResult<T, E> = when (this) {
    is AppResult.Success -> AppResult.Success(transform(data))
    is AppResult.Error -> this
}

inline fun <D, E : DomainError, T> AppResult<D, E>.flatMap(
    transform: (D) -> AppResult<T, E>
): AppResult<T, E> = when (this) {
    is AppResult.Success -> transform(data)
    is AppResult.Error -> this
}

inline fun <D, E : DomainError, F : DomainError> AppResult<D, E>.mapError(
    transform: (E) -> F
): AppResult<D, F> = when (this) {
    is AppResult.Success -> this
    is AppResult.Error -> AppResult.Error(transform(error))
}

/**
 * Runs [action] on success. Returns this result, to chain more calls. Not ignorable, unlike
 * [onError]: dropping it would drop the error.
 */
inline fun <D, E : DomainError> AppResult<D, E>.onSuccess(
    action: (D) -> Unit
): AppResult<D, E> {
    if (this is AppResult.Success) action(data)
    return this
}

/** Runs [action] on error. Returns this result, to chain more calls; it may be ignored. */
@IgnorableReturnValue
inline fun <D, E : DomainError> AppResult<D, E>.onError(
    action: (E) -> Unit
): AppResult<D, E> {
    if (this is AppResult.Error) action(error)
    return this
}

inline fun <D, E : DomainError> AppResult<D, E>.getOrElse(defaultValue: (E) -> D): D = when (this) {
    is AppResult.Success -> data
    is AppResult.Error -> defaultValue(error)
}

fun <D, E : DomainError> AppResult<D, E>.getOrNull(): D? = when (this) {
    is AppResult.Success -> data
    is AppResult.Error -> null
}


/**
 * Returns data [D] on success, or executes [action] and interrupts the flow (Nothing) on error.
 */
inline fun <D, E : DomainError> AppResult<D, E>.onFailure(action: (E) -> Nothing): D {
    return when (this) {
        is AppResult.Success -> data
        is AppResult.Error -> action(error)
    }
}
