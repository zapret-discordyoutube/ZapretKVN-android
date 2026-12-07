package io.github.zapretkvn.clientreports

import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.GZIPInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The diagnostics upload contract on Android: the same short code, address rules and limits as the Windows app and the report intake (2026-12-07). */
class DiagnosticsUploadTest {
    private val id = "3f9ac21b7e04d5a6b7c8d9e0f1a2b3c4"

    @Test
    fun `short code is the first twelve hex in groups of four`() {
        assertEquals("KVN-3F9A-C21B-7E04", DiagnosticsUpload.shortCode(id))
    }

    @Test
    fun `addresses are caught and clock times are not, as the intake checks them`() {
        val addresses = listOf("2001:db8::1", "fe80::1", "2001:db8:0:0:0:0:0:1", "2001:0:0:0:0:0:0:1", "::1", "fe80::1%12", "[2a00:1450:4010:c05::64]:443", "10.20.30.40", "https://example.com/x", "nl-147-45-50-181", "mtg_5_178_109_10", "0.9.30.0")
        val plain = listOf("14:13:09", "2026-12-07T14:13:09Z", "17:38:52.514", "10:52", "12:34:56 cafe", "abc:def", "KVN-3F9A-C21B-7E04", "Kvn.Services.X.Method", "ntdll+0x2b8a4", "io.github.zapretkvn.android.vpn.VpnRuntime.start")
        addresses.forEach { assertTrue(it, DiagnosticsUpload.carriesRaw(it)); assertFalse(it, DiagnosticsUpload.carriesRaw(DiagnosticsUpload.cleanText(it))) }
        plain.forEach { assertFalse(it, DiagnosticsUpload.carriesRaw(it)); assertEquals(it, DiagnosticsUpload.cleanText(it)) }
    }

    @Test
    fun `an automatic trigger sends no log, no address, and only once a day per trigger`() {
        val sent = mutableListOf<JsonObject>(); var clock = 1_796_650_000_000L
        val upload = DiagnosticsUpload({ body -> sent += Json.parseToJsonElement(GZIPInputStream(ByteArrayInputStream(body)).readBytes().toString(Charsets.UTF_8)).jsonObject; Triple(202, "{}", null) },
            { id }, "android", "0.6.96", "stable", File.createTempFile("diag", ".json").also { it.delete() }, now = { clock })
        DiagnosticsUpload.enabled = true
        try {
            val summary = buildJsonObject { put("failures", buildJsonArray { add(buildJsonObject { put("code", "dial 147.45.50.181:443") }) }) }
            assertTrue(upload.sendAutomatic("failures", summary).sent)
            assertEquals("", sent[0]["log"]!!.jsonPrimitive.content); assertFalse(DiagnosticsUpload.carriesRaw(sent[0]["summary"].toString()))
            assertEquals(id, sent[0]["install_id"]!!.jsonPrimitive.content); assertEquals("failures", sent[0]["trigger"]!!.jsonPrimitive.content)
            assertFalse(upload.sendAutomatic("failures", summary).sent)
            assertTrue(upload.sendAutomatic("crash", summary).sent)
            clock += 25 * 60 * 60 * 1000L; assertTrue(upload.sendAutomatic("failures", summary).sent)
        } finally { DiagnosticsUpload.enabled = false }
    }

    @Test
    fun `the budget keeps the newest lines`() {
        val lines = (0 until 120_000).map { "2026-12-07 15:10:04.123 I runtime-log line number $it with the usual words of a core message" }
        val chunks = DiagnosticsUpload.chunks(lines)
        assertTrue(chunks.sumOf { it.toByteArray().size } <= DiagnosticsUpload.MAX_UPLOAD_BYTES)
        assertTrue(chunks.last().endsWith(lines.last() + "\n"))
        chunks.forEach { assertTrue(DiagnosticsUpload.gzip(buildJsonObject { put("log", it) }).size <= DiagnosticsUpload.MAX_PART_GZIP_BYTES) }
    }
}
