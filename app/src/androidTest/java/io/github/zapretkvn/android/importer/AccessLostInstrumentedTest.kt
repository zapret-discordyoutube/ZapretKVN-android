package io.github.zapretkvn.android.importer

import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.browserSubscriptionReply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume
import org.junit.Test

/**
 * The header of the key service for an ended subscription has to survive the browser transport, the road a phone really takes: it was
 * once dropped there while the tests went through the other transport. A public echo answers with the headers it is asked for; nothing
 * of the person or of the service is sent. What follows from the header is in AccessLostTest. Opt-in, needs the network: `-e kvnLive 1`.
 */
class AccessLostInstrumentedTest {
    @Test
    fun theWordOfTheServiceSurvivesTheBrowserTransport() {
        Assume.assumeTrue("opt-in: -e kvnLive 1", InstrumentationRegistry.getArguments().getString("kvnLive") == "1")
        val reply = browserSubscriptionReply(
            "https://postman-echo.com/response-headers?X-VPnBot-Outcome=access_lost&X-VPnBot-Renew=https%3A%2F%2Fbot.example%2Frenew&zapret-row-caps=test",
            emptyMap(),
        )
        assertNotNull("this build has the browser transport", reply)
        assertEquals(200, reply!!.status)
        assertEquals("access_lost", reply.outcome)
        assertEquals("https://bot.example/renew", reply.renewUrl)
        assertEquals("test", reply.rowCaps)
    }
}
