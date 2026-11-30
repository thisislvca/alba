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

    object None : RefreshDiagnostics {
        override fun start(step: RefreshStep) = RefreshTrace { }
        override fun throttled(step: RefreshStep, attempt: Int, waitMillis: Long) = Unit
    }
}
