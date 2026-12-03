package me.lvca.alba.app.fixture

import me.lvca.alba.app.AlbaApplication
import me.lvca.alba.app.di.AlbaGraph
import me.lvca.alba.app.platform.OnboardingPreferences

/**
 * The benchmark and profile builds' application (their manifests name it): first run done and the fixture account
 * signed in, so every launch opens straight on its library.
 */
class BenchmarkAlbaApplication : AlbaApplication() {
    override fun onCreate() {
        super.onCreate()
        OnboardingPreferences(this).complete()
    }

    override fun createGraph() = AlbaGraph(this, diagnostics, FixtureAccount(this, signedIn = true).overrides)
}
