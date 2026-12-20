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
    fun the_motion_is_slow_and_small() {
        assertTrue(IdleMotion.SWAY_DEGREES in 2f..8f)
        assertTrue(IdleMotion.SWAY_HALF_PERIOD_MS >= 2_000)
        assertTrue(IdleMotion.DRIFT_TURN_MS >= 20_000)
    }
}
