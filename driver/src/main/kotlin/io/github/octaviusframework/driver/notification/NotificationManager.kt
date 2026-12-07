package io.github.octaviusframework.driver.notification

import io.github.octaviusframework.driver.concurrent.OctaviusDispatchers
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.identifier.quoteAsPgIdentifier
import io.github.octaviusframework.driver.session.OctaviusSessionImpl
import io.github.octaviusframework.driver.session.TransactionState
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.SharedFlow
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/**
 * `LISTEN` on this session. Notifications arrive on [messages] while the connection is read: during any query, or in
 * [runListenerLoop].
 */
class NotificationManager internal constructor(private val session: OctaviusSessionImpl) {

    private val connection get() = session.octaviusConnection

    /** Ties a log line to the backend this manager listens on. */
    private val pid: String get() = "[PID: ${connection.stream.processId}]"

    /** The notifications received on this connection. */
    val messages: SharedFlow<PgNotification>
        get() = connection.stream.notifications

    /**
     * Reads the connection until the coroutine is cancelled, waking every [pollTimeoutMs] to check. Cancelling
     * leaves the connection usable.
     *
     * @param dispatcher `null` for virtual threads.
     * @param keepalive How often the loop checks that the server still answers, `null` for never.
     * @throws NetworkException `CONNECTION_TIMEOUT` where the server leaves a check unanswered for [keepalive].
     * @throws InvalidOperationException `CONNECTION_BUSY` where a transaction is open, which would hold back every
     * notification; `INVALID_ARGUMENT` where [keepalive] is not positive.
     */
    suspend fun runListenerLoop(
        pollTimeoutMs: Int = 500,
        dispatcher: CoroutineDispatcher? = null,
        keepalive: Duration? = 30.seconds
    ) {
        val keepaliveMs = keepaliveMillis(keepalive)
        if (connection.closeRequested) return
        refuseOpenTransaction()

        withContext(dispatcher ?: OctaviusDispatchers.Virtual) {
            val context = currentCoroutineContext()
            connection.stream.lock.withLock {
                connection.stream.checkAvailable()
                try {
                    logger.debug {
                        "$pid Listener loop started (polling every ${pollTimeoutMs}ms, keepalive ${keepalive ?: "off"})"
                    }
                    val checks = keepaliveMs?.let { Keepalive(it) }

                    while (context.isActive && !connection.closeRequested) {
                        try {
                            checks?.checkIfDue()
                            connection.stream.pollMessage(checks?.waitMs(pollTimeoutMs) ?: pollTimeoutMs)
                        } catch (e: NetworkException) {
                            if (connection.closeRequested || !context.isActive) {
                                // Connection closed explicitly or coroutine cancelled
                                break
                            } else {
                                // Connection dropped by network or server
                                throw e
                            }
                        }
                    }
                } finally {
                    logger.debug { "$pid Listener loop stopped" }
                }
            }
        }
    }

    /** [keepalive] in whole milliseconds, at least one, or `null` for none. */
    private fun keepaliveMillis(keepalive: Duration?): Int? {
        if (keepalive == null) return null
        if (!keepalive.isPositive()) {
            throw InvalidOperationException(
                InvalidOperationExceptionReason.INVALID_ARGUMENT,
                details = "The keepalive must be positive, was $keepalive; null turns it off."
            )
        }
        return keepalive.inWholeMilliseconds.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    }

    /**
     * The checks of one listener loop: a `Sync` every [intervalMs], whose answer may take as long. One left unanswered
     * fails with `NetworkException(CONNECTION_TIMEOUT)`, since a connection that died without a word, behind a NAT
     * that dropped it or to a host gone without a reset, is otherwise read for good.
     */
    private inner class Keepalive(private val intervalMs: Int) {
        private val intervalNanos = intervalMs * 1_000_000L
        private var dueAt = System.nanoTime() + intervalNanos

        /** Round-trips a `Sync` once one is due. */
        fun checkIfDue() {
            if (System.nanoTime() - dueAt < 0) return
            connection.stream.withReadTimeout(intervalMs) { connection.queryExecutor.sync() }
            dueAt = System.nanoTime() + intervalNanos
        }

        /** [ms], or what is left until the next check where that is sooner. */
        fun waitMs(ms: Int): Int {
            val untilDue = ((dueAt - System.nanoTime() + 999_999) / 1_000_000).coerceAtLeast(1)
            return minOf(ms.toLong(), untilDue).toInt()
        }
    }

    /**
     * Refuses a loop that would wait for nothing: the server holds notifications back until a transaction ends.
     * Reads the server's state, so a `BEGIN` still waiting does not count.
     */
    private fun refuseOpenTransaction() {
        if (connection.transactionControl.serverState == TransactionState.IDLE) return
        throw InvalidOperationException(
            InvalidOperationExceptionReason.CONNECTION_BUSY,
            details = "A transaction is open on this connection, and PostgreSQL delivers no notification to it until " +
                "the transaction ends - which nothing could do while the loop holds the connection. Commit or roll " +
                "back before starting the loop."
        )
    }

    /** Whether this session has subscribed to anything, which [releaseSubscriptions] undoes with `UNLISTEN *`. */
    @Volatile
    private var hasSubscribed: Boolean = false

    /** Listens on [channels]. */
    fun listen(vararg channels: String) {
        if (channels.isEmpty()) return
        val sql = channels.joinToString("; ") { "LISTEN ${it.quoteAsPgIdentifier()}" }
        session.createNativeQuery(sql).execute()
        hasSubscribed = true
        logger.debug { "$pid Listening on ${channels.joinToString(", ")}" }
    }

    /** Stops listening on [channels]. */
    fun unlisten(vararg channels: String) {
        if (channels.isEmpty()) return
        val sql = channels.joinToString("; ") { "UNLISTEN ${it.quoteAsPgIdentifier()}" }
        session.createNativeQuery(sql).execute()
        logger.debug { "$pid Stopped listening on ${channels.joinToString(", ")}" }
    }

    /** Stops listening on every channel. */
    fun unlistenAll() {
        session.createNativeQuery("UNLISTEN *").execute()
        hasSubscribed = false
        logger.debug { "$pid Stopped listening on all channels" }
    }

    /**
     * Drops this session's subscriptions before its connection goes to the next borrower. Never opens a waiting
     * transaction, since inside one `UNLISTEN` takes effect only at commit.
     */
    internal fun releaseSubscriptions() {
        if (!hasSubscribed) return
        connection.queryExecutor.control("UNLISTEN *")
        hasSubscribed = false
        logger.debug { "$pid Stopped listening on all channels" }
    }
}