package ru.papajon.meshcentralmobile.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText

/** Synthetic control replies for pending clipboard requests. No server or Android state is used. */
class ClipboardReplyTest {
    private val node = "node//test"
    private val sentText = "synthetic clipboard text"

    private fun reply(raw: String): MeshControlEvent.ClipMessage =
        MeshControlParser.parse(raw) as MeshControlEvent.ClipMessage

    private fun write(raw: String): ClipboardTransfer =
        requireNotNull(ClipboardReply.resolve(ClipboardKind.Send, node, sentText, reply(raw)))

    private fun read(raw: String): ClipboardTransfer =
        requireNotNull(ClipboardReply.resolve(ClipboardKind.Fetch, node, null, reply(raw)))

    private fun assertFailed(result: ClipboardTransfer, detail: Int) {
        assertEquals(ClipboardStatus.Failed, result.status)
        assertEquals(node, result.nodeId)
        assertEquals(UiText.Resource(detail), result.detail)
        assertNull(result.text)
    }

    @Test
    fun onlyExplicitBooleanTrueAcknowledgesAWrite() {
        val result = write("""{"action":"msg","type":"setclip","success":true,"nodeid":"node//test"}""")

        assertEquals(ClipboardKind.Send, result.kind)
        assertEquals(node, result.nodeId)
        assertEquals(sentText, result.text)
        assertEquals(ClipboardStatus.Success, result.status)
        assertEquals(UiText.Resource(R.string.runtime_clipboard_sent), result.detail)
    }

    @Test
    fun explicitFalseIsARejection() {
        for (raw in listOf(
            """{"action":"msg","type":"setclip","success":false}""",
            """{"action":"msg","type":"setclip","success":false,"data":"ignored","tag":"android-1"}""",
        )) assertFailed(write(raw), R.string.runtime_clipboard_rejected)
    }

    @Test
    fun missingNullStringAndNumericSuccessDoNotAcknowledgeAWrite() {
        for (raw in listOf(
            """{"action":"msg","type":"setclip"}""",
            """{"action":"msg","type":"setclip","nodeid":"node//test","tag":"android-1"}""",
            """{"action":"msg","type":"setclip","success":null}""",
            """{"action":"msg","type":"setclip","success":"true"}""",
            """{"action":"msg","type":"setclip","success":"false"}""",
            """{"action":"msg","type":"setclip","success":1}""",
            """{"action":"msg","type":"setclip","success":0}""",
            """{"action":"msg","type":"setclip","success":[true]}""",
            """{"action":"msg","type":"setclip","success":{"value":true}}""",
        )) {
            val result = write(raw)
            assertFailed(result, R.string.runtime_clipboard_send_invalid_reply)
            assertNotEquals(UiText.Resource(R.string.runtime_clipboard_sent), result.detail)
            assertNotEquals(UiText.Resource(R.string.runtime_clipboard_rejected), result.detail)
            assertNotEquals(UiText.Resource(R.string.runtime_clipboard_send_unconfirmed), result.detail)
        }
    }

    @Test
    fun malformedWriteReplyIsDistinctFromTimeout() {
        val malformed = write("""{"action":"msg","type":"setclip"}""")
        val timeout = ClipboardReply.timeout(ClipboardKind.Send, node)

        assertFailed(malformed, R.string.runtime_clipboard_send_invalid_reply)
        assertFailed(timeout, R.string.runtime_clipboard_send_unconfirmed)
        assertNotEquals(
            (malformed.detail as UiText.Resource).id,
            (timeout.detail as UiText.Resource).id,
        )
    }

    @Test
    fun timeoutDetailDependsOnThePendingOperation() {
        assertFailed(ClipboardReply.timeout(ClipboardKind.Fetch, node), R.string.runtime_clipboard_fetch_timeout)
        assertFailed(ClipboardReply.timeout(ClipboardKind.Send, node), R.string.runtime_clipboard_send_unconfirmed)
    }

    @Test
    fun readsStillUseDataWhenSuccessIsMissingOrNonBoolean() {
        for (raw in listOf(
            """{"action":"msg","type":"getclip","data":"synthetic"}""",
            """{"action":"msg","type":"getclip","success":true,"data":"synthetic"}""",
            """{"action":"msg","type":"getclip","success":null,"data":"synthetic"}""",
            """{"action":"msg","type":"getclip","success":"true","data":"synthetic"}""",
            """{"action":"msg","type":"getclip","success":"false","data":"synthetic"}""",
            """{"action":"msg","type":"getclip","success":1,"data":"synthetic"}""",
        )) {
            val result = read(raw)
            assertEquals(ClipboardKind.Fetch, result.kind)
            assertEquals(node, result.nodeId)
            assertEquals("synthetic", result.text)
            assertEquals(ClipboardStatus.Success, result.status)
            assertEquals(
                UiText.resource(R.string.runtime_clipboard_received_chars, "synthetic".length),
                result.detail,
            )
        }
    }

    @Test
    fun explicitRejectionStillOverridesReadData() {
        assertFailed(
            read("""{"action":"msg","type":"getclip","success":false,"data":"ignored"}"""),
            R.string.runtime_clipboard_rejected,
        )
    }

    @Test
    fun missingReadDataStillFailsWithMissingOrPositiveSuccess() {
        for (raw in listOf(
            """{"action":"msg","type":"getclip"}""",
            """{"action":"msg","type":"getclip","success":true}""",
            """{"action":"msg","type":"getclip","success":null,"data":null}""",
            """{"action":"msg","type":"getclip","success":"true"}""",
        )) assertFailed(read(raw), R.string.runtime_clipboard_empty_response)
    }

    @Test
    fun replyForTheOtherClipboardOperationIsIgnored() {
        assertNull(
            ClipboardReply.resolve(
                ClipboardKind.Fetch, node, null,
                reply("""{"action":"msg","type":"setclip","success":true,"data":"synthetic"}"""),
            ),
        )
        assertNull(
            ClipboardReply.resolve(
                ClipboardKind.Send, node, sentText,
                reply("""{"action":"msg","type":"getclip","data":"synthetic"}"""),
            ),
        )
    }
}
