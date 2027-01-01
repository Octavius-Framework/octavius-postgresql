package io.github.octaviusframework.client.session

import io.github.octaviusframework.client.transaction.TransactionDefinition
import io.github.octaviusframework.client.transaction.TransactionPropagation
import io.github.octaviusframework.driver.jdbc.getOctaviusSession
import io.github.octaviusframework.driver.session.OctaviusSession
import io.github.octaviusframework.driver.session.OctaviusSessionOperations
import javax.sql.DataSource

/**
 * The [SessionProvider] for an application that runs its own transactions: the outermost operation on a thread
 * borrows a session from [dataSource], binds it to the thread, and gives it back when it returns.
 *
 * Operations made from inside one another share that session, in a transaction or not, so nesting holds one
 * connection. A level that begins while the one above is still reading a result - in a `forEach*` block or a
 * `ResultConverter` - is refused by the driver with `CONNECTION_BUSY`; a second connection there is taken from
 * the `DataSource` by hand.
 *
 * Where a framework owns the transactions, use a provider that finds its session instead.
 *
 * @param dataSource Where connections come from. Not closed by [close].
 */
class DefaultSessionProvider(private val dataSource: DataSource) : SessionProvider {

    /** The session bound to this thread, in a transaction or not. */
    private val bound = ThreadLocal<OctaviusSession?>()

    override fun <T> execute(action: OctaviusSessionOperations.() -> T): T {
        val active = bound.get()
        if (active != null) return active.action()
        return inNewSession { it.action() }
    }

    override fun <T> transaction(definition: TransactionDefinition, block: () -> T): T {
        // REQUIRES_NEW takes a session of its own; inNewSession puts the outer binding back afterwards.
        val active = if (definition.propagation == TransactionPropagation.REQUIRES_NEW) null else bound.get()
        if (active == null) return inNewSession { session -> open(session, definition, block) }
        return open(active, definition, block)
    }

    /**
     * Runs [block] in a transaction on [session]: a new one, or the one running there, joined or, for `NESTED`, under
     * a savepoint. The driver decides which, so one begun through the session itself counts too, and warns of the
     * terms a running one cannot honour. Every term of a new one goes out with the `BEGIN` and ends with the
     * transaction, so none follows the connection back to the pool.
     */
    private fun <T> open(session: OctaviusSession, definition: TransactionDefinition, block: () -> T): T =
        if (definition.propagation == TransactionPropagation.NESTED) {
            session.transaction.nested(
                definition.isolation,
                definition.readOnly,
                definition.statementTimeout,
                definition.transactionTimeout,
                definition.snapshot
            ) { block() }
        } else {
            session.transaction.required(
                definition.isolation,
                definition.readOnly,
                definition.statementTimeout,
                definition.transactionTimeout,
                definition.snapshot
            ) { block() }
        }

    /** Borrows a session, binds it for the duration of [body], and gives it back afterwards. */
    private fun <T> inNewSession(body: (OctaviusSession) -> T): T {
        val session = dataSource.getOctaviusSession()
        try {
            return withBinding(session) { body(session) }
        } finally {
            session.close()
        }
    }

    /** Runs [body] with [session] bound, then the previous one again, so `REQUIRES_NEW` returns to the outer one. */
    private fun <T> withBinding(session: OctaviusSession, body: () -> T): T {
        val previous = bound.get()
        bound.set(session)
        try {
            return body()
        } finally {
            if (previous != null) bound.set(previous) else bound.remove()
        }
    }
}
