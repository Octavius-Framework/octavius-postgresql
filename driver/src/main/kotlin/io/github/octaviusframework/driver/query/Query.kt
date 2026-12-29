package io.github.octaviusframework.driver.query

import io.github.octaviusframework.driver.converter.parameter.mapper.ParameterConverter
import io.github.octaviusframework.driver.converter.parameter.mapper.ParameterMapper
import io.github.octaviusframework.driver.converter.result.mapper.ResultConverter
import io.github.octaviusframework.driver.converter.result.mapper.ResultMapper
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.driver.exception.OctaviusException
import io.github.octaviusframework.driver.execution.QueryExecutor
import io.github.octaviusframework.driver.execution.ParameterSerializer
import io.github.octaviusframework.driver.registry.TypeCatalog
import io.github.octaviusframework.driver.registry.TypeManager
import io.github.octaviusframework.driver.session.OctaviusSession
import kotlin.reflect.KType

/**
 * What every query shares: converters registered for it alone, [execute], and the row counts its terminals accept.
 *
 * @param T The concrete query, returned for chaining.
 */
@Suppress("UNCHECKED_CAST")
abstract class Query<T : Query<T>> internal constructor(
    internal val sql: String,
    private val session: OctaviusSession
) {
    private val typeManager: TypeManager = session.typeManager

    /** The executor of the session's connection, refused once the session is closed: the query may outlive it. */
    internal val queryExecutor: QueryExecutor
        get() {
            session.checkOpen()
            return session.octaviusConnection.queryExecutor
        }

    // Null until something is registered, so a query without converters of its own allocates no lists.
    private var localResultConverters: MutableList<ResultConverter<*, *>>? = null
    private var localParameterConverters: MutableList<ParameterConverter<*>>? = null

    /**
     * Registers [converter] for this query alone, ahead of the session's and of those registered before it. Rows
     * a terminal already returned are not affected.
     */
    fun registerResultConverter(converter: ResultConverter<*, *>): T {
        (localResultConverters ?: mutableListOf<ResultConverter<*, *>>().also { localResultConverters = it })
            .add(converter)
        return this as T
    }

    /** Registers [converter] for this query alone, ahead of the session's and of those registered before it. */
    fun registerParameterConverter(converter: ParameterConverter<*>): T {
        (localParameterConverters ?: mutableListOf<ParameterConverter<*>>().also { localParameterConverters = it })
            .add(converter)
        return this as T
    }

    /**
     * Pins the catalog this run reads and builds the mappers over it. Everything the run produces, `Row`s
     * included, reads that one catalog; a second run sees registrations made since. The query's converters are
     * copied, since the `Row`s outlive the run.
     */
    internal fun beginExecution(): Execution {
        val catalog = typeManager.catalog
        val pinned = typeManager.pinnedTo(catalog)
        return Execution(
            catalog = catalog,
            resultMapper = ResultMapper(catalog, localResultConverters?.toList(), pinned),
            parameterSerializer = ParameterSerializer(
                pinned,
                ParameterMapper(catalog, localParameterConverters?.toList(), pinned)
            )
        )
    }

    internal inline fun <R> withQueryContext(
        sql: String,
        crossinline paramsProvider: () -> List<QueryContext.Parameter>,
        crossinline dbSqlProvider: () -> String?,
        block: () -> R
    ): R {
        try {
            return block()
        } catch (e: OctaviusException) {
            if (e.queryContext == null) {
                e.queryContext = QueryContext(sql, paramsProvider(), dbSqlProvider())
            }
            throw e
        }
    }

    /**
     * Runs SQL through the Simple Query Protocol, with no parameters and no result: DDL, `SET`, or a `;`-separated
     * script in one round trip, which PostgreSQL runs in an implicit transaction. A placeholder in it reaches the
     * server as literal text.
     *
     * @param ignoreRows Whether a statement returning rows may pass, its rows discarded. Set it for a script
     * whose `SELECT`s are meant, such as `SELECT setval(...)`.
     * @throws io.github.octaviusframework.driver.exception.InvalidOperationException `RESULT_MISMATCH` if a
     * statement returned rows and [ignoreRows] is `false`, or started a `COPY`.
     */
    fun execute(ignoreRows: Boolean = false) {
        withQueryContext(sql, { emptyList() }, { sql }) {
            queryExecutor.execute(sql, ignoreRows)
        }
    }

    //---------------------------------------------------RESULT SIZE----------------------------------------------------

    /** The one result, or `null` for none, of a fetch limited to two so a second one shows. */
    internal fun <R> atMostOne(results: List<R>): R? {
        if (results.size > 1) throw InvalidOperationException(
            InvalidOperationExceptionReason.INCORRECT_RESULT_SIZE,
            details = "Expected 0 or 1, got at least 2 rows."
        )
        return results.firstOrNull()
    }

    /** The one result of a fetch limited to two so a second one shows. */
    internal fun <R> exactlyOne(results: List<R>): R {
        if (results.isEmpty()) throw InvalidOperationException(
            InvalidOperationExceptionReason.INCORRECT_RESULT_SIZE,
            details = "Expected 1, got 0 rows."
        )
        if (results.size > 1) throw InvalidOperationException(
            InvalidOperationExceptionReason.INCORRECT_RESULT_SIZE,
            details = "Expected 1, got at least 2 rows."
        )
        return results.first()
    }

    /** [atMostOne] of first-column values as [targetType], where no row is the same absence as a `NULL`. */
    internal fun <F> atMostOneField(fields: List<F>, targetType: KType): F {
        val field = atMostOne(fields)
        if (fields.isEmpty() && !targetType.isMarkedNullable) throw MappingException(
            MappingExceptionReason.REQUIRED_ATTRIBUTE_MISSING,
            details = "No rows returned, and the requested type $targetType is not nullable. " +
                "Declare it nullable to receive null when nothing matched."
        )
        // Empty here means F is nullable, checked just above; a present row already holds an F.
        @Suppress("UNCHECKED_CAST")
        return field as F
    }
}

/** One run of a query and the catalog it reads, built by [Query.beginExecution] at the start of every terminal. */
internal class Execution(
    val catalog: TypeCatalog,
    val resultMapper: ResultMapper,
    val parameterSerializer: ParameterSerializer
)
