package io.github.zapretkvn.android.vpn

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.nekohasekai.libbox.Libbox
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** The pinned libbox exports `serverFamily` (core patch 0036) and answers 0 for a name nothing connected to. */
@RunWith(AndroidJUnit4::class)
class ServerFamilyBindingInstrumentedTest {
    @Test
    fun anUnknownServerHasNoFamily() {
        assertEquals(0, Libbox.serverFamily("never-connected.invalid"))
        assertEquals(0, Libbox.serverFamily(""))
        assertEquals(0, Libbox.serverFamily("Never-Connected.Invalid."))
    }
}
