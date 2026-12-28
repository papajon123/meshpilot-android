package ru.papajon.meshcentralmobile.ui.screens.session

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.papajon.meshcentralmobile.mesh.MeshDevice

/** Keep text and controls out of the gesture surface, including while waiting for the first frame. */
@Composable
internal fun PhoneSessionLayout(
    device: MeshDevice,
    notice: String?,
    toolbar: @Composable () -> Unit,
    viewport: @Composable BoxScope.() -> Unit,
    controls: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        val sideBySide = maxWidth > maxHeight && maxHeight < 480.dp
        // At 260 dp the normal toolbar needs 112 dp. Give each message its own scroll range
        // so a long local explanation can never push the agent's message out of view.
        val headerHeight = if (sideBySide) maxHeight else maxHeight * 0.65f
        val header = @Composable { modifier: Modifier ->
            Column(modifier.heightIn(max = headerHeight)) {
                Box(Modifier.weight(112f, fill = false).verticalScroll(rememberScrollState())) { toolbar() }
                key(device.nodeId, device.remoteInput) {
                    PhoneViewOnlyNotice(device, Modifier.weight(56f, fill = false)
                        .padding(horizontal = 8.dp, vertical = 4.dp), compact = true)
                }
                if (notice != null) key(device.nodeId, notice) {
                    PhoneAgentNotice(notice, Modifier.weight(92f, fill = false))
                }
            }
        }
        val desktop = @Composable { modifier: Modifier ->
            Column(modifier) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center, content = viewport)
                controls()
            }
        }
        if (sideBySide) {
            Row(Modifier.fillMaxSize()) {
                header(Modifier.weight(1f))
                desktop(Modifier.weight(1f))
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                header(Modifier.fillMaxWidth())
                desktop(Modifier.weight(1f))
            }
        }
    }
}
