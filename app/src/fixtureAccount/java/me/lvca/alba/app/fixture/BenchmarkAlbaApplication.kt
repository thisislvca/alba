package me.lvca.alba.app.fixture

import me.lvca.alba.app.AlbaApplication
import me.lvca.alba.app.di.AlbaGraph
import me.lvca.alba.app.platform.OnboardingPreferences

/**
 * The benchmark and profile builds' application (their manifests name it): first run done and the fixture account
 * signed in, so every launch opens straight on its library.
 *
 * A benchmark of a large library sets the system property [GENERATED_ITEMS_PROPERTY] (`adb shell setprop`) before it
 * starts Alba, and the fixture library then holds that many more photos.
 */
class BenchmarkAlbaApplication : AlbaApplication() {
    override fun onCreate() {
        super.onCreate()
        OnboardingPreferences(this).complete()
    }

    override fun createGraph() = AlbaGraph(this, diagnostics,
        FixtureAccount(this, signedIn = true, generatedItems = generatedItems()).overrides)

    /** The property's value; 0 when it is not set or cannot be read. */
    private fun generatedItems(): Int = runCatching {
        val process = ProcessBuilder("getprop", GENERATED_ITEMS_PROPERTY).redirectErrorStream(true).start()
        process.inputStream.bufferedReader().use { it.readText() }.trim().toIntOrNull()
    }.getOrNull()?.coerceIn(0, MAX_GENERATED_ITEMS) ?: 0

    companion object {
        const val GENERATED_ITEMS_PROPERTY = "debug.alba.fixture.items"
        private const val MAX_GENERATED_ITEMS = 100_000
    }
}
