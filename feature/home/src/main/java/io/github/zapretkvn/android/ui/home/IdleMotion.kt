package io.github.zapretkvn.android.ui.home

/**
 * The calm loop of the main button (owner 2026-12-21: «лёгкие анимации постоянно, только на главной, пока приложение активно, а не в
 * фоне… лёгкие покачивания, покручивания, по кругу»). At rest (off, connected, error) the shape sways a few degrees to one side and
 * the other and its colours turn once round in half a minute, forever; a connection in progress has its own faster motion.
 *
 * Where it lives: only inside [PowerOrb], and the orb exists only on the Home screen, so no other screen pays for it. When it runs:
 * only while the window is RESUMED (a paused or stopped activity stops the loop at once, not only the frame clock), never with system
 * animations off, never in battery saver, never while a connection is being made. Both values are read in the draw phase only: no
 * recomposition, one 120-point path rebuilt per frame. Pure rule, tested in IdleMotionTest.
 */
internal object IdleMotion {
    /** How far the shape leans to each side, in degrees. */
    const val SWAY_DEGREES = 5f

    /** One lean from one side to the other. */
    const val SWAY_HALF_PERIOD_MS = 3_200

    /** One full turn of the colours. */
    const val DRIFT_TURN_MS = 28_000

    fun loops(foreground: Boolean, animationsOff: Boolean, powerSave: Boolean, busy: Boolean): Boolean =
        foreground && !animationsOff && !powerSave && !busy
}
