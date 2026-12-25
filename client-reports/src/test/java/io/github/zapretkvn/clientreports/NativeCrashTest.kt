package io.github.zapretkvn.clientreports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `native-crash.real.pb`: the tombstone Android 16 wrote when the app was killed with SIGSEGV on the emulator (2026-12-25), cut to the
 * fields this class reads (signal, crashed thread, its frames). The whole file with memory and journal is not kept.
 */
class NativeCrashTest {
    private val real = checkNotNull(javaClass.getResourceAsStream("/native-crash.real.pb")).use { it.readBytes() }

    @Test
    fun `the place comes out of a real tombstone`() {
        val crash = checkNotNull(NativeCrash.parse(real))
        assertEquals("crash:native_crash SIGSEGV SI_USER", crash.text)
        assertEquals("libc.so.__epoll_pwait:0", crash.where.first())
        assertEquals(12, crash.frames.size)
        assertTrue(crash.sample, "libc.so+0xddbea (__epoll_pwait) [fcb82240218d] < libutils.so+0x1707d" in crash.sample)
        assertTrue(AppErrors.isValid(AppError(AppErrors.STEP_CRASH, "crash:native_crash", crash.where)))
        assertFalse("no path of the install", "/data/" in crash.sample)
    }

    @Test
    fun `two libraries are two signatures and a rebuilt library stays one`() {
        fun sig(vararg frames: NativeFrame) = NativeCrash("SIGABRT", "", frames.toList()).let { ErrorSignatures.sig("core", "app", "crash:native_crash", ErrorSignatures.normalize(it.text), it.where) }
        val ours = NativeFrame("libbox.so", 0x12345, "", "aa")
        assertEquals(sig(ours), sig(ours.copy(relPc = 0x99999, buildId = "bb")))
        assertFalse(sig(ours) == sig(ours.copy(module = "libxray.so")))
        assertEquals("repeats of a library without names are one frame", listOf("libbox.so:0"), NativeCrash("", "", listOf(ours, ours.copy(relPc = 1))).where)
    }

    @Test
    fun `anything else is not a tombstone`() {
        assertNull(NativeCrash.parse(ByteArray(0)))
        assertNull(NativeCrash.parse("*** *** Build fingerprint".toByteArray()))
        assertNull("a cut file", NativeCrash.parse(real.copyOf(real.size / 2)))
    }
}
