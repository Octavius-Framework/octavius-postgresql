package io.github.octaviusframework.driver.auth

import io.github.octaviusframework.driver.message.translator.ExceptionTranslator
import io.github.octaviusframework.driver.exception.InitializationException
import io.github.octaviusframework.driver.exception.InitializationExceptionReason
import io.github.octaviusframework.driver.io.PgStream
import io.github.octaviusframework.driver.message.backend.*
import io.github.octaviusframework.driver.message.frontend.PasswordMessage
import io.github.oshai.kotlinlogging.KotlinLogging



/** The login exchange, up to the first `ReadyForQuery`. */
internal object Authenticator {

    private val logger = KotlinLogging.logger {}

    /**
     * Logs in with SCRAM-SHA-256, or with an OAuth bearer token or a cleartext password over TLS; MD5 is refused.
     *
     * @throws InitializationException if the login is refused or fails, the server asks for credentials a second
     *   time, or it sends anything but an authentication request, an error or a protocol negotiation before
     *   `AuthenticationOk`.
     */
    fun authenticate(
        stream: PgStream,
        password: String?,
        channelBinding: ChannelBinding,
        scramMaxIterations: Int,
        tokenProvider: OAuthTokenProvider?,
        tokenRequest: OAuthTokenRequest
    ) {
        var boundToChannel = false
        // Set by the first request for credentials and by AuthenticationOk. PostgreSQL asks once per login, and
        // libpq refuses a second request: answering each would derive the SCRAM key, or fetch a token, per repeat.
        var answered = false

        while (true) {
            // Until AuthenticationOk the stream lets through only the exchange itself, as libpq does.
            val msg = stream.receiveMessage()

            if (msg is AuthenticationMessage.SASL || msg is AuthenticationMessage.CleartextPassword) {
                if (answered) throw askedAgain(msg)
                answered = true
            }

            when (msg) {
                is AuthenticationMessage.Ok -> {
                    // A login with no exchange, `trust` or a client certificate, is not a bound one.
                    if (channelBinding == ChannelBinding.REQUIRE && !boundToChannel) {
                        throw InitializationException(
                            InitializationExceptionReason.UNSUPPORTED_MECHANISM,
                            details = "channelBinding=require, but the server accepted this connection without " +
                                "a channel-bound authentication exchange."
                        )
                    }
                    answered = true
                    logger.trace { "Authentication successful!" }
                    // On to ReadyForQuery; the stream records the parameters reported on the way.
                }

                // An `oauth` line of pg_hba.conf offers OAUTHBEARER alone, and a SCRAM line never offers it.
                is AuthenticationMessage.SASL -> if (OAuthBearerAuthenticator.MECHANISM in msg.mechanisms) {
                    OAuthBearerAuthenticator.authenticate(stream, tokenProvider, tokenRequest, channelBinding)
                } else {
                    boundToChannel = ScramSha256Authenticator.authenticate(
                        stream, password, msg.mechanisms, channelBinding, scramMaxIterations
                    )
                }

                is AuthenticationMessage.CleartextPassword -> {
                    sendCleartextPassword(stream, password, channelBinding)
                }

                is AuthenticationMessage.MD5Password -> {
                    throw InitializationException(
                        InitializationExceptionReason.WITHHELD_CREDENTIALS,
                        details = "Server requested MD5Password, only SCRAM is supported"
                    )
                }

                is ErrorOrNoticeMessage -> {
                    throw ExceptionTranslator.translateRefusal(msg)
                }

                is NegotiateProtocolVersionMessage -> {
                    val minor = negotiatedMinorVersion(msg)
                    logger.trace { "Server speaks protocol 3.$minor; continuing on it" }
                }

                is BackendKeyDataMessage -> {
                    stream.processId = msg.processId
                    stream.secretKey = msg.secretKey
                    logger.trace { "Received process keys: ${msg.processId}" }
                }

                is ReadyForQueryMessage -> {
                    // One line for the whole burst.
                    logger.trace {
                        "Server ready for queries; session parameters: " +
                            stream.parameters.entries.joinToString("; ") { "${it.key}=${it.value}" }
                    }
                    // From here on the stream logs each ParameterStatus as a change.
                    stream.startupComplete = true
                    return // End of login phase
                }

                else -> {
                    logger.trace { "Ignoring unexpected message: $msg" }
                }
            }
        }
    }

    /** The refusal of a request for credentials in a login that already answered one, or was already accepted. */
    private fun askedAgain(msg: AuthenticationMessage) = InitializationException(
        InitializationExceptionReason.PROTOCOL_VIOLATION,
        details = "The server asked for credentials a second time in one login (Authentication${msg.javaClass.simpleName}). " +
            "PostgreSQL asks once, so the request was refused and nothing was computed or sent."
    )

    /**
     * The minor version a pooler or server on 3.0 named instead of 3.2, accepted since nothing depends on 3.2;
     * PostgreSQL 18 is checked after login. Read as the full version word or a bare minor number.
     */
    private fun negotiatedMinorVersion(msg: NegotiateProtocolVersionMessage): Int {
        val version = msg.newestVersion
        val major = if (version ushr 16 != 0) version ushr 16 else 3
        val minor = version and 0xFFFF
        if (major != 3 || minor > 2) {
            throw InitializationException(
                InitializationExceptionReason.PROTOCOL_VIOLATION,
                details = "Asked for protocol 3.2, the server answered with protocol $major.$minor."
            )
        }
        return minor
    }

    /**
     * Sends the password a `password`, `ldap`, `pam` or `radius` login asks for, only over TLS, and refuses it under
     * `channelBinding=require` before anything is sent.
     */
    private fun sendCleartextPassword(stream: PgStream, password: String?, channelBinding: ChannelBinding) {
        if (!stream.isSecure) {
            throw InitializationException(
                InitializationExceptionReason.WITHHELD_CREDENTIALS,
                details = "The server asked for a cleartext password, which this connection is not " +
                    "encrypted enough to send. Raise sslmode to require or above, so the password is " +
                    "not readable on the wire."
            )
        }

        if (channelBinding == ChannelBinding.REQUIRE) {
            throw InitializationException(
                InitializationExceptionReason.UNSUPPORTED_MECHANISM,
                details = "The server asked for a cleartext password, which cannot be bound to the TLS " +
                    "channel, but channelBinding=require was specified. The password was not sent."
            )
        }

        if (password == null) {
            throw InitializationException(
                InitializationExceptionReason.WITHHELD_CREDENTIALS,
                details = "The server asked for a cleartext password, but no password was configured."
            )
        }

        logger.trace { "Server requested a cleartext password; sending it over the encrypted connection" }
        stream.writeMessage(PasswordMessage(password))
        stream.flush()
    }
}
