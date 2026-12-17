package io.github.octaviusframework.driver.query

import io.github.octaviusframework.driver.exception.BLOCK_LINE
import io.github.octaviusframework.driver.util.formatDiagnosticValue

/**
 * The query a failure happened in, on
 * [OctaviusException.queryContext][io.github.octaviusframework.driver.exception.OctaviusException.queryContext].
 *
 * @property sql The statement as written.
 * @property parameters The values as supplied: the bound ones in the order of their `$n`, then any the statement does
 * not use.
 * @property dbSql The statement sent to the server, or `null` where the failure came first.
 */
data class QueryContext(
    val sql: String,
    val parameters: List<Parameter>,
    val dbSql: String? = null,
) {
    /** [sql], and each of [parameters] beside the `$n` it was bound as, which is how the server names it. */
    override fun toString(): String = buildString {
        append("SQL:\n").append(sql.trim())
        if (parameters.isNotEmpty()) {
            append('\n').append(BLOCK_LINE)
            append("\nPARAMETERS:")
            for (parameter in parameters) {
                append('\n')
                if (dbSql != null && parameter.position == null) append("not bound: ")
                append(parameter)
            }
        }
    }

    /**
     * A value given to the query.
     *
     * @property name Its name without the `@`, or `null` in a positional query.
     * @property position The number of the `$n` it was bound as, or `null` where the statement does not use it or the
     * failure came before binding.
     */
    data class Parameter(val name: String?, val position: Int?, val value: Any?) {
        /** `$1 @province = Gallia`, with a large value cut short. */
        override fun toString(): String {
            val label = listOfNotNull(position?.let { "$$it" }, name?.let { "@$it" }).joinToString(" ")
            return "$label = ${formatDiagnosticValue(value)}"
        }
    }
}
