package io.github.octaviusframework.driver.message.backend

/** `BackendKeyData`: what a cancel request names. */
internal class BackendKeyDataMessage(val processId: Int, val secretKey: ByteArray) : BackendMessage {
    override fun toString(): String = "BackendKeyData(pid=$processId, keySize=${secretKey.size})"
}

/** `ReadyForQuery`, with the transaction status. */
internal class ReadyForQueryMessage(val transactionStatus: Char) : BackendMessage {
    override fun toString(): String = "ReadyForQuery(status=$transactionStatus)"
}


