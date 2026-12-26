package io.github.zapretkvn.clientreports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Both texts are real, written by the Go runtime when the browser transport of the core (before patch 0062) ended the process on Linux on
 * 2026-12-26: `go-panic.real.txt` after a refused redirect, through the same crash output the core uses, `go-sigsegv.real.txt` after a canceled request.
 */
class GoPanicTest {
    private fun real(name: String) = checkNotNull(javaClass.getResourceAsStream("/$name")).use { it.readBytes() }.toString(Charsets.UTF_8)

    @Test
    fun `the reason and the place come out of a real panic`() {
        val panic = checkNotNull(GoPanic.parse(real("go-panic.real.txt")))
        assertEquals("crash:go panic: sync: negative WaitGroup counter", panic.text)
        assertEquals("cronet-go.urlResponse.close:0", panic.where.first())
        assertEquals(GoFrame("sync.WaitGroup.Add", "waitgroup.go:118", false), panic.frames.first())
        assertTrue(panic.sample, "cronet-go.urlResponse.close transport.go:267 < cronet-go.urlResponse.OnCanceled transport.go:250" in panic.sample)
        assertFalse("no argument and no path of the build", "0x" in panic.sample || "/root" in panic.sample)
        assertFalse("another goroutine is not read", "testing" in panic.sample)
        assertTrue(AppErrors.isValid(AppError(AppErrors.STEP_CRASH, "crash:native_crash", panic.where)))
    }

    @Test
    fun `a signal inside native code is told apart from a panic`() {
        val signal = checkNotNull(GoPanic.parse(real("go-sigsegv.real.txt")))
        assertEquals("crash:go SIGSEGV: segmentation violation", signal.text)
        assertEquals("cronet-go._Cfunc_Cronet_UrlResponseInfo_http_status_text_get:0", signal.where.first())
        assertFalse(signal.where.any { "runtime" in it })
    }

    @Test
    fun `an address in the reason does not leave the device`() {
        val named = real("go-panic.real.txt").replace("sync: negative WaitGroup counter", "dial tcp 203.0.113.7:443: key.example.org refused")
        val panic = checkNotNull(GoPanic.parse(named))
        assertFalse(panic.sample, "203.0" in panic.sample || "example" in panic.sample)
    }

    @Test
    fun `an empty or another file is no panic`() {
        assertNull(GoPanic.parse(""))
        assertNull(GoPanic.parse("INFO started"))
    }
}
