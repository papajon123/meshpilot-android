package ru.papajon.meshcentralmobile.security

import ru.papajon.meshcentralmobile.json.optText

import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** One active account per profile, exactly like its credentials. The backing record MUST be encrypted. */
class RememberedDeviceStore internal constructor(
    private val read: () -> String?,
    private val prepareWrite: (String, CredentialOperation) -> (() -> Unit)?,
    private val remove: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val decode: (String) -> String = { it },
    private val removeIfMatches: ((String) -> Unit)? = null,
) {
    class Device internal constructor(val cookie: String, val expiresAt: Long, val trust: RememberedDeviceTrust) {
        override fun toString(): String = "RememberedDevice(expiresAt=$expiresAt)"
    }

    fun save(serverUrl: String, username: String, cookie: String, days: Int, trust: RememberedDeviceTrust): Boolean {
        return saveIfCurrent(serverUrl, username, cookie, days, trust) { true } != null
    }

    internal fun saveIfCurrent(
        serverUrl: String, username: String, cookie: String, days: Int, trust: RememberedDeviceTrust,
        operation: CredentialOperation = CredentialOperation.unrestricted,
        isCurrent: () -> Boolean,
    ): Long? {
        val server = CredentialScope.normalize(serverUrl) ?: return null
        if (username.isBlank() || days <= 0 || !validCookie(cookie) || operation.whileCurrent(isCurrent) != true) return null
        val created = now()
        val expires = runCatching { Math.addExact(created, days * DAY_MILLIS) }.getOrNull() ?: return null
        val write = prepareWrite(JSONObject().put("server", server).put("username", username.trim())
            .put("cookie", cookie).put("createdAt", created).put("expiresAt", expires).put("days", days)
            .put("trust", encodeTrust(trust)).toString(), operation) ?: return null
        return operation.whileCurrent {
            synchronized(this) {
                if (!isCurrent()) return@synchronized null
                write()
                expires
            }
        }
    }

    fun get(serverUrl: String, username: String): Device? =
        readDevice(serverUrl, username, CredentialOperation.unrestricted)

    internal fun prepareSignIn(serverUrl: String, username: String, trust: RememberedDeviceTrust?,
        operation: CredentialOperation): Long? =
        readDevice(serverUrl, username, operation, checkTrust = true, expectedTrust = trust)?.expiresAt

    private fun readDevice(
        serverUrl: String, username: String, operation: CredentialOperation,
        checkTrust: Boolean = false, expectedTrust: RememberedDeviceTrust? = null,
    ): Device? {
        val (snapshot, json) = readRecord(operation) ?: return null
        val expires = json.optLong("expiresAt", 0)
        val created = json.optLong("createdAt", Long.MAX_VALUE)
        val cookie = json.optText("cookie")
        val trust = decodeTrust(json.optText("trust"))
        if (trust == null || now() >= expires || now() < created || !validCookie(cookie)) {
            discard(snapshot, operation)
            return null
        }
        val sameAccount = CredentialScope.matches(json.optText("server"), serverUrl) &&
            json.optText("username") == username.trim()
        if (!sameAccount || (checkTrust && trust != expectedTrust)) {
            if (checkTrust) discard(snapshot, operation)
            return null
        }
        return Device(cookie, expires, trust)
    }

    /** Used only by the control client's CookieJar, never by relays or the WebView. */
    fun cookieForRequest(serverUrl: String, username: String, requestUrl: HttpUrl, allowHttp: Boolean,
        trust: RememberedDeviceTrust?): Cookie? {
        val server = CredentialScope.normalize(serverUrl)?.toHttpUrlOrNull() ?: return null
        if (trust == null) return null
        if (!server.isHttps && !allowHttp) return null
        if (server.isHttps == (trust == RememberedDeviceTrust.DebugHttp)) return null
        // loginKey gates the same control endpoint; no other query auth, duplicates or fragments
        // may broaden the remembered-cookie destination.
        if (requestUrl.queryParameterValues("key").size > 1 ||
            requestUrl.newBuilder().removeAllQueryParameters("key").build() != server.resolve("control.ashx")) return null
        val device = get(serverUrl, username) ?: return null
        if (device.trust != trust) return null
        return Cookie.Builder().name("twofactor").value(device.cookie).hostOnlyDomain(server.host)
            .path(requestUrl.encodedPath).expiresAt(device.expiresAt).httpOnly()
            .apply { if (server.isHttps) secure() }.build()
    }

    @Synchronized
    fun clear() = remove()

    /** Restoring the same saved pin at startup is not a new trust approval. */
    fun bindTrust(trust: RememberedDeviceTrust?) {
        val operation = CredentialOperation.unrestricted
        val (snapshot, json) = readRecord(operation) ?: return
        if (trust == null || decodeTrust(json.optText("trust")) != trust) discard(snapshot, operation)
    }

    /** Switching endpoint/account must destroy the old record, including after a process restart. */
    fun bind(serverUrl: String, username: String? = null) {
        val operation = CredentialOperation.unrestricted
        val (snapshot, json) = readRecord(operation) ?: return
        if (!CredentialScope.matches(json.optText("server"), serverUrl) ||
            (username != null && json.optText("username") != username.trim())) discard(snapshot, operation)
    }

    private fun readRecord(operation: CredentialOperation): Pair<String, JSONObject>? {
        val snapshot = runCatching { operation.whileCurrent { synchronized(this) { read() } } }.getOrNull() ?: return null
        // A failure to access Keystore is not evidence that the remembered device is invalid.
        val payload = runCatching { decode(snapshot) }.getOrNull() ?: return null
        val json = runCatching { JSONObject(payload) }.getOrElse {
            discard(snapshot, operation)
            return null
        }
        return snapshot to json
    }

    private fun discard(snapshot: String, operation: CredentialOperation) {
        operation.whileCurrent {
            synchronized(this) {
                if (removeIfMatches != null) removeIfMatches.invoke(snapshot)
                else if (read() == snapshot) remove()
            }
        }
    }

    companion object {
        const val DEFAULT_DAYS = 30
        private const val DAY_MILLIS = 86_400_000L

        private fun encodeTrust(trust: RememberedDeviceTrust): String = when (trust) {
            RememberedDeviceTrust.Platform -> "platform"
            is RememberedDeviceTrust.Pinned -> "spki:${trust.spkiSha256}"
            RememberedDeviceTrust.DebugHttp -> "debug-http"
        }

        private fun decodeTrust(value: String): RememberedDeviceTrust? = when {
            value == "platform" -> RememberedDeviceTrust.Platform
            value == "debug-http" -> RememberedDeviceTrust.DebugHttp
            value.matches(Regex("spki:[0-9a-f]{64}")) -> RememberedDeviceTrust.Pinned(value.removePrefix("spki:"))
            else -> null
        }

        /** Zero disables issuance; malformed/nonpositive values have the server's 30-day fallback. */
        fun durationDays(value: Any?): Int {
            val number = (value as? Number)?.toDouble() ?: return DEFAULT_DAYS
            if (number == 0.0) return 0
            if (!number.isFinite() || number < 1) return DEFAULT_DAYS
            // Round down fractional durations: never retain a cookie beyond its server-side lifetime.
            return number.coerceAtMost(Int.MAX_VALUE.toDouble()).toInt()
        }

        fun validCookie(value: String): Boolean = value.length in 1..8192 && value.all {
            it.code in 0x21..0x7e && it !in "\";,\\"
        }
    }
}
