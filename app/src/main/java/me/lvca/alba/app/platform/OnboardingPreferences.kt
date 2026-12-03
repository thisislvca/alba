package me.lvca.alba.app.platform

import android.content.Context
import androidx.core.content.edit

/** Installation-level first run: done once there is an account; independent of Apple accounts and backup consent. */
internal class OnboardingPreferences(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    val completed: Boolean get() = preferences.getBoolean(COMPLETED, false)

    fun complete() {
        preferences.edit { putBoolean(COMPLETED, true) }
    }

    /** Stored on devices; device tests set them directly to start past or at sign-in. */
    companion object {
        // Named before the Alba rename; keep it.
        const val FILE = "mela-onboarding"
        const val COMPLETED = "completed"
    }
}
