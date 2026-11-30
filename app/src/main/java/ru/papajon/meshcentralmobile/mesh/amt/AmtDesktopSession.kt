package ru.papajon.meshcentralmobile.mesh.amt

import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.HttpUrl
import okhttp3.WebSocket
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.input.NativeRemoteInputSink
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.DesktopTransport
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.MouseButton
import ru.papajon.meshcentralmobile.mesh.RemoteDesktopState
import ru.papajon.meshcentralmobile.mesh.tls.serverCertificateFailure
import ru.papajon.meshcentralmobile.mesh.tls.ServerCertificateFailure
import ru.papajon.meshcentralmobile.model.ConnectionState
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Native Intel AMT remote desktop, shown by the same desktop screen as the Mesh Agent desktop.
 *
 * It writes the shared desktop [state] only while it owns the desktop slot; [MeshCentralClient]
 * gives the slot to one transport at a time. There is no automatic reconnect: Intel AMT allows a
 * single KVM viewer, so a retry is an explicit user action.
 */
class AmtDesktopSession(
    private val socketFactory: WebSocket.Factory,
    private val state: MutableStateFlow<RemoteDesktopState>,
    private val authCookie: () -> String?,
    private val onCertificateFailure: (ServerCertificateFailure) -> Unit = {},
) : NativeRemoteInputSink {
    private var baseUrl: HttpUrl? = null
    @Volatile private var device: MeshDevice? = null
    @Volatile private var connection: AmtKvmConnection? = null
    private var frame = AmtFrame()
    private var bitmap: Bitmap? = null
    private var frameVersion = 0L
    private var retriedWithTls1 = false
    @Volatile private var backgroundPaused = false
    @Volatile private var appLocked = false
    @Volatile private var inputSuppressed = false
    private var buttonMask = 0
    private var pointerX = 0
    private var pointerY = 0
    private var shiftDown = false
    private val pressedKeys = mutableSetOf<Int>()

    val active: Boolean get() = device != null

    fun connect(baseUrl: HttpUrl, device: MeshDevice) {
        close(resetState = false)
        this.baseUrl = baseUrl
        this.device = device
        retriedWithTls1 = false
        state.value = RemoteDesktopState(
            connectionState = ConnectionState.LoadingRemoteDesktop,
            device = device,
            message = UiText.Resource(R.string.amt_status_opening),
            viewOnly = !IntelAmtPolicy.inputAllowed(device),
            transport = DesktopTransport.IntelAmt,
        )
        open(tls1Only = false)
    }

    /** Explicit retry from the screen; keeps the device and replaces the WebSocket. */
    fun reconnect() {
        val target = device ?: return
        val server = baseUrl ?: return
        connect(server, target)
    }

    fun disconnect() {
        if (device == null && connection == null) return
        close(resetState = true)
    }

    private fun close(resetState: Boolean) {
        val previous = connection
        connection = null
        synchronized(this) { releaseInput(previous) }
        previous?.close()
        if (resetState) {
            device = null
            baseUrl = null
            synchronized(frame) { bitmap = null }
            if (state.value.transport == DesktopTransport.IntelAmt) state.value = RemoteDesktopState()
        }
    }

    @Synchronized fun setPaused(paused: Boolean) {
        backgroundPaused = paused
        if (paused) releaseInput(connection)
        connection?.setPaused(paused || appLocked)
    }

    @Synchronized fun setAppLocked(locked: Boolean) {
        if (appLocked == locked) return
        appLocked = locked
        if (locked) {
            releaseInput(connection)
            if (device != null) state.update { it.copy(framebuffer = null) }
        }
        connection?.setPaused(locked || backgroundPaused)
        if (!locked && device != null) bitmap?.let { frameBitmap -> state.update { it.copy(framebuffer = frameBitmap) } }
    }

    @Synchronized fun setInputSuppressed(suppressed: Boolean) {
        if (suppressed) releaseInput(connection)
        inputSuppressed = suppressed
    }

    fun requestRefresh(): Boolean = !appLocked && connection?.requestFull() == true

    private fun open(tls1Only: Boolean) {
        val server = baseUrl ?: return
        val target = device ?: return
        val cookie = authCookie()
        if (cookie.isNullOrBlank()) {
            fail(UiText.Resource(R.string.amt_error_session))
            return
        }
        val (port, tls) = IntelAmtPolicy.redirectionPort(target)
        frame = AmtFrame()
        val listener = Listener()
        val created = AmtKvmConnection(socketFactory, frame, listener)
        listener.owner = created
        connection = created
        created.setPaused(backgroundPaused || appLocked)
        created.open(AmtKvmConnection.url(server, target.nodeId, port, tls, cookie, tls1Only))
    }

    private inner class Listener : AmtKvmConnection.Listener {
        var owner: AmtKvmConnection? = null
        private fun current(): Boolean = owner != null && connection === owner && device != null

        override fun onPhase(phase: AmtConnectionPhase) {
            if (!current() || phase == AmtConnectionPhase.Streaming) return
            val text = when (phase) {
                AmtConnectionPhase.Opening, AmtConnectionPhase.Redirecting -> R.string.amt_status_opening
                AmtConnectionPhase.Authenticating -> R.string.amt_status_authenticating
                AmtConnectionPhase.StartingKvm, AmtConnectionPhase.Negotiating -> R.string.amt_status_starting
                AmtConnectionPhase.Streaming -> return
            }
            state.update { if (it.handshakeComplete) it else it.copy(message = UiText.Resource(text)) }
        }

        override fun onRecording() {
            if (current()) state.update { it.copy(recorded = true) }
        }

        override fun onScreen(width: Int, height: Int) {
            if (!current()) return
            synchronized(frame) { bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888) }
            publish(sizeChanged = true)
        }

        override fun onFrame() { if (current()) publish(sizeChanged = false) }

        override fun onEnded(end: AmtConnectionEnd) {
            if (end == AmtConnectionEnd.Closed || !current()) return
            // amt-redir-ws retries once with TLS 1.0 when the relay closed without any data.
            if (end == AmtConnectionEnd.NoRoute && !retriedWithTls1) {
                retriedWithTls1 = true
                connection = null
                open(tls1Only = true)
                return
            }
            connection = null
            if (end is AmtConnectionEnd.Lost) {
                end.error?.serverCertificateFailure()?.let(onCertificateFailure)
            }
            fail(message(end))
        }
    }

    private fun publish(sizeChanged: Boolean) {
        val target: Bitmap
        synchronized(frame) {
            target = bitmap ?: return
            val dirty = frame.takeDirty() ?: if (sizeChanged) intArrayOf(0, 0, frame.width, frame.height) else return
            val (left, top, right, bottom) = dirty.toList()
            val width = minOf(right, target.width) - left
            val height = minOf(bottom, target.height) - top
            if (width > 0 && height > 0) {
                target.setPixels(frame.pixels, top * frame.width + left, frame.width, left, top, width, height)
            }
            frameVersion++
        }
        state.update {
            it.copy(
                connectionState = ConnectionState.Connected,
                framebuffer = if (appLocked) null else target,
                remoteWidth = target.width,
                remoteHeight = target.height,
                frameVersion = frameVersion,
                handshakeComplete = true,
                message = null,
            )
        }
    }

    private fun fail(message: UiText) {
        synchronized(this) { pressedKeys.clear(); buttonMask = 0; shiftDown = false }
        state.update {
            it.copy(connectionState = ConnectionState.Failed, handshakeComplete = false, message = message)
        }
    }

    private fun inputAllowed(): Boolean {
        val current = state.value
        return connection?.streaming == true && !appLocked && !backgroundPaused && !inputSuppressed &&
            current.transport == DesktopTransport.IntelAmt && current.inputEnabled
    }

    private fun send(bytes: ByteArray): Boolean = connection?.send(bytes) == true

    @Synchronized override fun sendRemoteKey(remoteKeyCode: Int, down: Boolean, extended: Boolean): Boolean {
        val keysym = AmtKeysyms.fromVirtualKey(remoteKeyCode, extended, shiftDown) ?: return false
        if (!down && keysym in pressedKeys) {
            pressedKeys.remove(keysym)
            if (AmtKeysyms.isShift(keysym)) shiftDown = pressedKeys.any(AmtKeysyms::isShift)
            return send(AmtInputEncoder.key(keysym, false))
        }
        if (!down) {
            // A letter pressed before Shift changes case; release the variant that was pressed.
            val other = pressedKeys.firstOrNull { it != keysym && it in 0x41..0x7A && it or 0x20 == keysym or 0x20 }
            if (other != null) { pressedKeys.remove(other); return send(AmtInputEncoder.key(other, false)) }
            return false
        }
        if (!inputAllowed()) return false
        val sent = send(AmtInputEncoder.key(keysym, true))
        if (sent) {
            pressedKeys += keysym
            if (AmtKeysyms.isShift(keysym)) shiftDown = true
        }
        return sent
    }

    @Synchronized override fun sendUnicodeText(text: String): Int {
        if (!inputAllowed()) return 0
        var sent = 0
        for (char in text) {
            val key = AmtKeysyms.forChar(char) ?: continue
            val packets = buildList {
                if (key.shift) add(AmtInputEncoder.key(AmtKeysyms.SHIFT_L, true))
                add(AmtInputEncoder.key(key.keysym, true))
                add(AmtInputEncoder.key(key.keysym, false))
                if (key.shift) add(AmtInputEncoder.key(AmtKeysyms.SHIFT_L, false))
            }
            if (!packets.all(::send)) return sent
            sent++
        }
        return sent
    }

    override fun sendCtrlAltDel(): Boolean = inputAllowed() && AmtInputEncoder.ctrlAltDel().all(::send)

    fun sendCtrlShiftEsc(): Boolean = inputAllowed() && AmtInputEncoder.chord(AmtKeysyms.CONTROL_L, AmtKeysyms.SHIFT_L, AmtKeysyms.ESCAPE).all(::send)

    @Synchronized override fun sendMouseMove(x: Int, y: Int): Boolean {
        if (!inputAllowed()) return false
        pointerX = x; pointerY = y
        return send(AmtInputEncoder.pointer(buttonMask, x, y))
    }

    @Synchronized override fun sendMouseButton(x: Int, y: Int, button: MouseButton, down: Boolean): Boolean {
        val bit = AmtInputEncoder.mask(button)
        if (!down && buttonMask and bit != 0) {
            buttonMask = buttonMask and bit.inv()
            if (inputAllowed()) { pointerX = x; pointerY = y }
            return send(AmtInputEncoder.pointer(buttonMask, pointerX, pointerY))
        }
        if (!down || !inputAllowed()) return false
        pointerX = x; pointerY = y
        val sent = send(AmtInputEncoder.pointer(buttonMask or bit, x, y))
        if (sent) buttonMask = buttonMask or bit
        return sent
    }

    override fun sendMouseClick(x: Int, y: Int, button: MouseButton): Boolean =
        sendMouseButton(x, y, button, true) && sendMouseButton(x, y, button, false)

    override fun sendMouseDoubleClick(x: Int, y: Int): Boolean =
        sendMouseClick(x, y, MouseButton.Left) && sendMouseClick(x, y, MouseButton.Left)

    /** Positive deltas scroll up, as for the Mesh Agent; one wheel notch per 120 units. */
    @Synchronized override fun sendMouseScroll(x: Int, y: Int, delta: Float): Boolean {
        if (!inputAllowed() || delta == 0f) return false
        val wheel = if (delta > 0) AmtInputEncoder.WHEEL_UP else AmtInputEncoder.WHEEL_DOWN
        val notches = (abs(delta) / WHEEL_NOTCH).roundToInt().coerceIn(1, MAX_NOTCHES)
        pointerX = x; pointerY = y
        repeat(notches) {
            if (!send(AmtInputEncoder.pointer(buttonMask or wheel, x, y)) || !send(AmtInputEncoder.pointer(buttonMask, x, y))) return false
        }
        return true
    }

    private fun releaseInput(target: AmtKvmConnection?) {
        if (target != null) {
            pressedKeys.forEach { target.send(AmtInputEncoder.key(it, false)) }
            if (buttonMask != 0) target.send(AmtInputEncoder.pointer(0, pointerX, pointerY))
        }
        pressedKeys.clear()
        buttonMask = 0
        shiftDown = false
    }

    companion object {
        private const val WHEEL_NOTCH = 120f
        private const val MAX_NOTCHES = 10

        fun message(end: AmtConnectionEnd): UiText = UiText.Resource(when (end) {
            AmtConnectionEnd.NoRoute -> R.string.amt_error_no_route
            AmtConnectionEnd.SessionRejected -> R.string.amt_error_session
            is AmtConnectionEnd.Protocol -> when (end.failure) {
                AmtFailure.Refused -> R.string.amt_error_busy
                AmtFailure.DigestUnsupported, AmtFailure.AuthenticationRejected -> R.string.amt_error_auth
                AmtFailure.KvmRefused -> R.string.amt_error_kvm_refused
                AmtFailure.Protocol -> R.string.amt_error_protocol
            }
            is AmtConnectionEnd.Lost -> R.string.amt_error_lost
            AmtConnectionEnd.Closed -> R.string.runtime_desktop_session_finished
        })
    }
}
