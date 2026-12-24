package io.github.octaviusframework.migrations.history

import io.github.octaviusframework.driver.exception.ConcurrencyException
import io.github.octaviusframework.driver.exception.OctaviusException
import io.github.octaviusframework.driver.session.OctaviusSessionOperations
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.zip.CRC32
import kotlin.time.Duration
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

/**
 * The advisory lock that makes two instances starting at once safe.
 *
 * It **waits** rather than giving up on the spot, up to a limit - the instance that lost the race should start a
 * moment later, not fail to start. The key comes from the history table's name, so two applications keeping separate
 * histories in one database do not wait for each other.
 */
internal class MigrationLock(schema: String, table: String, private val timeout: Duration) {

    private val historyName = "$schema.$table"
    private val key = crc32(historyName)

    /**
     * Takes the lock, runs [block], and gives the lock back however that went.
     *
     * @throws ConcurrencyException `LOCK_NOT_AVAILABLE` if the wait ran out - which means another migrator is
     * still going, or a session somewhere is holding the lock and not moving.
     */
    fun <T> withLock(session: OctaviusSessionOperations, block: () -> T): T {
        acquire(session)
        try {
            return block()
        } finally {
            release(session)
        }
    }

    /**
     * Asks for the lock until it is free or [timeout] has passed.
     *
     * Asks rather than waits in one statement, because a waiting statement holds a snapshot, and a
     * `CREATE INDEX CONCURRENTLY` of the run that has the lock waits for every older snapshot to go: each would be
     * waiting for the other.
     */
    private fun acquire(session: OctaviusSessionOperations) {
        logger.debug { "Waiting for the migration lock ($NAMESPACE, $key), up to $timeout" }

        val deadline = TimeSource.Monotonic.markNow() + timeout
        try {
            while (!tryAcquire(session)) {
                if (deadline.hasPassedNow()) {
                    // The last try is one the server refuses, so what is thrown is its own LOCK_NOT_AVAILABLE. Sent as
                    // one message, the two are one implicit transaction, and the setting ends with it.
                    session.createNativeQuery(
                        """
                        -- The last try, after asking for $timeout
                        SET LOCAL lock_timeout = '1ms';
                        SELECT pg_advisory_lock($NAMESPACE, $key)
                        """.trimIndent()
                    ).execute(ignoreRows = true)
                    return
                }
                Thread.sleep(RETRY_INTERVAL_MS)
            }
        } catch (e: OctaviusException) {
            e.path.add("migration lock of $historyName")
            throw e
        }
    }

    private fun tryAcquire(session: OctaviusSessionOperations): Boolean =
        session.createNativeQuery("SELECT pg_try_advisory_lock($NAMESPACE, $key)").fetchFieldStrict()

    private fun release(session: OctaviusSessionOperations) {
        try {
            session.createNativeQuery("SELECT pg_advisory_unlock($NAMESPACE, $key)").execute(ignoreRows = true)
        } catch (e: Exception) {
            // Logged and no further: a lock this session cannot give back goes when the session does, and
            // raising here would replace whatever the run was already failing with.
            logger.warn(e) { "Could not release the migration lock ($NAMESPACE, $key)" }
        }
    }

    private companion object {
        /** How long to leave between two tries for the lock. */
        const val RETRY_INTERVAL_MS = 200L

        /**
         * The first half of the key, shared by every Octavius migrator.
         *
         * Advisory locks live in one space for the whole database, shared with anything else that takes them,
         * so the pair has to be unlikely to collide with a number somebody else picked. This half says
         * "Octavius", the other says which history table.
         */
        val NAMESPACE = crc32("io.github.octaviusframework.migrations")

        /** CRC32 folded into the signed 32-bit integer `pg_advisory_lock` takes. */
        fun crc32(text: String): Int {
            val crc = CRC32()
            crc.update(text.toByteArray(Charsets.UTF_8))
            return crc.value.toInt()
        }
    }
}
