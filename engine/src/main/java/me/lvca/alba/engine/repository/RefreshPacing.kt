package me.lvca.alba.engine.repository

import kotlinx.coroutines.CancellationException
import me.lvca.alba.engine.model.BackupTelemetry
import me.lvca.alba.engine.model.RefreshDiagnostics
import me.lvca.alba.engine.model.RefreshStep
import me.lvca.alba.engine.model.RefreshStepResult
import me.lvca.alba.engine.source.ThrottledFailure

/** The waits Apple asked for during one refresh step, for its diagnostics. */
internal class StepWaits(val step: RefreshStep) {
    var count = 0
    var millis = 0L
}

/**
 * How a library refresh paces itself: it waits and asks again while iCloud asks Alba to slow down, and tells
 * [diagnostics] how long each step took and how long it waited. One refresh runs at a time.
 */
internal class RefreshPacing(private val diagnostics: RefreshDiagnostics, private val pause: suspend (Long) -> Unit) {
    /** The library read's waits while it runs. */
    @Volatile private var libraryWaits: StepWaits? = null

    /** Runs the library read as its step; the waits of every throttled call inside it count toward it. */
    suspend fun <T> library(block: suspend () -> T): T = traced(RefreshStep.LIBRARY) { waits ->
        libraryWaits = waits
        try { block() } finally { libraryWaits = null }
    }

    /** Runs [block] as refresh step [step], telling diagnostics how long it took, how it ended and how long it waited. */
    suspend fun <T> traced(step: RefreshStep, count: (T) -> Int? = { null }, block: suspend (StepWaits) -> T): T {
        val trace = diagnostics.start(step)
        val waits = StepWaits(step)
        fun failed(outcome: String, error: Throwable) =
            trace.finish(RefreshStepResult(outcome, waits.count, waits.millis, error = BackupTelemetry.errorClass(error)))
        val result = try { block(waits) }
        catch (cancelled: CancellationException) { failed(BackupTelemetry.CANCELLED, cancelled); throw cancelled }
        catch (@Suppress("TooGenericExceptionCaught") error: Exception) { failed(BackupTelemetry.FAILED, error); throw error }
        trace.finish(RefreshStepResult(BackupTelemetry.SUCCESS, waits.count, waits.millis, count(result)))
        return result
    }

    /**
     * Runs [block], waiting and trying again while iCloud asks Alba to slow down: as long as it says, or with growing
     * waits when it does not. A wait longer than Alba keeps a refresh open for fails the refresh, so background work
     * can come back later.
     */
    suspend fun <T> throttled(waits: StepWaits? = libraryWaits, block: suspend () -> T): T {
        var attempt = 0
        while (true) {
            val outcome = runCatching { block() }
            val error = outcome.exceptionOrNull() ?: return outcome.getOrThrow()
            attempt++
            val wait = throttleWait(error, attempt) ?: throw error
            waits?.let {
                it.count++
                it.millis += wait
                diagnostics.throttled(it.step, attempt, wait)
            }
            pause(wait)
        }
    }

    /** How long to wait before attempt [attempt] after [error], or null when it is not throttling or waited enough. */
    private fun throttleWait(error: Throwable, attempt: Int): Long? {
        if (error is CancellationException || attempt > MAX_THROTTLE_RETRIES) return null
        val throttle = generateSequence(error) { it.cause }.take(MAX_CAUSE_DEPTH).filterIsInstance<ThrottledFailure>().firstOrNull()
            ?: return null
        val wait = throttle.retryAfterMillis?.coerceAtLeast(MIN_THROTTLE_WAIT_MILLIS)
            ?: (MIN_THROTTLE_WAIT_MILLIS shl (attempt - 1).coerceAtMost(MAX_BACKOFF_SHIFT))
        return wait.takeIf { it <= MAX_THROTTLE_WAIT_MILLIS }
    }

    private companion object {
        const val MAX_CAUSE_DEPTH = 8
        const val MAX_THROTTLE_RETRIES = 5
        const val MIN_THROTTLE_WAIT_MILLIS = 2_000L
        const val MAX_BACKOFF_SHIFT = 5
        const val MAX_THROTTLE_WAIT_MILLIS = 60_000L
    }
}
