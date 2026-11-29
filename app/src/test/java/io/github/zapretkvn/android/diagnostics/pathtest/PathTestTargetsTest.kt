package io.github.zapretkvn.android.diagnostics.pathtest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PathTestTargetsTest {
    private val config = """
        {"outbounds":[
          {"type":"vless","tag":"v1","server":"vless.example.test","server_port":443},
          {"type":"naive","tag":"n1","server":"naive-a.example.test","server_port":443,"username":"u","password":"p"},
          {"type":"naive","tag":"n2","server":"NAIVE-A.example.test","server_port":443,"username":"u","password":"p"},
          {"type":"naive","tag":"n3","server":"naive-b.example.test","server_port":8443},
          {"type":"direct","tag":"d"}
        ]}
    """.trimIndent()

    private val targets = PathTestTargets.from(listOf(PathTestTargets.Source("p1", config)), "control.example.test", allServers = true)

    @Test
    fun controlComesFirstAndIsNotASavedServer() {
        assertTrue(targets.first().control)
        assertEquals("control.example.test", targets.first().host)
    }

    @Test
    fun naiveServersComeBeforeOthersAndDuplicatesByHostAndPortAreDropped() {
        val servers = targets.drop(1)
        assertEquals(listOf("naive", "naive", "vless"), servers.map { it.kind })
        assertEquals(listOf("naive-a.example.test", "naive-b.example.test"), servers.take(2).map { it.host })
        assertEquals(8443, servers[1].port)
    }

    @Test
    fun refsAreTheStableMaskedIdsAndNeverTheHostName() {
        targets.drop(1).forEach {
            assertTrue(it.ref, it.ref.matches(Regex("ep-[0-9a-f]{12}")))
        }
    }

    @Test
    fun theNumberOfServersIsCapped() {
        val many = (1..20).joinToString(",") { """{"type":"naive","tag":"t$it","server":"h$it.example.test","server_port":443}""" }
        val capped = PathTestTargets.from(listOf(PathTestTargets.Source("p", """{"outbounds":[$many]}""")), "c.example.test", allServers = true)
        assertEquals(1 + PathTestTargets.MAX_SERVERS, capped.size)
    }

    private val withSelector = """
        {"outbounds":[
          {"type":"selector","tag":"zapret-proxy","outbounds":["v1","n1","n2"],"default":"v1"},
          {"type":"vless","tag":"v1","server":"vless.example.test","server_port":443},
          {"type":"naive","tag":"n1","server":"naive-a.example.test","server_port":443},
          {"type":"naive","tag":"n2","server":"naive-b.example.test","server_port":443}
        ]}
    """.trimIndent()

    /** The project's probe rule: by a button, ONE server (a pack of probes would show the subscription list). */
    @Test
    fun byDefaultOnlyTheSelectedServerOfTheActiveProfileIsTested() {
        val sources = listOf(
            PathTestTargets.Source("other", withSelector.replace("\"default\":\"v1\"", "\"default\":\"n2\"")),
            PathTestTargets.Source("p1", withSelector),
        )
        val got = PathTestTargets.from(sources, "control.example.test", activeProfileId = "p1")
        assertEquals(listOf("control.example.test", "vless.example.test"), got.map { it.host })
        assertTrue(got.first().control)
        val other = PathTestTargets.from(sources, "control.example.test", activeProfileId = "other")
        assertEquals("naive-b.example.test", other[1].host)
    }

    @Test
    fun withoutASelectorTheFirstNaiveServerIsTheDefault() {
        val plain = withSelector.replace("\"default\":\"v1\"", "\"default\":\"gone\"")
        val got = PathTestTargets.from(listOf(PathTestTargets.Source("p", plain)), "c.example.test")
        assertEquals("naive-a.example.test", got[1].host)
        assertEquals(1, PathTestTargets.from(emptyList(), "c.example.test").size)
    }
}
