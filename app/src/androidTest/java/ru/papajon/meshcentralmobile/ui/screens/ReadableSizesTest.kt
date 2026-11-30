package ru.papajon.meshcentralmobile.ui.screens

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.mesh.files.RemoteFile
import ru.papajon.meshcentralmobile.transfer.QueuedTransfer
import ru.papajon.meshcentralmobile.transfer.TransferStatus
import ru.papajon.meshcentralmobile.ui.screens.transfers.TransferQueueRow
import ru.papajon.meshcentralmobile.ui.theme.MeshCentralMobileTheme

/**
 * Sizes are shown with the system short size format of the composition's own context, so the
 * expectations are built with the same formatter and work in every device locale. The default
 * (merged) semantics tree is what a screen reader announces for a row.
 */
@RunWith(AndroidJUnit4::class)
class ReadableSizesTest {
    @get:Rule val compose = createComposeRule()
    private lateinit var ui: Context

    private fun size(bytes: Long) = Formatter.formatShortFileSize(ui, bytes)

    private fun assertNoRawBytes(vararg values: Long) {
        for (value in values) compose.onAllNodesWithText(value.toString(), substring = true).assertCountEquals(0)
    }

    @Test fun fileRowsShowAndAnnounceShortSizes() {
        compose.setContent {
            ui = LocalContext.current
            MeshCentralMobileTheme {
                Column {
                    FileRow(RemoteFile("report.pdf", type = 3, size = LARGE), enabled = true, onClick = {})
                    FileRow(RemoteFile("notes", type = 3, size = MEDIUM), enabled = true, onClick = {})
                    FileRow(RemoteFile("twin.txt", type = 3, size = SMALL, listingIndex = 1, ambiguousName = true),
                        enabled = true, onClick = {})
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("PDF · ${size(LARGE)}").assertIsDisplayed()
        compose.onNodeWithText(size(MEDIUM)).assertIsDisplayed()
        compose.onNodeWithText("#2 · ${size(SMALL)}").assertIsDisplayed()
        assertNoRawBytes(LARGE, MEDIUM, SMALL)
    }

    @Test fun transferRowsAndBannerShowAndAnnounceShortProgress() {
        compose.setContent {
            ui = LocalContext.current
            MeshCentralMobileTheme {
                Column {
                    TransferQueueRow(QueuedTransfer(1, "backup.iso", LARGE, TransferStatus.Active, bytes = MEDIUM),
                        onCancel = {}, onRetry = {})
                    TransferQueueRow(QueuedTransfer(2, "stream.bin", null, TransferStatus.Active, bytes = SMALL),
                        onCancel = {}, onRetry = {})
                    TransferBanner("backup.iso", MEDIUM, onCancel = {})
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText(ui.getString(R.string.transfer_progress_size, size(MEDIUM), size(LARGE))).assertIsDisplayed()
        compose.onNodeWithText(ui.getString(R.string.transfer_progress, size(SMALL))).assertIsDisplayed()
        compose.onNodeWithText(ui.getString(R.string.files_progress, size(MEDIUM))).assertIsDisplayed()
        assertNoRawBytes(LARGE, MEDIUM, SMALL)
    }

    private companion object {
        const val LARGE = 4_831_838_208L
        const val MEDIUM = 734_003_200L
        const val SMALL = 1_572_864L
    }
}
