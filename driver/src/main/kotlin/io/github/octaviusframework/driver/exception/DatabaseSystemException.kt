package io.github.octaviusframework.driver.exception

import io.github.octaviusframework.driver.message.ServerErrorMessage

/**
 * The server failed on its own account rather than over the query: out of disk or memory, an internal error, or
 * another server it could not reach, as through `dblink`. The session goes on.
 *
 * @property details The server's message, with the SQLSTATE in it.
 */
class DatabaseSystemException(
    val details: String,
    sqlState: String,
    serverErrorMessage: ServerErrorMessage
) : OctaviusException("DATABASE_SYSTEM_EXCEPTION", sqlState = sqlState, serverErrorMessage = serverErrorMessage) {
    override fun getDetailedMessage(): String = buildString {
        appendLine(details)
        val detail = serverErrorMessage?.detail
        if (detail != null) appendLine("Detail: $detail")
    }
}