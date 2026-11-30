package ru.papajon.meshcentralmobile.update

import android.app.Application
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.BuildConfig
import ru.papajon.meshcentralmobile.ui.components.SupportCard
import ru.papajon.meshcentralmobile.ui.theme.MeshCentralMobileTheme

/** Runs for every store flavor (Google Play and RuStore) through ci/run-device-tests.sh. */
class PlayDistributionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun storeBuildShowsNoSupportCard() {
        assumeFalse(BuildConfig.EXTERNAL_UPDATES_ENABLED)
        // Settings renders exactly this card with the build's support link.
        compose.setContent { MeshCentralMobileTheme { SupportCard(url = BuildConfig.SUPPORT_URL) } }
        compose.onNodeWithTag("support-card").assertDoesNotExist()
    }

    @Test fun playNeverOffersOrChecksExternalUpdatesEvenAfterADirectInstall() {
        assumeFalse(BuildConfig.EXTERNAL_UPDATES_ENABLED)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as Application
        val store = UpdatePreferencesStore(app)
        val original = store.load()
        val remembered = original.copy(enabled = true, consentVersionCode = BuildConfig.VERSION_CODE.toLong(), lastAttemptMillis = 0)
        val models = ViewModelStore()
        try {
            store.save(remembered)
            instrumentation.runOnMainSync {
                val model = AppUpdateViewModel(app)
                models.put("play", model)
                assertFalse(model.state.value.preferences.enabled)
                assertFalse(model.state.value.needsConsent)
                assertNull(model.state.value.candidate)
                model.consent(true)
                model.check(manual = true)
                assertFalse(model.state.value.checking)
                assertEquals("No attempt may be scheduled or persisted", remembered, store.load())
                assertTrue(BuildConfig.SUPPORT_URL.isEmpty())
            }
        } finally {
            instrumentation.runOnMainSync { models.clear() }
            store.save(original)
        }
    }
}
