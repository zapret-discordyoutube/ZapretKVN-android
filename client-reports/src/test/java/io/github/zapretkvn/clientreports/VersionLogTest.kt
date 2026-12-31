package io.github.zapretkvn.clientreports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The times are those of the releases 0.7.44, 0.7.47 and 0.7.50 (30-31.12.2026). */
class VersionLogTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `what happened before an update belongs to the version that ran then`() {
        val file = folder.root.resolve("client-reports/versions")
        VersionLog(file).started("0.7.44", 1_798_610_000_000)
        repeat(3) { VersionLog(file).started("0.7.47", 1_798_660_000_000) }
        VersionLog(file).started("0.7.50", 1_798_688_000_000)
        val log = VersionLog(file)
        assertNull("before the first known one", log.at(1_798_609_999_999))
        assertEquals("0.7.44", log.at(1_798_659_999_999))
        assertEquals("0.7.47", log.at(1_798_660_000_000))
        assertEquals("0.7.50", log.at(1_798_700_000_000))
        assertEquals("written only when the version changes", 3, file.readLines().size)
    }

    @Test
    fun `the file stays short and a damaged one is no failure`() {
        val file = folder.root.resolve("versions")
        repeat(20) { VersionLog(file).started("0.8.$it", 1_000L + it) }
        assertEquals(8, file.readLines().size)
        assertEquals("0.8.19", VersionLog(file).at(5_000))
        file.writeText("not a line\n\n77")
        assertNull(VersionLog(file).at(5_000))
        VersionLog(file).started("0.9.0", 6_000)
        assertEquals("0.9.0", VersionLog(file).at(6_000))
    }
}
