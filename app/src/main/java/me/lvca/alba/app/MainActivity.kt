package me.lvca.alba.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.material3.adaptive.Posture
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import me.lvca.alba.app.intake.IncomingSession
import me.lvca.alba.app.platform.OnboardingPreferences
import me.lvca.alba.app.ui.account.ProfilePage
import me.lvca.alba.app.ui.adaptive.FoldPosture
import me.lvca.alba.app.ui.adaptive.LocalFoldPosture
import me.lvca.alba.app.work.EXTRA_OPEN_BACKUP

/** Reads what the launching or new intent asks for, keeps it across recreation, and shows [AlbaRoot]. */
class MainActivity : ComponentActivity() {
    private val viewModel by viewModels<AlbaViewModel> { AlbaViewModel.Factory(this) }
    private var incoming by mutableStateOf(IncomingSession.None)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (openBackupFrom(intent)) return
        incoming = IncomingSession.from(intent)
    }

    /** A backup notification opens the Backup page; the extra is consumed so recreation does not reopen it. */
    private fun openBackupFrom(intent: Intent): Boolean {
        if (!intent.getBooleanExtra(EXTRA_OPEN_BACKUP, false)) return false
        intent.removeExtra(EXTRA_OPEN_BACKUP)
        viewModel.account.openAccount(ProfilePage.BACKUP)
        return true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        incoming.save(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Swaps Theme.Alba.Starting for Theme.Alba; on Android 11 the library draws the same splash the system draws on 12+.
        installSplashScreen()
        super.onCreate(savedInstanceState)
        incoming = IncomingSession.restore(savedInstanceState) ?: IncomingSession.from(intent)
        if (savedInstanceState == null) openBackupFrom(intent)
        enableEdgeToEdge()
        val onboarding = OnboardingPreferences(this)
        val app = application as AlbaApplication
        val appearance = app.graph.appearance
        val fold = if (app.readsFoldPosture) FoldPosture.Window else FoldPosture.Fixed(Posture())
        if (BuildConfig.BENCHMARK_MODE) { onboarding.complete(); onboarding.enabled = true }
        setContent {
            CompositionLocalProvider(LocalFoldPosture provides fold) {
                AlbaRoot(viewModel, onboarding, appearance, incoming, onIncomingChange = { incoming = it })
            }
        }
    }
}
