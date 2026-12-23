package io.github.octaviusframework.driver.transaction

import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.execution.QueryExecutor
import io.github.octaviusframework.driver.io.PgStream
import io.github.octaviusframework.driver.session.TransactionIsolationLevel
import io.github.octaviusframework.driver.session.TransactionState
import io.github.oshai.kotlinlogging.KotlinLogging
import java.sql.Savepoint

private val logger = KotlinLogging.logger {}

/**
 * The transaction state of one physical connection: auto-commit and the `BEGIN` it leaves to the first statement,
 * read only, isolation and savepoints. Changes arrive through the JDBC `Connection`, which a pool's proxy stands in
 * front of.
 */
internal class TransactionControl(private val stream: PgStream, private val queryExecutor: QueryExecutor) {

    /** The backend process id every log line carries, as `pg_stat_activity` and the server's log show it. */
    private val pid: String get() = "[PID: ${stream.processId}]"

    //-------------------------------------------------CHARACTERISTICS--------------------------------------------------
    var readOnly: Boolean = false
        private set

    var isolation: TransactionIsolationLevel = TransactionIsolationLevel.READ_COMMITTED
        private set

    fun setReadOnly(readOnly: Boolean) {
        if (this.readOnly == readOnly) return
        setCharacteristic(if (readOnly) "READ ONLY" else "READ WRITE")
        this.readOnly = readOnly
    }

    fun setIsolation(level: TransactionIsolationLevel) {
        setCharacteristic("ISOLATION LEVEL ${level.sqlName}")
        isolation = level
    }

    /**
     * Sets [mode] for the session, which a `BEGIN` still waiting picks up. Refused in a transaction the server has
     * begun, whose rollback would undo it there.
     */
    private fun setCharacteristic(mode: String) {
        if (serverState != TransactionState.IDLE) throw InvalidOperationException(
            InvalidOperationExceptionReason.TRANSACTION_OPEN,
            details = "The session cannot be set to $mode while a transaction is open. Set it before the " +
                "transaction's first statement, or give it to transaction.required for that transaction alone."
        )
        queryExecutor.control("SET SESSION CHARACTERISTICS AS TRANSACTION $mode")
        logger.debug { "$pid Session characteristics set to $mode" }
    }

    //---------------------------------------------------TRANSACTIONS---------------------------------------------------
    var autoCommit: Boolean = true
        private set

    /** The server's transaction state, with a `BEGIN` still waiting counted as `IN_TRANSACTION`. */
    val state: TransactionState
        get() {
            val reported = serverState
            return if (reported == TransactionState.IDLE && !autoCommit) TransactionState.IN_TRANSACTION else reported
        }

    /** The transaction state as the server reported it on its last `ReadyForQuery`, a waiting `BEGIN` not counted. */
    val serverState: TransactionState
        get() = TransactionState.fromChar(stream.transactionStatus)

    /**
     * Switching off sends nothing, leaving `BEGIN` to the first statement; switching on commits a transaction a
     * statement began, and leaves auto-commit off where that fails.
     */
    fun setAutoCommit(autoCommit: Boolean) {
        if (this.autoCommit == autoCommit) return
        if (autoCommit) {
            refuseCommitOfFailedTransaction()
            if (serverState != TransactionState.IDLE) queryExecutor.control("COMMIT")
        }
        this.autoCommit = autoCommit
        queryExecutor.beginsTransactions = !autoCommit
        queryExecutor.deferredTerms = null
        logger.debug {
            if (autoCommit) "$pid Auto-commit enabled; no transaction is open"
            else "$pid Auto-commit disabled; the first statement begins the transaction"
        }
    }

    /**
     * Hands [terms] - `SET TRANSACTION`, `SET LOCAL` - to the waiting `BEGIN`, or sends them now where a
     * hand-written `BEGIN` already opened the transaction.
     */
    fun deferTerms(terms: String) {
        if (!autoCommit && serverState == TransactionState.IDLE) {
            queryExecutor.deferredTerms = terms
        } else {
            queryExecutor.execute(terms)
        }
    }

    /**
     * Commits and leaves the next `BEGIN` to the next statement, so its `now()` is not fixed here. A transaction no
     * statement began ends with nothing sent.
     */
    fun commit() {
        if (autoCommit) throw InvalidOperationException(InvalidOperationExceptionReason.AUTO_COMMIT_VIOLATION)
        refuseCommitOfFailedTransaction()
        endTransaction("COMMIT")
    }

    /** Rolls back, on the same terms as [commit]. */
    fun rollback() {
        if (autoCommit) throw InvalidOperationException(InvalidOperationExceptionReason.AUTO_COMMIT_VIOLATION)
        endTransaction("ROLLBACK")
    }

    /** Raises `COMMIT_OF_FAILED_TRANSACTION` where an earlier error aborted the transaction. */
    private fun refuseCommitOfFailedTransaction() {
        if (state == TransactionState.FAILED) {
            throw InvalidOperationException(InvalidOperationExceptionReason.COMMIT_OF_FAILED_TRANSACTION)
        }
    }

    /** Sends [command] where a statement began a transaction, and drops the terms a waiting `BEGIN` held. */
    private fun endTransaction(command: String) {
        queryExecutor.deferredTerms = null
        if (serverState == TransactionState.IDLE) {
            logger.debug { "$pid $command with no statement since the last; nothing had begun, so nothing sent" }
            return
        }
        queryExecutor.control(command)
        logger.debug { "$pid $command sent; the next statement begins the next transaction" }
    }

    //----------------------------------------------------SAVEPOINTS----------------------------------------------------
    private var savepointIdCounter: Int = 1

    fun setSavepoint(): Savepoint {
        if (autoCommit) throw InvalidOperationException(InvalidOperationExceptionReason.AUTO_COMMIT_VIOLATION, "Cannot set a savepoint when auto-commit is enabled")
        val sp = OctaviusSavepointImpl("octavius_savepoint_${savepointIdCounter++}")
        queryExecutor.execute("SAVEPOINT ${sp.pgName}")
        logger.debug { "$pid Savepoint ${sp.pgName} set" }
        return sp
    }

    fun setSavepoint(name: String?): Savepoint {
        if (autoCommit) throw InvalidOperationException(InvalidOperationExceptionReason.AUTO_COMMIT_VIOLATION, "Cannot set a savepoint when auto-commit is enabled")
        if (name == null) throw InvalidOperationException(InvalidOperationExceptionReason.INVALID_ARGUMENT, "Savepoint name cannot be null")
        val sp = OctaviusSavepointImpl(name)
        queryExecutor.execute("SAVEPOINT ${sp.pgName}")
        logger.debug { "$pid Savepoint ${sp.pgName} set" }
        return sp
    }

    fun rollback(savepoint: Savepoint?) {
        if (autoCommit) throw InvalidOperationException(InvalidOperationExceptionReason.AUTO_COMMIT_VIOLATION, "Cannot rollback to a savepoint when auto-commit is enabled")
        if (savepoint !is OctaviusSavepointImpl) throw InvalidOperationException(InvalidOperationExceptionReason.INVALID_ARGUMENT, "Not a savepoint of this driver: $savepoint")
        queryExecutor.control("ROLLBACK TO SAVEPOINT ${savepoint.pgName}")
        logger.debug { "$pid Rolled back to savepoint ${savepoint.pgName}" }
    }

    fun releaseSavepoint(savepoint: Savepoint?) {
        if (autoCommit) throw InvalidOperationException(InvalidOperationExceptionReason.AUTO_COMMIT_VIOLATION, "Cannot release a savepoint when auto-commit is enabled")
        if (savepoint !is OctaviusSavepointImpl) throw InvalidOperationException(InvalidOperationExceptionReason.INVALID_ARGUMENT, "Not a savepoint of this driver: $savepoint")
        queryExecutor.control("RELEASE SAVEPOINT ${savepoint.pgName}")
        logger.debug { "$pid Savepoint ${savepoint.pgName} released" }
    }
}
