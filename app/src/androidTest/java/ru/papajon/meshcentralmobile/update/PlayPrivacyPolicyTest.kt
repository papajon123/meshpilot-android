package ru.papajon.meshcentralmobile.update

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.BuildConfig
import ru.papajon.meshcentralmobile.MainActivity
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.model.ProfileCatalog
import ru.papajon.meshcentralmobile.settings.SettingsRepository

class PlayPrivacyPolicyTest {
    // Queue the continuation from the IO asset read on the Compose test scheduler.
    @get:Rule val compose = createEmptyComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun policyOpensOfflineWithoutAServerAccountAndCanBeDismissed() {
        assumeFalse(BuildConfig.EXTERNAL_UPDATES_ENABLED)
        // A fresh install has one empty placeholder, even before a server is configured.
        val profile = SettingsRepository(context).profilesState.value.single()
        assertEquals(ProfileCatalog.DEFAULT_ID, profile.id)
        assertTrue("Expected fresh onboarding", profile.serverUrl.isBlank() && !profile.onboardingCompleted)

        ActivityScenario.launch(MainActivity::class.java).use {
            openPolicy()
            compose.onNodeWithText(context.getString(R.string.common_action_close))
                .assertIsDisplayed().assertIsEnabled().assertHasClickAction().performClick()
            assertDismissed()

            openPolicy()
            pressBack()
            assertDismissed()
        }
    }

    private fun openPolicy() {
        compose.onNodeWithTag("play-privacy-policy").performScrollTo()
            .assertIsDisplayed().assertIsEnabled().assertHasClickAction()
            .assertTextEquals(context.getString(R.string.play_privacy_policy)).performClick()

        val dialog = compose.onNodeWithTag("play-privacy-dialog")
        val content = compose.onAllNodesWithTag("play-privacy-content")
        val error = compose.onAllNodesWithText(context.getString(R.string.play_privacy_unavailable))
        try {
            compose.waitUntil(15_000) {
                content.fetchSemanticsNodes().isNotEmpty() || error.fetchSemanticsNodes().isNotEmpty()
            }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError(policyState(), timeout)
        }
        if (error.fetchSemanticsNodes().isNotEmpty() || content.fetchSemanticsNodes().size != 1) {
            throw AssertionError(policyState())
        }
        dialog.assertIsDisplayed()
        val body = compose.onNodeWithTag("play-privacy-content")
            .assertIsDisplayed().assert(hasAnyAncestor(isDialog()))
        val store = if (BuildConfig.FLAVOR == "rustore") "RuStore" else "Google Play"
        body.assertTextContains(store, substring = true)
        val language = if (context.resources.configuration.locales[0].language == "ru") "ru" else "en"
        val expected = context.assets.open("privacy.$language.txt").bufferedReader().use { it.readText() }
        body.assertTextEquals(expected)
        if (BuildConfig.FLAVOR == "rustore") {
            compose.onNodeWithText("Google Play", substring = true).assertDoesNotExist()
        }
    }

    private fun policyState(): String {
        val loading = hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate) and hasAnyAncestor(isDialog())
        val unavailable = context.getString(R.string.play_privacy_unavailable)
        return "dialogVisible=${compose.onNodeWithTag("play-privacy-dialog").isDisplayed()}, " +
            "loading=${compose.onAllNodes(loading).fetchSemanticsNodes().size}, " +
            "readErrors=${compose.onAllNodesWithText(unavailable).fetchSemanticsNodes().size}, " +
            "contentNodes=${compose.onAllNodesWithTag("play-privacy-content").fetchSemanticsNodes().size}"
    }

    private fun assertDismissed() {
        compose.onNodeWithTag("play-privacy-dialog").assertDoesNotExist()
        compose.onNodeWithTag("play-privacy-content").assertDoesNotExist()
        compose.onNodeWithTag("play-privacy-policy").assertIsDisplayed().assertIsEnabled()
    }
}
