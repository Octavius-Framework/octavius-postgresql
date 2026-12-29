package io.github.octaviusframework.driver.io

import io.github.octaviusframework.driver.copy.CopyOperation
import io.github.octaviusframework.driver.exception.InitializationException
import io.github.octaviusframework.driver.exception.InitializationExceptionReason
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.NetworkExceptionReason
import io.github.octaviusframework.driver.exception.OctaviusException
import io.github.octaviusframework.driver.exception.SessionTerminatedException
import io.github.octaviusframework.driver.message.backend.*
import io.github.octaviusframework.driver.message.frontend.FrontendMessage
import io.github.octaviusframework.driver.message.frontend.TerminateMessage
import io.github.octaviusframework.driver.message.translator.ExceptionTranslator
import io.github.octaviusframework.driver.notice.NoticeHandler
import io.github.octaviusframework.driver.notice.PgNotice
import io.github.octaviusframework.driver.notification.PgNotification
import io.github.octaviusframework.driver.ssl.SslConfiguration
import io.github.octaviusframework.driver.ssl.SslNegotiator
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import kotlin.concurrent.withLock

/**
 * One socket to the server, reading and writing protocol messages.
 *
 * @property host The host as written, which a certificate is matched against.
 * @property address The address [host] resolved to that the socket reached, where a cancel request goes too.
 * @param connectTimeoutSecs Seconds allowed for the connect and for every read until [networkTimeout] is set, `0`
 *   standing for 10: `loginTimeout` for a connection, `cancelSignalTimeout` for a cancel request.
 * @property sslConfiguration The TLS settings, which a cancel request is sent under too.
 * @property cancelSignalTimeoutSecs Seconds allowed for a cancel request's connect and reads.
 */
internal class PgStream(
    val host: String,
    val port: Int,
    val address: InetAddress,
    connectTimeoutSecs: Int = 10,
    notificationBufferCapacity: Int = 256,
    val noticeHandler: NoticeHandler? = null,
    val sslConfiguration: SslConfiguration? = null,
    val cancelSignalTimeoutSecs: Int = 10
) : AutoCloseable {
    companion object {
        private val logger = KotlinLogging.logger {}
        // A logger of its own, so notices can be filtered apart.
        private val noticeLogger = KotlinLogging.logger("io.github.octaviusframework.driver.Notice")

        /** How long a failed write may read what the server sent before closing, for a message that arrived in part. */
        private const val WRITE_FAILURE_READ_TIMEOUT_MS = 1000

        /** How long to wait for the message in a TLS record that has started to arrive, and may hold none. */
        private const val TLS_RECORD_READ_TIMEOUT_MS = 1

        /**
         * The longest message taken before `AuthenticationOk`, libpq's bound for every type that is never long; none
         * that comes before it is.
         */
        private const val MAX_PRE_AUTH_MESSAGE_LENGTH = 30_000

        /** The messages taken before `AuthenticationOk`: an authentication request, an error, a protocol negotiation. */
        private const val PRE_AUTH_TAGS = "REv"
    }

    //------------------------------------------------------SOCKET------------------------------------------------------
    /** The TCP socket, beneath the TLS one [socket] becomes; closing it fails whatever either is doing. */
    private val plainSocket = Socket()
    private var socket: Socket = plainSocket

    /** The timeout of the connect and of every read until [networkTimeout] is set, in milliseconds. */
    val connectTimeoutMs: Int = if (connectTimeoutSecs > 0) connectTimeoutSecs * 1000 else 10_000

    var inputStream: PgInputStream
    var outputStream: PgOutputStream

    init {
        socket.connect(InetSocketAddress(address, port), connectTimeoutMs)
        socket.soTimeout = connectTimeoutMs
        socket.tcpNoDelay = true
        inputStream = PgInputStream(socket.getInputStream(), ::outOfStep)
        outputStream = PgOutputStream(socket.getOutputStream())
    }

    /** Wraps the socket in TLS, verifying [host] as [config] says. */
    fun upgradeToSSL(host: String, port: Int, config: SslConfiguration) {
        val sslSocket = SslNegotiator.upgrade(socket, host, port, config)
        socket = sslSocket
        inputStream.changeStream(socket.getInputStream())
        outputStream.changeStream(socket.getOutputStream())
    }

    /** Whether the connection ended up encrypted, whatever `sslmode` asked for. */
    val isSecure: Boolean
        get() = socket is SSLSocket

    /** The certificate the server presented, verified or not, which channel binding hashes; `null` in plaintext. */
    val peerCertificate: X509Certificate?
        get() {
            val sslSocket = socket as? SSLSocket ?: return null
            return try {
                sslSocket.session.peerCertificates.firstOrNull() as? X509Certificate
            } catch (_: SSLPeerUnverifiedException) {
                null
            }
        }

    //-----------------------------------------------------SESSION------------------------------------------------------
    var processId: Int = -1
    var secretKey: ByteArray = ByteArray(0)

    val parameters = mutableMapOf<String, String>()

    /**
     * Whether the server sent `AuthenticationOk`. Until it does, a message other than [PRE_AUTH_TAGS] fails the login,
     * one longer than [MAX_PRE_AUTH_MESSAGE_LENGTH] is refused before anything is allocated for it, and one whose
     * contents do not agree with its length fails the login rather than breaking the stream.
     */
    var authenticated: Boolean = false
        private set

    /** Whether login reached its first `ReadyForQuery`; a parameter reported after it is logged as a change. */
    var startupComplete: Boolean = false

    /** The status of the last `ReadyForQuery`: `I` idle, `T` in a transaction, `E` in a failed one. */
    var transactionStatus: Char = 'I'
        private set

    private val _notifications = MutableSharedFlow<PgNotification>(
        extraBufferCapacity = notificationBufferCapacity,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val notifications: SharedFlow<PgNotification> = _notifications

    //----------------------------------------------------EXCHANGES-----------------------------------------------------
    val lock = ReentrantLock()

    /**
     * The transfer that last held this connection in copy mode, live or spent; [CopyOperation.isActive] says which.
     * Here because it outlives the session that started it.
     */
    var activeCopy: CopyOperation? = null

    /** Whether a `COPY` holds the connection in copy mode. */
    val copyInProgress: Boolean
        get() = activeCopy?.isActive == true

    /**
     * Whether an exchange runs, from its first message sent until it is drained. Set under [lock], so what it
     * catches is the exchange's own thread: a `forEach` block or a converter running a statement of its own.
     */
    var exchangeInProgress: Boolean = false

    /** How many cancel requests are on their way. One names no statement and hits whatever the server runs by then. */
    val cancelsInFlight = AtomicInteger()

    /**
     * Refuses a broken stream, and a second exchange or transfer while one runs, which [lock] cannot: it is
     * reentrant, and the thread running a callback is the one that holds it. Asked under [lock], since the exchange
     * waited for may be the one that broke the stream.
     */
    fun checkAvailable() {
        checkIntact()
        if (copyInProgress) {
            throw InvalidOperationException(
                InvalidOperationExceptionReason.CONNECTION_BUSY,
                "A COPY operation is still in progress on this connection. Finish it - endCopy/cancelCopy, or " +
                    "read the export to its end - before using the session for anything else."
            )
        }
        if (exchangeInProgress) {
            throw InvalidOperationException(
                InvalidOperationExceptionReason.CONNECTION_BUSY,
                "A statement is already executing on this connection. This usually means a query was issued " +
                    "from inside a forEach block or a ResultConverter, while the driver was still reading the " +
                    "result - such code needs a separate session."
            )
        }
    }

    /**
     * Starts an exchange, paired with [endExchange] in a `finally`, after [readUnsolicited].
     *
     * @throws NetworkException if the stream broke earlier.
     * @throws SessionTerminatedException if the server ended the session while nobody was reading.
     */
    fun beginExchange() {
        checkAvailable()
        readUnsolicited()
        exchangeInProgress = true
    }

    /** Marks the end of an exchange. */
    fun endExchange() {
        exchangeInProgress = false
    }

    //---------------------------------------------------READ TIMEOUT---------------------------------------------------
    /** Guards [configuredTimeout] and [temporaryTimeout] together with the socket's timeout, which follows them. */
    private val timeoutLock = ReentrantLock()

    /** The read timeout [networkTimeout] holds, which every temporary one returns to. */
    private var configuredTimeout = connectTimeoutMs

    /** The read timeout in force instead of [configuredTimeout] while [withReadTimeout] runs, or `null`. */
    private var temporaryTimeout: Int? = null

    /**
     * The read timeout in milliseconds, `0` for none: the one set here, whatever [withReadTimeout] has in force for a
     * while. Set during one, it applies once that one ends. A dead socket raises a [NetworkException].
     */
    var networkTimeout: Int
        get() = timeoutLock.withLock { configuredTimeout }
        set(value) = timeoutLock.withLock {
            if (temporaryTimeout == null) applyTimeout(value)
            configuredTimeout = value
        }

    /**
     * Runs [block] under the read timeout [ms], then returns the socket to the one of the [withReadTimeout] around
     * this, or else to [networkTimeout] as it stands by then, so a timeout set meanwhile from another thread is not
     * lost.
     */
    fun <T> withReadTimeout(ms: Int, block: () -> T): T {
        val outer = timeoutLock.withLock {
            applyTimeout(ms)
            temporaryTimeout.also { temporaryTimeout = ms }
        }
        val result = try {
            block()
        } catch (t: Throwable) {
            try {
                returnToTimeout(outer)
            } catch (restore: Exception) {
                t.addSuppressed(restore)
            }
            throw t
        }
        returnToTimeout(outer)
        return result
    }

    private fun returnToTimeout(outer: Int?) = timeoutLock.withLock {
        temporaryTimeout = outer
        applyTimeout(outer ?: configuredTimeout)
    }

    private fun applyTimeout(ms: Int) {
        try {
            socket.soTimeout = ms
        } catch (e: SocketException) {
            val because = "Setting the read timeout failed: ${e.message}"
            markBroken(because)
            throw NetworkException(NetworkExceptionReason.CONNECTION_ERROR, details = because, cause = e)
        }
    }

    //-----------------------------------------------------WRITING------------------------------------------------------
    /**
     * Writes [msg] to the buffer, which goes out to the socket whenever it fills up. Callers check what a message
     * carries before writing it; anything that still stops it halfway closes the connection, since the bytes written
     * next would complete it and the server would read the rest of them as messages of their own.
     *
     * @throws NetworkException if the write fails or stops halfway.
     * @throws SessionTerminatedException if the write failed because the server had ended the session.
     */
    fun writeMessage(msg: FrontendMessage) {
        try {
            msg.encode(outputStream)
        } catch (e: IOException) {
            throw writeFailed(e)
        } catch (e: Throwable) {
            val because = "A message was left half-written, so the connection was closed: $e"
            markBroken(because)
            dropSocket()
            if (e !is Exception) throw e
            throw NetworkException(NetworkExceptionReason.CONNECTION_ERROR, details = because, cause = e)
        }
    }

    /**
     * Sends what was written.
     *
     * @throws NetworkException if the write fails.
     * @throws SessionTerminatedException if the write failed because the server had ended the session.
     */
    fun flush() {
        try {
            outputStream.flush()
        } catch (e: IOException) {
            throw writeFailed(e)
        }
    }

    /**
     * What a failed write raises: the `FATAL` the server sent before closing, where it is still there to read, else
     * a `NetworkException`. Over TLS nothing can be read after a failed write.
     */
    private fun writeFailed(e: IOException): OctaviusException {
        val because = "A write failed: ${e.message}"
        markBroken(because)
        try {
            socket.soTimeout = WRITE_FAILURE_READ_TIMEOUT_MS
            readUnsolicited()
        } catch (terminated: SessionTerminatedException) {
            terminated.addSuppressed(e)
            return terminated
        } catch (_: Exception) {
            // Nothing to read, or nothing that could be: the failed write is all there is to report.
        }
        return NetworkException(NetworkExceptionReason.CONNECTION_ERROR, details = because, cause = e)
    }

    //-----------------------------------------------------READING------------------------------------------------------
    var maxCachedRowSize: Int = 65536

    /** Buffers reused for each `DataRow`, which a `Row` decodes as it is built. */
    private var sharedRowData = ByteArray(1024)
    private var sharedColumnOffsets = IntArray(16)
    private var sharedColumnLengths = IntArray(16)

    /**
     * The columns of the `RowDescription` the next `DataRow` belongs to, or `-1` once its result is complete or the
     * exchange is over.
     */
    private var describedColumns = -1

    /**
     * The next message, waiting for it.
     *
     * @throws NetworkException if the read fails.
     * @throws SessionTerminatedException if the message is a `FATAL` or `PANIC` that ended an open session.
     */
    fun receiveMessage(): BackendMessage {
        return receiveMessageInternal(isPolling = false)!!
    }

    /**
     * The next message, or `null` if none starts within [startWithinMs], or within [networkTimeout] for `0`, or if
     * the one that does is a notification, notice or parameter report, handled on the way. Only the wait for its
     * first byte is bounded so; the rest is read under [networkTimeout], so a large message that arrives slowly is not
     * cut off.
     */
    fun pollMessage(startWithinMs: Int): BackendMessage? {
        return receiveMessageInternal(isPolling = true, startWithinMs = startWithinMs)
    }

    /**
     * Reads what the server sent between exchanges, without waiting: notifications, notices, parameters, and a
     * `FATAL` that ended an idle session. Read before the next write, since a write to an exited backend draws a
     * reset, on which Windows discards the `FATAL`.
     *
     * @throws SessionTerminatedException if the server ended the session in the meantime.
     */
    fun readUnsolicited() {
        do {
            // Notices and notifications are taken care of by the read itself, a ParameterStatus is recorded by
            // it, and a FATAL raises from inside it. Nothing else is sent unasked.
            val message = receiveMessageInternal(pendingOnly = true)
        } while (message != null)
    }

    /**
     * One message if one has started to arrive, else `null`, for a transfer the server speaks into only to end it.
     *
     * @throws SessionTerminatedException if the server ended the session.
     */
    fun receivePendingMessage(): BackendMessage? = receiveMessageInternal(pendingOnly = true)

    /**
     * Reads one message, handling notices, notifications and parameter reports on the way.
     *
     * @param isPolling Returns `null` on a read timeout before the message starts, and after a message handled on the
     *   way.
     * @param pendingOnly Returns `null` rather than wait for a message that has not started. A TLS record that has
     *   is waited for, for [TLS_RECORD_READ_TIMEOUT_MS], since until it is read nothing says what it holds.
     * @param startWithinMs Where positive, the read timeout while waiting for a message to start; the rest of it is
     *   read under [networkTimeout].
     */
    private fun receiveMessageInternal(
        isPolling: Boolean = false,
        pendingOnly: Boolean = false,
        startWithinMs: Int = 0
    ): BackendMessage? {
        var readingTag = true
        try {
            while (true) {
                val tagTimeoutMs = when {
                    !pendingOnly || inputStream.hasPending() -> startWithinMs
                    isSecure && plainSocket.getInputStream().available() > 0 -> TLS_RECORD_READ_TIMEOUT_MS
                    else -> return null
                }
                readingTag = true
                val tagByte = if (tagTimeoutMs > 0) {
                    withReadTimeout(tagTimeoutMs) { inputStream.readByte() }
                } else {
                    inputStream.readByte()
                }
                val tag = tagByte.toInt().toChar()
                readingTag = false
                // As libpq has it: a server that went straight to ReadyForQuery would skip the checks made at
                // AuthenticationOk, and one reporting parameters first would have them taken unauthenticated.
                if (!authenticated && tag !in PRE_AUTH_TAGS) {
                    throw InitializationException(
                        InitializationExceptionReason.PROTOCOL_VIOLATION,
                        details = "Expected an authentication request from the server, got a '$tag' message."
                    )
                }
                val length = inputStream.readInt()
                if (!authenticated && length > MAX_PRE_AUTH_MESSAGE_LENGTH) {
                    throw InitializationException(
                        InitializationExceptionReason.PROTOCOL_VIOLATION,
                        details = "The server sent a '$tag' message declaring $length bytes before authenticating; " +
                            "until it does, a message is at most $MAX_PRE_AUTH_MESSAGE_LENGTH bytes long."
                    )
                }
                inputStream.startMessage(tag, length)
                val message = readBody(tag, length - 4)
                inputStream.endMessage()
                if (message != null || isPolling) return message
            }
        } catch (e: SocketTimeoutException) {
            if ((isPolling || pendingOnly) && readingTag) {
                return null
            }
            val because = "A read timed out after ${temporaryTimeout ?: configuredTimeout} ms"
            markBroken(because)
            throw NetworkException(NetworkExceptionReason.CONNECTION_TIMEOUT, details = because, cause = e)
        } catch (e: EOFException) {
            // On Windows the same close can arrive as the reset below, so both are one failure.
            val because = "The server closed the connection"
            markBroken(because)
            throw NetworkException(NetworkExceptionReason.CONNECTION_ERROR, details = because, cause = e)
        } catch (e: IOException) {
            val because = "A read failed: ${e.message}"
            markBroken(because)
            throw NetworkException(NetworkExceptionReason.CONNECTION_ERROR, details = because, cause = e)
        } catch (e: Error) {
            // A constant: after an OutOfMemoryError there may be no room to build a text.
            markBroken("A message was left half-read, so the connection was closed")
            dropSocket()
            throw e
        }
    }

    /**
     * Reads the body of a [tag] message, [payloadLength] bytes; `null` for a notice, a notification, a parameter
     * report or a type the driver skips.
     */
    private fun readBody(tag: Char, payloadLength: Int): BackendMessage? {
        when (tag) {
            'S' -> {
                val name = inputStream.readCString()
                val value = inputStream.readCString()
                val previous = parameters.put(name, value)
                if (name == "client_encoding" && !value.equals("UTF8", ignoreCase = true)) {
                    throw clientEncodingChanged(value)
                }
                // Logged only where the value moved; a rollback re-reports parameters unchanged.
                if (startupComplete && previous != value) {
                    logger.trace {
                        if (previous == null) "[PID: $processId] Session parameter set: $name = $value"
                        else "[PID: $processId] Session parameter changed: $name = $value (was $previous)"
                    }
                }
            }
            'N' -> {
                val notice = PgNotice.from(processId, parseErrorOrNotice())

                when (notice.severity) {
                    "WARNING" -> noticeLogger.warn { "$notice" }
                    "NOTICE", "INFO", "LOG" -> noticeLogger.info { "$notice" }
                    "DEBUG" -> noticeLogger.debug { "$notice" }
                    else -> noticeLogger.info { "$notice" }
                }

                if (noticeHandler != null) {
                    try {
                        noticeHandler.handleNotice(notice)
                    } catch (e: Throwable) {
                        logger.error(e) { "[PID: $processId] Error in custom NoticeHandler while handling code ${notice.code}" }
                    }
                }
            }
            'A' -> {
                val pid = inputStream.readInt()
                val channel = inputStream.readCString()
                val payload = inputStream.readCString()
                _notifications.tryEmit(PgNotification(pid, channel, payload))
            }
            'R' -> return parseAuthentication(payloadLength)
            'E' -> {
                val error = parseErrorOrNotice()
                if (error.isFatal) endedByServer(error)
                return error
            }
            'v' -> {
                val newestVersion = inputStream.readInt()
                val numUnrecognizedOptions = inputStream.readInt()
                val unrecognizedOptions = mutableListOf<String>()
                for (i in 0 until numUnrecognizedOptions) {
                    unrecognizedOptions.add(inputStream.readCString())
                }
                return NegotiateProtocolVersionMessage(newestVersion, unrecognizedOptions)
            }
            'K' -> {
                val pid = inputStream.readInt()
                val keyBytes = inputStream.readBytes(payloadLength - 4)
                return BackendKeyDataMessage(pid, keyBytes)
            }
            'Z' -> {
                val status = inputStream.readByte().toInt().toChar()
                transactionStatus = status
                describedColumns = -1
                return ReadyForQueryMessage(status)
            }
            '1' -> return ParseCompleteMessage
            '2' -> return BindCompleteMessage
            'n' -> return NoDataMessage
            's' -> return PortalSuspendedMessage
            'I' -> return EmptyQueryResponseMessage
            'C' -> {
                val commandTag = inputStream.readCString()
                describedColumns = -1
                return CommandCompleteMessage(commandTag)
            }
            'T' -> {
                val numFields = inputStream.readShort().toInt()
                val fields = mutableListOf<FieldDescription>()
                for (i in 0 until numFields) {
                    val fieldName = inputStream.readCString()
                    val tableOid = inputStream.readInt()
                    val columnAttr = inputStream.readShort()
                    val dataTypeOid = inputStream.readInt()
                    val dataTypeSize = inputStream.readShort()
                    val typeModifier = inputStream.readInt()
                    val formatCode = inputStream.readShort()
                    fields.add(
                        FieldDescription(
                            fieldName, tableOid, columnAttr, dataTypeOid, dataTypeSize, typeModifier, formatCode
                        )
                    )
                }
                describedColumns = numFields
                return RowDescriptionMessage(fields)
            }
            'D' -> {
                val numColumns = inputStream.readShort().toInt()
                if (numColumns != describedColumns) {
                    val how = if (describedColumns == -1) "with no RowDescription before it"
                    else "with $numColumns columns where its RowDescription has $describedColumns"
                    outOfStep(tag, payloadLength + 4, how)
                }
                val rowDataSize = payloadLength - 2

                val rowDataBuffer: ByteArray
                if (rowDataSize > maxCachedRowSize) { // Don't cache arrays larger than maxCachedRowSize to avoid memory leaks on huge values
                    rowDataBuffer = ByteArray(rowDataSize)
                } else {
                    if (sharedRowData.size < rowDataSize) {
                        var newSize = sharedRowData.size * 2
                        while (newSize < rowDataSize) newSize *= 2
                        sharedRowData = ByteArray(newSize)
                    }
                    rowDataBuffer = sharedRowData
                }

                if (sharedColumnOffsets.size < numColumns) {
                    var newSize = sharedColumnOffsets.size * 2
                    while (newSize < numColumns) newSize *= 2
                    sharedColumnOffsets = IntArray(newSize)
                    sharedColumnLengths = IntArray(newSize)
                }

                inputStream.readFully(rowDataBuffer, rowDataSize)

                // Read from the buffer, which the stream's bound does not cover; past this row, a shared one still
                // holds the last.
                var offset = 0
                for (i in 0 until numColumns) {
                    if (rowDataSize - offset < 4) outOfStep(tag, payloadLength + 4, "fewer than its columns take")
                    val colLength = rowDataBuffer.getIntBE(offset)
                    offset += 4
                    sharedColumnLengths[i] = colLength
                    if (colLength == -1) {
                        sharedColumnOffsets[i] = -1
                    } else {
                        if (colLength < 0 || colLength > rowDataSize - offset) {
                            val how = if (colLength < 0) "one column $colLength bytes long"
                            else "fewer than its columns take"
                            outOfStep(tag, payloadLength + 4, how)
                        }
                        sharedColumnOffsets[i] = offset
                        offset += colLength
                    }
                }
                if (offset != rowDataSize) {
                    outOfStep(tag, payloadLength + 4, "${rowDataSize - offset} more than its columns take")
                }
                return DataRowMessage(rowDataBuffer, sharedColumnOffsets, sharedColumnLengths, numColumns)
            }
            'G' -> {
                val format = inputStream.readByte()
                val numColumns = inputStream.readShort()
                val columnFormats = mutableListOf<Short>()
                for (i in 0 until numColumns) {
                    columnFormats.add(inputStream.readShort())
                }
                return CopyInResponseMessage(format, numColumns, columnFormats)
            }
            'H' -> {
                val format = inputStream.readByte()
                val numColumns = inputStream.readShort()
                val columnFormats = mutableListOf<Short>()
                for (i in 0 until numColumns) {
                    columnFormats.add(inputStream.readShort())
                }
                return CopyOutResponseMessage(format, numColumns, columnFormats)
            }
            'W' -> {
                val format = inputStream.readByte()
                val numColumns = inputStream.readShort()
                val columnFormats = mutableListOf<Short>()
                for (i in 0 until numColumns) {
                    columnFormats.add(inputStream.readShort())
                }
                return CopyBothResponseMessage(format, numColumns, columnFormats)
            }
            'd' -> {
                val data = inputStream.readBytes(payloadLength)
                return BackendCopyDataMessage(data)
            }
            'c' -> return BackendCopyDoneMessage
            else -> {
                inputStream.skip(payloadLength)
                logger.trace { "IGNORING: Unsupported synchronous message type: $tag" }
            }
        }
        return null
    }

    /**
     * Parses an authentication request.
     *
     * @throws InitializationException if the mechanism is unsupported.
     */
    private fun parseAuthentication(payloadLength: Int): BackendMessage {
        return when (val type = inputStream.readInt()) {
            0 -> {
                authenticated = true
                AuthenticationMessage.Ok
            }
            3 -> AuthenticationMessage.CleartextPassword
            5 -> {
                val salt = inputStream.readBytes(4)
                AuthenticationMessage.MD5Password(salt)
            }
            10 -> {
                val mechanisms = mutableListOf<String>()
                while (true) {
                    val mech = inputStream.readCString()
                    if (mech.isEmpty()) break
                    mechanisms.add(mech)
                }
                AuthenticationMessage.SASL(mechanisms)
            }
            11 -> {
                val data = inputStream.readBytes(payloadLength - 4)
                AuthenticationMessage.SASLContinue(data)
            }
            12 -> {
                val data = inputStream.readBytes(payloadLength - 4)
                AuthenticationMessage.SASLFinal(data)
            }
            else -> throw InitializationException(
                InitializationExceptionReason.UNSUPPORTED_MECHANISM,
                details = "Unknown authentication type: $type"
            )
        }
    }

    /** Parses the fields an `ErrorResponse` and a `NoticeResponse` share. */
    private fun parseErrorOrNotice(): ErrorOrNoticeMessage {
        val fields = mutableMapOf<Char, String>()
        while (true) {
            val token = inputStream.readByte().toInt().toChar()
            if (token == '\u0000') break
            val value = inputStream.readCString()
            fields[token] = value
        }
        return ErrorOrNoticeMessage(fields)
    }

    //--------------------------------------------------BROKEN STREAM---------------------------------------------------
    /** Whether the stream broke, after which nothing more is sent or read on it; [brokenBecause] says how. */
    @Volatile
    var isBroken: Boolean = false
        private set

    /**
     * How the stream broke, for the `details` of every call after the one that found it: the `FATAL` the server ended
     * the session with, or else the first thing that failed here.
     */
    @Volatile
    var brokenBecause: String? = null
        private set

    /** Raises `CONNECTION_ERROR` (`08006`) with [brokenBecause] in `details` if the stream broke. */
    fun checkIntact() {
        if (isBroken) throw NetworkException(
            NetworkExceptionReason.CONNECTION_ERROR,
            details = "This connection broke earlier. $brokenBecause",
            sqlState = "08006"
        )
    }

    /** Marks the stream broken, keeping [because] unless something broke it first. */
    private fun markBroken(because: String) {
        if (brokenBecause == null) brokenBecause = because
        isBroken = true
    }

    /**
     * Fails on a [tag] message of [length] whose contents do not agree with it, [how]: a refused login before
     * `AuthenticationOk`, a broken stream after it.
     */
    private fun outOfStep(tag: Char, length: Int, how: String): Nothing {
        val because = "The server sent a '$tag' message declaring $length bytes, $how: the stream is out of step " +
            "with the protocol"
        if (!authenticated) {
            throw InitializationException(InitializationExceptionReason.PROTOCOL_VIOLATION, details = because)
        }
        markBroken(because)
        throw NetworkException(NetworkExceptionReason.CONNECTION_ERROR, details = because)
    }

    /**
     * Gives the connection up once the session's `client_encoding` is [value]: text goes both ways as UTF-8, which the
     * server would read and write as [value] from then on. What is left of the response is never read.
     */
    private fun clientEncodingChanged(value: String): NetworkException {
        val because = "The session's client_encoding was set to $value, and this driver sends and reads text as " +
            "UTF-8 only, so the server would misread every character outside ASCII. The connection is closed."
        markBroken(because)
        dropSocket()
        return NetworkException(NetworkExceptionReason.CONNECTION_ERROR, details = because)
    }

    /**
     * Gives the connection up on a `FATAL` or `PANIC`, which only the close follows, and raises it as
     * [SessionTerminatedException]. During login it returns, and the handshake reports it as a refusal.
     */
    private fun endedByServer(error: ErrorOrNoticeMessage) {
        // The server's own reason, over a write that failed on finding the session gone.
        brokenBecause = "The server ended this session (${error.code}): ${error.message}"
        isBroken = true
        dropSocket()
        if (startupComplete) throw ExceptionTranslator.translateTermination(error)
    }

    //-----------------------------------------------------CLOSING------------------------------------------------------
    /**
     * Waits, within the read timeout, for the server to close this connection, which is how it answers a cancel
     * request. Never throws.
     */
    fun awaitServerClose() {
        try {
            val raw = socket.getInputStream()
            @Suppress("ControlFlowWithEmptyBody")
            while (raw.read() != -1) {
            }
        } catch (_: Exception) {
            // A timeout, a reset or a closed socket all mean nothing more is coming.
        }
    }

    /**
     * Closes the TCP socket beneath TLS at once, from any thread, without the Terminate [close] sends or the TLS
     * close [dropSocket] makes. Whatever is reading, writing or in a TLS handshake on it fails.
     */
    fun abortSocket() {
        try {
            plainSocket.close()
        } catch (e: IOException) {
            logger.trace(e) { "[PID: $processId] Failed to close the socket" }
        }
    }

    /**
     * Closes the socket without the Terminate [close] sends, for a connection with no session behind it. Where another
     * thread is in an exchange, the TCP socket alone: a TLS close waits for a write in progress, which may be stuck.
     */
    fun dropSocket() {
        if (lock.isLocked && !lock.isHeldByCurrentThread) return abortSocket()
        if (!socket.isClosed) {
            try {
                socket.close()
            } catch (e: Exception) {
                logger.trace(e) { "[PID: $processId] Failed to close socket" }
            }
        }
    }

    /**
     * Closes the socket, sending Terminate first unless another thread is in an exchange. That thread may be writing
     * into the same buffer, so it gets the closed socket alone, which ends its exchange anyway.
     */
    override fun close() {
        if (socket.isClosed) return
        if (lock.tryLock()) {
            try {
                // Not through writeMessage, whose failed write waits to read what the server sent.
                TerminateMessage().encode(outputStream)
                outputStream.flush()
            } catch (e: Exception) {
                logger.trace(e) { "[PID: $processId] Failed to send Terminate before closing" }
            } finally {
                lock.unlock()
            }
        }
        dropSocket()
        logger.debug { "[PID: $processId] Connection to $host:$port closed" }
    }
}

