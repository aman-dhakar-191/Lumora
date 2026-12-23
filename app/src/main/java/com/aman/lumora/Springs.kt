package com.aman.lumora

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring

/**
 * The springs Sonique uses (the design system's values), so the two apps move alike.
 * [threshold] is how close counts as arrived, in the units being animated: small enough to
 * keep the little overshoot, large enough not to wait on movement nobody can see.
 */
object Springs {
    /** A photo or album growing out of its card and back: a soft landing with a slight bounce. */
    fun slow(threshold: Float): SpringSpec<Float> = spring(dampingRatio = 0.8f, stiffness = 200f, visibilityThreshold = threshold)

    /** A drag let go without closing. */
    fun default(threshold: Float): SpringSpec<Float> = spring(dampingRatio = 0.8f, stiffness = 380f, visibilityThreshold = threshold)
}
