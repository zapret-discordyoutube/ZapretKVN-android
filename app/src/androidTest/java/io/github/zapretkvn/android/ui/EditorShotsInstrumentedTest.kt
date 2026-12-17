package io.github.zapretkvn.android.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.platform.app.InstrumentationRegistry
import io.github.zapretkvn.android.MainActivity
import io.github.zapretkvn.android.ZapretApplication
import io.github.zapretkvn.android.importer.ImportCandidate
import io.github.zapretkvn.android.importer.ImportParser
import io.github.zapretkvn.android.profiles.ManagedProfileFactory
import io.github.zapretkvn.android.profiles.ProfileSource
import io.github.zapretkvn.android.profiles.ProfilesViewModel
import java.io.File
import java.io.FileInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assume
import org.junit.Rule
import org.junit.Test

/**
 * Pictures of the profile JSON editor after its field became an Android EditText (owner 2026-12-17; workspace rule: every
 * changed picture is shown to the owner). The profile is the REAL test subscription (`/data/local/tmp/kvn-test-sub-body`);
 * the pictures keep the server addresses hidden (the app's default), they are never revealed here. Opt-in: `-e kvnShots 1`;
 * pictures in the app's external files `shots/`.
 */
class EditorShotsInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val container get() = (composeRule.activity.application as ZapretApplication).container

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use { fd ->
            FileInputStream(fd.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) }
        }

    @Test
    fun theJsonEditorOfARealSubscription() {
        Assume.assumeTrue("opt-in: -e kvnShots 1", InstrumentationRegistry.getArguments().getString("kvnShots") == "1")
        val body = shell("cat /data/local/tmp/kvn-test-sub-body").trim()
        Assume.assumeTrue("no real subscription body on the device", body.length > 100)
        val servers = (ImportParser.parse(body, ProfileSource.Subscription) as ImportCandidate.Managed).servers
        val dir = File(composeRule.activity.getExternalFilesDir(null), "shots").apply { mkdirs() }
        val profile = runBlocking {
            container.profileStore.initialize()
            container.uiSettingsStore.setHideServerAddresses(true)
            container.profileStore.create(name = "Подписка VLESS", rawJson = ManagedProfileFactory.subscription(servers), source = ProfileSource.RawJson)
                .also { container.uiSettingsStore.setActiveProfile(it.id) }
        }
        try {
            for (theme in listOf(ThemeMode.Light, ThemeMode.Dark)) {
                runBlocking { container.uiSettingsStore.setThemeMode(theme) }
                composeRule.waitForIdle()
                openEditor(profile.id)
                composeRule.waitForIdle()
                Thread.sleep(1500)
                save(dir, "${theme.name.lowercase()}-profile-json-editor.png")
                composeRule.runOnUiThread { profilesViewModel().closeEditor(force = true) }
                composeRule.waitForIdle()
            }
            // The whole edit path on the real profile: reveal, change the text in the field, save, read the store.
            openEditor(profile.id)
            composeRule.onNodeWithText("Показать адреса и разрешить редактирование").tap()
            composeRule.waitUntil(10_000) { jsonField() != null }
            val edited = runBlocking { container.profileStore.read(profile.id).json }
                .replaceFirst("\"fingerprint\": \"firefox\"", "\"fingerprint\": \"chrome\"")
            composeRule.runOnUiThread { jsonField()!!.setText(edited) }
            composeRule.waitForIdle()
            val state = profilesViewModel().state.value
            val inState = state.editor?.text.orEmpty()
            composeRule.onNodeWithText("Сохранить").tap()
            org.junit.Assert.assertEquals("the whole edited profile reaches the editor (no length limit on the field)", edited.length, inState.length)
            composeRule.waitUntil(15_000) { runBlocking { container.profileStore.read(profile.id).json.contains("\"fingerprint\": \"chrome\"") } }
            org.junit.Assert.assertTrue("the saved profile is whole", runBlocking { container.profileStore.read(profile.id).json.length } > 300_000)
        } finally {
            runBlocking { container.profileStore.delete(profile.id); container.uiSettingsStore.setActiveProfile(null) }
        }
    }

    /** A click through the semantics action: on this emulator the injected touch fails before the editor is reached ("Failed to inject touch input" at «Сменить»), in the old test too. */
    private fun SemanticsNodeInteraction.tap() = performSemanticsAction(SemanticsActions.OnClick)

    /** The same view-model instance the screen uses (MainActivity's `by viewModels`). */
    private fun profilesViewModel(): ProfilesViewModel =
        androidx.lifecycle.ViewModelProvider(composeRule.activity, container.profilesViewModelFactory)[ProfilesViewModel::class.java]

    /** Opens the real editor screen of [id] the way «Исходный JSON» does (the menu path of the old UI tests is stale). */
    private fun openEditor(id: String) {
        composeRule.runOnUiThread { profilesViewModel().openEditor(id) }
        composeRule.waitUntil(10_000) { profilesViewModel().state.value.editor != null }
        composeRule.waitForIdle()
    }

    private fun jsonField(): android.widget.EditText? {
        var found: android.widget.EditText? = null
        composeRule.runOnUiThread {
            val views = ArrayList<android.view.View>()
            composeRule.activity.window.decorView.findViewsWithText(views, JsonEditText.DESCRIPTION, android.view.View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
            found = views.filterIsInstance<android.widget.EditText>().firstOrNull()
        }
        return found
    }

    private fun save(dir: File, name: String) {
        val bitmap = composeRule.onRoot().captureToImage().asAndroidBitmap()
        File(dir, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
