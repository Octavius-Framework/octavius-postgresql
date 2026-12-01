package io.github.octaviusframework.driver.initialization

import io.github.octaviusframework.driver.io.PgStream
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

/**
 * Aborts [stream]'s socket at [deadlineNanos], a [System.nanoTime] reading, unless [end] comes first, so a server
 * that keeps sending, or sends a byte at a time, cannot hold a login past `loginTimeout`. What the login is doing at
 * that moment, a read, a write or a TLS handshake, fails on the closed socket. A SCRAM proof or an OAuth token provider
 * running on the connecting thread is not stopped, and fails at the write that follows it.
 */
internal class LoginDeadline(private val stream: PgStream, deadlineNanos: Long) {

    private enum class State { WATCHED, ENDED, EXPIRED }

    private val state = AtomicReference(State.WATCHED)

    private val watcher: Thread = Thread.ofVirtual().name("octavius-login-deadline").start {
        val remainingNanos = deadlineNanos - System.nanoTime()
        try {
            if (remainingNanos > 0) Thread.sleep(Duration.ofNanos(remainingNanos))
        } catch (_: InterruptedException) {
            return@start
        }
        if (state.compareAndSet(State.WATCHED, State.EXPIRED)) stream.abortSocket()
    }

    /** Ends the watch, and says whether the deadline came first and closed the socket; asked again, it says the same. */
    fun end(): Boolean {
        if (state.compareAndSet(State.WATCHED, State.ENDED)) watcher.interrupt()
        return state.get() == State.EXPIRED
    }
}
