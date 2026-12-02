package me.lvca.alba.app.ui.navigation

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Screen-to-screen navigation's numbers. Its motion comes from the theme's [MotionScheme]; only the gesture-driven
 * transition keeps a fixed timeline, because the back gesture seeks through it by fraction (see [GESTURE_SEEK_LIMIT]).
 */
internal object NavigationMotion {
    /** Shared-axis travel for screens of the same hierarchy. */
    const val SHARED_AXIS_DP = 30

    /** The gesture-driven transition's length, and when the screen being left starts to fade within it. */
    const val GESTURE_MILLIS = 300
    const val GESTURE_EXIT_FADE_DELAY_MILLIS = 200
    const val GESTURE_EXIT_FADE_MILLIS = 100

    /** Material's emphasized easing, for the gesture-driven slide. */
    val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)
}

/** Which way a navigation goes, which picks the Material pattern for it. */
internal enum class NavigationDirection { FORWARD, BACK, LATERAL }

/**
 * Material shared axis X for going into and out of a hierarchy, and fade through for switching between unrelated
 * places such as bottom-navigation destinations.
 *
 * [gesture] is true when the system back gesture drives the transition, whatever the direction: the screen being left
 * then takes its pose from the gesture (see [predictiveBackPose]) and only fades once the gesture commits, while the
 * screen back leads to comes in underneath it.
 */
internal fun navigationTransform(
    direction: NavigationDirection,
    slidePx: Int,
    motion: MotionScheme,
    gesture: Boolean = false,
    reduceMotion: Boolean = false,
): ContentTransform {
    if (reduceMotion) return fadeIn(motion.fastEffectsSpec()).togetherWith(fadeOut(motion.fastEffectsSpec()))
    if (gesture) {
        // The gesture seeks this timeline by fraction, so it keeps fixed durations: the screen being left holds its
        // opacity for the part the finger scrubs and fades only once the gesture commits.
        val slide = tween<IntOffset>(NavigationMotion.GESTURE_MILLIS, easing = NavigationMotion.Emphasized)
        val enter = slideInHorizontally(slide) { -slidePx } +
            fadeIn(tween(NavigationMotion.GESTURE_MILLIS, easing = LinearEasing))
        val exit = fadeOut(tween(NavigationMotion.GESTURE_EXIT_FADE_MILLIS,
            delayMillis = NavigationMotion.GESTURE_EXIT_FADE_DELAY_MILLIS, easing = LinearEasing))
        return (enter togetherWith exit).apply { targetContentZIndex = -1f }
    }
    val slide = motion.defaultSpatialSpec<IntOffset>()
    // The screen being left fades out on the fast effects spring, quicker than the one coming in fades in on the
    // default one, so the two never read as one blended page.
    val incoming = fadeIn(motion.defaultEffectsSpec())
    val outgoing = fadeOut(motion.fastEffectsSpec())
    return when (direction) {
        NavigationDirection.LATERAL -> incoming.togetherWith(outgoing)
        NavigationDirection.FORWARD ->
            (slideInHorizontally(slide) { slidePx } + incoming).togetherWith(slideOutHorizontally(slide) { -slidePx } + outgoing)
        NavigationDirection.BACK -> (slideInHorizontally(slide) { -slidePx } + incoming)
            .togetherWith(slideOutHorizontally(slide) { slidePx } + outgoing)
            .apply { targetContentZIndex = -1f }
    }
}

/**
 * Fade through between destinations, run ahead of the switch itself: the current screen fades out, then the switch
 * happens while nothing shows, then the new screen fades in. The host must neither animate that switch nor show the
 * screen that left again while the new one fades in (see [switched]). The destination [pending] shows as selected at
 * once, so the first frame after a tap already answers it even when the new screen is costly to compose.
 *
 * The fade out runs on the theme's fast effects spring and the fade in on its default one.
 * A tap during the fade continues from the opacity it has reached, so quick taps never flash back to full or blank.
 */
@Stable
internal class FadeThrough<T : Any>(private val scope: CoroutineScope, private val motion: MotionScheme) {
    private val fade = Animatable(1f)
    private var job: Job? = null

    /** The content's opacity. */
    val alpha: Float get() = fade.value

    /** The destination being faded to, before the switch happens; null otherwise. */
    var pending by mutableStateOf<T?>(null)
        private set

    /** True while a switch made here fades in; the screen host must not animate that switch or show the screen left. */
    var switched by mutableStateOf(false)
        private set

    /** Fades from [current] to [next], calling [switch] once the current screen is gone. */
    fun start(current: T, next: T, reduceMotion: Boolean, switch: (T) -> Unit) {
        job?.cancel()
        if (next == current || reduceMotion) {
            // Back to where it was before switching, or switching without motion: no fade out.
            pending = null
            job = scope.launch { if (reduceMotion) fade.snapTo(1f) else fade.animateTo(1f, motion.defaultEffectsSpec()) }
            if (next != current) switch(next)
            return
        }
        pending = next
        job = scope.launch {
            try {
                fade.animateTo(0f, motion.fastEffectsSpec())
                switched = true
                pending = null
                switch(next)
                fade.animateTo(1f, motion.defaultEffectsSpec())
            } finally {
                switched = false
            }
        }
    }
}
