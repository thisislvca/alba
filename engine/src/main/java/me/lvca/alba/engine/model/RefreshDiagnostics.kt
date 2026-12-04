package me.lvca.alba.engine.model

/** A timed step of a library refresh. Its [id] is what diagnostics see; keep the ids. */
enum class RefreshStep(val id: String) {
    LIBRARY("library"),
    RECENTLY_DELETED("recently_deleted"),
    HIDDEN("hidden"),
    ALBUMS("albums"),
    PUBLISH("publish"),
    SHARED_ALBUMS("shared_albums"),
    PUBLISH_SHARED("publish_shared"),
}

/** How a refresh step ended: its outcome, how long Apple made it wait, and how many items it read when that is known. */
data class RefreshStepResult(
    val outcome: String,
    val throttleWaits: Int = 0,
    val throttleWaitMillis: Long = 0,
    val itemCount: Int? = null,
    /** The error's class name, never its message. */
    val error: String? = null,
)

/** Why a refresh read the whole library again instead of the changes since the last one. Its [id] is what diagnostics see. */
enum class FullReadReason(val id: String) {
    /** No saved change token: a first read, or one after a read that ended without a token. */
    NO_CHANGE_TOKEN("no_change_token"),

    /** iCloud no longer accepts the saved change token. */
    TOKEN_RESET("token_reset"),

    /** iCloud stopped accepting the token captured when a full read began, so the read starts over. */
    TOKEN_RESET_DURING_READ("token_reset_during_read"),

    /** The same page of changes could not be read several refreshes in a row. */
    CHANGES_UNREADABLE("changes_unreadable"),
}

/** A refresh step being timed; [finish] once. */
fun interface RefreshTrace {
    fun finish(result: RefreshStepResult)
}

/**
 * Where a library refresh reports how long each step took and each wait Apple asked for. The app sends them to Sentry
 * only while the user allows diagnostics; the engine never calls Sentry itself. Nothing here names a photo or an account.
 */
interface RefreshDiagnostics {
    fun start(step: RefreshStep): RefreshTrace

    /** Apple asked Alba to slow down during [step]: it waits [waitMillis] before attempt [attempt]. */
    fun throttled(step: RefreshStep, attempt: Int, waitMillis: Long)

    /** The refresh reads the whole library again, for [reason]. */
    fun fullRead(reason: FullReadReason) = Unit

    /** A page of changes could not be read in full; the refresh keeps the token from before it. [attempt] counts from 1. */
    fun changesDeferred(attempt: Int) = Unit

    object None : RefreshDiagnostics {
        override fun start(step: RefreshStep) = RefreshTrace { }
        override fun throttled(step: RefreshStep, attempt: Int, waitMillis: Long) = Unit
    }
}
