package io.github.zapretkvn.android.network.probes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LivenessAnswerTest {
    @Test
    fun aRefusalOfTheSiteItselfProvesTheLine() {
        for (status in listOf(200, 204, 301, 403, 429)) assertNull(LivenessAnswer.reason(status))
        assertEquals("http502", LivenessAnswer.reason(502))
        assertEquals("http-1", LivenessAnswer.reason(-1))
    }
}
