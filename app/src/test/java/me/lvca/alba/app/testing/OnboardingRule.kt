package me.lvca.alba.app.testing

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.runBlocking
import me.lvca.alba.app.platform.OnboardingPreferences
import org.junit.rules.ExternalResource
import org.robolectric.shadows.ShadowStatFs

/**
 * Prepares Robolectric's fresh application for Alba: a phone with free space, a test WorkManager, and the first run
 * either completed with the fixture account signed in ([completed]) or starting at sign-in, as on a fresh install.
 * [completed] without [signedIn] is a first run an earlier version finished with no account at all. [demo] selects the
 * demo instead of the account.
 *
 * Robolectric creates a new application, database, files and preferences for every test, so nothing needs restoring.
 */
class OnboardingRule(
    private val completed: Boolean = true,
    private val signedIn: Boolean = completed,
    private val demo: Boolean = false,
) : ExternalResource() {
    override fun before() {
        val context = ApplicationProvider.getApplicationContext<JvmAlbaApplication>()
        // Robolectric reports every volume as full; give the app a roomy phone so caches and previews write.
        ShadowStatFs.registerStats("/", FREE_BLOCKS, FREE_BLOCKS, FREE_BLOCKS)
        // WorkManager is a process-wide singleton; give each test's application its own synchronous instance.
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        check(
            context.getSharedPreferences(OnboardingPreferences.FILE, Context.MODE_PRIVATE).edit()
                .putBoolean(OnboardingPreferences.COMPLETED, completed)
                .putBoolean(OnboardingPreferences.DEMO_SELECTED, demo)
                .commit(),
        )
        if (demo) {
            runBlocking { context.graph.accountManager.selectDemo(true) }
        } else if (signedIn) {
            runBlocking { context.fixtureAccount.signIn(context.graph.accountManager) }
        }
    }

    private companion object {
        /** 64 GB in 4 KB blocks. */
        const val FREE_BLOCKS = 16 * 1024 * 1024
    }
}
