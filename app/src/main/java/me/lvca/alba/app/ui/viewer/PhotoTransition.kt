package me.lvca.alba.app.ui.viewer

import android.provider.Settings
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

@Composable
internal fun reduceGalleryMotion(): Boolean {
    val context = LocalContext.current
    return Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
}

internal data class PhotoTransitionScope(
    val shared: SharedTransitionScope,
    val visibility: AnimatedVisibilityScope,
    val active: Boolean,
    val returningMediaId: String? = null,
)

internal val LocalPhotoTransition = staticCompositionLocalOf<PhotoTransitionScope?> { null }

/** Only the image travels above the screen crossfade; toolbars and tile badges stay in place. */
@Composable
internal fun Modifier.sharedPhoto(id: String?): Modifier {
    val scope = LocalPhotoTransition.current ?: return this
    if (id == null) return this
    val reduceMotion = reduceGalleryMotion()
    val motion = MaterialTheme.motionScheme
    return with(scope.shared) {
        sharedElement(
            rememberSharedContentState("photo-$id"),
            animatedVisibilityScope = scope.visibility,
            boundsTransform = { _, _ -> if (reduceMotion) snap() else motion.fastSpatialSpec() },
        )
    }
}

@Composable
internal fun Modifier.photoChrome(): Modifier {
    val scope = LocalPhotoTransition.current ?: return this
    // The chrome fades alongside the geometry, with no delay; with reduced motion this cross-fade is all that moves.
    val fade = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    return with(scope.visibility) {
        animateEnterExit(enter = fadeIn(fade), exit = fadeOut(fade))
    }
}
