package io.github.zapretkvn.networkbootstrap

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Real captures: a DoH POST to a public resolver for the A and AAAA records of a public name (resources/doh). */
class DnsAnswerCacheTest {
    private fun res(name: String): ByteArray = checkNotNull(javaClass.getResourceAsStream("/doh/$name")) { name }.readBytes()

    private val queryA = res("a-query.bin")
    private val answerA = res("a-answer.bin")
    private val queryAaaa = res("aaaa-query.bin")
    private val answerAaaa = res("aaaa-answer.bin")

    // A real answer of dns.google (2026-12-21) for the AAAA record of ipv4.icanhazip.com: the name exists, there is no AAAA, the SOA is in the authority section.
    private val queryNodata = res("aaaa-nodata-query.bin")
    private val answerNodata = res("aaaa-nodata-answer.bin")

    @Test
    fun theQuestionTypeIsReadFromTheRealQueries() {
        assertEquals(DnsWire.TYPE_A, DnsWire.questionType(queryA))
        assertEquals(DnsWire.TYPE_AAAA, DnsWire.questionType(queryAaaa))
        assertEquals("www.gstatic.com", DnsWire.questionName(queryA))
    }

    @Test
    fun aPositiveAnswerIsReusedWithTheAskersId() {
        val cache = DnsAnswerCache(ttlMillis = 1_000)
        assertNull(cache.get(queryA, 0))
        cache.put(queryA, answerA, 0)
        val asker = queryA.copyOf().also { it[0] = 0x12; it[1] = 0x34 }
        val reply = cache.get(asker, 500)!!
        assertEquals(0x12, reply[0].toInt())
        assertEquals(0x34, reply[1].toInt())
        assertArrayEquals(answerA.copyOfRange(2, answerA.size), reply.copyOfRange(2, reply.size))
        assertEquals(1, cache.hits)
        assertEquals(1, cache.misses)
    }

    @Test
    fun aAndAaaaAreKeptApartAndAnAnswerExpires() {
        val cache = DnsAnswerCache(ttlMillis = 1_000)
        cache.put(queryA, answerA, 0)
        assertNull(cache.get(queryAaaa, 10))
        cache.put(queryAaaa, answerAaaa, 0)
        assertNotNull(cache.get(queryAaaa, 999))
        assertNull(cache.get(queryA, 1_000))
        assertEquals(1, cache.size())
    }

    @Test
    fun onlyAPositiveAnswerIsKept() {
        val cache = DnsAnswerCache()
        val noName = answerA.copyOf().also { it[3] = ((it[3].toInt() and 0xF0) or 3).toByte() }
        cache.put(queryA, noName, 0)
        val empty = answerA.copyOf().also { it[6] = 0; it[7] = 0 }
        cache.put(queryA, empty, 0)
        assertEquals(0, cache.size())
    }

    @Test
    fun aRealNoSuchRecordAnswerIsKeptButAnEmptyOneWithoutSoaIsNot() {
        assertEquals(0, DnsWire.rcode(answerNodata))
        assertEquals(0, DnsWire.answerCount(answerNodata))
        assertEquals(1, DnsWire.authorityCount(answerNodata))
        val cache = DnsAnswerCache(ttlMillis = 1_000)
        cache.put(queryNodata, answerNodata, 0)
        val asker = queryNodata.copyOf().also { it[0] = 0x55; it[1] = 0x66 }
        val reply = cache.get(asker, 500)!!
        assertEquals(0x55, reply[0].toInt())
        assertArrayEquals(answerNodata.copyOfRange(2, answerNodata.size), reply.copyOfRange(2, reply.size))
        assertNull(cache.get(queryNodata, 1_000))
        val noSoa = answerNodata.copyOf().also { it[8] = 0; it[9] = 0 }
        val other = DnsAnswerCache()
        other.put(queryNodata, noSoa, 0)
        assertEquals(0, other.size())
    }

    @Test
    fun aNoSuchRecordAnswerEndsTheRoundForAaaaButNotForA() {
        // The real dns.google answer for the AAAA of ipv4.icanhazip.com: the name exists, no AAAA, the SOA is in the authority section.
        assertEquals(true, RawAnswerPolicy.isNoData(answerNodata))
        assertEquals(true, RawAnswerPolicy.isFinal(queryNodata, answerNodata))
        // The same empty answer to an A question is suspect: the next resolver is still asked.
        assertEquals(false, RawAnswerPolicy.isFinal(queryA, answerNodata))
        // Real positive answers end the round whatever the type; a positive answer is not «no data».
        assertEquals(true, RawAnswerPolicy.isFinal(queryA, answerA))
        assertEquals(true, RawAnswerPolicy.isFinal(queryAaaa, answerAaaa))
        assertEquals(false, RawAnswerPolicy.isNoData(answerA))
        // An empty answer without the SOA is not a genuine one.
        val noSoa = answerNodata.copyOf().also { it[8] = 0; it[9] = 0 }
        assertEquals(false, RawAnswerPolicy.isFinal(queryNodata, noSoa))
    }

    @Test
    fun theOldestEntryLeavesWhenTheCacheIsFull() {
        val cache = DnsAnswerCache(maxEntries = 1)
        cache.put(queryA, answerA, 0)
        cache.put(queryAaaa, answerAaaa, 0)
        assertNull(cache.get(queryA, 1))
        assertNotNull(cache.get(queryAaaa, 1))
    }
}
