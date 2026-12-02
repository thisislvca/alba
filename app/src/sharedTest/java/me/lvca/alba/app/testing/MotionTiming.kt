package me.lvca.alba.app.testing

import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.VectorizedFiniteAnimationSpec
import androidx.compose.material3.MotionScheme
import me.lvca.alba.app.ui.designsystem.theme.AlbaMotionScheme

/**
 * How long one of Alba's [AlbaMotionScheme] springs takes to take a value from 0 to 1, rounded up to whole
 * milliseconds. Springs have no fixed duration, so a test that runs the clock past an animation asks the spec itself.
 */
internal fun motionMillis(spec: MotionScheme.() -> FiniteAnimationSpec<Float>): Long {
    val vectorized: VectorizedFiniteAnimationSpec<AnimationVector1D> = AlbaMotionScheme.spec().vectorize(Float.VectorConverter)
    val nanos = vectorized.getDurationNanos(AnimationVector1D(0f), AnimationVector1D(1f), AnimationVector1D(0f))
    return (nanos + NANOS_PER_MILLI - 1) / NANOS_PER_MILLI
}

private const val NANOS_PER_MILLI = 1_000_000L
