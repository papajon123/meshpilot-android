package ru.papajon.meshcentralmobile.mesh.amt

import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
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

/** The drawable copy of the remote screen. Android uses a bitmap; JVM tests use an array. */
interface AmtSurface {
    val width: Int
    val height: Int
    val bitmap: Bitmap?
    /** Same contract as [Bitmap.setPixels]: throws when the region or stride does not fit. */
    fun setPixels(pixels: IntArray, offset: Int, stride: Int, x: Int, y: Int, width: Int, height: Int)
}

class BitmapSurface(override val width: Int, override val height: Int) : AmtSurface {
    override val bitmap: Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    override fun setPixels(pixels: IntArray, offset: Int, stride: Int, x: Int, y: Int, width: Int, height: Int) =
        bitmap.setPixels(pixels, offset, stride, x, y, width, height)
}

/** A session ended in a way only a new user action can change; it no longer needs the desktop slot. */
data class AmtSessionFailure(val generation: Long, val nodeId: String, val reason: UiText)

/**
 * Native Intel AMT remote desktop, shown by the same desktop screen as the Mesh Agent desktop.
 *
 * It writes the shared desktop [state] only while it owns the desktop slot; [MeshCentralClient]
 * gives the slot to one transport at a time. There is no automatic reconnect: Intel AMT allows a
 * single KVM viewer, so a retry is an explicit user action. The input policy is read from the
 * current device list and server features at every input event, never from a connect-time copy.
 * An explicit loss of access ends the session through [onAccessLost]; see [AmtAccessLoss].
 */
class AmtDesktopSession(
    private val socketFactory: WebSocket.Factory,
    private val state: MutableStateFlow<RemoteDesktopState>,
    private val authCookie: () -> String?,
    /** The device as the client currently knows it, or null when it is gone. */
    private val currentDevice: (String) -> MeshDevice?,
    /** `serverinfo.features2`, or null before it is known. */
    private val features2: () -> Long?,
    private val onCertificateFailure: (ServerCertificateFailure) -> Unit = {},
    private val surfaceFactory: (Int, Int) -> AmtSurface = ::BitmapSurface,
    private val negotiationTimeoutMillis: Long = AmtKvmConnection.NEGOTIATION_TIMEOUT_MILLIS,
) : NativeRemoteInputSink {
    private val lock = Any()
    private var baseUrl: HttpUrl? = null
    @Volatile private var device: MeshDevice? = null
    /** The group of [device] at open or the last reported move; null when unknown or contradicted. */
    private var group: String? = null
    @Volatile private var connection: AmtKvmConnection? = null
    @Volatile private var frame = AmtFrame()
    private var surface: AmtSurface? = null
    private var frameVersion = 0L
    private var generation = 0L
    private var retriedWithTls1 = false
    /** The current session already reported its terminal failure; the slot is being released. */
    private var ended = false
    /** Set by [onAccessLost]: this session never opens a relay again, not even on Retry. */
    private var lostAccess = false
    @Volatile private var backgroundPaused = false
    @Volatile private var appLocked = false
    @Volatile private var inputSuppressed = false
    private var buttonMask = 0
    private var pointerX = 0
    private var pointerY = 0
    private var shiftDown = false
    private val pressedKeys = mutableSetOf<Int>()

    private val _failures = MutableSharedFlow<AmtSessionFailure>(replay = 1, extraBufferCapacity = 4)
    /** Terminal failures, tagged with the [connect] generation they belong to. */
    val failures: SharedFlow<AmtSessionFailure> = _failures

    val active: Boolean get() = device != null

    /** Opens a new session and returns its generation for [failures]. */
    fun connect(baseUrl: HttpUrl, device: MeshDevice): Long = requireNotNull(start(baseUrl, device, retryOf = null))

    /**
     * A new session, or with [retryOf] the Retry of the session of that generation: refused (null) when
     * that session lost access or was replaced since Retry read it. A loss between publishing the open
     * and creating the socket changes the generation, so no socket is created.
     */
    private fun start(baseUrl: HttpUrl, device: MeshDevice, retryOf: Long?): Long? {
        val created: Long
        val previous = synchronized(lock) {
            if (retryOf != null && (lostAccess || generation != retryOf)) return null
            val old = detachLocked()
            generation++
            created = generation
            this.baseUrl = baseUrl
            this.device = device
            group = device.meshId.ifBlank { null }
            retriedWithTls1 = false
            ended = false
            lostAccess = false
            state.value = RemoteDesktopState(
                connectionState = ConnectionState.LoadingRemoteDesktop,
                device = device,
                message = UiText.Resource(R.string.amt_status_opening),
                viewOnly = !IntelAmtPolicy.inputAllowed(currentDevice(device.nodeId) ?: device, features2()),
                transport = DesktopTransport.IntelAmt,
            )
            old
        }
        previous?.close()
        synchronized(lock) { if (generation == created && !lostAccess) open(tls1Only = false) }
        return created
    }

    /**
     * Explicit retry: uses the device as it is now, so revoked rights or credentials are honoured. A
     * session that lost access stays ended.
     */
    fun reconnect(): Long? {
        val (server, target, retryOf) = synchronized(lock) {
            if (lostAccess) return null
            Triple(baseUrl ?: return null, device ?: return null, generation)
        }
        val now = currentDevice(target.nodeId)
        val availability = now?.let(IntelAmtPolicy::kvm)
        if (now == null || availability != AmtKvmAvailability.Available) {
            val previous = synchronized(lock) { detachLocked() }
            previous?.close()
            synchronized(lock) {
                if (lostAccess) return null
                generation++
                terminalLocked(UiText.Resource(availability?.reason() ?: R.string.amt_reason_not_connected))
            }
            return null
        }
        return start(server, now, retryOf)
    }

    /**
     * An explicit loss of access that covers this session's device: close the relay, free the frame and
     * report the reason that releases the desktop slot. Irreversible for this session: later list
     * updates and Retry do not reopen it; only a new [connect] does.
     */
    fun onAccessLost(loss: AmtAccessLoss) {
        val previous = synchronized(lock) {
            val target = device ?: return
            if (lostAccess || !loss.covers(target.nodeId, establishedGroupLocked(target.nodeId))) return
            lostAccess = true
            val old = detachLocked()
            if (ended) {
                // Already ending for another reason and the slot is being released: show why it cannot come back.
                if (state.value.transport == DesktopTransport.IntelAmt) state.update { it.copy(message = loss.reason) }
            } else {
                terminalLocked(loss.reason)
            }
            // Invalidates an open in progress and its socket's callbacks.
            generation++
            old
        }
        previous?.close()
    }

    /** The server moved [nodeId] to [meshId], or to a group it did not name (null). */
    fun onDeviceMoved(nodeId: String, meshId: String?) {
        synchronized(lock) { if (device?.nodeId == nodeId) group = meshId }
    }

    /** Record contradictory list evidence even if the state-flow observer misses that snapshot. */
    fun onDeviceListUpdated(devices: List<MeshDevice>) {
        synchronized(lock) {
            val target = device ?: return
            reconcileGroupLocked(devices.firstOrNull { it.nodeId == target.nodeId })
        }
    }

    /** A contradicted group stays ambiguous until an explicit move or a new session establishes it. */
    private fun reconcileGroupLocked(listed: MeshDevice?) {
        val listedGroup = listed?.meshId?.ifBlank { null }
        if (listedGroup != null && listedGroup != group) group = null
    }

    /**
     * Keep established membership while the list is loading or no longer shows the device, but
     * never restore a group that a current list has already contradicted.
     */
    private fun establishedGroupLocked(nodeId: String): String? {
        reconcileGroupLocked(currentDevice(nodeId))
        return group
    }

    fun disconnect() {
        val previous = synchronized(lock) {
            if (device == null && connection == null) return
            val old = detachLocked()
            generation++
            device = null
            baseUrl = null
            if (state.value.transport == DesktopTransport.IntelAmt) state.value = RemoteDesktopState()
            old
        }
        previous?.close()
    }

    /** The network is gone: the relay cannot survive it. Keep the device so Retry stays possible. */
    fun onNetworkLost() {
        val previous = synchronized(lock) {
            if (device == null || connection == null) return
            val old = detachLocked()
            state.update {
                it.copy(connectionState = ConnectionState.Failed, handshakeComplete = false, framebuffer = null,
                    message = UiText.Resource(R.string.amt_error_lost))
            }
            old
        }
        previous?.close()
    }

    /**
     * Device list or server features changed: apply the current input policy at once. A confirmed
     * revocation (the device is still listed and its rights now deny remote control, Intel AMT or the
     * desktop) ends the session, as admission would refuse it.
     */
    fun refreshPolicy() {
        val revoked = synchronized(lock) {
            val target = device ?: return
            val now = currentDevice(target.nodeId)
            reconcileGroupLocked(now)
            if (now != null && connection != null && IntelAmtPolicy.accessDenied(now)) {
                val old = detachLocked()
                terminalLocked(UiText.Resource(R.string.amt_reason_denied))
                old
            } else null
        }
        if (revoked != null) { revoked.close(); return }
        synchronized(lock) {
            val target = device ?: return
            val allowed = IntelAmtPolicy.inputAllowed(currentDevice(target.nodeId), features2())
            if (!allowed) releaseInputLocked(connection)
            if (state.value.transport == DesktopTransport.IntelAmt && state.value.viewOnly == allowed) {
                state.update { it.copy(viewOnly = !allowed) }
            }
        }
    }

    fun setPaused(paused: Boolean) = synchronized(lock) {
        backgroundPaused = paused
        if (paused) releaseInputLocked(connection)
        connection?.setPaused(paused || appLocked)
    }

    fun setAppLocked(locked: Boolean) = synchronized(lock) {
        if (appLocked == locked) return
        appLocked = locked
        if (locked) {
            releaseInputLocked(connection)
            if (device != null) state.update { it.copy(framebuffer = null) }
        }
        connection?.setPaused(locked || backgroundPaused)
        if (!locked && device != null) surface?.bitmap?.let { frameBitmap -> state.update { it.copy(framebuffer = frameBitmap) } }
    }

    fun setInputSuppressed(suppressed: Boolean) = synchronized(lock) {
        if (suppressed) releaseInputLocked(connection)
        inputSuppressed = suppressed
    }

    fun requestRefresh(): Boolean = !appLocked && connection?.requestFull() == true

    /** Frees the frame buffers; for tests and diagnostics. */
    internal val retainedPixels: Int get() = frame.pixels.size + (surface?.let { it.width * it.height } ?: 0)

    /** Detaches the current connection and frees the frame; the caller closes it outside the lock. */
    private fun detachLocked(): AmtKvmConnection? {
        val old = connection
        connection = null
        releaseInputLocked(old)
        frame.release()
        surface = null
        return old
    }

    /** Called with [lock] held. */
    private fun open(tls1Only: Boolean) {
        val server = baseUrl ?: return
        val target = device ?: return
        val cookie = authCookie()
        if (cookie.isNullOrBlank()) {
            terminalLocked(UiText.Resource(R.string.amt_error_session))
            return
        }
        val (port, tls) = IntelAmtPolicy.redirectionPort(target)
        frame = AmtFrame()
        val listener = Listener(generation)
        val created = AmtKvmConnection(socketFactory, frame, listener, negotiationTimeoutMillis = negotiationTimeoutMillis)
        listener.owner = created
        connection = created
        created.setPaused(backgroundPaused || appLocked)
        created.open(AmtKvmConnection.url(server, target.nodeId, port, tls, cookie, tls1Only))
    }

    private inner class Listener(private val generation: Long) : AmtKvmConnection.Listener {
        @Volatile var owner: AmtKvmConnection? = null
        private fun currentLocked(): Boolean =
            owner != null && connection === owner && device != null && generation == this@AmtDesktopSession.generation

        override fun onPhase(phase: AmtConnectionPhase) {
            val text = when (phase) {
                AmtConnectionPhase.Opening, AmtConnectionPhase.Redirecting -> R.string.amt_status_opening
                AmtConnectionPhase.Authenticating -> R.string.amt_status_authenticating
                AmtConnectionPhase.StartingKvm, AmtConnectionPhase.Negotiating -> R.string.amt_status_starting
                AmtConnectionPhase.Streaming -> return
            }
            synchronized(lock) {
                if (currentLocked()) state.update { if (it.handshakeComplete) it else it.copy(message = UiText.Resource(text)) }
            }
        }

        override fun onRecording() {
            synchronized(lock) { if (currentLocked()) state.update { it.copy(recorded = true) } }
        }

        override fun onScreen(width: Int, height: Int) = publish(this::currentLocked)

        override fun onFrame() = publish(this::currentLocked)

        override fun onEnded(end: AmtConnectionEnd) {
            if (end == AmtConnectionEnd.Closed) return
            synchronized(lock) {
                if (!currentLocked()) return
                // amt-redir-ws retries once with TLS 1.0 when an established relay closed without any
                // data. A connection that never opened (for example a rejected certificate) is not retried.
                if (end == AmtConnectionEnd.NoRouteOrRefused && !retriedWithTls1 && owner?.receivedData == false) {
                    retriedWithTls1 = true
                    connection = null
                    open(tls1Only = true)
                    return
                }
                val error = (end as? AmtConnectionEnd.Lost)?.error ?: (end as? AmtConnectionEnd.Interrupted)?.error
                    ?: (end as? AmtConnectionEnd.ConnectFailed)?.error
                // The same trust path as every other relay: the client shows the certificate decision.
                error?.serverCertificateFailure()?.let(onCertificateFailure)
                if (end is AmtConnectionEnd.Lost) {
                    // A dropped desktop keeps its slot for an explicit Retry.
                    detachLocked()
                    state.update {
                        it.copy(connectionState = ConnectionState.Failed, handshakeComplete = false, framebuffer = null,
                            message = message(end))
                    }
                } else {
                    detachLocked()
                    terminalLocked(message(end))
                }
            }
        }
    }

    /** Copies changed pixels into a surface that always has the frame's current size. */
    private fun publish(current: () -> Boolean) {
        synchronized(lock) {
            if (!current()) return
            val target: AmtSurface
            synchronized(frame) {
                val width = frame.width
                val height = frame.height
                if (width == 0 || height == 0) return
                var dirty = frame.takeDirty()
                val existing = surface
                target = if (existing == null || existing.width != width || existing.height != height) {
                    // Drop the old surface before allocating the new one; copy the whole new frame.
                    surface = null
                    dirty = intArrayOf(0, 0, width, height)
                    surfaceFactory(width, height).also { surface = it }
                } else existing
                val area = dirty ?: return
                val left = area[0].coerceIn(0, width)
                val top = area[1].coerceIn(0, height)
                val copyWidth = area[2].coerceAtMost(width) - left
                val copyHeight = area[3].coerceAtMost(height) - top
                if (copyWidth > 0 && copyHeight > 0) {
                    target.setPixels(frame.pixels, top * width + left, width, left, top, copyWidth, copyHeight)
                }
                frameVersion++
            }
            state.update {
                it.copy(
                    connectionState = ConnectionState.Connected,
                    framebuffer = if (appLocked) null else target.bitmap,
                    remoteWidth = target.width,
                    remoteHeight = target.height,
                    frameVersion = frameVersion,
                    handshakeComplete = true,
                    message = null,
                )
            }
        }
    }

    /** Called with [lock] held: show the reason and announce that the desktop slot can be released. */
    private fun terminalLocked(message: UiText) {
        ended = true
        pressedKeys.clear(); buttonMask = 0; shiftDown = false
        state.update {
            it.copy(connectionState = ConnectionState.Failed, handshakeComplete = false, framebuffer = null, message = message)
        }
        device?.let { _failures.tryEmit(AmtSessionFailure(generation, it.nodeId, message)) }
    }

    private fun inputAllowed(): Boolean {
        val target = device ?: return false
        return connection?.streaming == true && !appLocked && !backgroundPaused && !inputSuppressed &&
            state.value.transport == DesktopTransport.IntelAmt &&
            IntelAmtPolicy.inputAllowed(currentDevice(target.nodeId), features2())
    }

    private fun send(bytes: ByteArray): Boolean = connection?.send(bytes) == true

    override fun sendRemoteKey(remoteKeyCode: Int, down: Boolean, extended: Boolean): Boolean = synchronized(lock) {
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
        sent
    }

    override fun sendUnicodeText(text: String): Int = synchronized(lock) {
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
        sent
    }

    override fun sendCtrlAltDel(): Boolean = synchronized(lock) { inputAllowed() && AmtInputEncoder.ctrlAltDel().all(::send) }

    fun sendCtrlShiftEsc(): Boolean = synchronized(lock) {
        inputAllowed() && AmtInputEncoder.chord(AmtKeysyms.CONTROL_L, AmtKeysyms.SHIFT_L, AmtKeysyms.ESCAPE).all(::send)
    }

    override fun sendMouseMove(x: Int, y: Int): Boolean = synchronized(lock) {
        if (!inputAllowed()) return false
        pointerX = x; pointerY = y
        send(AmtInputEncoder.pointer(buttonMask, x, y))
    }

    override fun sendMouseButton(x: Int, y: Int, button: MouseButton, down: Boolean): Boolean = synchronized(lock) {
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
        sent
    }

    override fun sendMouseClick(x: Int, y: Int, button: MouseButton): Boolean =
        sendMouseButton(x, y, button, true) && sendMouseButton(x, y, button, false)

    override fun sendMouseDoubleClick(x: Int, y: Int): Boolean =
        sendMouseClick(x, y, MouseButton.Left) && sendMouseClick(x, y, MouseButton.Left)

    /** Positive deltas scroll up, as for the Mesh Agent; one wheel notch per 120 units. */
    override fun sendMouseScroll(x: Int, y: Int, delta: Float): Boolean = synchronized(lock) {
        if (!inputAllowed() || delta == 0f) return false
        val wheel = if (delta > 0) AmtInputEncoder.WHEEL_UP else AmtInputEncoder.WHEEL_DOWN
        val notches = (abs(delta) / WHEEL_NOTCH).roundToInt().coerceIn(1, MAX_NOTCHES)
        pointerX = x; pointerY = y
        repeat(notches) {
            if (!send(AmtInputEncoder.pointer(buttonMask or wheel, x, y)) || !send(AmtInputEncoder.pointer(buttonMask, x, y))) return false
        }
        true
    }

    /** Releases what this client pressed, on the connection that carried it. */
    private fun releaseInputLocked(target: AmtKvmConnection?) {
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

        fun message(end: AmtConnectionEnd): UiText {
            // Connection and certificate errors read exactly as for every other relay in the app.
            if (end is AmtConnectionEnd.ConnectFailed) return ru.papajon.meshcentralmobile.mesh.MeshConnectionError.describe(end.error, end.httpCode)
            return UiText.Resource(when (end) {
            AmtConnectionEnd.NoRouteOrRefused -> R.string.amt_error_no_route
            AmtConnectionEnd.Timeout -> R.string.amt_error_timeout
            AmtConnectionEnd.SessionRejected -> R.string.amt_error_session
            is AmtConnectionEnd.Protocol -> when (end.failure) {
                AmtFailure.Refused -> R.string.amt_error_busy
                AmtFailure.DigestUnsupported -> R.string.amt_error_auth_method
                AmtFailure.AuthenticationRejected -> R.string.amt_error_auth
                AmtFailure.KvmRefused -> R.string.amt_error_kvm_refused
                AmtFailure.Protocol -> R.string.amt_error_protocol
                AmtFailure.ScreenTooLarge -> R.string.amt_error_screen_too_large
            }
            is AmtConnectionEnd.Interrupted -> R.string.amt_error_interrupted
            is AmtConnectionEnd.ConnectFailed -> R.string.runtime_connection_lost
            is AmtConnectionEnd.Lost -> R.string.amt_error_lost
            AmtConnectionEnd.Closed -> R.string.runtime_desktop_session_finished
        })
        }

        fun AmtKvmAvailability.reason(): Int = when (this) {
            AmtKvmAvailability.Available -> R.string.amt_reason_available
            AmtKvmAvailability.Denied -> R.string.amt_reason_denied
            AmtKvmAvailability.NotActivated -> R.string.amt_reason_not_activated
            AmtKvmAvailability.NoKvm -> R.string.amt_reason_no_kvm
            AmtKvmAvailability.NoCredentials -> R.string.amt_reason_no_credentials
            AmtKvmAvailability.NotConnected -> R.string.amt_reason_not_connected
        }
    }
}
