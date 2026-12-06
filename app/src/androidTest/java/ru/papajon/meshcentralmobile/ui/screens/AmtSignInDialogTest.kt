package ru.papajon.meshcentralmobile.ui.screens

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.TwoFactorChallenge
import ru.papajon.meshcentralmobile.mesh.amt.AmtSignInPrompt
import ru.papajon.meshcentralmobile.ui.theme.MeshCentralMobileTheme

class AmtSignInDialogTest {
    @get:Rule val compose = createComposeRule()

    @Test fun explicitVerificationSubmitsOnceAndDisablesRepeatedSubmission() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prompt = mutableStateOf(AmtSignInPrompt(
            "node//work", UiText.Resource(R.string.runtime_auth_two_factor_required),
            TwoFactorChallenge(twoFactorCookieDays = 0),
        ))
        val submissions = mutableListOf<Pair<String?, String?>>()
        compose.setContent {
            MeshCentralMobileTheme {
                AmtSignInDialog(prompt.value, { password, token ->
                    submissions += password to token
                    prompt.value = prompt.value.copy(busy = true)
                }, {})
            }
        }
        val submit = context.getString(R.string.login_action_sign_in_with_code)
        compose.onNodeWithText(submit).assertIsNotEnabled()
        compose.onNodeWithText(context.getString(R.string.login_two_factor_code)).performTextInput("123456")
        compose.onNodeWithText(submit).performClick()
        compose.onNodeWithText(context.getString(R.string.login_action_signing_in)).assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf(null to "123456"), submissions) }
    }
}
