package io.github.zapretkvn.android.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IdleMotionTest {
    @Test
    fun the_loop_runs_only_in_the_foreground_with_animations_on_outside_battery_saver_and_while_not_connecting() {
        assertTrue(IdleMotion.loops(foreground = true, animationsOff = false, powerSave = false, busy = false))
        assertFalse("in the background", IdleMotion.loops(foreground = false, animationsOff = false, powerSave = false, busy = false))
        assertFalse("system animations off", IdleMotion.loops(foreground = true, animationsOff = true, powerSave = false, busy = false))
        assertFalse("battery saver", IdleMotion.loops(foreground = true, animationsOff = false, powerSave = true, busy = false))
        assertFalse("connecting has its own motion", IdleMotion.loops(foreground = true, animationsOff = false, powerSave = false, busy = true))
    }

    @Test
    fun every_combination_other_than_the_calm_one_is_still() {
        var running = 0
        for (mask in 0 until 16) {
            if (IdleMotion.loops(mask and 1 != 0, mask and 2 != 0, mask and 4 != 0, mask and 8 != 0)) running++
        }
        assertEquals(1, running)
    }

    @Test
    fun the_phase_goes_round_once_per_period_and_continues_from_where_it_stopped() {
        assertEquals(0f, IdleMotion.phaseAt(0f, 0), 0.001f)
        assertEquals(180f, IdleMotion.phaseAt(0f, IdleMotion.PERIOD_MS / 2L), 0.001f)
        assertEquals(0f, IdleMotion.phaseAt(0f, IdleMotion.PERIOD_MS.toLong()), 0.001f)
        assertEquals(90f, IdleMotion.phaseAt(270f, IdleMotion.PERIOD_MS / 2L), 0.001f)
        // A step of the loop moves the lean by well under a degree, so 20 steps a second look continuous.
        val step = IdleMotion.phaseAt(0f, IdleMotion.FRAME_MILLIS) - IdleMotion.phaseAt(0f, 0)
        assertTrue(step * (IdleMotion.TILT_DEGREES / 360f) * 6.3f < 1f)
    }

    @Test
    fun the_motion_is_slow_and_small() {
        assertTrue(IdleMotion.TILT_DEGREES in 3f..10f)
        assertTrue(IdleMotion.ROCK_DEGREES in 1f..5f)
        assertTrue(IdleMotion.PERIOD_MS >= 6_000)
    }
}
