package me.lvca.alba.app.diagnostics

import io.sentry.Breadcrumb
import io.sentry.Sentry
import io.sentry.SentryLevel
import io.sentry.SpanStatus
import me.lvca.alba.engine.model.BackupTelemetry
import me.lvca.alba.engine.model.FullReadReason
import me.lvca.alba.engine.model.RefreshDiagnostics
import me.lvca.alba.engine.model.RefreshStep
import me.lvca.alba.engine.model.RefreshStepResult
import me.lvca.alba.engine.model.RefreshTrace
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Each library refresh step as its own `alba.gallery.refresh_step` transaction, and each wait Apple asked for, each full
 * read of the library (with its reason) and each page of changes put off as a breadcrumb, sent only while [active]. They
 * carry the step, outcome, counts, durations, a reason and an error class only.
 */
internal class SentryRefreshTracing(private val active: () -> Boolean) : RefreshDiagnostics {
    override fun start(step: RefreshStep): RefreshTrace {
        if (!active()) return RefreshDiagnostics.None.start(step)
        val operation = "alba.${DiagnosticOperation.GALLERY_REFRESH_STEP.wireName}"
        val transaction = Sentry.startTransaction("$operation.${step.id}", operation)
        transaction.setData("step", step.id)
        val finished = AtomicBoolean(false)
        return RefreshTrace { result ->
            if (!finished.compareAndSet(false, true)) return@RefreshTrace
            transaction.setData("outcome", result.outcome)
            transaction.setData("throttle_waits", result.throttleWaits)
            transaction.setData("throttle_wait_ms", result.throttleWaitMillis)
            result.itemCount?.let { transaction.setData("item_count", it) }
            result.error?.let { transaction.setData("error", it) }
            transaction.finish(status(result))
        }
    }

    override fun throttled(step: RefreshStep, attempt: Int, waitMillis: Long) {
        if (!active()) return
        Sentry.addBreadcrumb(
            Breadcrumb().apply {
                category = "alba.gallery.refresh"
                message = "throttled"
                level = SentryLevel.INFO
                setData("step", step.id)
                setData("attempt", attempt)
                setData("wait_ms", waitMillis)
            },
        )
    }

    override fun fullRead(reason: FullReadReason) = breadcrumb("full_read", SentryLevel.WARNING) { setData("reason", reason.id) }

    override fun changesDeferred(attempt: Int) = breadcrumb("changes_deferred", SentryLevel.INFO) { setData("attempt", attempt) }

    private fun breadcrumb(name: String, severity: SentryLevel, data: Breadcrumb.() -> Unit) {
        if (!active()) return
        Sentry.addBreadcrumb(
            Breadcrumb().apply {
                category = "alba.gallery.refresh"
                message = name
                level = severity
                data()
            },
        )
    }

    private fun status(result: RefreshStepResult) = when (result.outcome) {
        BackupTelemetry.SUCCESS -> SpanStatus.OK
        BackupTelemetry.CANCELLED -> SpanStatus.CANCELLED
        else -> SpanStatus.INTERNAL_ERROR
    }
}
