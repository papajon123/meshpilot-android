package ru.papajon.meshcentralmobile.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.asString
import ru.papajon.meshcentralmobile.mesh.TwoFactorChannel
import ru.papajon.meshcentralmobile.mesh.amt.AmtSignInPrompt

@Composable
internal fun AmtSignInDialog(
    prompt: AmtSignInPrompt,
    submit: (String?, String?) -> Unit,
    dismiss: () -> Unit,
) {
    var password by remember(prompt.nodeId) { mutableStateOf("") }
    var code by remember(prompt.nodeId) { mutableStateOf("") }
    val passwordReady = !prompt.passwordRequired || password.isNotBlank()
    val challenge = prompt.challenge
    val ready = !prompt.busy && passwordReady && (challenge == null || code.isNotBlank())
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(if (challenge == null) R.string.login_title else R.string.login_two_factor_title)) },
        text = {
            Column {
                Text(prompt.reason.asString())
                if (prompt.passwordRequired) OutlinedTextField(
                    value = password, onValueChange = { password = it }, singleLine = true,
                    enabled = !prompt.busy, label = { Text(stringResource(R.string.login_password)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = PasswordVisualTransformation(),
                )
                if (challenge != null) {
                    OutlinedTextField(
                        value = code, onValueChange = { code = it }, singleLine = true,
                        enabled = !prompt.busy, label = { Text(stringResource(R.string.login_two_factor_code)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    val channels = listOfNotNull(
                        TwoFactorChannel.Email.takeIf { challenge.email }?.let { it to R.string.login_two_factor_email },
                        TwoFactorChannel.Sms.takeIf { challenge.sms }?.let { it to R.string.login_two_factor_sms },
                        TwoFactorChannel.Push.takeIf { challenge.push }?.let { it to R.string.login_two_factor_push },
                    )
                    channels.forEach { (channel, label) ->
                        TextButton(enabled = passwordReady && !prompt.busy, onClick = {
                            code = ""
                            submit(password.takeIf { prompt.passwordRequired }, channel.requestToken)
                        }) { Text(stringResource(label)) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = ready, onClick = {
                val token = code.takeIf { challenge != null }?.trim()
                code = ""
                submit(password.takeIf { prompt.passwordRequired }, token)
            }) {
                Text(stringResource(when {
                    prompt.busy -> R.string.login_action_signing_in
                    challenge != null -> R.string.login_action_sign_in_with_code
                    else -> R.string.login_action_sign_in
                }))
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
