package ru.papajon.meshcentralmobile.security

/**
 * A cancellable boundary for snapshots and short commits. Keystore work happens between them.
 * A child also requires its owner to be current at the same commit point.
 */
internal class CredentialOperation(
    private val owner: CredentialOperation? = null,
    private val monitor: Any = Any(),
    private val isCurrent: () -> Boolean = { true },
) {
    private var cancelled = false

    fun cancel() = synchronized(monitor) { cancelled = true }

    fun <T> whileCurrent(action: () -> T): T? {
        fun run() = synchronized(monitor) {
            if (cancelled || !isCurrent()) null else action()
        }
        return if (owner == null) run() else owner.whileCurrent(::run)
    }

    companion object {
        val unrestricted: CredentialOperation get() = CredentialOperation()
    }
}
