package io.github.octaviusframework.driver.session

import io.github.octaviusframework.driver.copy.CopyManager
import io.github.octaviusframework.driver.lo.LargeObjectManager
import io.github.octaviusframework.driver.notification.NotificationManager
import io.github.octaviusframework.driver.query.NamedParameterQuery
import io.github.octaviusframework.driver.query.NativeQuery
import io.github.octaviusframework.driver.registry.TypeManager
import io.github.octaviusframework.driver.transaction.TransactionBlocks

/** What a session offers apart from its transaction lifecycle: no commit, rollback or auto-commit. */
interface OctaviusSessionOperations {

    /** Registers converters and resolves types on this session's database. */
    val typeManager: TypeManager

    /** `LISTEN` and `NOTIFY`. */
    val notifications: NotificationManager

    /** `COPY` in and out. */
    val copy: CopyManager

    /** Large objects. */
    val largeObjects: LargeObjectManager

    /** Runs blocks in transaction scopes, committing or rolling back on how they end. */
    val transaction: TransactionBlocks

    /** Re-reads the type catalog of this session's database. */
    fun reloadTypes()

    /** A query with positional parameters, `$1`, `$2`. */
    fun createNativeQuery(sql: String): NativeQuery

    /** A query with named parameters, `@name`. */
    fun createNamedQuery(sql: String): NamedParameterQuery

    /** Asks the server to cancel the statement running on this session. */
    fun cancelQuery()

    /**
     * The schemas the current `search_path` lists, as the server reads them: unquoted names in lower case,
     * `$user` and `pg_temp` as they stand. Follows a `SET search_path` without a round trip.
     *
     * This is the setting, not the lookup order, which adds `pg_catalog` and resolves `$user`.
     */
    val searchPath: List<String>

    /**
     * Aborts the connection, so a pool evicts it instead of reusing it. Anything asked of the session afterwards
     * raises [NetworkException][io.github.octaviusframework.driver.exception.NetworkException].
     */
    fun abort()

    /** The transaction state. With auto-commit off it is `IN_TRANSACTION` before the first statement too. */
    val transactionState: TransactionState

    /**
     * The session's isolation level. A level given to [TransactionBlocks.required] belongs to that transaction
     * and does not show here. Setting it is refused with `TRANSACTION_OPEN` once a statement has begun a transaction.
     */
    var transactionIsolationLevel: TransactionIsolationLevel

    /** Whether the session is read-only, on the same terms as [transactionIsolationLevel]. */
    var readOnly: Boolean

    /** The network timeout, in milliseconds; it starts at the `socketTimeout` the connection was opened with. */
    var networkTimeout: Int

    /** Whether the connection answers within [timeout] seconds. A closed or aborted session answers `false`. */
    fun isValid(timeout: Int): Boolean
}
