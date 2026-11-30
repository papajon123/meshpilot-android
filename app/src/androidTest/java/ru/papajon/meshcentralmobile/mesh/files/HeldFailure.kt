package ru.papajon.meshcentralmobile.mesh.files

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import org.junit.Assert.assertTrue

/**
 * A frame failure that holds the controller's frame handler while FailureLog records it, that is
 * after the handler caught the failure and before it takes the controller's mutex.
 */
internal class HeldFailure : IOException("Synthetic relay failure") {
    private val held = CountDownLatch(1)
    private val released = CountDownLatch(1)

    override val cause: Throwable?
        get() {
            if (Thread.currentThread().stackTrace.any { it.className.endsWith("FailureLog") }) {
                held.countDown()
                released.await(5, TimeUnit.SECONDS)
            }
            return null
        }

    fun awaitHeld() = assertTrue("The frame handler did not record the failure", held.await(5, TimeUnit.SECONDS))
    fun release() = released.countDown()
}

/** Unfinished coroutines of the controllers started in [scope], to await a held handler's end. */
internal fun controllerJobs(scope: CoroutineScope): List<Job> =
    scope.coroutineContext.job.children.flatMap { it.children }.toList()
