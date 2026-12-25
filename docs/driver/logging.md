# Logging

*The vigiles walked their rounds every night of the year and filed nothing when the streets were quiet; a report existed
because something had happened, not because anyone had been watching. Raising a level here works the same way: it does
not make the driver more careful, it only asks it to write down rounds it was already walking. What changes between
`info` and `trace` is how much of that walking you have agreed to read.*

Octavius logs through [SLF4J](https://www.slf4j.org/), so it writes wherever the rest of your application already
writes. Levels are set in your logging config, not on the driver; the one driver property is
[`logParameterValues`](#parameter-values-are-a-property-not-a-level).

Contents:
* [You supply the backend](#you-supply-the-backend)
* [What each level says](#what-each-level-says)
* [The driver does not log what it throws](#the-driver-does-not-log-what-it-throws)
* [Server notices](#server-notices)
* [What never reaches the log](#what-never-reaches-the-log)
* [Logger names](#logger-names)

## You supply the backend

The driver depends on `slf4j-api` and nothing else. SLF4J with no backend on the classpath prints one warning at startup
and then discards everything, so a driver that is silent at every level is usually a missing dependency. Spring Boot's
`spring-boot-starter` brings one; anywhere else, add it:

```kotlin
runtimeOnly("ch.qos.logback:logback-classic:1.6.3")
```

The logging calls go through [kotlin-logging](https://github.com/oshai/kotlin-logging), which prints one line of its own
to standard output when the first logger in the JVM is created. Where standard output is the program's result, as in a
command-line tool, `-Dkotlin-logging.logStartupMessage=false` or the environment variable
`KOTLIN_LOGGING_STARTUP_MESSAGE=false` turns it off.

## What each level says

| Level   | How often                                      | What you get                                                                              |
|:--------|:-----------------------------------------------|:------------------------------------------------------------------------------------------|
| `error` | Practically never                              | A `NoticeHandler` of yours that threw                                                     |
| `warn`  | When something needs a look                    | [What the driver put up with](#the-driver-does-not-log-what-it-throws) and went on from   |
| `info`  | Once per database, plus every `reloadTypes()`  | The type catalog load                                                                     |
| `debug` | Once per connection, per transaction, per COPY | Connections, transactions, savepoints, `LISTEN`, cancel requests, COPY, replication slots |
| `trace` | Twice per statement                            | Every statement and its duration, and session parameters that change                      |

[Server notices](#server-notices) take their level from the server's severity instead.

### `info` is the catalog

[The catalog load](initialization.md#the-first-connection-pays-for-the-type-catalog) is written once per database for
the lifetime of the JVM, and again at every [`reloadTypes()`](type-system.md#keeping-the-catalog-fresh-reloadtypes). The
first line is also how much slower a pool's first connection was:

```
ROME (Relational-Object Mapping Engine) open for localhost:5432/curia - 421 types read in 38ms
ROME rebuilt for localhost:5432/curia - 423 types re-read in 31ms
```

### `debug` is one line per connection

```
[PID: 41288] Connected to localhost:5432/curia as 'octavius' (PostgreSQL 18.1, TLS, sslmode=verify-full)
```

`sslmode` is there because `plaintext` alone does not say whether that was intended: under `sslmode=prefer` it means the
server refused to encrypt. The number is the backend process id, `pg_stat_activity.pid` and the `%p` of PostgreSQL's own
`log_line_prefix`, so it joins the driver's log, the server's log and the view.

### `trace` is every statement

Two lines per statement, one on the way out and one on the way back:

```
[PID: 41288] > (2 params)
INSERT INTO senators (name, province) VALUES ($1, $2)
[PID: 41288] < 1 rows affected in 0.431ms
```

A `>` with no `<` after it is a statement that has not come back, which is how you see what a connection is stuck on, or
one that failed. A `> (sync)` runs no statement: it is a pool validating the connection, or a listener loop's keepalive.

A `SET` of a parameter PostgreSQL reports back gets a line with both values. A `TYPE_NOT_FOUND` that appears mid-session
often has one above it:

```
[PID: 41288] Session parameter changed: search_path = pg_catalog, public (was "$user", public)
```

At a few thousand statements a second, two lines each are real load on your appender. With `trace` off a statement costs
one check of the level. Nothing is logged per row, per column or per replicated change, at any level.

## The driver does not log what it throws

A failure that reaches your code is not logged by the driver. The exception is the report, and it carries
[the SQL, the parameters and a caret under the offending token](exceptions.md#message-format-and-logging). **If you
swallow an `OctaviusException`, nothing anywhere records that it happened**, at any level.

What it does log is what it went on from, since that reaches nobody else. The loggers are named without their common
`io.github.octaviusframework.driver`:

| What happened                                                                                         | Logger                                     | Level   |
|:------------------------------------------------------------------------------------------------------|:-------------------------------------------|:--------|
| A session closed with a `COPY` unfinished, or could not be reset; the pool loses that connection      | `session.OctaviusSession`                  | `warn`  |
| A session was closed after its connection had gone back                                               | `session.OctaviusSession`                  | `warn`  |
| Auto-commit could not be restored after a successful commit                                           | `transaction.TransactionBlocks`            | `warn`  |
| A block asked for [terms](transactions.md#terms-for-one-transaction) in a transaction already running | `transaction.TransactionBlocks`            | `warn`  |
| A registered codec names a type the catalog does not have                                             | `registry.CodecDictionary`                 | `warn`  |
| A listed server [belongs to another cluster](initialization.md#one-catalog-for-the-list)              | `initialization.OctaviusConnectionFactory` | `warn`  |
| A `NoticeHandler` you configured threw                                                                | `io.PgStream`                              | `error` |

What failed without a loss is at `debug`, with the reason: a validation probe, a cancel request that could not be sent,
a listed server passed over.

## Server notices

A `RAISE NOTICE` from a routine or a "does not exist, skipping" from `DROP ... IF EXISTS` is the server talking, and how
much of it arrives depends on your `client_min_messages`. Notices go to the logger
`io.github.octaviusframework.driver.Notice`: a `WARNING` at `warn`, a `DEBUG` at `debug`, the rest at `info`. They are
logged whether or not you configured a handler; to act on one in code, see
[Handling them yourself](initialization.md#handling-them-yourself).

## What never reaches the log

These are absent at every level, `trace` included:

* **Passwords**, every SCRAM intermediate, and **OAuth tokens**, sent or refused.
* **Anything a large object or a replication stream carried.**

What is present, and worth knowing before turning a level up in production:

* `debug` writes the **username** each connection authenticates as, and the **SQL of every COPY statement**.
* `trace` writes the **SQL of every statement**, including any literals inlined into it
  ([one more reason to bind them](queries.md#two-ways-to-pass-parameters)).

### Parameter values are a property, not a level

A traced statement carries the count of its parameters and nothing about them. The values appear only with
[`logParameterValues`](initialization.md#network-and-limits) set, so turning the driver up to find a slow statement does
not start recording the data in it:

```
[PID: 41288] > ($1=Marcus Tullius, $2=42, $3=ByteArray(4000000 bytes))
INSERT INTO senators (name, century, seal) VALUES ($1, $2, $3)
```

A long value is cut rather than written whole, except that a class the driver does not know renders through its own
`toString()`.

An `OctaviusException` carries the values whatever the property says; see [Query context](exceptions.md#query-context).

## Logger names

Every logger is under `io.github.octaviusframework.driver`, so one entry configures the lot, and all but `Notice` are
named after their class. These are the main ones, not all of them, for following one thing at a time. Each is a name or
a package under that prefix:

| Logger                                     | What it carries                                            |
|:-------------------------------------------|:-----------------------------------------------------------|
| `Notice`                                   | Server notices                                             |
| `execution.QueryExecutor`                  | Every statement and its duration                           |
| `initialization.OctaviusConnectionFactory` | Connections opened, and listed servers passed over         |
| `jdbc.OctaviusConnection`                  | Cancel requests, aborts and validation probes              |
| `transaction.TransactionControl`           | Transactions, savepoints, isolation and read-only          |
| `copy.CopyManager`                         | COPY transfers, with row and byte counts                   |
| `notification.NotificationManager`         | `LISTEN`, `UNLISTEN` and the listener loops                |
| `replication`                              | Replication slots and streams                              |
| `registry`                                 | The type catalog, and registered codecs it has no type for |
| `auth`, `ssl`                              | The steps of a login, and the TLS protocol and cipher      |

The two set apart most often:

```xml
<!-- Statements and their timings, without the rest -->
<logger name="io.github.octaviusframework.driver.execution.QueryExecutor" level="TRACE"/>

<!-- The driver quiet, the server's notices kept -->
<logger name="io.github.octaviusframework.driver" level="WARN"/>
<logger name="io.github.octaviusframework.driver.Notice" level="INFO"/>
```

With the driver at `WARN` and nothing said about `Notice`, a server `WARNING` still arrives; `Notice` at `OFF` stops it.

[`migrations`](../migrations/logging.md) logs under names of its own, and the client writes nothing at all; see
[Logging](../client/README.md#logging) there.
