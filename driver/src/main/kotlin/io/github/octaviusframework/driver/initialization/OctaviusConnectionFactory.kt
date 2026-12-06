package io.github.octaviusframework.driver.initialization

import io.github.octaviusframework.driver.auth.Authenticator
import io.github.octaviusframework.driver.auth.ChannelBinding
import io.github.octaviusframework.driver.auth.ScramSha256Authenticator
import io.github.octaviusframework.driver.auth.OAuthTokenProvider
import io.github.octaviusframework.driver.auth.OAuthTokenRequest
import io.github.octaviusframework.driver.converter.result.mapper.ResultMapper
import io.github.octaviusframework.driver.exception.InitializationException
import io.github.octaviusframework.driver.exception.InitializationExceptionReason
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.NetworkExceptionReason
import io.github.octaviusframework.driver.exception.OctaviusException
import io.github.octaviusframework.driver.io.PgStream
import io.github.octaviusframework.driver.jdbc.OctaviusConnection
import io.github.octaviusframework.driver.message.frontend.StartupMessage
import io.github.octaviusframework.driver.notice.NoticeHandler
import io.github.octaviusframework.driver.properties.LoadBalanceHosts
import io.github.octaviusframework.driver.properties.OctaviusProperties
import io.github.octaviusframework.driver.properties.ServerAddress
import io.github.octaviusframework.driver.properties.TargetSessionAttrs
import io.github.octaviusframework.driver.registry.DatabaseKey
import io.github.octaviusframework.driver.registry.GlobalCatalogStore
import io.github.octaviusframework.driver.registry.TypeManager
import io.github.octaviusframework.driver.ssl.SslConfiguration
import io.github.octaviusframework.driver.ssl.SslNegotiator
import io.github.oshai.kotlinlogging.KotlinLogging
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.sql.Connection
import java.sql.DriverManager
import java.util.*

private val logger = KotlinLogging.logger {}

/** What a connection calls itself when nothing else was asked for. */
private const val DEFAULT_APPLICATION_NAME = "Octavius Driver"

/**
 * What a server answers while it takes no connections - starting up, shutting down, recovering without hot standby.
 * Another server may, so it moves the search on rather than ending it.
 */
private const val CANNOT_CONNECT_NOW = "57P03"

/**
 * Opens connections: picks a server among those listed, negotiates TLS, logs in, and refuses a server below
 * PostgreSQL 18 or one that does not report `server_version` or `search_path`.
 */
internal object OctaviusConnectionFactory {

    /** One server, or one address of it, that did not become the connection: where, and what it failed with. */
    private class Failure(val where: String, val error: Throwable)

    /** How a try at one address ended, where it did not end the whole search. */
    private sealed interface Attempt<out T> {
        class Connected<T>(val connection: T) : Attempt<T>

        /** Nothing answered at the address, or not in time. The server's next address may. */
        class Unreachable(val failure: Failure) : Attempt<Nothing>

        /** A server answered and is not one to use. Its other addresses lead to the same server. */
        class Unsuitable(val failure: Failure) : Attempt<Nothing>
    }

    /** What a logged-in socket becomes: a connection of one kind, or the reason the server is not one to use. */
    private fun interface Completion<T> {
        fun complete(stream: PgStream, databaseKey: DatabaseKey, server: ServerAddress, where: String): Attempt<T>
    }

    /**
     * Opens a connection to [url], with [info] beneath what the URL states.
     *
     * @throws InitializationException if no connection could be opened.
     */
    fun createConnection(url: String, info: Properties? = null): Connection {
        val properties = OctaviusProperties.parse(url, info)
        return createConnection(properties)
    }

    /**
     * Opens a connection configured by [properties], trying each listed server and each of its addresses in turn,
     * as `libpq` does. An address that does not answer in time moves on to the next address; a server that takes
     * no connections now (`57P03`), is not the kind `target_session_attrs` asks for, or is of another cluster moves
     * on to the next server; anything else ends the search. `prefer-standby` searches for a standby first, then for
     * any server.
     *
     * @throws InitializationException if no connection could be opened: the failure that ended the search, or
     *   `CONNECTION_ERROR` listing every address tried.
     * @throws InvalidOperationException `INVALID_ARGUMENT` if the user, the database name or a startup parameter
     *   holds a NUL character; nothing is sent.
     */
    fun createConnection(properties: OctaviusProperties): Connection =
        search(properties, emptyMap()) { stream, databaseKey, server, where ->
            catalogConnection(properties, stream, databaseKey, server, where)
        }

    /**
     * Opens a logical replication connection, chosen among the listed servers as [createConnection] chooses. The
     * server answers it only through the simple query protocol, so it neither reads the type catalog nor asks a
     * server which cluster it belongs to.
     *
     * @throws InitializationException if no connection could be opened.
     * @throws InvalidOperationException `INVALID_ARGUMENT` as [createConnection] throws it.
     */
    fun createReplicationStream(properties: OctaviusProperties): PgStream =
        search(properties, mapOf("replication" to "database")) { stream, _, _, _ -> Attempt.Connected(stream) }

    /** The search [createConnection] describes, logging in with [startup] on top of the usual parameters. */
    private fun <T> search(properties: OctaviusProperties, startup: Map<String, String>, completion: Completion<T>): T {
        val servers = properties.servers()
        val databaseKey = DatabaseKey(servers.toSet(), properties.databaseName ?: "postgres")
        val startupParams = startupParameters(properties, databaseKey.database) + startup
        val target = properties.targetSessionAttrs ?: TargetSessionAttrs.ANY
        val shuffled = properties.loadBalanceHosts == LoadBalanceHosts.RANDOM

        val sslConfiguration = SslNegotiator.configurationOf(properties)
        val noticeHandler = properties.noticeHandler ?: try {
            instanceOf<NoticeHandler>(properties.noticeHandlerClassName)
        } catch (e: Exception) {
            throw InitializationException(InitializationExceptionReason.CONNECTION_ERROR, e.message, e)
        }
        // Loaded here rather than when a server asks, so a misnamed class fails every login and not only OAuth ones.
        val tokenProvider = properties.oauthTokenProvider ?: try {
            instanceOf<OAuthTokenProvider>(properties.oauthTokenProviderClassName)
        } catch (e: Exception) {
            throw InitializationException(
                InitializationExceptionReason.TOKEN_PROVIDER_FAILED,
                "The OAuth token provider ${properties.oauthTokenProviderClassName} could not be instantiated: ${e.message}",
                e
            )
        }

        val passes = if (target == TargetSessionAttrs.PREFER_STANDBY) {
            listOf(TargetSessionAttrs.STANDBY, TargetSessionAttrs.ANY)
        } else {
            listOf(target)
        }
        val order = if (shuffled) servers.shuffled() else servers
        val failures = mutableListOf<Failure>()

        fun record(failure: Failure) {
            failures += failure
            logger.debug { "Could not use ${failure.where}: ${failure.error.summary()}" }
        }

        for (wanted in passes) {
            for (server in order) {
                val addresses = try {
                    InetAddress.getAllByName(server.host).toList().let { if (shuffled) it.shuffled() else it }
                } catch (e: UnknownHostException) {
                    record(Failure("$server", InitializationException(InitializationExceptionReason.CONNECTION_ERROR, e.message, e)))
                    continue
                }
                for (address in addresses) {
                    val attempt = try {
                        attempt(
                            properties, startupParams, sslConfiguration, noticeHandler, tokenProvider, databaseKey,
                            server, address, wanted, target, completion
                        )
                    } catch (e: Exception) {
                        failures.forEach { e.addSuppressed(it.error) }
                        throw e
                    }
                    when (attempt) {
                        is Attempt.Connected -> return attempt.connection
                        is Attempt.Unreachable -> record(attempt.failure)
                        is Attempt.Unsuitable -> {
                            record(attempt.failure)
                            break
                        }
                    }
                }
            }
        }
        throw exhausted(failures, target)
    }

    /**
     * The parameters of the `StartupMessage`: [properties]' additional ones, then the driver's own over them.
     *
     * @throws InvalidOperationException `INVALID_ARGUMENT` if a name or a value holds a NUL character. The message
     *   ends each string at one, so what follows would reach the server as parameters of its own, and the last
     *   `user` or `database` is the one the server takes.
     */
    private fun startupParameters(properties: OctaviusProperties, databaseName: String): Map<String, String> {
        // Copied, so the driver's parameters do not leak into the caller's properties.
        val startupParams = HashMap(properties.additionalProperties)
        startupParams["client_encoding"] = "UTF8"
        startupParams["user"] = properties.user ?: "postgres"
        startupParams["database"] = databaseName
        // The typed property beats one in additionalProperties, which beats the driver's own name.
        properties.applicationName?.let { startupParams["application_name"] = it }
        startupParams.putIfAbsent("application_name", DEFAULT_APPLICATION_NAME)

        for ((name, value) in startupParams) {
            if ('\u0000' in name || '\u0000' in value) {
                throw InvalidOperationException(
                    InvalidOperationExceptionReason.INVALID_ARGUMENT,
                    details = "The startup parameter '${name.replace("\u0000", "\\0")}' holds a NUL character, " +
                        "which would end it on the wire and send the rest as parameters of their own. Nothing was sent."
                )
            }
        }
        return startupParams
    }

    /**
     * Logs into [server] at [address] with [startupParams], and has [completion] make a connection of it if it is the
     * kind [wanted] asks for. [target] is what the configuration named, for the messages.
     */
    private fun <T> attempt(
        properties: OctaviusProperties,
        startupParams: Map<String, String>,
        sslConfiguration: SslConfiguration,
        noticeHandler: NoticeHandler?,
        tokenProvider: OAuthTokenProvider?,
        databaseKey: DatabaseKey,
        server: ServerAddress,
        address: InetAddress,
        wanted: TargetSessionAttrs,
        target: TargetSessionAttrs,
        completion: Completion<T>
    ): Attempt<T> {
        val where = "$server (${address.hostAddress})"
        val databaseName = databaseKey.database
        val user = startupParams.getValue("user")

        // loginTimeout counts from the connect, which constructing the stream makes.
        val connectStartedAt = System.nanoTime()
        val stream = try {
            PgStream(
                host = server.host,
                port = server.port,
                address = address,
                connectTimeoutSecs = properties.loginTimeout ?: DriverManager.getLoginTimeout(),
                notificationBufferCapacity = properties.notificationBufferCapacity ?: 256,
                noticeHandler = noticeHandler,
                sslConfiguration = sslConfiguration,
                cancelSignalTimeoutSecs = properties.cancelSignalTimeout ?: 10
            )
        } catch (e: Exception) {
            return Attempt.Unreachable(Failure(where, InitializationException(InitializationExceptionReason.CONNECTION_ERROR, e.message, e)))
        }

        val deadline = LoginDeadline(stream, connectStartedAt + stream.connectTimeoutMs * 1_000_000L)

        // Whatever fails from here ends the stream, or a pool retrying a bad password leaks a socket per attempt.
        try {
            SslNegotiator.negotiate(stream, server.host, server.port, sslConfiguration)

            stream.writeMessage(StartupMessage(startupParams))
            stream.flush()

            Authenticator.authenticate(
                stream,
                properties.password,
                properties.channelBinding ?: ChannelBinding.PREFER,
                properties.scramMaxIterations ?: ScramSha256Authenticator.DEFAULT_MAX_ITERATIONS,
                tokenProvider,
                OAuthTokenRequest(server.host, server.port, user, databaseName)
            )
            // The deadline may have closed the socket after the last read; a connection on it would fail at its first call.
            if (deadline.end()) throw loginTimedOut(stream, cause = null)

            stream.networkTimeout = properties.socketTimeout?.let { it * 1000 } ?: 0
            properties.maxCachedRowSize?.let { stream.maxCachedRowSize = it }

            // Without it the version would be guessed, and a server older than 18 let in.
            val serverVersion = stream.parameters["server_version"]
            if (serverVersion == null) throw notReported("server_version", "and PostgreSQL 18 or higher is required")
            val majorVersion = serverVersion.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
            if (majorVersion < 18) {
                throw InitializationException(
                    InitializationExceptionReason.UNSUPPORTED_SERVER_VERSION,
                    "Octavius Driver requires PostgreSQL database version 18 or higher. Received version: $serverVersion"
                )
            }

            // Type names resolve against the search path the server reports; without it they would be guessed.
            if (stream.parameters["search_path"] == null) throw notReported("search_path")

            mismatch(stream, wanted, target)?.let { reason ->
                stream.close()
                return Attempt.Unsuitable(
                    Failure(where, InitializationException(
                        InitializationExceptionReason.CONNECTION_ERROR,
                        "$server $reason, and target_session_attrs=${target.value}."
                    ))
                )
            }

            val attempt = completion.complete(stream, databaseKey, server, where)
            if (attempt is Attempt.Connected) {
                logger.debug {
                    "[PID: ${stream.processId}] Connected to $server/$databaseName as '$user' " +
                        "(PostgreSQL $serverVersion, " +
                        "${if (stream.isSecure) "TLS" else "plaintext"}, sslmode=${sslConfiguration.mode.value}" +
                        "${if ("replication" in startupParams) ", replication" else ""})"
                }
            }
            return attempt
        } catch (e: Throwable) {
            val expired = deadline.end()
            // Both are the login running out: what fails on a socket the deadline closed says only that it was closed,
            // and a bare SocketTimeoutException comes only from the SSLRequest's answer or the TLS handshake.
            val failure = if (!e.timedOut() && (expired || e is SocketTimeoutException)) loginTimedOut(stream, e) else e
            // Past login there is a session to send Terminate for; before it, only a socket to drop.
            if (stream.startupComplete) stream.close() else stream.dropSocket()
            if (failure.timedOut()) return Attempt.Unreachable(Failure(where, failure))
            if ((failure as? OctaviusException)?.sqlState == CANNOT_CONNECT_NOW) {
                return Attempt.Unsuitable(Failure(where, failure))
            }
            throw failure
        }
    }

    /** The failure of a login the deadline cut off; [cause] is what the closed socket made of what it was doing. */
    private fun loginTimedOut(stream: PgStream, cause: Throwable?) = NetworkException(
        NetworkExceptionReason.CONNECTION_TIMEOUT,
        details = "The connect and login to ${stream.host}:${stream.port} did not finish within loginTimeout " +
            "(${stream.connectTimeoutMs / 1000} s).",
        cause = cause
    )

    /**
     * Makes a session's connection of [stream]: refuses a server of another cluster than the catalog's, and reads the
     * catalog if no connection has yet.
     */
    private fun catalogConnection(
        properties: OctaviusProperties,
        stream: PgStream,
        databaseKey: DatabaseKey,
        server: ServerAddress,
        where: String
    ): Attempt<Connection> {
        val connection = OctaviusConnection(
            stream,
            databaseKey,
            properties.maxParameterWriterCapacity,
            properties.initialParameterWriterCapacity,
            properties.logParameterValues ?: false
        )

        foreignCluster(connection, databaseKey, server)?.let { reason ->
            // Warned about: a server listed for a database it does not hold is a configuration to fix.
            logger.warn { "$server $reason" }
            stream.close()
            return Attempt.Unsuitable(
                Failure(where, InitializationException(InitializationExceptionReason.CONNECTION_ERROR, "$server $reason"))
            )
        }

        GlobalCatalogStore.ensureLoaded(databaseKey, connection.catalogHolder, connection.queryExecutor)
        return Attempt.Connected(connection)
    }

    /** Why the server [stream] logged into is not the kind [wanted] asks for, or `null`; read from the login. */
    private fun mismatch(stream: PgStream, wanted: TargetSessionAttrs, target: TargetSessionAttrs): String? {
        if (wanted == TargetSessionAttrs.ANY) return null
        val hotStandby = reported(stream, "in_hot_standby", target)
        return when (wanted) {
            TargetSessionAttrs.ANY -> null
            TargetSessionAttrs.PRIMARY -> if (hotStandby) "is in hot standby" else null
            TargetSessionAttrs.STANDBY, TargetSessionAttrs.PREFER_STANDBY -> if (hotStandby) null else "is not in hot standby"
            TargetSessionAttrs.READ_WRITE -> when {
                hotStandby -> "is in hot standby"
                reported(stream, "default_transaction_read_only", target) -> "has default_transaction_read_only on"
                else -> null
            }
            TargetSessionAttrs.READ_ONLY ->
                if (hotStandby || reported(stream, "default_transaction_read_only", target)) null
                else "accepts writes - it is not in hot standby, and default_transaction_read_only is off"
        }
    }

    /**
     * The `on`/`off` parameter [name] the server reported at login. Missing, something in between dropped it, and
     * the server is refused rather than guessed at.
     */
    private fun reported(stream: PgStream, name: String, target: TargetSessionAttrs): Boolean {
        val value = stream.parameters[name]
            ?: throw notReported(name, "and target_session_attrs=${target.value} is decided by it")
        return value == "on"
    }

    /**
     * The refusal of a login whose server did not report [name], which PostgreSQL 18 reports on every connection.
     * [why] says what the driver needs it for, where the name alone does not.
     */
    private fun notReported(name: String, why: String? = null) = InitializationException(
        InitializationExceptionReason.MISSING_PROTOCOL_PARAMETER,
        "The server did not report $name at login" + (why?.let { ", $it" } ?: "") + ". PostgreSQL 18 reports it on " +
            "every connection, so something in between is not passing it on - a connection pooler or a proxy, " +
            "most likely."
    )

    /**
     * Why the server [connection] reached is not of the cluster [key]'s type catalog belongs to, or `null`. Asked
     * once per server, and only where [key] lists several.
     */
    private fun foreignCluster(connection: OctaviusConnection, key: DatabaseKey, server: ServerAddress): String? {
        if (key.servers.size < 2) return null
        val holder = connection.catalogHolder
        if (holder.isAdmitted(server)) return null

        val types = TypeManager(holder)
        val identifier = connection.queryExecutor.query(
            "SELECT system_identifier FROM pg_catalog.pg_control_system()",
            mapper = ResultMapper(types.catalog, null, types.lookup)
        ).single().getRaw(0) as Long

        val cluster = holder.admit(server, identifier)
        if (cluster == identifier) return null
        return "belongs to the cluster with system identifier $identifier, and the type catalog of $key was read " +
            "from the one with $cluster. The catalog maps types by OID, which only a physical standby is sure to " +
            "share with its primary, so this server is not used."
    }

    /** What to throw once no address became a connection: one failure as it is, several listed under one. */
    private fun exhausted(failures: List<Failure>, target: TargetSessionAttrs): Throwable {
        failures.singleOrNull()?.let { return it.error }
        val under = if (target == TargetSessionAttrs.ANY) "" else " under target_session_attrs=${target.value}"
        val exception = InitializationException(
            InitializationExceptionReason.CONNECTION_ERROR,
            "No server could be used$under. Tried:\n" +
                failures.joinToString("\n") { "  ${it.where}: ${it.error.summary()}" }
        )
        failures.forEach { exception.addSuppressed(it.error) }
        return exception
    }

    /**
     * The [T] [className] names: a Kotlin `object` as it is, a class through its no-arg constructor, looked up
     * through the thread's context class loader and then the driver's. A class that is not a [T] is refused before its
     * static initializer or its constructor runs, since the name can come from a URL.
     *
     * @throws ClassCastException if the class is not a [T].
     */
    private inline fun <reified T : Any> instanceOf(className: String?): T? {
        if (className == null) return null
        val clazz = Thread.currentThread().contextClassLoader
            ?.let { loader -> try { loader.loadClass(className) } catch (_: ClassNotFoundException) { null } }
            ?: Class.forName(className, false, OctaviusConnectionFactory::class.java.classLoader)
        if (!T::class.java.isAssignableFrom(clazz)) {
            throw ClassCastException("$className is not a ${T::class.java.name}")
        }
        return (clazz.kotlin.objectInstance ?: clazz.getDeclaredConstructor().newInstance()) as T
    }

    /** Whether this is a read or the login running out, `loginTimeout` or `socketTimeout` spent at one address. */
    private fun Throwable.timedOut(): Boolean =
        (this as? NetworkException)?.reason == NetworkExceptionReason.CONNECTION_TIMEOUT

    /** The part of this a person reads, for a line in a list - an [OctaviusException]'s `message` is its identifier. */
    private fun Throwable.summary(): String = when (this) {
        is InitializationException -> details
        is OctaviusException -> serverErrorMessage?.message ?: cause?.message
        else -> null
    } ?: message ?: javaClass.name
}
