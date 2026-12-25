package io.github.zapretkvn.android.diagnostics

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The gated [SecretRedactor.redactInline] must give exactly what the plain chain of passes gives. The forms below carry fake secrets of every
 * kind the patterns know; with `KVN_REAL_LOG_DIR` set (a folder of unpacked runtime-log segments, never committed: it holds addresses) every
 * line of a real phone log is compared too, and the run says so.
 */
class SecretRedactorGateTest {
    private val forms = listOf(
        "dns: lookup domain v1.example.invalid",
        "inbound/tun[tun-in]: inbound connection from 10.0.0.2:51234",
        "vless://11111111-2222-3333-4444-555555555555@host.invalid:443?security=reality&pbk=AAAA&sid=ab#name",
        "uuid=11111111-2222-3333-4444-555555555555 started",
        "id 11111111-2222-3333-4444-555555555555 is up",
        "Authorization: Bearer abc.def-ghi_jkl==",
        "request with bearer abc123 token",
        "password=hunter2&x=1",
        "{\"password\":\"hunter2\",\"server\":\"a\"}",
        "private_key = abcdef",
        "short-id: 0123abcd",
        "-----BEGIN PRIVATE KEY-----\nabc\n-----END PRIVATE KEY-----",
        "ping 34 ms, check ok, echo, keyboard",
        "pin-sha256=abc certificate_path=/x/y",
        "xray: [Warning] common/errors: The feature gRPC transport is deprecated",
        "netmap: self: [abcde] auth=machine u=user.name@example.com [100.64.0.7/32]",
        "at Lcom.example.Foo@1a2b3c",
        "",
    )

    @Test
    fun `gated and plain chains agree on every form`() {
        forms.forEach { assertEquals(it, SecretRedactor.redactInlineUngated(it), SecretRedactor.redactInline(it)) }
    }

    @Test
    fun `the account of Tailscale does not stay in the journal`() {
        assertEquals("netmap: self: [abcde] u=${SecretRedactor.MASK} [100.64.0.7/32]", SecretRedactor.redactInline("netmap: self: [abcde] u=user.name@example.com [100.64.0.7/32]"))
    }

    @Test
    fun `gated and plain chains agree on every line of a real log when one is given`() {
        val dir = System.getenv("KVN_REAL_LOG_DIR")?.let(::File)?.takeIf { it.isDirectory } ?: return
        var lines = 0
        dir.listFiles { f -> f.name.endsWith(".zkvn") }!!.sorted().forEach { f ->
            f.useLines { seq -> seq.forEach { line -> assertEquals(line, SecretRedactor.redactInlineUngated(line), SecretRedactor.redactInline(line)); lines++ } }
        }
        assertTrue(lines > 0)
        // cost on the same lines, plain chain vs gated chain (second pass of each, after warm-up)
        val all = dir.listFiles { f -> f.name.endsWith(".zkvn") }!!.sorted().flatMap { it.readLines() }.take(200_000)
        repeat(2) { round ->
            val a = System.nanoTime(); all.forEach { SecretRedactor.redactInlineUngated(it) }; val b = System.nanoTime(); all.forEach { SecretRedactor.redactInline(it) }; val c = System.nanoTime()
            if (round == 1) println("SecretRedactorGateTest: " + lines + " real log lines compared; " + all.size + " lines: plain " + (b - a) / 1_000_000 + " ms, gated " + (c - b) / 1_000_000 + " ms")
        }
    }
}
