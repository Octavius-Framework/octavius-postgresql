package io.github.octaviusframework.driver.exception

import io.github.octaviusframework.driver.message.ServerErrorMessage


/** What happened to the connection. */
enum class NetworkExceptionReason {
    /**
     * The connection broke, at this call or an earlier one: a read or a write failed, the server closed it or sent a
     * class `08` error, or the session was set to something the driver cannot work with. `details` says which.
     */
    CONNECTION_ERROR,
    /** A read, the connect or the login timed out. */
    CONNECTION_TIMEOUT,
    /** The connection was closed on this side, by `close()`, an abort or a pool; a call that raises this sent no statement. */
    CONNECTION_CLOSED
}

/** The connection failed or was already closed. */
class NetworkException(
    val reason: NetworkExceptionReason,
    val details: String? = null,
    cause: Throwable? = null,
    sqlState: String? = "08006",
    serverErrorMessage: ServerErrorMessage? = null,
) : OctaviusException("NETWORK_EXCEPTION:${reason.name}", sqlState, serverErrorMessage, cause) {
    override fun getDetailedMessage(): String = buildString {
        appendLine("Reason: ${generateDeveloperMessage(reason)}")
        if (details != null) appendLine("Details: $details")
    }
}

private fun generateDeveloperMessage(reason: NetworkExceptionReason): String =
    when (reason) {
        NetworkExceptionReason.CONNECTION_ERROR -> "The connection to the database broke."
        NetworkExceptionReason.CONNECTION_TIMEOUT -> "The network connection to the database timed out."
        NetworkExceptionReason.CONNECTION_CLOSED -> "Operation cannot be performed because the connection is closed."
    }

