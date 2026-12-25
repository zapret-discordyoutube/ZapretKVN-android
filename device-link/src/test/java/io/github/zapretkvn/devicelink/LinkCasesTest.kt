package io.github.zapretkvn.devicelink

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rules against shared/device-link-cases.json (its sums come from Python), the same file the Windows module is held to. */
class LinkCasesTest {
    private val cases = Json.parseToJsonElement(
        generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "shared/device-link-cases.json") }.first(File::isFile).readText(),
    ).jsonObject

    private fun each(name: String, check: (JsonObject) -> Unit) {
        val list = cases.getValue(name).jsonArray
        assertTrue(list.isNotEmpty())
        list.forEach { check(it.jsonObject) }
    }

    @Test
    fun theSumsAreTheSharedOnes() {
        each("codes") {
            assertEquals(it.text("commit"), LinkCode.commit(it.text("caller_nonce")!!))
            assertEquals(it.text("digits"), LinkCode.digits(it.text("caller")!!, it.text("listener")!!, it.text("caller_nonce")!!, it.text("listener_nonce")!!))
        }
        each("proofs") { assertEquals(it.text("proof"), LinkCode.qrProof(it.text("secret")!!, it.text("caller")!!, it.text("listener")!!)) }
        each("rights") { assertEquals(it.toString(), it.text("refusal"), LinkRights.refusal(it.text("method")!!, it.flag("paired"), it.flag("allow"))) }
        each("home") { assertEquals(it.toString(), it.flag("home"), LinkDiscovery.isHomeAddress(it.text("address")!!)) }
        each("names") { assertEquals(it.text("shown"), LinkProtocol.cleanName(it.text("given"))) }
        assertFalse("a name is never resolved", LinkDiscovery.isHomeAddress("localhost"))
    }

    @Test
    fun aDeviceInTheMiddleGivesOtherDigitsAndCannotChangeItsNumber() {
        val (pcId, phoneId, middle) = listOf("1", "2", "3").map { it.repeat(64) }
        val phone = LinkPairing(true, phoneId, middle)
        val pc = LinkPairing(false, pcId, middle)
        val toPhone = LinkPairing(false, middle, phoneId)
        val toPc = LinkPairing(true, middle, pcId)
        toPhone.handle(phone.handle(toPhone.handle(phone.start())!!)!!)
        pc.handle(toPc.handle(pc.handle(toPc.start())!!)!!)
        assertEquals(PairingStatus.Compare, phone.status)
        assertEquals(PairingStatus.Compare, pc.status)
        assertNotEquals(phone.digits, pc.digits)

        val honest = LinkPairing(false, pcId, middle)
        honest.handle(message("pair.start", "commit" to JsonPrimitive(LinkCode.commit(LinkCode.newNonce()))))
        assertEquals("pair.no", honest.handle(message("pair.reveal", "nonce" to JsonPrimitive(LinkCode.newNonce())))!!.text("t"))
        assertEquals(PairingStatus.Failed, honest.status)
        val early = LinkPairing(false, pcId, middle)
        early.handle(message("pair.yes"))
        assertEquals(PairingStatus.Failed, early.status)
    }

    /** Real check 2026-12-25: the PC refuses an old code with the same frame as a person does, the phone said «отказались». */
    @Test
    fun aRefusedCodeIsSaidToBeOld() {
        val byCode = LinkPairing(true, "1".repeat(64), "2".repeat(64))
        byCode.start("0123456789abcdef".repeat(2))
        byCode.handle(message("pair.no"))
        assertTrue(byCode.why, "устарел" in byCode.why)
        val byDigits = LinkPairing(true, "1".repeat(64), "2".repeat(64))
        byDigits.start()
        byDigits.handle(message("pair.no"))
        assertTrue(byDigits.why, "отказались" in byDigits.why)
    }

    @Test
    fun theInviteOfThePc() {
        val id = "ab".repeat(32)
        val secret = "0123456789abcdef".repeat(2)
        val invite = LinkInvite.parse("kvnlink://pair?id=$id&s=$secret&p=47814&a=192.168.1.2,192.168.137.1,8.8.8.8&n=%D0%9F%D0%9A+1")
        assertNotNull(invite)
        assertEquals(LinkInvite(id, secret, 47814, listOf("192.168.1.2", "192.168.137.1"), "ПК+1"), invite)
        assertNull(LinkInvite.parse("socks5://a:b@192.168.1.2:1392#PC"))
        assertNull(LinkInvite.parse("kvnlink://pair?id=$id&s=$secret&p=47814&a=8.8.8.8&n=x"))
    }
}
