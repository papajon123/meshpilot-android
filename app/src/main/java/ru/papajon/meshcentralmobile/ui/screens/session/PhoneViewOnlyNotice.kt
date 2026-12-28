package ru.papajon.meshcentralmobile.ui.screens.session

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.PhoneRemoteInput

@Composable
internal fun PhoneAgentNotice(text: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.medium,
    ) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp)) {
            Text(stringResource(R.string.phone_agent_name), style = MaterialTheme.typography.labelMedium)
            Text(text, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun PhoneViewOnlyNotice(device: MeshDevice, modifier: Modifier = Modifier, compact: Boolean = false) {
    if (!device.isAndroidAgent || device.phoneInputAllowed) return
    val reason = when (device.remoteInput) {
        PhoneRemoteInput.Disabled -> R.string.phone_control_disabled
        PhoneRemoteInput.Unsupported -> R.string.phone_control_unsupported
        PhoneRemoteInput.Unknown -> R.string.phone_control_unknown
        PhoneRemoteInput.Enabled -> R.string.phone_control_no_permission
    }
    Surface(modifier.fillMaxWidth().testTag("phone_view_only"),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = MaterialTheme.shapes.medium) {
        val textModifier = if (compact) {
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp)
        } else Modifier.padding(12.dp)
        Text(stringResource(reason), textModifier, style = MaterialTheme.typography.bodyMedium)
    }
}
