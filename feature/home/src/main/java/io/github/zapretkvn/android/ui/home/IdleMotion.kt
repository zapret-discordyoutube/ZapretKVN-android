package io.github.zapretkvn.android.ui.home

/**
 * The calm loop of the main button (owner 2026-12-21: «лёгкие анимации постоянно, только на главной, пока приложение активно, а не в
 * фоне… лёгкие покачивания, покручивания, по кругу»). At rest (off, connected, error) the button leans towards a point that circles
 * round it once in [PERIOD_MS] and rocks a little to each side twice in that time, forever; a connection in progress has its own
 * faster motion.
 *
 * Why a layer transform: the first version redrew the iridescent fill every frame (turning the colours); measured on the phone
 * (debug build, idle Home, 30 s) that took 0.72 of a core, 11 s of it on the main thread. A tilt and a rock are a transform of the
 * button's layer, which the render thread applies without the picture being drawn again.
 *
 * Where it lives: only inside [PowerOrb], and the orb exists only on the Home screen, so no other screen pays for it. When it runs:
 * only while the window is RESUMED (a paused or stopped activity stops the loop at once, not only the frame clock), never with system
 * animations off, never while a connection is being made. Battery saver does NOT stop it (owner 2026-12-21: «анимации включаем всегда, даже при энергосбережении»). Pure rule, tested in IdleMotionTest.
 */
internal object IdleMotion {
    /** How far the button leans towards the circling point, in degrees. */
    const val TILT_DEGREES = 7f

    /** How far it rocks in the plane of the screen, in degrees (twice per period). */
    const val ROCK_DEGREES = 3f

    /** One round of the lean. */
    const val PERIOD_MS = 9_000

    /**
     * The loop moves in steps this long (10 a second), not on every vsync: a lean of 7 degrees in 9 seconds changes by about half a degree
     * per step, and a modern phone draws 90-120 frames a second, so every frame skipped is work the main and render threads do not do.
     */
    const val FRAME_MILLIS = 100L

    const val FADE_IN_MS = 600
    const val FADE_OUT_MS = 400

    /** The phase (degrees, 0..360) [elapsedMillis] after the loop started from [from]. */
    fun phaseAt(from: Float, elapsedMillis: Long): Float = ((from + 360f * (elapsedMillis % PERIOD_MS) / PERIOD_MS) % 360f)

    fun loops(foreground: Boolean, animationsOff: Boolean, busy: Boolean): Boolean =
        foreground && !animationsOff && !busy
}
