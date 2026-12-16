# Octavius and JDBC

*The Republic was never abolished. Consuls were still elected, the Senate still met, the old titles were still spoken
aloud in the Forum, and behind those familiar forms the machinery of government had been replaced entirely. Octavius
keeps the JDBC interfaces on the outside for much the same reason, and asks to be judged by what runs underneath them.*

Octavius implements `java.sql.Driver`, `Connection` and `DataSource` so that connection pools and Spring can manage it,
and stops there: `jdbcCompliant()` returns `false`, and means it. Even the driver's own name nods to that: Gaius
Octavius was the birth name of the man Rome came to know as Augustus. This page says what that changes against pgjdbc,
what is kept of JDBC and for whom, and what each JDBC habit turns into.

Contents:
* [What changes against pgjdbc](#what-changes-against-pgjdbc)
* [The Restored Republic (connection pools)](#the-restored-republic-connection-pools)
* [What throws, and what to use instead](#what-throws-and-what-to-use-instead)
* [What answers quietly instead of throwing](#what-answers-quietly-instead-of-throwing)
* [Nothing is prepared server-side](#nothing-is-prepared-server-side)

## What changes against pgjdbc

Few applications write against bare JDBC any more. A layer on top of pgjdbc already takes care of binding by index and
closing what was opened, so the comparison worth making is with pgjdbc under that layer. What follows is decided in the
driver, and a layer on pgjdbc starts from what pgjdbc hands it.

**A value keeps its type all the way down.** Values arrive in binary, each field of a composite or a `ROW(...)` with
the OID of its type, and the driver decodes them by your catalog. pgjdbc hands both over as text. A layer that knows a
composite's type can parse that text back, as jOOQ and Hibernate do, but an anonymous `ROW(...)` has no type to know.
Here an array of them reads straight into a list of data classes, a range inside included, with no type created in the
database and nothing registered:

```kotlin
data class Centurion(val id: Int, val cognomen: String, val term: Range<Int>)

val centurions = session.createNativeQuery(
    """
    SELECT ARRAY(SELECT ROW('id', c.id, 'cognomen', c.cognomen, 'term', c.term)
                 FROM centurions c ORDER BY c.id)
    """
).fetchField<List<Centurion>>()
```

pgjdbc gives each element of the same array as a `PGobject` holding `(id,1,cognomen,Pullo,term,"[10,20)")`, where
nothing says whether `1` was an `int` or text, or what `[10,20)` ranges over. That is how one query returns
[a row with its children](composites-reflection.md#pgrecord-anonymous-row).

Writing goes the same way: a `Range` goes out as a range, and a data class
[registered](composites-reflection.md#reading-needs-a-class-writing-needs-a-type) for a composite as that composite,
where pgjdbc takes either as text you write into a `PGobject`.

**`?` is never a placeholder.** Parameters are written `$1` or [`@name`](queries.md#named-createnamedquery), so the
`jsonb` operators `?`, `?|` and `?&` are written as they are. pgjdbc takes `?` for a placeholder and wants it doubled
in each of them: `??`, `??|`, `??&`.

**A result streams whether or not a transaction is open.** [`forEach*`](queries.md#streaming-large-results) asks the
server for `fetchSize` rows at a time, inside a transaction or outside one. pgjdbc fetches in batches only with
autocommit off; under autocommit `setFetchSize()` is ignored, and the whole result is read into memory before the
first row is handed over, whatever the layer above asked for.

**A type is registered once per database.** The catalog, and whatever you register in it, is shared by every
connection to that database, so registration is one step at startup. pgjdbc's `addDataType()` registers a `PGobject`
subclass, written to parse the type's text, on one `PGConnection`, and is repeated on every physical connection a pool
opens. [Design Philosophy](../../DESIGN_PHILOSOPHY.md#why-the-type-registry-is-global-per-database) has why it is per
database and not per `DataSource`.

**Notifications arrive as a flow, and replication as rows.** `LISTEN` delivers to
[a `SharedFlow`](listen-notify.md#receiving-them), kept fed by a listener loop that also notices a connection that
stopped answering, where pgjdbc gives `getNotifications(timeout)` to call in a loop of your own.
A [logical replication](logical-replication.md) stream reads its changes as rows, through the same catalog and
converters as a query, where pgjdbc's `PGReplicationStream` hands over each message of the output plugin as a
`ByteBuffer`.

**Nothing is prepared on the server**, so there is no statement cache to size and none to lose; what that costs and
what it buys is [below](#nothing-is-prepared-server-side).

Reading keeps pace with pgjdbc, and arrays read faster; see [Performance](performance.md#reading). What all of this
costs is JDBC itself: anything that reads rows through `ResultSet` or identifies the database through
`DatabaseMetaData` does not run here, as [the next sections](#what-throws-and-what-to-use-instead) say.

## The Restored Republic (connection pools)

Augustus got his name from exactly this arrangement: in 27 BC he announced that he was handing the Republic back to the
Senate and people of Rome, and the Senate voted him the name in return. He kept the forms because they were what the
rest of Rome knew how to deal with. If the driver throws away most of JDBC, why implement `java.sql.Connection` at all?

The answer is connection pooling. Pools such as HikariCP, and [Spring's transaction management](spring-integration.md)
on top of them, manage, validate and recycle connections through JDBC's interfaces, so Octavius keeps just enough of
JDBC for them to recognise:

- Connection lifecycle (`close()`, `isClosed()`, `isValid()`)
- Transaction control (`commit()`, `rollback()`, `setAutoCommit()`, isolation level, read-only mode, savepoints)
- Network timeout handling
- A plain `java.sql.Statement`, narrowed to `execute()` and `executeUpdate()`, with no `ResultSet` and no batching. It
  exists so a pool can run its `connectionInitSql`, and it is what carries Spring Boot's `spring.sql.init` scripts.

Its `execute()` runs a statement that returns rows and drops them, so a script with a `SELECT setval(...)` among its
statements runs through. It returns `false` even then, where JDBC expects `true`, because `getResultSet()` has nothing
to give afterwards. `executeUpdate()` refuses such a statement with
[a `SQLException`](exceptions.md#the-sqlexception-of-a-raw-connection) whose `findOctaviusCause()` is
`InvalidOperationException(UNEXPECTED_RESULT)`.

Leave the pool's test query unset all the same. HikariCP then validates through `isValid()`, which round-trips a
protocol `Sync`, runs no statement, and only ever tightens the connection's existing network timeout for the duration
of the check. A test query costs a statement on every check, and Spring Boot's Actuator runs it through
`executeQuery()`, which Octavius does not implement.

Past the pool, take the session:

```kotlin
val session = dataSource.getOctaviusSession()
```

It is built around the connection the pool lent, which is why `close()` on the session still returns that connection
to the pool; `connection.getOctaviusSession()` does the same for a `Connection` you already hold. There is no vendor
interface to unwrap. The one unwrap on the public surface points at the `DataSource`: `dataSource.unwrapToOctavius()`
digs out the `OctaviusDataSource` behind a pool configured with it.

## What throws, and what to use instead

Everything else on the connection, and on the `Statement` it hands out, throws `InvalidOperationException` with reason
`FEATURE_NOT_SUPPORTED`.

That exception is **not** a `SQLException`. The methods Octavius implements report their failures as
[a `SQLException`](exceptions.md#the-sqlexception-of-a-raw-connection), because pools read the SQLSTATE off it and
Spring's script runner carries on past a failed statement only when it is one. The unsupported ones throw the
Octavius exception, an unchecked `RuntimeException`, so a `catch (e: SQLException)` carried over from JDBC code lets it
past.

| JDBC / pgjdbc                                                | Octavius                                                                                                                                                                                                                    |
|:-------------------------------------------------------------|:----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `prepareStatement(sql)` + `setString(1, …)`                  | `createNativeQuery` with `$1`, or `createNamedQuery` with `@name`                                                                                                                                                           |
| `prepareThreshold`, statement caching                        | Nothing to set: [every execution is parsed afresh](#nothing-is-prepared-server-side)                                                                                                                                        |
| `executeQuery()` + `while (rs.next())`                       | `fetchRows()`, `fetchObjects<T>()`, `fetchField<T>()`                                                                                                                                                                       |
| `setFetchSize(n)` + a cursor loop                            | [`forEach*`](queries.md#streaming-large-results)                                                                                                                                                                            |
| `setMaxRows(n)`                                              | `LIMIT`                                                                                                                                                                                                                     |
| `RETURN_GENERATED_KEYS` + `getGeneratedKeys()`               | `RETURNING id`, read with `fetchFieldStrict<Long>()`                                                                                                                                                                        |
| `setQueryTimeout(s)`                                         | `statementTimeout` on [`transaction.required`](transactions.md#terms-for-one-transaction), or `statement_timeout` as a [startup parameter](initialization.md#startup-parameters); `session.cancelQuery()` for one in flight |
| `addBatch()` / `executeBatch()`                              | [`UNNEST` with one array per column](bulk-writes.md), or [`COPY`](copy.md)                                                                                                                                                  |
| `prepareCall("{call proc(?)}")`                              | [`CALL proc($1)`](queries.md#functions-and-procedures) as an ordinary statement                                                                                                                                             |
| `createArrayOf(…)`, a `PGobject` holding a composite as text | Pass the Kotlin `List` or data class; [the registry](type-system.md) encodes it                                                                                                                                             |
| `createSQLXML()`                                             | `xml` reads as a `String`                                                                                                                                                                                                   |
| `conn.unwrap(PGConnection).getLargeObjectAPI()`              | `session.largeObjects` ([Large Objects](large-objects.md))                                                                                                                                                                  |
| `conn.unwrap(PGConnection).getCopyAPI()`                     | `session.copy` ([COPY](copy.md))                                                                                                                                                                                            |
| `conn.getMetaData()`                                         | Query `pg_catalog` through the session                                                                                                                                                                                      |
| `conn.setSchema(…)` / `conn.getSchema()`                     | `search_path` as a [startup parameter](initialization.md#startup-parameters); `session.searchPath` reads it back                                                                                                            |
| `conn.setCatalog(…)` / `conn.getCatalog()`                   | `SELECT current_database()`; the database a connection is on cannot change                                                                                                                                                  |

JDBC escape syntax goes with `PreparedStatement` and `CallableStatement`: `{call proc(?)}`, `{fn now()}` and
`{d '2026-08-15'}` are never rewritten, and `setEscapeProcessing()` throws.

**`DatabaseMetaData` has the longest shadow.** Hibernate, Spring Data JDBC and JPA, Flyway and Liquibase all identify
the database through it before they do anything else, so none of them run on Octavius, and `JdbcTemplate` and
`JdbcClient` fail on `PreparedStatement` and `ResultSet`. Schema migrations at startup, the usual reason to want one of
those tools, are what [`migrations`](../migrations/README.md) does on the driver itself. Where one of them is
non-negotiable all the same, give it a second `DataSource` on pgjdbc, and leave Octavius to the application and, under
Spring Boot, marked `@Primary`, the one [the auto-configuration](spring-integration.md#auto-configuration) builds on.

**A pool configured with a default schema or catalog fails when it opens the connection**: HikariCP's `schema` and
`catalog` properties, `spring.datasource.hikari.schema` among them. Neither is connection state in PostgreSQL. A catalog
is the database itself, which nothing on an open connection can change, and what JDBC calls the connection's schema is
the head of `search_path`, a server-reported setting. Supply `search_path` as
a [startup parameter](initialization.md#startup-parameters) instead, where it becomes part of every connection's
identity rather than something set afterwards
and [left behind for the next borrower](initialization.md#what-survives-a-return-to-the-pool).

## What answers quietly instead of throwing

Pools call some methods on every borrow or return, so throwing there would break pooling for no gain. These answer
with a plausible constant instead:

| Call                                            | What comes back                                                                    | Where the real answer lives                                              |
|:------------------------------------------------|:-----------------------------------------------------------------------------------|:-------------------------------------------------------------------------|
| `getWarnings()` / `clearWarnings()`             | `null` / nothing happens                                                           | A `NoticeHandler`                                                        |
| `getClientInfo()`                               | An empty `Properties`                                                              | Nowhere (the name-taking overload and both setters throw)                |
| `getMetaData()`                                 | `true` from `supportsSavepoints()`, `"PostgreSQL"` from `getDatabaseProductName()` | `pg_catalog`, queried through the session; every other method throws     |
| `Statement.getUpdateCount()`                    | `-1`                                                                               | The return value of `executeUpdate()`                                    |
| `Statement.getResultSet()` / `getMoreResults()` | `null` / `false`                                                                   | Nowhere (`execute()` never produces rows)                                |
| `Driver.getPropertyInfo()`                      | An empty array                                                                     | [The configuration reference](initialization.md#configuration-reference) |

The first row is the one to remember when migrating: **existing `getWarnings()` calls do not fail, and report nothing,
ever.** Notices reach a `NoticeHandler` the moment they arrive, configured through
the [`noticeHandler` property](initialization.md#network-and-limits).

One method throws where the spec says it should not: `abort(executor)` closes the connection and then throws a
`SQLException`, so the pool marks the connection dead and evicts it rather than handing it to the next borrower.
`session.abort()` does the same work without the throw.

## Nothing is prepared server-side

pgjdbc promotes a statement to a *named* server-side prepared statement once it has been executed `prepareThreshold`
times (five, by default) and keeps a per-connection cache of them. Octavius has no such machinery and no property to
tune: every execution goes out as `Parse` into the **unnamed** statement, then `Bind` and `Execute`. Run the same query
twenty times and `pg_prepared_statements` still has nothing in it.

What you give up is plan reuse. Parsing and planning happen on every execution, which is real work for a trivial
statement in a tight loop. Where that loop is the problem, fewer round trips through [`UNNEST`](bulk-writes.md) or
[`COPY`](copy.md) buy more than a cached plan would. [Performance](performance.md#what-not-preparing-costs) measures
what it costs on a primary-key lookup, where it shows the most. It is a cost per statement and not per row, so a query
doing real work hardly notices it.

What a cache brings with it is the other half of the trade:

* **The plan stops following the parameter.** PostgreSQL plans the unnamed statement at `Bind`, with the values in
  hand, so every execution is planned for its own arguments. A statement prepared on the server gets that for its
  first five executions; from the sixth, PostgreSQL compares the generic plan's *estimated* cost against the average of
  those five and keeps whichever looks cheaper, for every value after that. Where one value fills most of a column, the
  generic plan expects the same handful of rows whichever value comes, and can win that comparison all the same. What
  it costs from there depends on the table and on which value you are unlucky with; nothing measures the plan it
  settled on and reconsiders.
* **A named statement can go missing.** It belongs to one backend, and anything that clears that backend's session
  state takes it along: a `DISCARD ALL`, a failover, a pooler that hands the client another backend without carrying
  its statements over. The client is then the one that has to recognise `26000`, prepare it again and re-run the
  statement, which means being right about when re-running is safe.
* **No stale cached plans.** `cached plan must not change result type`, the error that follows a migration on a
  long-lived pooled connection, has no cache to come from.
* **Nothing to deallocate.** A connection returned to the pool carries no statements forward, and there is no leak to
  chase when a pool is large and the query set is larger.

None of which makes the absence something to prefer. It is one side of a trade: that cost, against a plan fitted to its
arguments and a good deal of machinery kept out of the driver. Where plan reuse is worth more than that on your
workload, pgjdbc's model is the one that has it.
