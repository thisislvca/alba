package me.lvca.alba.app.testing

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.lvca.alba.app.platform.OnboardingPreferences
import org.junit.rules.ExternalResource

/**
 * Starts past sign-in with the fixture account signed in ([completed]), or at sign-in as a fresh install does. [demo]
 * selects the demo instead of the account.
 *
 * Nothing is restored afterwards: the test orchestrator clears the app's data before every test (`clearPackageData`
 * in the build's device-test conventions), so no test sees another's preferences.
 */
class OnboardingRule(private val completed: Boolean = true, private val demo: Boolean = false) : ExternalResource() {
    override fun before() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as DeviceAlbaApplication
        check(
            app.getSharedPreferences(OnboardingPreferences.FILE, Context.MODE_PRIVATE).edit()
                .putBoolean(OnboardingPreferences.COMPLETED, completed)
                .putBoolean(OnboardingPreferences.DEMO_SELECTED, demo)
                .commit(),
        )
        if (demo) {
            runBlocking { app.graph.accountManager.selectDemo(true) }
        } else if (completed) {
            runBlocking { app.fixtureAccount.signIn(app.graph.accountManager) }
        }
    }
}
