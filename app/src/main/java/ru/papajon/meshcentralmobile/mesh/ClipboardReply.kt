package ru.papajon.meshcentralmobile.mesh

import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.ClipMessage

/**
 * Resolves a clipboard reply for a pending request without client or Android state.
 *
 * Only an explicit boolean `success:true` acknowledges a write. `success:false` is a rejection.
 * Missing, null or non-boolean success values leave a write unconfirmed and are reported as an
 * invalid reply, not as an acknowledgement or a permission denial. Reads keep using `data`.
 */
internal object ClipboardReply {
    /** Returns null when the reply belongs to the other clipboard operation and must be ignored. */
    fun resolve(
        kind: ClipboardKind,
        nodeId: String,
        text: String?,
        message: ClipMessage,
    ): ClipboardTransfer? {
        val matchesKind = when (kind) {
            ClipboardKind.Fetch -> message.type == "getclip"
            ClipboardKind.Send -> message.type == "setclip"
        }
        if (!matchesKind) return null
        return when (kind) {
            ClipboardKind.Fetch -> when {
                message.success == false -> failed(kind, nodeId, R.string.runtime_clipboard_rejected)
                message.data == null -> failed(kind, nodeId, R.string.runtime_clipboard_empty_response)
                else -> ClipboardTransfer(
                    kind = kind,
                    nodeId = nodeId,
                    text = message.data,
                    status = ClipboardStatus.Success,
                    detail = UiText.resource(R.string.runtime_clipboard_received_chars, message.data.length),
                )
            }

            ClipboardKind.Send -> when (message.success) {
                true -> ClipboardTransfer(
                    kind = kind,
                    nodeId = nodeId,
                    text = text,
                    status = ClipboardStatus.Success,
                    detail = UiText.Resource(R.string.runtime_clipboard_sent),
                )
                false -> failed(kind, nodeId, R.string.runtime_clipboard_rejected)
                // Missing, null and non-boolean values prove neither acceptance nor rejection.
                null -> failed(kind, nodeId, R.string.runtime_clipboard_send_invalid_reply)
            }
        }
    }

    /** No matching reply arrived within the client timeout. */
    fun timeout(kind: ClipboardKind, nodeId: String): ClipboardTransfer = failed(
        kind,
        nodeId,
        if (kind == ClipboardKind.Fetch) R.string.runtime_clipboard_fetch_timeout
        else R.string.runtime_clipboard_send_unconfirmed,
    )

    private fun failed(kind: ClipboardKind, nodeId: String, detail: Int): ClipboardTransfer =
        ClipboardTransfer(
            kind = kind,
            nodeId = nodeId,
            status = ClipboardStatus.Failed,
            detail = UiText.Resource(detail),
        )
}
