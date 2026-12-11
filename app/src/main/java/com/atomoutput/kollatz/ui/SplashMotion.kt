package com.atomoutput.kollatz.ui

/**
 * How much motion the splash is allowed to use.
 *
 * The splash used to re-seed its randomness once per frame, so every dropout, dim and
 * blank-a-whole-row decision was retaken about thirty times a second across a screen of
 * high-contrast white-on-black. WCAG 2.3.1 puts the general flash threshold at three per
 * second. There was also no way to skip it, no way to turn it off, and it held the app
 * closed for its full run whether or not the user wanted decoration.
 *
 * Two kinds of movement are separated here, because only one of them is a flash:
 *
 * - **Continuous interpolation** — bars growing, alpha ramping, the fade out. Smooth motion
 *   is not a flash at any frame rate, and it still runs per frame.
 * - **Discrete re-rolls** — a row blanking, a segment dropping out, a fragment switching
 *   on. These are the flashes, and [flashIntervalMs] is the floor on how often they may be
 *   retaken.
 *
 * [forAnimationScale] reads the system's animator duration scale, which is what Android's
 * "Remove animations" accessibility setting drives to zero.
 */
data class SplashMotion(
    /** False when the user has asked for no animation; the splash is then not shown at all. */
    val animated: Boolean,
    /** How long the whole sequence runs. Zero means it does not run. */
    val durationMs: Long,
    /** The shortest gap allowed between two discrete re-rolls. */
    val flashIntervalMs: Long
) {
    /**
     * [ms] taken from the nominal choreography, re-timed to [durationMs].
     *
     * Never returns zero: an animation of zero duration is not a shorter animation, it is
     * an invalid one, and `tween(0)` is a crash rather than an instant transition.
     */
    fun scale(ms: Int): Int =
        if (!animated) 1
        else (ms * durationMs.toFloat() / NOMINAL_DURATION_MS).toInt().coerceAtLeast(1)

    companion object {
        /** WCAG 2.3.1, general flash threshold. */
        const val MAX_FLASHES_PER_SECOND = 3

        /**
         * The floor that threshold implies, rounded up.
         *
         * 1000/3 is 333, and 1000/333 is 3.003 flashes a second — over the limit rather
         * than at it. Dividing the other way is the difference between satisfying the
         * threshold and missing it by a rounding step.
         */
        const val MIN_FLASH_INTERVAL_MS =
            (1000L + MAX_FLASHES_PER_SECOND - 1) / MAX_FLASHES_PER_SECOND

        /** How long the choreography runs when the system asks for normal animation. */
        const val NOMINAL_DURATION_MS = 1600L

        /** No splash: the app opens straight into the workspace. */
        val None = SplashMotion(animated = false, durationMs = 0L, flashIntervalMs = Long.MAX_VALUE)

        /**
         * The motion budget for a system animator duration scale.
         *
         * Zero — which is what the accessibility setting writes — means no splash rather
         * than a fast one, because the review's point is that nothing should delay
         * readiness for decoration alone.
         *
         * Scales above 1 do not lengthen the splash. A user who has slowed their
         * animations down has not asked to wait longer to make a sound, and a device set
         * to 10x would otherwise hold the app shut for sixteen seconds.
         *
         * The flash floor is not scaled in either direction. It is a safety limit, not a
         * preference, and scaling it by 0.5 would put the rate back above the threshold.
         */
        fun forAnimationScale(scale: Float): SplashMotion = when {
            !scale.isFinite() || scale <= 0f -> None
            else -> SplashMotion(
                animated = true,
                durationMs = (NOMINAL_DURATION_MS * scale).toLong()
                    .coerceIn(1L, NOMINAL_DURATION_MS),
                flashIntervalMs = MIN_FLASH_INTERVAL_MS
            )
        }
    }
}
