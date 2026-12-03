package me.lvca.alba.app.testing

import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import me.lvca.alba.app.MainActivity
import me.lvca.alba.app.di.AlbaGraph
import me.lvca.alba.app.fixture.FixtureAccount
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * The whole app on a device: [MainActivity] with the real graph on the fixture account, like the JVM tests' rule of
 * the same name.
 *
 * [onboarded] starts past sign-in with the account signed in, and its library in the repository and on screen before
 * the test's first Compose call ([FixtureCatalogRule]). `false` starts at sign-in as a fresh install does.
 * A failing test saves a screenshot and its semantics tree ([FailureCapture]). A test that passed fails if the app
 * asked Apple for anything the fixture account does not answer.
 */
class AlbaAppRule(private val onboarded: Boolean = true) : TestRule {
    val compose: AndroidComposeTestRule<ActivityScenarioRule<MainActivity>, MainActivity> = createAndroidComposeRule<MainActivity>()

    val activity: MainActivity get() = compose.activity

    private val application: DeviceAlbaApplication get() = ApplicationProvider.getApplicationContext()

    val graph: AlbaGraph get() = application.graph

    val fixtureAccount: FixtureAccount get() = application.fixtureAccount

    override fun apply(base: Statement, description: Description): Statement {
        val chain = RuleChain.outerRule(OnboardingRule(onboarded))
        val test = (if (onboarded) chain.around(FixtureCatalogRule(compose)) else chain)
            .around(compose)
            .around(FailureCapture { compose })
            .apply(base, description)
        return object : Statement() {
            override fun evaluate() {
                test.evaluate()
                fixtureAccount.transport.verifyNoUnexpectedRequests()
            }
        }
    }
}
