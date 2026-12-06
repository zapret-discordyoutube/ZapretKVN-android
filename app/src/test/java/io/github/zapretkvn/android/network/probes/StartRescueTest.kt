package io.github.zapretkvn.android.network.probes

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Only the naive outbound reports that its server answered (core patch 0040); every other line keeps the fast failover cap. */
class StartRescueTest {
    @Test
    fun onlyTheNaiveOutboundIsRescued() {
        assertTrue(StartRescue.appliesTo("naive"))
        assertTrue(StartRescue.appliesTo(" Naive "))
        for (type in listOf("vless", "vmess", "trojan", "hysteria2", "shadowsocks", "wireguard", "xray", "selector", "urltest", "", null)) {
            assertFalse("$type must keep the fast failover cap", StartRescue.appliesTo(type))
        }
    }
}
