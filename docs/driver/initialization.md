# Session Initialization and Configuration

*A governor leaving for his province carried one sealed set of instructions, the mandata. He might sail from Ostia,
ride the Via Appia, or take ship at Brundisium; the document was the same whichever road he took, and nothing he did out
there went beyond what it said. `OctaviusProperties` is that document, and everything below is only a different road to
the same province.*

Every connection is configured through one class, `OctaviusProperties`, and this page is the routes to filling it in:
factory functions take it directly, `OctaviusDataSource` exposes its fields as bean properties, and `DriverManager`
parses it out of a JDBC URL. String keys from a URL or a `java.util.Properties` are matched case-insensitively, and a
key the driver does not know is [sent to the server as a startup parameter](#startup-parameters). How a login
authenticates, and TLS, are in [Authentication and TLS](authentication-and-tls.md).

Contents:
* [Getting a session](#getting-a-session)
* [Adding HikariCP Connection Pooling](#adding-hikaricp-connection-pooling)
* [What survives a return to the pool](#what-survives-a-return-to-the-pool)
* [Session health and lifecycle](#session-health-and-lifecycle)
* [What happens when a session opens](#what-happens-when-a-session-opens)
* [Several servers](#several-servers)
* [Startup parameters](#startup-parameters)
* [Notices from the server](#notices-from-the-server)
* [Configuration reference](#configuration-reference)

## Getting a session

| Entry point                               | Reach for it when                                                     |
|:------------------------------------------|:----------------------------------------------------------------------|
| `getOctaviusSession(properties)`          | Native, typed, no pool. The simplest path in Kotlin code.             |
| `getOctaviusSession(url, user, password)` | You already have a URL and just need credentials alongside it.        |
| `getOctaviusSession(url, properties)`     | A URL supplies the address, typed properties supply the rest.         |
| `dataSource.getOctaviusSession()`         | Anything behind a `DataSource`, including a HikariCP pool.            |
| `connection.getOctaviusSession()`         | You are handed a `java.sql.Connection` and want the native API on it. |

### Typed properties

```kotlin
import io.github.octaviusframework.driver.properties.OctaviusProperties
import io.github.octaviusframework.driver.jdbc.getOctaviusSession
import io.github.octaviusframework.driver.ssl.SslMode

val properties = OctaviusProperties().apply {
    serverName = "localhost"
    portNumber = 5432
    databaseName = "res_publica"
    user = "consul"
    password = "senatus_populusque"
    loginTimeout = 10
    sslMode = SslMode.REQUIRE
    applicationName = "LegioXIII-App"

    // Anything the driver does not know becomes a server startup parameter
    additionalProperties["search_path"] = "castra, public"
}

val session = getOctaviusSession(properties)
```

`getOctaviusSession(url, properties)` parses the URL first and puts the typed properties on top, so they win on any
field set in both.

### A URL

The driver registers itself with `java.sql.DriverManager`, so `DriverManager.getConnection(url)` takes
`jdbc:octavius://localhost:5432/res_publica?user=consul&password=senatus_populusque`, and `getOctaviusSession()` on the
connection gives the session. An IPv6 address with a port goes in brackets, as libpq writes it:
`jdbc:octavius://[::1]:5432/res_publica`.

### `OctaviusDataSource`

`OctaviusDataSource` has an accessor for every field of `OctaviusProperties`, and `setProperty` for a startup parameter.
Its `url` property parses a whole URL into the same configuration, so `url` and `user` and `password` can be set side by
side. [A pool](#via-a-configured-instance) is where it is usually built.

> [!NOTE]
> Reading `dataSource.url` back renders the configuration as a URL without the password, the string most likely to
> reach a log. `dataSource.password` still reads it, and `OctaviusProperties.copy()` duplicates a configuration whole.

## Adding HikariCP Connection Pooling

HikariCP takes the driver three ways, and in Kotlin code the first is the one to reach for.

### Via a configured instance

```kotlin
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.github.octaviusframework.driver.jdbc.OctaviusDataSource
import io.github.octaviusframework.driver.jdbc.getOctaviusSession
import io.github.octaviusframework.driver.ssl.SslMode

val octavius = OctaviusDataSource().apply {
    serverName = "localhost"
    databaseName = "res_publica"
    user = "consul"
    password = "senatus_populusque"
    sslMode = SslMode.REQUIRE
    applicationName = "curia-api"
}

val pool = HikariDataSource(HikariConfig().apply {
    dataSource = octavius
    maximumPoolSize = 10
})

val session = pool.getOctaviusSession() // borrows a session
```

HikariCP uses that object as it is, so every accessor works at its real type, an enum or a
[`noticeHandler`](#handling-them-yourself) instance included, and the compiler checks the configuration.

### Via `dataSourceClassName`

Where the configuration comes from a properties file or from Spring's `spring.datasource.hikari.data-source-properties`,
HikariCP builds the data source itself and sets each property by name:

```kotlin
val config = HikariConfig().apply {
    dataSourceClassName = "io.github.octaviusframework.driver.jdbc.OctaviusDataSource"
    addDataSourceProperty("serverName", "localhost")
    addDataSourceProperty("databaseName", "res_publica")
    addDataSourceProperty("user", "consul")
    addDataSourceProperty("password", "senatus_populusque")
    addDataSourceProperty("socketTimeout", "30")
    maximumPoolSize = 10
}
```

The name has to match an accessor on `OctaviusDataSource`, `sslMode` and not libpq's `sslmode`, and one it does not know
fails the pool at startup. Every property in the [configuration reference](#configuration-reference) takes a string
there, except:

* `sslMode`, `sslNegotiation`, `channelBinding`, `targetSessionAttrs`, `loadBalanceHosts`, `noticeHandler` and
  `oauthTokenProvider`.
  HikariCP hands them a string unconverted, which fails the pool with *"argument type mismatch"*; only the object itself
  goes through.
* Startup parameters. They have no accessor, `application_name` aside.

From a properties file, the enums and startup parameters go into the `url` property, and a handler or a token provider
goes in by class name, as `noticeHandlerClassName` or `oauthTokenProviderClassName`:

```kotlin
addDataSourceProperty("url", "jdbc:octavius://localhost:5432/res_publica?sslmode=require&search_path=castra")
```

### Via JDBC URL

```kotlin
val pool = HikariDataSource(HikariConfig().apply {
    jdbcUrl = "jdbc:octavius://localhost:5432/res_publica"
    username = "consul"
    password = "senatus_populusque"
    maximumPoolSize = 10
})
```

### Failures, closing and auto-commit

Constructing the pool opens a connection, so a driver failure surfaces there as HikariCP's `PoolInitializationException`
with the driver's exception as its cause, which `e.findOctaviusCause() ?: e` gets. A borrow throws the driver's
exception itself: an [`InitializationException`](exceptions.md#4-initializationexception), or a `NetworkException` where
the connection was lost during the login.

Closing a session borrowed from a pool returns its connection, and anything asked of the session afterwards is refused
with `InvalidOperationException(RESOURCE_CLOSED)`, as it is when `connection.close()` returned the connection first.
Close the session first: once the connection is back in the pool it may be the next borrower's, so the session's own
`close()` leaves it alone, and whatever the session left on it stays there.

Leave the pool's auto-commit at its default, `true`. Turning it off saves this driver no round trip, and it puts every
borrowed session inside a transaction that is rolled back if the session closes without committing; see
[Transactions](transactions.md#manual-control).

## What survives a return to the pool

A pooled connection outlives the session borrowed through it, so whatever is left set on it becomes the next borrower's
starting state. Some of that is cleaned up for you:

| Connection state                                                               | Undone when the session closes?                                             |
|:-------------------------------------------------------------------------------|:----------------------------------------------------------------------------|
| `autoCommit`, `readOnly`, `transactionIsolationLevel`                          | Yes: HikariCP tracks these through its own proxy and restores its defaults. |
| A `COPY` the caller never finished                                             | Yes, by evicting the connection instead of handing it back.                 |
| `LISTEN` registrations made via `notifications.listen`                         | Yes: the session issues `UNLISTEN *` if it subscribed to anything.          |
| A transaction left open (never committed, or opened by a hand-written `BEGIN`) | Yes, rolled back, since the driver cannot know what that work was for.      |
| **Anything else you set by running the SQL yourself**                          | **No.**                                                                     |

Neither the pool nor the driver parses the statements you send, so a `SET search_path`, a `SET statement_timeout`, a
`SET SESSION CHARACTERISTICS AS TRANSACTION ...`, a hand-written `LISTEN` or a temporary table stays on the connection
for the next borrower. The typed API is the tracked path, `session.transactionIsolationLevel` and
`session.notifications.listen`, and a per-connection default belongs in a [startup parameter](#startup-parameters),
which every connection starts with. Ordinary queries leave nothing behind on the server.

**Read-only and the isolation level are set on the pool instead**, as HikariCP's `isReadOnly` and
`transactionIsolation`. Once a session has changed one of them, its connection goes back to the pool's setting, and a
`default_transaction_read_only` or `default_transaction_isolation` from a startup parameter, the role or the database is
gone from it: the next borrower can write, or runs at `READ COMMITTED`.

## Session health and lifecycle

`isValid(timeout)` proves the connection alive with a protocol `Sync`, which runs no statement, and is what HikariCP
validates with. It answers `false` for a dead connection rather than throwing, and waits behind a query running on
[another thread](concurrency.md#one-session-runs-one-statement-at-a-time). `abort()` closes the connection outright, so
a pool drops it, without the exception `Connection.abort(executor)` throws to make a pool notice.

## What happens when a session opens

**PostgreSQL 18 or newer is required, and the server is checked once the login succeeds.** An older one gets the
connection closed and an `InitializationException(UNSUPPORTED_SERVER_VERSION)` naming the version received. So does a
login that did not report `server_version` or `search_path`, with `MISSING_PROTOCOL_PARAMETER`: PostgreSQL 18 always
reports both, so one is missing only when a pooler or a proxy in between did not pass it on. With [several
servers](#several-servers) listed, this is also where one that is not the kind `target_session_attrs` asks for is left
for the next one.

The first connection to a database also loads its type catalog; see
[below](#the-first-connection-pays-for-the-type-catalog). What the driver answers when the server asks for a password or
a token is in [Authentication and TLS](authentication-and-tls.md#what-the-driver-answers).

### The first connection pays for the type catalog

The catalog is read once per database in the JVM and reused by every later connection to that database, from any pool.
So the first connection a pool opens is slower than the rest, and opening one at startup moves that cost out of your
first request. What is loaded, how catalogs are keyed and shared, and how to refresh one after a migration are in
[Type System](type-system.md#where-types-come-from).

## Several servers

The address can list several servers, as libpq's does, each with a port of its own or the one `portNumber` gives the
rest:

```kotlin
val url = "jdbc:octavius://db1:5432,db2:5432,db3/res_publica?target_session_attrs=read-write"
```

`serverName` takes the same list, `"db1,db2:5433,[::1]:5434"`, and so does a `host` parameter. The servers are tried in
turn until one becomes a connection, and so is every address each name resolves to.

**A server is chosen when a connection opens**, and an open session never moves. A pool replaces a connection whose
server went away, and the replacement goes through the list again.

### Which server: `target_session_attrs`

| `TargetSessionAttrs`                | Settles for                                                                                |
|:------------------------------------|:-------------------------------------------------------------------------------------------|
| `ANY` (`any`)                       | The first server that accepts the connection. Default.                                     |
| `READ_WRITE` (`read-write`)         | One whose sessions accept writes: not in hot standby, `default_transaction_read_only` off. |
| `READ_ONLY` (`read-only`)           | The converse: in hot standby, or `default_transaction_read_only` on.                       |
| `PRIMARY` (`primary`)               | One not in hot standby.                                                                    |
| `STANDBY` (`standby`)               | One in hot standby.                                                                        |
| `PREFER_STANDBY` (`prefer-standby`) | A standby where the list has one; where it has none, a second pass takes any server.       |

The values and their meaning are libpq's. A server's kind is read from what it reports at login, `in_hot_standby` and,
for the two read/write modes, `default_transaction_read_only`. A server that does not report what the setting needs is
refused with `MISSING_PROTOCOL_PARAMETER`.

### In what order: `load_balance_hosts`

`disable`, the default, tries the servers as listed and each one's addresses in the order its name resolves to. `random`
shuffles both, afresh for every connection, which spreads a pool's connections over every server `target_session_attrs`
accepts.

### What moves the search on

| At a server                                                                                                                                        | The search                     |
|:---------------------------------------------------------------------------------------------------------------------------------------------------|:-------------------------------|
| Nothing answers at the address, or the login does not finish within `loginTimeout`                                                                 | Goes on to the next address    |
| It takes no connections now: starting up, shutting down, in recovery (`57P03`)                                                                     | Goes on to the next server     |
| It is not the kind `target_session_attrs` asks for                                                                                                 | Goes on to the next server     |
| It belongs to another cluster than the catalog ([below](#one-catalog-for-the-list))                                                                | Goes on to the next server     |
| Anything else: a rejected password, a TLS failure, a connection dropped during the login, a database that does not exist, PostgreSQL older than 18 | Ends, and that error is thrown |

What the last row covers would fail the same way on every server. A dropped connection might not, and it ends the search
all the same, as in libpq. `loginTimeout` is spent per address, so three servers that do not answer can take three times
as long.

Where nothing in the list could be used, the `InitializationException(CONNECTION_ERROR)` lists every server and address
tried and why each was passed over, and carries their exceptions as suppressed. A single server at a single address
fails as it would with nothing to choose between.

### One catalog for the list

The servers of one list share one [type catalog](#the-first-connection-pays-for-the-type-catalog), and with it every
converter and registration, whichever server a connection lands on. That is correct only while they are one cluster:
the catalog maps types by OID, and only a physical standby is sure to have its primary's. So before a server of a list
is used for the first time, the driver asks it for its `system_identifier`, and one from another cluster, such as a
logical replica or another node of a multi-master set, is passed over with a warning in the log every time the search
reaches it. Servers like that need a data source each.

## Startup parameters

A property the driver does not recognize goes to PostgreSQL in the startup message, which makes `additionalProperties`
the place for server-side session defaults, with no `SET` round trip after connecting:

```kotlin
val properties = OctaviusProperties().apply {
    // ... address and credentials ...
    additionalProperties["search_path"] = "castra, public"
    additionalProperties["statement_timeout"] = "5000"
}
```

The same works through a URL, `?search_path=castra`, since unknown query parameters land in the same place.

**A NUL character is refused.** The startup message ends each name and value at a NUL, so one inside the user, the
database name or a startup parameter, `%00` in a URL among them, would reach the server as further parameters, a
second `user` among them. Such a configuration throws `InvalidOperationException(INVALID_ARGUMENT)` before anything
connects.

**`application_name` is the one with a property of its own**, so that a pool or a properties file reaches it without a
URL. `applicationName` and PostgreSQL's `application_name` fill the same field, and the property wins over an
`application_name` put into `additionalProperties` by hand. Set in neither place, the connection reports
`Octavius Driver` in `pg_stat_activity`.

**The client encoding is always UTF-8.** A `client_encoding` in `additionalProperties` is replaced, and there is no
setting for it. A session that sets it to anything else is closed, and the call that set it throws
`NetworkException(CONNECTION_ERROR)`: from then on the server would misread every character outside ASCII the driver
sends, and the driver every one it reads.

## Notices from the server

PostgreSQL sends notices alongside ordinary traffic: a `RAISE NOTICE` from a routine, a "skipping" from a
`DROP ... IF EXISTS`, a deprecation warning. They are not errors and interrupt nothing. The driver logs each one as it
arrives, under [a logger name of its own](logging.md#server-notices), and hands it to a `NoticeHandler` if one is
configured. Nothing collects them as [`SQLWarning`](octavius-vs-jdbc.md#what-answers-quietly-instead-of-throwing), so
nothing needs draining.

### Handling them yourself

Implement `NoticeHandler` and name the class in the [`noticeHandlerClassName` property](#network-and-limits):

```kotlin
import io.github.octaviusframework.driver.notice.NoticeHandler
import io.github.octaviusframework.driver.notice.PgNotice

object AuditNoticeHandler : NoticeHandler {
    override fun handleNotice(notice: PgNotice) {
        if (notice.severity == "WARNING") {
            metrics.counter("db.warnings", "code", notice.code).increment()
        }
    }
}
```

```kotlin
properties.noticeHandlerClassName = "com.example.AuditNoticeHandler"
// or on the URL: ?noticeHandlerClassName=com.example.AuditNoticeHandler
```

A Kotlin `object` is used as it is by every connection, and a class is built per connection through its no-arg
constructor; a class name that does not lead to a `NoticeHandler` fails every connection with `InitializationException`.
A handler that needs something passed to its constructor is built in code and set as `noticeHandler`, which
wins over the class name, and every connection opened with it shares that one instance:

```kotlin
class AuditNoticeHandler(private val metrics: MeterRegistry) : NoticeHandler { /* as above */ }

dataSource.noticeHandler = AuditNoticeHandler(meterRegistry)
```

A URL cannot carry an instance, so a pool reaches one only through [a configured data
source](#via-a-configured-instance) or as the object given to [`addDataSourceProperty`](#via-datasourceclassname). One
that builds the driver from a URL, as Spring Boot does, gets the class name or nothing. A shared handler is called from
the threads of all its connections at once, so whatever it keeps has to be safe for that.

`severity` is in English whatever the server's `lc_messages`, so the comparison above holds anywhere, and `processId`
tells the connections of a shared handler apart.

> [!WARNING]
> **`handleNotice` runs synchronously on the connection's thread**, in the middle of reading the protocol stream, and
> the query behind it waits for it. So no blocking calls, no database work, no HTTP: hand anything slow to a queue or an
> executor and return.

An exception thrown by a handler is caught and logged, so a broken handler cannot desynchronize the connection or fail
a query.

## Configuration reference

A value that does not parse as its property's type is refused where it is set, in a URL, through `setProperty` or from a
pool's property map, naming the property and the value; nothing falls back to a default. A property *name* the driver
does not know is not refused, since that is what a [startup parameter](#startup-parameters) is.

### Connection and authentication

| Property                                         | Default           | Meaning                                                                                                |
|:-------------------------------------------------|:------------------|:-------------------------------------------------------------------------------------------------------|
| `user`                                           | `postgres`        | Database username.                                                                                     |
| `password`                                       | none              | Password for that user.                                                                                |
| `serverName` (or `host`)                         | `localhost`       | Address of the database server, or [several](#several-servers) separated by commas.                    |
| `portNumber` (or `port`)                         | `5432`            | Port the server listens on; with several, of every one not stating its own.                            |
| `databaseName` (or `database`)                   | `postgres`        | Database to connect to.                                                                                |
| `targetSessionAttrs` (or `target_session_attrs`) | `ANY`             | Which kind of server to settle for among several; see [the table](#which-server-target_session_attrs). |
| `loadBalanceHosts` (or `load_balance_hosts`)     | `DISABLE`         | `RANDOM` tries the servers, and each one's addresses, in random order.                                 |
| `applicationName` (or `application_name`)        | `Octavius Driver` | Name this connection reports to the server, shown in `pg_stat_activity`.                               |
| `oauthTokenProviderClassName`                    | none              | Fully-qualified class name of an `OAuthTokenProvider`; see [OAuth](authentication-and-tls.md#oauth).   |
| `oauthTokenProvider`                             | none              | An `OAuthTokenProvider` already built, used in place of the class name. Only code can set it.          |
| `scramMaxIterations`                             | `100000`          | Most iterations a SCRAM login computes; a server asking for more is refused.                           |

No property selects an authentication method: the server names it, and
[the driver answers or refuses](authentication-and-tls.md#what-the-driver-answers).

### Network and limits

| Property                         | Default                                                     | Meaning                                                                                                                                                                                                                     |
|:---------------------------------|:------------------------------------------------------------|:----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `loginTimeout`                   | `DriverManager.getLoginTimeout()`, or 10 s when that is `0` | Seconds the socket connect and the login together may take, at each address tried.                                                                                                                                          |
| `socketTimeout`                  | `0` (wait forever)                                          | Seconds to wait on a socket read before failing.                                                                                                                                                                            |
| `cancelSignalTimeout`            | `10`                                                        | Seconds allowed for a [cancel request](queries.md#cancelling-a-query-in-flight), covering both its connect and its reads.                                                                                                   |
| `maxCachedRowSize`               | `65536`                                                     | Largest row, in bytes, kept in the reusable row buffer.                                                                                                                                                                     |
| `notificationBufferCapacity`     | `256`                                                       | Capacity of the `LISTEN`/`NOTIFY` buffer; see [Listen & Notify](listen-notify.md).                                                                                                                                          |
| `noticeHandlerClassName`         | none                                                        | Fully-qualified class name of a `NoticeHandler` for server notices; see [Handling them yourself](#handling-them-yourself).                                                                                                  |
| `noticeHandler`                  | none                                                        | A `NoticeHandler` already built, used in place of `noticeHandlerClassName`. Only code can set it.                                                                                                                           |
| `initialParameterWriterCapacity` | `1024`                                                      | Starting size, in bytes, of the per-connection parameter buffer.                                                                                                                                                            |
| `maxParameterWriterCapacity`     | `65536`                                                     | Cap for that buffer; it shrinks back to the initial size after a query that exceeded it.                                                                                                                                    |
| `logParameterValues`             | `false`                                                     | Whether a traced statement carries the values bound to it rather than only their count. Effective only at `trace`, and never applies to credentials; see [Logging](logging.md#parameter-values-are-a-property-not-a-level). |

### SSL

| Property                               | Default                                | Meaning                                                                                                         |
|:---------------------------------------|:---------------------------------------|:----------------------------------------------------------------------------------------------------------------|
| `sslMode` (or `sslmode`)               | `PREFER`, or `REQUIRE` if `ssl = true` | Negotiation mode; see [TLS](authentication-and-tls.md#tls).                                                     |
| `ssl`                                  | unset                                  | Shorthand: `true` raises the default to `REQUIRE`. Ignored when `sslMode` is set explicitly.                    |
| `sslNegotiation` (or `sslnegotiation`) | `POSTGRES`                             | `DIRECT` starts the TLS handshake without asking first; see [Direct TLS](authentication-and-tls.md#direct-tls). |
| `sslRootCert` (or `sslrootcert`)       | JVM default trust store                | Path to the root CA certificate. Optional.                                                                      |
| `sslCert` (or `sslcert`)               | none                                   | Path to the client certificate. Needs `sslKey` too, or neither is used.                                         |
| `sslKey` (or `sslkey`)                 | none                                   | Path to the client private key. PKCS#8 in PEM form, encrypted or not; RSA or EC.                                |
| `sslPassword` (or `sslpassword`)       | none                                   | Decrypts `sslKey` when that key is encrypted; ignored when it is not.                                           |
| `channelBinding`                       | `PREFER`                               | How hard to insist on [channel binding](authentication-and-tls.md#channel-binding).                             |

The accessor is camelCase and libpq's all-lowercase spelling is accepted beside it, so a URL pasted from PostgreSQL's
documentation, `?sslmode=verify-full&sslrootcert=/etc/ca.pem`, is read as written.

