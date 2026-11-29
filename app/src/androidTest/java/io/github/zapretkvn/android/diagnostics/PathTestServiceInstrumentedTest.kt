package io.github.zapretkvn.android.diagnostics

import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt-in end-to-end run of `PathTestService` on a device: a naive profile imported the way a user's key is imported
 * (with DUMMY credentials, never a real key), the real stock client, the share intent, the masked log and the log inside
 * the diagnostic archive. `-e kvnPathTestNaiveHost host` names a working naive host; without it the test skips.
 */
class PathTestServiceInstrumentedTest {
    @Test
    fun serviceRunsOnASavedNaiveProfileAndTheLogRidesInTheArchive() = runBlocking {
        val host = InstrumentationRegistry.getArguments().getString("kvnPathTestNaiveHost").orEmpty()
        assumeTrue("opt-in: pass -e kvnPathTestNaiveHost <naive host>", host.isNotBlank())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val container = (context.applicationContext as ZapretApplication).container
        container.profileStore.initialize()
        val candidate = ImportParser.parse("naive+https://dummyuser:$DUMMY_SECRET@$host:443#PathTest", ProfileSource.Link)
            as ImportCandidate.Managed
        val profile = container.profileStore.create(
            "Path test profile", ManagedProfileFactory.subscription(candidate.servers), ProfileSource.Link,
        )
        try {
            val progress = mutableListOf<Pair<Int, Int>>()
            val share: Intent = container.pathTestService.run(includeHostNames = false, allServers = false) { done, total -> progress += done to total }

            assertEquals(Intent.ACTION_SEND, share.action)
            assertEquals("text/plain", share.type)
            assertTrue("progress reaches the total: $progress", progress.isNotEmpty() && progress.last().let { it.first == it.second })

            val text = container.pathTestService.lastLogEntries().toMap()["path-test/last.txt"]!!.toString(Charsets.UTF_8)
            assertFalse("host names are masked by default", text.contains(host))
            assertFalse("no dummy credential in the log", text.contains(DUMMY_SECRET) || text.contains("dummyuser"))
            assertTrue(text.contains("real_client"))
            assertTrue("a working server with dummy credentials is answered: $text", text.contains("verdict=ok"))

            val archive = container.diagnosticExporter.createShareIntent()
            assertNotNull(archive)
            val names = mutableListOf<String>()
            val stream = context.contentResolver.openInputStream(archive.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)!!)!!
            ZipInputStream(stream).use { zip ->
                generateSequence { zip.nextEntry }.forEach { names += it.name }
            }
            assertTrue("the path-test log is inside the diagnostic archive: $names", names.contains("path-test/last.txt"))
        } finally {
            container.profileStore.delete(profile.id)
        }
    }

    private companion object {
        /** A made-up secret of the shape the importer accepts; never a real key. */
        const val DUMMY_SECRET = "Q2xpZW50U2VjcmV0MDEyMzQ1Njc4OQ"
    }
}
