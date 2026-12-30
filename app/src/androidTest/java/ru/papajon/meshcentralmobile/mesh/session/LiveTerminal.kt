package ru.papajon.meshcentralmobile.mesh.session

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.DeflaterOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/** Reuse the ready shell for disk probes. Never include a command or shell output in an error. */
internal class LiveTerminal(private val relay: RelayConnection, scope: CoroutineScope) {
    private val frames = relay.incoming.produceIn(scope)
    private val ssh = relay.protocol == RelayProtocol.SshTerminal
    var phase = "connect"
        private set

    suspend fun prepare(username: String, password: String) {
        relay.connect()
        withTimeout(35_000) {
            check(!relay.state.first { it.phase == RelayPhase.Connected || it.ended }.ended)
        }
        if (ssh) {
            phase = "auth"
            withTimeout(20_000) {
                while (true) {
                    val raw = text(frames.receive())
                    if (!raw.startsWith("{")) continue
                    val event = JSONObject(raw)
                    check(!event.optBoolean("askkeypass"))
                    if (event.optString("action") == "sshauth") break
                }
                val auth = JSONObject().put("action", "sshauth").put("username", username)
                    .put("password", password).put("keep", false)
                    .put("cols", 80).put("rows", 24).put("width", 800).put("height", 480)
                check(relay.sendText(auth.toString()))
                while (true) {
                    val raw = text(frames.receive())
                    if (raw == "c" || raw == "cr") break
                    if (raw.startsWith("{")) check(JSONObject(raw).optString("action") !in SSH_ERRORS)
                }
            }
        }
        phase = "output"
        withTimeout(15_000) {
            while (payload(frames.receive()).isEmpty()) continue
        }
        phase = "ready"
    }

    private fun text(frame: RelayFrame) = when (frame) {
        is RelayFrame.Text -> frame.value
        is RelayFrame.Binary -> frame.value.toString(Charsets.UTF_8)
    }

    private fun payload(frame: RelayFrame): String {
        if (!ssh) return if (frame is RelayFrame.Binary) text(frame) else ""
        val raw = text(frame)
        return if (raw.startsWith("~")) raw.drop(1) else ""
    }

    suspend fun run(script: String, timeoutMs: Long = 15_000): String? {
        phase = "send"
        val id = UUID.randomUUID().toString().replace("-", "")
        val packed = ByteArrayOutputStream()
        DeflaterOutputStream(packed).use { it.write(script.toByteArray()) }
        val encoded = Base64.encodeToString(packed.toByteArray(), Base64.NO_WRAP)
        // Keep the command under the Linux PTY line limit. Neither marker occurs in the echo.
        val command = "python3 -c \"import base64,zlib;exec(zlib.decompress(base64.b64decode('$encoded')))\" " +
            "&& printf 'MC_ANDROID_%s\\n' '$id' || printf 'MC_FAILED_%s\\n' '$id'\r"
        check(command.length < 4096)
        check(if (ssh) relay.sendText("~$command") else relay.sendBinary(command.toByteArray()))
        phase = "marker"
        return withTimeout(timeoutMs) {
            val output = StringBuilder()
            while (!output.contains("MC_ANDROID_$id")) {
                output.append(payload(frames.receive()))
                check(output.length <= 65_536)
                if (output.contains("MC_FAILED_$id")) throw CommandFailed()
            }
            phase = "ready"
            DISK.find(output)?.groupValues?.get(1)
        }
    }

    fun close() {
        relay.close()
        frames.cancel()
    }

    class CommandFailed : Exception()

    companion object {
        private val SSH_ERRORS = setOf("autherror", "connectionerror", "sessiontimeout")
        private val DISK = Regex("""MC_DISK ((?:original|complete|partial) (?:ok|absent|type|long|io|missing|changed|short|digest|content) (?:none|[0-9]{1,5}) (?:match|mismatch|unknown))\r*\n""")
    }
}
