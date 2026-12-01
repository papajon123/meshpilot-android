package ru.papajon.meshcentralmobile.mesh.files

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue

/**
 * A frame failure that holds the controller's frame handler while FailureLog records it, that is
 * after the handler caught the failure and before it takes the controller's mutex.
 *
 * Call [release] in `finally` so a failing test never leaves the handler waiting, and
 * [assertHeldUntilReleased] after the release in the test body: if the handler's wait expired
 * first, it went on at an uncontrolled moment and the test proves nothing, so it fails.
 */
internal class HeldFailure : IOException("Synthetic relay failure") {
    private val held = CountDownLatch(1)
    private val released = CountDownLatch(1)
    @Volatile private var expired = false

    override val cause: Throwable?
        get() {
            if (Thread.currentThread().stackTrace.any { it.className.endsWith("FailureLog") }) {
                held.countDown()
                if (!released.await(HOLD_SECONDS, TimeUnit.SECONDS)) expired = true
            }
            return null
        }

    fun awaitHeld() = assertTrue("The frame handler did not record the failure", held.await(5, TimeUnit.SECONDS))

    /** Lets the held handler go on. Idempotent. */
    fun release() = released.countDown()

    fun assertHeldUntilReleased() = assertFalse(
        "The held frame handler stopped waiting after $HOLD_SECONDS s before the test released it", expired)

    private companion object {
        /** Longer than every wait a test makes while the handler is held. */
        const val HOLD_SECONDS = 15L
    }
}

/** Unfinished coroutines of the controllers started in [scope], to await a held handler's end. */
internal fun controllerJobs(scope: CoroutineScope): List<Job> =
    scope.coroutineContext.job.children.flatMap { it.children }.toList()
