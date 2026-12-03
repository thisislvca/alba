package me.lvca.alba.app.testing

import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.work.WorkManager
import me.lvca.alba.app.MainActivity
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * The whole app on Robolectric: [MainActivity] with the real graph (Room, repositories, view model) on the fixture
 * account, signed in to an iCloud library that never reaches Apple. Robolectric gives every test a fresh application, so
 * its database, files and preferences start empty and nothing one test changes reaches another.
 *
 * [onboarded] starts past sign-in with the account signed in, and its library in the repository and on screen before
 * the test's first Compose call ([FixtureCatalogRule]). `false` starts at sign-in as a fresh install does. [onboarded]
 * without [signedIn] is a first run an earlier version finished with no account. [demo] runs the demo instead.
 * A test that passed fails if the app asked Apple for anything the fixture account does not answer.
 */
class AlbaAppRule(
    private val onboarded: Boolean = true,
    private val signedIn: Boolean = onboarded,
    private val demo: Boolean = false,
) : TestRule {
    private val onboarding = OnboardingRule(onboarded, signedIn, demo)

    val compose: AndroidComposeTestRule<ActivityScenarioRule<MainActivity>, MainActivity> = createAndroidComposeRule<MainActivity>()

    val activity: MainActivity get() = compose.activity

    val application: JvmAlbaApplication get() = ApplicationProvider.getApplicationContext()

    fun string(id: Int, vararg args: Any): String = application.getString(id, *args)

    fun recreate() {
        compose.activityRule.scenario.recreate()
        compose.waitForIdle()
    }

    override fun apply(base: Statement, description: Description): Statement {
        val chain = RuleChain.outerRule(onboarding)
        val test = (if (signedIn || demo) chain.around(FixtureCatalogRule(compose)) else chain).around(compose).apply(base, description)
        return object : Statement() {
            override fun evaluate() {
                try {
                    test.evaluate()
                } finally {
                    stopBackgroundWork()
                }
                application.fixtureAccount.transport.verifyNoUnexpectedRequests()
            }
        }
    }

    /**
     * The activity is gone by now and its view model scopes are cancelled, but WorkManager's executors and Room's query
     * threads belong to the application and outlive the test. Left running, they keep reading and writing files and
     * bitmaps while the next test (and the JVM's shutdown) tears the Robolectric environment down. Best effort: a
     * failure here must not hide the test's own.
     */
    private fun stopBackgroundWork() {
        runCatching { WorkManager.getInstance(application).cancelAllWork() }
        runCatching { application.graph.database.close() }
    }
}
