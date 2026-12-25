package io.github.zapretkvn.android.diagnostics

import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** By hand after the app was killed with a native signal (`kill -SEGV` of its pid as root): the place comes out of the system's own record. `-e kvnCrash 1`. */
class NativeCrashPlaceInstrumentedTest {
    @Test
    fun theLastNativeCrashHasAPlace() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("kvnCrash") == "1")
        val place = AppProcessExitReader.readNativeCrash(InstrumentationRegistry.getInstrumentation().targetContext)
        assertNotNull("the system kept no tombstone for us", place)
        Log.i("CrashPlace", place!!.text + " | " + place.where + " | " + place.sample)
        assertTrue(place.where.isNotEmpty() && "SIG" in place.text)
    }
}
