package me.lvca.alba.app.testing

import me.lvca.alba.app.AlbaApplication
import me.lvca.alba.app.di.AlbaGraph
import me.lvca.alba.app.fixture.FixtureAccount

/** Alba's application for device tests ([AlbaTestRunner] starts it), on the fixture account rather than Apple. */
class DeviceAlbaApplication : AlbaApplication() {
    /** The account the app runs on: signed out until a test signs it in ([OnboardingRule] does). */
    val fixtureAccount by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { FixtureAccount(this) }

    override fun createGraph() = AlbaGraph(this, diagnostics, fixtureAccount.overrides)
}
