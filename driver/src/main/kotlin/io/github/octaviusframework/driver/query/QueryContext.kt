package io.github.octaviusframework.driver.query

import io.github.octaviusframework.driver.exception.BLOCK_LINE
import io.github.octaviusframework.driver.util.formatDiagnosticValue

/**
 * The query a failure happened in, on
 * [OctaviusException.queryContext][io.github.octaviusframework.driver.exception.OctaviusException.queryContext].
 *
 * @property sql The statement as written.
 * @property parameters The values as supplied: by name, or by position as `"1"`, `"2"`. Those in [dbParameters] come
 * first, in the same order.
 * @property dbSql The statement sent to the server, or `null` where the failure came first.
 * @property dbParameters The values in the order they were bound, or `null` where the failure came first.
 */
data class QueryContext(
    val sql: String,
    val parameters: Map<String, Any?>,
    val dbSql: String? = null,
    val dbParameters: List<Any?>? = null,
) {
    /** [sql], and each of [parameters] beside the `$n` it was bound as, which is how the server names it. */
    override fun toString(): String = buildString {
        append("SQL:\n").append(sql.trim())
        if (parameters.isNotEmpty()) {
            append('\n').append(BLOCK_LINE)
            append("\nPARAMETERS:")
            parameters.entries.forEachIndexed { index, (key, value) ->
                // Through the shared formatter, so a large value does not reach the log whole.
                append('\n').append(parameterLabel(index, key)).append(" = ").append(formatDiagnosticValue(value))
            }
        }
    }

    private fun parameterLabel(index: Int, key: String): String {
        val position = "$${index + 1}"
        // A native query's values are keyed by position already.
        val name = if (key == "${index + 1}") position else "@$key"
        return when {
            dbParameters != null && index >= dbParameters.size -> "not bound: $name"
            dbParameters == null || name == position -> name
            else -> "$position $name"
        }
    }
}
