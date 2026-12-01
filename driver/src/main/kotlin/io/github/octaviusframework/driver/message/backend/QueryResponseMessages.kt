package io.github.octaviusframework.driver.message.backend

/** `ParseComplete`. */
internal object ParseCompleteMessage : BackendMessage {
    override fun toString(): String = "ParseComplete"
}

/** `EmptyQueryResponse`, the answer to an empty statement. */
internal object EmptyQueryResponseMessage : BackendMessage {
    override fun toString(): String = "EmptyQueryResponse"
}

/** `BindComplete`. */
internal object BindCompleteMessage : BackendMessage {
    override fun toString(): String = "BindComplete"
}

/** `NoData`: the statement described returns no rows. */
internal object NoDataMessage : BackendMessage {
    override fun toString(): String = "NoData"
}

/** `CommandComplete`, with the command [tag] such as `UPDATE 5`. */
internal class CommandCompleteMessage(val tag: String) : BackendMessage {
    /**
     * The rows the command touched, the number ending [tag] (`INSERT 0 1`, `UPDATE 5`, `COPY 3`), or `0` for a tag
     * that ends in none, as `CREATE TABLE` does. Read without allocating, since every `executeUpdate` asks.
     */
    val rowCount: Long
        get() {
            val lastSpace = tag.lastIndexOf(' ')
            if (lastSpace == -1) return 0L
            var parsed = 0L
            for (i in lastSpace + 1 until tag.length) {
                val c = tag[i]
                if (c !in '0'..'9') return 0L
                parsed = parsed * 10 + (c - '0')
            }
            return parsed
        }

    override fun toString(): String = "CommandComplete(tag=$tag)"
}

/** `RowDescription`: the columns of the rows that follow. */
internal class RowDescriptionMessage(val fields: List<FieldDescription>) : BackendMessage {
    override fun toString(): String = "RowDescription(fields=${fields.size})"
}

/**
 * `DataRow`. Its arrays may be buffers the next row overwrites, so they are read before that one is received, and
 * may be longer than its [columnCount] columns.
 */
internal class DataRowMessage(
    val rawData: ByteArray,
    val columnOffsets: IntArray,
    val columnLengths: IntArray,
    val columnCount: Int
) : BackendMessage {
    override fun toString(): String = "DataRow(columns=$columnCount)"
}

/** `PortalSuspended`: an `Execute` reached its row limit. */
internal object PortalSuspendedMessage : BackendMessage {
    override fun toString(): String = "PortalSuspended"
}
