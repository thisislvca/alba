package me.lvca.alba.app

import android.app.Application
import androidx.work.Configuration
import me.lvca.alba.app.di.AlbaGraph
import me.lvca.alba.app.diagnostics.DiagnosticOperation
import me.lvca.alba.app.diagnostics.DiagnosticOutcome
import me.lvca.alba.app.diagnostics.SentryAlbaDiagnostics
import me.lvca.alba.app.work.LegacyWorkerFactory

open class AlbaApplication : Application(), Configuration.Provider {
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            // Keep WorkManager IDs separate from the user-initiated transfer job.
            .setJobSchedulerJobIdRange(10_000, 19_999)
            .setWorkerFactory(LegacyWorkerFactory())
            .build()

    lateinit var diagnostics: SentryAlbaDiagnostics
        private set

    override fun onCreate() {
        super.onCreate()
        diagnostics = SentryAlbaDiagnostics(this)
        diagnostics.initialize()
        diagnostics.start(DiagnosticOperation.APP_INITIALIZED).finish(DiagnosticOutcome.SUCCESS)
    }

    val graph: AlbaGraph by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { createGraph() }

    /** The app's dependencies. Tests and benchmarks run the app on a fake account through [AlbaGraph]'s overrides. */
    protected open fun createGraph(): AlbaGraph = AlbaGraph(this, diagnostics)

    /**
     * Whether the activity reads the window's fold posture, so list-detail panes keep off a foldable's hinge. The JVM
     * tests' application turns it off: the window library's layout tracker stalls Robolectric (see LocalFoldPosture).
     */
    open val readsFoldPosture: Boolean get() = true
}
