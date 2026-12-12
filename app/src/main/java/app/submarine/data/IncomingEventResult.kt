package app.submarine.data

sealed interface IncomingEventResult {
    val acknowledgment: String? get() = null

    data class Applied(override val acknowledgment: String) : IncomingEventResult
    data class Duplicate(override val acknowledgment: String) : IncomingEventResult
    data object ProfileOnly : IncomingEventResult
    data object RetryLater : IncomingEventResult
    data object IdentityConflict : IncomingEventResult
}
