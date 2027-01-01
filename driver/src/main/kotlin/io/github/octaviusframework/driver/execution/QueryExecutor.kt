package io.github.octaviusframework.driver.execution

import io.github.octaviusframework.driver.converter.result.mapper.ResultMapper
import io.github.octaviusframework.driver.exception.*
import io.github.octaviusframework.driver.io.PgByteWriter
import io.github.octaviusframework.driver.io.PgStream
import io.github.octaviusframework.driver.message.backend.*
import io.github.octaviusframework.driver.message.frontend.*
import io.github.octaviusframework.driver.message.translator.ExceptionTranslator
import io.github.octaviusframework.driver.parser.SqlScanner
import io.github.octaviusframework.driver.row.Row
import io.github.octaviusframework.driver.row.RowMetadata
import io.github.octaviusframework.driver.row.Rows
import io.github.octaviusframework.driver.util.formatDiagnosticValue
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.Locale
import kotlin.concurrent.withLock

private val logger = KotlinLogging.logger {}

/**
 * Runs statements on one connection: the simple protocol for unparameterized SQL, the extended protocol for the
 * rest, with the `BEGIN` a transaction waits on sent ahead of its first statement.
 */
internal class QueryExecutor(
    private val stream: PgStream,
    maxParameterWriterCapacity: Int?,
    initialParameterWriterCapacity: Int?,
    private val logParameterValues: Boolean
) {
    private companion object {
        /** The name of every statement and portal: nothing outlives its exchange. */
        const val UNNAMED = ""

        /** Binary for every parameter and column, held so no statement allocates it. */
        val BINARY_FORMAT = listOf(1)
    }

    //-----------------------------------------------------LOGGING------------------------------------------------------
    /** The backend process id every log line carries. */
    val pid: String get() = "[PID: ${stream.processId}]"

    /** Logs a statement at `trace` and returns the clock reading [traceDone] measures from; `0` with tracing off. */
    private fun traceStart(sql: String, params: Array<out Any?>): Long {
        if (!logger.isTraceEnabled()) return 0L
        logger.trace {
            if (sql.isEmpty()) "$pid > (empty query)"
            else "$pid >" + describeParameters(params) + "\n$sql"
        }
        return System.nanoTime()
    }

    /** Logs a `Sync` at `trace`, as [traceStart] does a statement. */
    private fun traceSync(): Long {
        if (!logger.isTraceEnabled()) return 0L
        logger.trace { "$pid > (sync)" }
        return System.nanoTime()
    }

    /** The parameters of a traced statement: their count, or with [logParameterValues] each `$n` truncated. */
    private fun describeParameters(params: Array<out Any?>): String {
        if (params.isEmpty()) return ""
        if (!logParameterValues) return " (${params.size} params)"
        return params.mapIndexed { index, value -> "\$${index + 1}=${formatDiagnosticValue(value)}" }
            .joinToString(", ", prefix = " (", postfix = ")")
    }

    /** Logs what a successful statement produced and how long it took; [outcome] is built only when logged. */
    private inline fun traceDone(startedAt: Long, crossinline outcome: () -> String) {
        if (startedAt == 0L || !logger.isTraceEnabled()) return
        val elapsedNanos = System.nanoTime() - startedAt
        logger.trace { "$pid < ${outcome()} in ${formatMillis(elapsedNanos)}" }
    }

    /** Milliseconds with three decimals, in [Locale.ROOT] so the separator is always a dot. */
    private fun formatMillis(elapsedNanos: Long): String =
        String.format(Locale.ROOT, "%.3fms", elapsedNanos / 1_000_000.0)

    //----------------------------------------------------EXCHANGES-----------------------------------------------------
    /** Runs [block] as one exchange, under the lock and marked busy, so a reentrant call is refused. */
    private inline fun <T> exchange(block: () -> T): T = stream.lock.withLock {
        stream.beginExchange()
        try {
            block()
        } finally {
            stream.endExchange()
        }
    }

    /**
     * Refuses [sql] holding a NUL, which would end it on the wire and leave the rest to be read as other fields. Called
     * before anything is written, a waiting `BEGIN` included.
     */
    fun refuseNul(sql: String) {
        val index = sql.indexOf('\u0000')
        if (index >= 0) throw StatementException(
            StatementExceptionReason.SYNTAX_ERROR,
            details = "SQL cannot contain the NUL (\\0) character. Nothing was sent.",
            position = SqlScanner.positionOf(sql, index)
        )
    }

    //--------------------------------------------------WAITING BEGIN---------------------------------------------------
    /** Whether a statement that finds the server idle sends `BEGIN` first; on while auto-commit is off. */
    var beginsTransactions: Boolean = false

    /** What the next `BEGIN` carries - `SET TRANSACTION`, `SET LOCAL` - dropped once it has gone. */
    var deferredTerms: String? = null

    /**
     * Writes, without flushing, the `BEGIN` a transaction waits on, so it goes out with the statement. The terms
     * follow in a message of their own: one the server cannot parse then fails the transaction rather than leave
     * the statement to run outside one.
     *
     * While a cancel request is on its way, the `BEGIN` goes alone and is answered here: a cancelled one is thrown
     * before the statement is sent, which would run outside a transaction.
     *
     * @return How many messages are left to answer - none, one, or two with terms - each by a `ReadyForQuery`.
     */
    private fun sendWaitingBegin(): Int {
        if (!beginsTransactions || stream.transactionStatus != 'I') return 0
        val terms = deferredTerms
        stream.writeMessage(SimpleQueryMessage("BEGIN"))
        if (terms != null) stream.writeMessage(SimpleQueryMessage(terms))
        val messages = if (terms == null) 1 else 2
        if (stream.cancelsInFlight.get() == 0) return messages
        completeBegin(messages)
        return 0
    }

    /** Sends the [messages] [sendWaitingBegin] wrote and reads their answers, throwing the error among them, if any. */
    private fun completeBegin(messages: Int) {
        stream.flush()
        receiveBegin(messages)?.let { throw ExceptionTranslator.translate(it) }
    }

    /**
     * Reads the answer to [sendWaitingBegin], ahead of the statement's, and returns the error, if any, for the caller
     * to throw once the statement's own answer is read. [deferredTerms] are dropped once the transaction has begun,
     * and stay for the next try if it has not.
     *
     * @param messages What [sendWaitingBegin] returned.
     */
    private fun receiveBegin(messages: Int): ErrorOrNoticeMessage? {
        if (messages == 0) return null
        var refusal: ErrorOrNoticeMessage? = null
        try {
            var remaining = messages
            while (remaining > 0) {
                when (val msg = stream.receiveMessage()) {
                    is ErrorOrNoticeMessage -> if (refusal == null) refusal = msg
                    is ReadyForQueryMessage -> remaining--
                    else -> { /* The CommandComplete of the BEGIN, and of each term */ }
                }
            }
        } finally {
            if (stream.transactionStatus != 'I') deferredTerms = null
        }
        if (refusal == null) logger.debug { "$pid Transaction begun ahead of its first statement" }
        return refusal
    }

    /** Sends the waiting `BEGIN` now and reads its answer, for a `COPY`, which starts outside an exchange. */
    fun beginWaitingTransactionNow() = exchange {
        val messages = sendWaitingBegin()
        if (messages > 0) completeBegin(messages)
    }

    //---------------------------------------------------SIMPLE QUERY---------------------------------------------------
    /** Runs [sql] through the simple protocol, dropping any rows; they raise unless [ignoreRows]. */
    fun execute(sql: String, ignoreRows: Boolean = false) = exchange { simpleQuery(sql, ignoreRows, beginFirst = true) }

    /**
     * [execute] without a waiting `BEGIN` first, for what ends a transaction, needs one running, or is about the
     * session: `COMMIT`, `ROLLBACK`, savepoints, session settings.
     */
    fun control(sql: String) = exchange { simpleQuery(sql, ignoreRows = false, beginFirst = false) }

    /**
     * Round-trips a `Sync`, which an idle server answers with `ReadyForQuery` alone, to see that the connection still
     * answers: `isValid` and a listener's keepalive. Runs no statement and opens no transaction, a waiting `BEGIN`
     * included, so the statement log records none.
     */
    fun sync() = exchange {
        val startedAt = traceSync()
        stream.writeMessage(SyncMessage())
        stream.flush()
        while (stream.receiveMessage() !is ReadyForQueryMessage) {
            // Nothing else answers a Sync; a notification on the way is taken by the read.
        }
        traceDone(startedAt) { "done" }
    }

    /** The body of [execute] and [control], inside their exchange. */
    private fun simpleQuery(sql: String, ignoreRows: Boolean, beginFirst: Boolean) {
        refuseNul(sql)
        val startedAt = traceStart(sql, emptyArray())

        val beginMessages = if (beginFirst) sendWaitingBegin() else 0
        stream.writeMessage(SimpleQueryMessage(sql))
        stream.flush()
        val failure = ExchangeFailure()
        failure.beginRefusal = receiveBegin(beginMessages)

        while (true) {
            val msg = stream.receiveMessage()
            when (msg) {
                is ErrorOrNoticeMessage -> failure.serverError = msg
                is ReadyForQueryMessage -> break
                is RowDescriptionMessage, is DataRowMessage -> {
                    if (!ignoreRows && !failure.occurred) {
                        failure.refuse(InvalidOperationException(
                            InvalidOperationExceptionReason.RESULT_MISMATCH,
                            "Method execute() received result rows. Use a fetch* method for DQL queries, " +
                                "or execute(ignoreRows = true) for a script whose rows are not wanted."
                        ))
                    }
                }
                is CommandCompleteMessage, is EmptyQueryResponseMessage -> { /* Ignore - expected */ }
                is CopyInResponseMessage, is CopyOutResponseMessage ->
                    failure.refuse(refuseCopy(msg, syncAfterFail = false))
                else -> { /* Ignore */ }
            }
        }

        failure.raise()

        traceDone(startedAt) { "done" }
    }

    //--------------------------------------------------EXTENDED QUERY--------------------------------------------------
    /** The buffer every statement's parameters are serialized into, reused from one statement to the next. */
    private val parameterWriter = PgByteWriter(
        initialCapacity = initialParameterWriterCapacity ?: 1024,
        maxCapacity = maxParameterWriterCapacity ?: 65536
    )

    /**
     * Serializes the parameters, then writes a waiting `BEGIN`, `Parse`, `Bind` and `Describe`; the caller writes
     * the `Execute`s. A parameter that cannot be encoded, or a NUL in [sql], leaves nothing written.
     *
     * @return What [sendWaitingBegin] returned, for [receiveBegin] once the caller has flushed.
     */
    private fun sendParseBindDescribe(
        sql: String,
        params: Array<out Any?>,
        parameterSerializer: ParameterSerializer?
    ): Int {
        refuseNul(sql)
        val paramTypes = parameterSerializer?.serializeAll(params, parameterWriter) ?: IntArray(0)
        val paramValues = if (parameterSerializer != null) parameterWriter.data else ByteArray(0)
        val paramValuesLength = if (parameterSerializer != null) parameterWriter.position else 0

        val beginMessages = sendWaitingBegin()
        stream.writeMessage(ParseMessage(UNNAMED, sql, paramTypes))
        stream.writeMessage(
            BindMessage(
                UNNAMED, UNNAMED, params.size, paramValues, BINARY_FORMAT, BINARY_FORMAT, paramValuesLength
            )
        )
        stream.writeMessage(DescribeMessage('P', UNNAMED))
        return beginMessages
    }

    /**
     * Runs a statement that returns no rows and returns how many it changed.
     *
     * @throws InvalidOperationException `RESULT_MISMATCH` if it returned rows or started a `COPY`.
     */
    fun executeUpdate(
        sql: String,
        params: Array<out Any?> = emptyArray(),
        parameterSerializer: ParameterSerializer? = null
    ): Long = exchange {
        val startedAt = traceStart(sql, params)

        val beginMessages = sendParseBindDescribe(sql, params, parameterSerializer)
        stream.writeMessage(ExecuteMessage(UNNAMED, 0))
        stream.writeMessage(SyncMessage())

        stream.flush()
        val failure = ExchangeFailure()
        failure.beginRefusal = receiveBegin(beginMessages)

        var rowsAffected = 0L

        while (true) {
            val msg = stream.receiveMessage()
            when (msg) {
                is ParseCompleteMessage, is BindCompleteMessage, is NoDataMessage -> { /* Expected */ }
                is CommandCompleteMessage -> rowsAffected = msg.rowCount
                is DataRowMessage, is RowDescriptionMessage -> {
                    if (!failure.occurred) {
                        failure.refuse(InvalidOperationException(
                            InvalidOperationExceptionReason.RESULT_MISMATCH,
                            "Method executeUpdate() received result rows. Use a fetch* method for DQL queries."
                        ))
                    }
                }
                is CopyInResponseMessage, is CopyOutResponseMessage ->
                    failure.refuse(refuseCopy(msg, syncAfterFail = true))
                // At most one error: the server skips everything up to the Sync after one.
                is ErrorOrNoticeMessage -> failure.serverError = msg
                is ReadyForQueryMessage -> break
                else -> { /* Ignore */ }
            }
        }

        failure.raise()

        // A val: the trace lambda capturing the var would box it on every statement, tracing or not.
        val affected = rowsAffected
        traceDone(startedAt) { "$affected rows affected" }
        return rowsAffected
    }

    /** Runs a query and returns its rows, at most [maxRows] of them where it is not `0`. */
    fun query(
        sql: String,
        params: Array<out Any?> = emptyArray(),
        parameterSerializer: ParameterSerializer? = null,
        mapper: ResultMapper,
        maxRows: Int = 0
    ): Rows = read(sql, params, parameterSerializer, mapper, maxRows, { it }) { metadata, rows -> Rows(metadata, rows) }

    /** Runs a query and returns each row through [transform], at most [maxRows] of them where it is not `0`. */
    fun <R> query(
        sql: String,
        params: Array<out Any?> = emptyArray(),
        parameterSerializer: ParameterSerializer?,
        mapper: ResultMapper,
        maxRows: Int = 0,
        transform: (Row) -> R
    ): List<R> = read(sql, params, parameterSerializer, mapper, maxRows, transform) { _, rows -> rows }

    /**
     * Runs a query and hands [result] its metadata and its rows.
     *
     * @throws InvalidOperationException `RESULT_MISMATCH` if the statement returns no rows or started a `COPY`.
     */
    private fun <R, T> read(
        sql: String,
        params: Array<out Any?>,
        parameterSerializer: ParameterSerializer?,
        mapper: ResultMapper,
        maxRows: Int,
        transform: (Row) -> R,
        result: (RowMetadata, List<R>) -> T
    ): T = exchange {
        val startedAt = traceStart(sql, params)

        val beginMessages = sendParseBindDescribe(sql, params, parameterSerializer)
        stream.writeMessage(ExecuteMessage(UNNAMED, maxRows))
        stream.writeMessage(SyncMessage())

        stream.flush()
        val failure = ExchangeFailure()
        failure.beginRefusal = receiveBegin(beginMessages)

        val rows = mutableListOf<R>()
        var rowMetadata: RowMetadata? = null

        while (true) {
            val msg = failure.draining { stream.receiveMessage() }
            when (msg) {
                is ParseCompleteMessage, is BindCompleteMessage, is PortalSuspendedMessage -> { /* Expected */ }
                is RowDescriptionMessage -> {
                    try {
                        rowMetadata = RowMetadata(msg.fields, mapper.catalog.dictionary)
                    } catch (e: OctaviusException) {
                        failure.thrown = e
                    }
                }
                is NoDataMessage -> { /* Refused below, after a COPY, which has it too and a refusal of its own */ }
                is DataRowMessage -> {
                    if (!failure.occurred) {
                        try {
                            rows.add(transform(Row(msg.rawData, msg.columnOffsets, msg.columnLengths, rowMetadata!!, mapper)))
                        } catch (e: Throwable) {
                            failure.thrown = e
                            // Nobody gets them now, and where they filled the heap, the rest could not be read.
                            rows.clear()
                        }
                    }
                }
                is CommandCompleteMessage -> { /* Ignored in DQL queries */ }
                is CopyInResponseMessage, is CopyOutResponseMessage ->
                    failure.refuse(refuseCopy(msg, syncAfterFail = true))
                // One Sync, so at most one error.
                is ErrorOrNoticeMessage -> failure.serverError = msg
                is ReadyForQueryMessage -> break
                else -> { /* Ignore */ }
            }
        }

        failure.raise()
        val metadata = rowMetadata ?: throw returnedNoRows()

        traceDone(startedAt) { "${rows.size} rows" }
        return result(metadata, rows)
    }

    /**
     * Runs a query and hands each row through [transform] to [block], fetching [fetchSize] rows at a time, or all
     * of them under `0`. Anything [block] throws is rethrown as it came once the result is drained, with a connection
     * lost meanwhile suppressed on it.
     *
     * @throws InvalidOperationException `INVALID_ARGUMENT` if [fetchSize] is negative, `RESULT_MISMATCH` if the
     *   statement returns no rows or started a `COPY`.
     */
    fun <R> queryForEach(
        sql: String,
        params: Array<out Any?> = emptyArray(),
        parameterSerializer: ParameterSerializer,
        mapper: ResultMapper,
        fetchSize: Int,
        transform: (Row) -> R,
        block: (R) -> Unit
    ) {
        // Before the lock, so a bad argument does not wait for a running query.
        if (fetchSize < 0) throw InvalidOperationException(
            InvalidOperationExceptionReason.INVALID_ARGUMENT,
            details = "fetchSize cannot be negative, was $fetchSize. State how many rows a batch should pull, " +
                "or 0 for the whole result in a single Execute."
        )

        exchange {
            val startedAt = traceStart(sql, params)

            var beginMessages = sendParseBindDescribe(sql, params, parameterSerializer)
            val failure = ExchangeFailure()

            var rowMetadata: RowMetadata? = null
            // Counted whatever the log level: cheaper than a branch per row.
            var rowCount = 0L

            fetchLoop@ while (true) {
                stream.writeMessage(ExecuteMessage(UNNAMED, fetchSize))
                stream.writeMessage(FlushMessage())
                stream.flush()
                // Only after the first Execute: the BEGIN goes out in the same write as the statement, and a
                // refused term leaves the statement to be refused in turn, which the loop below reads as usual.
                if (beginMessages > 0) {
                    failure.beginRefusal = receiveBegin(beginMessages)
                    beginMessages = 0
                }

                msgLoop@ while (true) {
                    when (val msg = stream.receiveMessage()) {
                        is ParseCompleteMessage, is BindCompleteMessage -> { /* Expected */ }
                        is RowDescriptionMessage -> {
                            try {
                                rowMetadata = RowMetadata(msg.fields, mapper.catalog.dictionary)
                            } catch (e: OctaviusException) {
                                failure.thrown = e
                                break@fetchLoop
                            }
                        }
                        is DataRowMessage -> {
                            try {
                                block(transform(Row(msg.rawData, msg.columnOffsets, msg.columnLengths, rowMetadata!!, mapper)))
                                rowCount++
                            } catch (e: Throwable) {
                                failure.thrown = e
                                break@fetchLoop
                            }
                        }
                        is PortalSuspendedMessage -> {
                            break@msgLoop
                        }
                        is NoDataMessage, is CommandCompleteMessage -> {
                            break@fetchLoop
                        }
                        is ErrorOrNoticeMessage -> {
                            failure.serverError = msg
                            break@fetchLoop
                        }
                        else -> { /* Ignore */ }
                    }
                }
            }

            failure.draining {
                stream.writeMessage(SyncMessage())
                stream.flush()

                while (true) {
                    when (val msg = stream.receiveMessage()) {
                        is ReadyForQueryMessage -> break
                        // One Sync, so at most one error here too: the statement's own, where NoData ended the loop
                        // above, or one that came after a block threw.
                        is ErrorOrNoticeMessage -> failure.serverError = msg
                        // A COPY answers Describe with NoData, so it starts here, past the Sync.
                        is CopyInResponseMessage, is CopyOutResponseMessage ->
                            failure.refuse(refuseCopy(msg, syncAfterFail = true))
                        else -> { /* The rest of the statement, the data of a refused COPY TO STDOUT among it */ }
                    }
                }
            }

            failure.raise()
            if (rowMetadata == null) throw returnedNoRows()

            // A val, as in executeUpdate().
            val streamed = rowCount
            traceDone(startedAt) { "$streamed rows streamed" }
        }
    }

    /** The refusal of a statement the server described as returning no rows, such as an `INSERT` without `RETURNING`. */
    private fun returnedNoRows() = InvalidOperationException(
        InvalidOperationExceptionReason.RESULT_MISMATCH,
        "The statement returns no rows, and has run. Use executeUpdate() for DML, or give it a RETURNING clause."
    )

    //---------------------------------------------------REFUSED COPY---------------------------------------------------
    /**
     * Ends a `COPY` that a statement method started and returns the refusal to raise once the exchange is over. A
     * COPY IN is failed through [refuseCopyIn]. A COPY OUT cannot be stopped, so the caller's loop reads its data to
     * the end and drops it.
     *
     * @param response The `CopyInResponse` or `CopyOutResponse` the server answered with.
     * @param syncAfterFail What [refuseCopyIn] takes.
     */
    private fun refuseCopy(response: BackendMessage, syncAfterFail: Boolean): InvalidOperationException {
        val what = if (response is CopyInResponseMessage) {
            refuseCopyIn(syncAfterFail)
            "a COPY FROM STDIN, which was failed before any data went"
        } else {
            "a COPY TO STDOUT, which ran to its end with its data dropped"
        }
        return InvalidOperationException(
            InvalidOperationExceptionReason.RESULT_MISMATCH,
            "The statement started $what. COPY runs through session.copy."
        )
    }

    /**
     * Fails a COPY IN that started without a handle to write it, since the server would otherwise wait for data,
     * and reads the error the server answers with.
     *
     * @param syncAfterFail Whether a `Sync` follows the `CopyFail`. An extended-protocol statement needs it: a
     *   failed one skips to the next `Sync`, and copy mode ignored the one already sent.
     */
    fun refuseCopyIn(syncAfterFail: Boolean) {
        stream.writeMessage(FrontendCopyFailMessage("No CopyIn handle was asked for, so there is no data to send."))
        if (syncAfterFail) stream.writeMessage(SyncMessage())
        stream.flush()
        while (stream.receiveMessage() !is ErrorOrNoticeMessage) { /* nothing comes ahead of it */ }
    }
}
