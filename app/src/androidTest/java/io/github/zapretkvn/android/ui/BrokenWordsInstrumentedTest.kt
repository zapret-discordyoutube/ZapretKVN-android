package io.github.zapretkvn.android.ui

import android.Manifest
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.Hyphens
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.android.ui.nav.AppTab
import io.github.zapretkvn.android.ui.settings.SettingsPage
import io.github.zapretkvn.android.vpn.LatencyFailure
import io.github.zapretkvn.android.vpn.LatencyProbeState
import io.github.zapretkvn.android.vpn.LatencySample
import io.github.zapretkvn.android.vpn.VpnConnectionState
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * No line of the app may end in the middle of a word (owner 2026-12-22: on Home the server name stood as a column one letter
 * wide, because the phrase «не отвечал 1 д назад · было 144 мс» beside it took the width). Walks every tab, settings page and
 * sheet of the real app with the REAL subscription of the test person, scrolls each to its end and reads the layout of every
 * text: a line that ends between two letters is a defect wherever it is, so a new row that squeezes its text is caught without
 * a test of its own. So is a line cut by the edge of its place without «…» (the labels of the bottom tabs). The run script turns the system animations off (the power button spins forever otherwise and the screen is
 * never idle) and sets the width (360 dp) and the system font size; the report (`words-NAME.json`) and the
 * pictures stay on the device. Opt-in: `-e kvnWords NAME`, with `-e kvnWordsVpn 1` also connected.
 */
class BrokenWordsInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val container get() = (composeRule.activity.application as ZapretApplication).container
    private val arguments = InstrumentationRegistry.getArguments()
    private val runName: String? = arguments.getString("kvnWords")
    private val broken = linkedMapOf<String, JSONObject>()
    private val cut = linkedMapOf<String, JSONObject>()
    private val screens = JSONArray()
    private var textsSeen = 0
    private val texts = mutableSetOf<String>()
    private val dir by lazy { File(composeRule.activity.getExternalFilesDir(null), "words").apply { mkdirs() } }

    @After
    fun clean() {
        if (runName == null) return
        runBlocking {
            if (container.vpnController.state.value !is VpnConnectionState.Stopped) {
                container.vpnController.stop()
                withTimeoutOrNull(20_000) { container.vpnController.state.first { it is VpnConnectionState.Stopped } }
            }
            container.profileStore.profiles.value.forEach { container.profileStore.delete(it.id) }
            container.uiSettingsStore.setActiveProfile(null)
        }
        shell("appops set ${composeRule.activity.packageName} ACTIVATE_VPN default")
    }

    @Test
    fun noLineEndsInsideAWord() {
        assumeTrue("opt-in: pass -e kvnWords NAME", runName != null)
        val subscription = shell("cat $SUBSCRIPTION").takeIf { it.startsWith("{") }
        assumeTrue("no real test subscription on the device (adb push to $SUBSCRIPTION)", subscription != null)
        val profileId = prepare(subscription!!)

        AppTab.entries.forEach { tab ->
            openTab(tab)
            scan(tab.name)
        }
        assertTrue("Home showed the saved failure of the server", texts.any { it.startsWith("Home: ") && "не отвечал" in it })

        sheet(AppTab.Servers, "servers-add")
        sheet(AppTab.Subscriptions, "subscriptions-add")
        sheet(AppTab.Routing, "routing-add-rule")
        sheet(AppTab.Home, "home-about-us")
        SettingsPage.entries.forEach { page ->
            openTab(AppTab.Settings)
            if (page == SettingsPage.Hiding || page == SettingsPage.Diagnostics) press(hasText(SettingsPage.Advanced.title), SettingsPage.Advanced.title)
            press(hasText(page.title), page.title)
            scan("settings-${page.id}")
            back()
            if (page == SettingsPage.Hiding || page == SettingsPage.Diagnostics) back()
        }

        if (arguments.getString("kvnWordsVpn") == "1") {
            container.vpnController.start(profileId)
            composeRule.waitUntil(150_000) {
                container.vpnController.state.value.let { it is VpnConnectionState.Connected || it is VpnConnectionState.Error }
            }
            val connected = container.vpnController.state.value is VpnConnectionState.Connected
            val suffix = if (connected) "connected" else "failed"
            Thread.sleep(6_000) // the address, the traffic and the services arrive after the start
            listOf(AppTab.Home, AppTab.Servers, AppTab.Services).forEach { tab ->
                openTab(tab)
                scan("${tab.name}-$suffix")
            }
        }

        val report = JSONObject().put("run", runName).put("texts", textsSeen).put("screens", screens)
            .put("broken", JSONArray(broken.values.toList())).put("cut", JSONArray(cut.values.toList()))
        File(dir, "words-$runName.json").writeText(report.toString(1))
        assertTrue("the walk read the texts: $textsSeen", textsSeen > 300)
        assertEquals("lines that end inside a word", emptyList<String>(), broken.keys.toList())
    }

    /** The real servers, longest names first (the widest rows), with every kind of saved check the list and Home can show. */
    private fun prepare(subscription: String): String = runBlocking {
        val context = composeRule.activity
        shell("appops set ${context.packageName} ACTIVATE_VPN allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shell("pm grant ${context.packageName} ${Manifest.permission.POST_NOTIFICATIONS}")
        }
        val parsed = ImportParser.parse(fetch(JSONObject(subscription).getString("vless_subscription_url")), ProfileSource.Url)
        val servers = (parsed as ImportCandidate.Managed).servers.sortedByDescending { it.displayName.length }.take(SERVERS)
        container.profileStore.initialize()
        container.profileStore.profiles.value.forEach { container.profileStore.delete(it.id) }
        container.appSelectionStore.replaceAllowlist(setOf("com.android.shell"))
        val profile = container.profileStore.create("Подписка", ManagedProfileFactory.subscription(servers), ProfileSource.RawJson)
        container.uiSettingsStore.setActiveProfile(profile.id)
        container.uiSettingsStore.setServiceSlots(true)
        val now = System.currentTimeMillis()
        val tags = ManagedProfileFactory.taggedServers(servers).map { it.tag }
        container.serverLatencyStore.awaitPersisted()
        container.serverLatencyStore.record(
            profile.id, emptyMap(),
            tags.mapIndexed { i, tag -> tag to LatencyProbeState.Success(LatencySample(144 + i * 37, now - 2 * DAY, null)) }.toMap(),
        )
        container.serverLatencyStore.record(
            profile.id, emptyMap(),
            tags.filterIndexed { i, _ -> i % 3 != 1 }.mapIndexed { i, tag ->
                tag to LatencyProbeState.Failed(LatencyFailure.NoResponse, null, if (i % 2 == 0) now - DAY else now)
            }.toMap(),
        )
        container.serverLatencyStore.awaitPersisted()
        profile.id
    }

    private fun sheet(tab: AppTab, tag: String) {
        openTab(tab)
        press(hasTestTag(tag), tag)
        scan(tag)
        back()
    }

    private fun openTab(tab: AppTab) {
        val matcher = hasText(tab.title) and hasClickAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)
        waitFor("tab ${tab.title}") { composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        composeRule.onAllNodes(matcher)[0].performClick()
        composeRule.waitForIdle()
        scroll(-1_000_000f)
    }

    /** Finds a control by scrolling the open screen from its top, then clicks it. */
    private fun press(matcher: SemanticsMatcher, name: String) {
        val clickable = matcher and hasClickAction()
        scroll(-1_000_000f)
        repeat(MAX_STEPS) {
            composeRule.waitForIdle()
            val nodes = composeRule.onAllNodes(clickable).fetchSemanticsNodes()
            if (nodes.isNotEmpty()) {
                composeRule.runOnUiThread { nodes.last().config[SemanticsActions.OnClick].action?.invoke() }
                composeRule.waitForIdle()
                Thread.sleep(700)
                composeRule.waitForIdle()
                return
            }
            if (!scroll(SCROLL_STEP)) throw AssertionError("'$name' is not on the screen")
        }
        throw AssertionError("'$name' is not on the screen")
    }

    private fun scan(screen: String) {
        composeRule.waitForIdle()
        scroll(-1_000_000f)
        var step = 0
        do {
            composeRule.waitForIdle()
            read(screen)
            picture("$runName-$screen-$step")
            step++
        } while (step < MAX_STEPS && scroll(SCROLL_STEP))
        screens.put("$screen: $step")
    }

    private fun read(screen: String) {
        val withLayout = SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult)
        composeRule.onAllNodes(withLayout, useUnmergedTree = true).fetchSemanticsNodes().forEach { node ->
            if (node.config.getOrNull(SemanticsProperties.EditableText) != null) return@forEach
            val layouts = mutableListOf<TextLayoutResult>()
            composeRule.runOnUiThread { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts) }
            layouts.forEach { layout -> check(screen, layout) }
        }
    }

    private fun check(screen: String, layout: TextLayoutResult) {
        val text = layout.layoutInput.text.text
        textsSeen++
        texts += "$screen: $text"
        fun entry(at: Int) = JSONObject().put("screen", screen).put("text", text.take(90)).put("at", at)
            .put("width_dp", (layout.size.width / composeRule.density.density).toInt()).put("lines", layout.lineCount)
        for (line in 0 until layout.lineCount - 1) {
            val end = layout.getLineEnd(line)
            if (end in 1 until text.length && text[end - 1].isLetter() && text[end].isLetter() && !hyphenated(layout, line) && insideAWord(text, end)) {
                broken.getOrPut("$screen: ${text.take(60)}") { entry(end) }
            }
        }
        // cut by the edge of its own place without «…»: one line that is wider than the room it got
        val sliced = (0 until layout.lineCount).any {
            !layout.isLineEllipsized(it) && layout.getLineRight(it) - layout.getLineLeft(it) > layout.size.width + composeRule.density.density
        }
        if (sliced) broken.getOrPut("$screen: ${text.take(60)} (sliced)") { entry(-2) }
        if (layout.didOverflowHeight || (0 until layout.lineCount).any(layout::isLineEllipsized)) {
            cut.getOrPut("$screen: ${text.take(60)}") { entry(-1) }
        }
    }

    /**
     * The end of a line inside a Russian word that the system split by syllables. The layout does not say that it drew a hyphen, but
     * with the hyphens on (the typography of the app) it cuts at a random letter only when no syllable fits: a scrap of one letter or
     * a word over three lines and more is that case and stays a defect.
     */
    private fun hyphenated(layout: TextLayoutResult, line: Int): Boolean {
        if (layout.layoutInput.style.hyphens != Hyphens.Auto) return false
        val text = layout.layoutInput.text.text
        val at = layout.getLineEnd(line)
        val before = text.substring(layout.getLineStart(line), at).takeLastWhile(Char::isLetter)
        val after = text.substring(at, layout.getLineEnd(line + 1)).takeWhile(Char::isLetter)
        val wholeWordStarts = at - before.length == 0 || !text[at - before.length - 1].isLetter()
        val wholeWordEnds = at + after.length == text.length || !text[at + after.length].isLetter()
        return wholeWordStarts && wholeWordEnds && before.length >= 2 && after.length >= 2 && (before + after).all { it in 'А'..'я' || it in "Ёё" }
    }

    /** An address or a key has no place to break at and may be split anywhere; a word may not. */
    private fun insideAWord(text: String, at: Int): Boolean {
        val from = text.lastIndexOf(' ', at - 1) + 1
        val to = text.indexOfAny(charArrayOf(' ', '\n'), at).let { if (it < 0) text.length else it }
        return text.substring(from, to).none { it.isDigit() || it in "/:=_@" || it == '.' && text.substring(from, to).trimEnd('.').contains('.') }
    }

    /** Scrolls the largest vertical list of the topmost window; false when it stood at its end already. */
    private fun scroll(by: Float): Boolean {
        composeRule.waitForIdle()
        val lists = composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .fetchSemanticsNodes().filter { it.config.getOrNull(SemanticsActions.ScrollBy) != null }
        val top = lists.lastOrNull()?.root ?: return false
        val list = lists.filter { it.root == top }.maxBy { it.size.height.toLong() * it.size.width }
        val before = position(list)
        composeRule.runOnUiThread {
            list.config[SemanticsActions.ScrollBy].action?.invoke(0f, if (by == SCROLL_STEP) list.size.height * 0.8f else by)
        }
        composeRule.waitForIdle()
        return position(list) != before
    }

    private fun position(node: SemanticsNode): Float =
        composeRule.runOnUiThread { node.config[SemanticsProperties.VerticalScrollAxisRange].value() }

    private fun back() {
        shell("input keyevent 4")
        Thread.sleep(700)
        composeRule.waitForIdle()
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        runCatching { composeRule.waitUntil(20_000, condition) }.onFailure { error ->
            picture("$runName-stopped")
            val controls = runCatching {
                composeRule.onAllNodes(hasClickAction()).fetchSemanticsNodes().map { it.config.toString().take(160) }.take(12)
            }.getOrElse { listOf(it.toString()) }
            throw AssertionError("never came: $what (${error.message}); controls: $controls")
        }
    }

    private fun picture(name: String) {
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun fetch(url: String): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.setRequestProperty("User-Agent", "ZapretKVN")
        connection.connectTimeout = 20_000
        connection.readTimeout = 30_000
        return connection.inputStream.bufferedReader().use { it.readText() }
    }

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).bufferedReader().readText().trim()
        }

    private companion object {
        const val SUBSCRIPTION = "/data/local/tmp/kvn-test-subscription"
        const val SERVERS = 24
        const val DAY = 86_400_000L
        const val MAX_STEPS = 40
        const val SCROLL_STEP = -1f
    }
}
