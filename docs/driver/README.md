# Octavius Driver Documentation

*An itinerarium never described the empire. It listed the roads: which ones existed, where each began, and what a
traveler would meet along the way. Nobody carried one to admire it; they carried it to find out which turn to take.
These pages are the itinerarium of the **driver**. The API reference has every declaration in the library; what
follows is the map of how they behave together.*

Detailed documentation for Octavius Driver, a PostgreSQL driver for Kotlin that speaks Wire Protocol v3.2.

## Guides

| Document                                            | Description                                                                                               |
|-----------------------------------------------------|-----------------------------------------------------------------------------------------------------------|
| [Quickstart](quickstart.md)                         | Dependency, connection, first query: from an empty project to a returned row                              |
| [Octavius and JDBC](octavius-vs-jdbc.md)            | What changes against pgjdbc, which JDBC surface is kept and for whom, what each JDBC habit turns into     |
| [Session Initialization](initialization.md)         | Entry points, `OctaviusProperties`, HikariCP pooling, startup parameters, notices, property reference     |
| [Authentication and TLS](authentication-and-tls.md) | What the driver answers when the server asks for a password or a token, TLS modes, channel binding, OAuth |
| [Executing Queries](queries.md)                     | Parameters, the `fetch*` family, streaming, functions and procedures, cancellation, per-query converters  |
| [Transaction Management](transactions.md)           | Block API, manual control, savepoints, transaction state, isolation levels and read-only mode             |
| [Type System & Mapping](type-system.md)             | What each type reads as, what a parameter goes out as, registering enums, classes, converters and codecs  |
| [Arrays, Ranges and JSON](arrays-ranges-json.md)    | Nullable elements, multiple dimensions, inclusive and exclusive bounds, multiranges, JSON DTOs            |
| [Composites & Reflection](composites-reflection.md) | Rows and composites onto data classes, what reflection reads, `ROW(...)`, converters written by hand      |
| [Bulk Writes](bulk-writes.md)                       | `UNNEST` inserts, updates and deletes, upserts, `RETURNING`, batch sizing, when to reach for COPY instead |
| [Error Handling & Exceptions](exceptions.md)        | The SQLSTATE-keyed hierarchy, message format, query context, catching at the right altitude               |
| [Logging](logging.md)                               | Logger names, what each level says, what never reaches the log, and what tracing costs                    |
| [Spring Integration](spring-integration.md)         | `OctaviusTemplate`, autoconfiguration, `application.yml`, transaction manager, the driver's exceptions    |
| [Concurrency and Virtual Threads](concurrency.md)   | What one session serializes, pinning, `OctaviusDispatchers`, the shared catalog, where the real limit is  |
| [COPY Protocol](copy.md)                            | COPY IN and COPY OUT, data formats, cancelling, transactions, what a rejected row throws                  |
| [Listen & Notify](listen-notify.md)                 | Subscribing and emitting, when delivery actually happens, receiving as a flow, the listener loop          |
| [Logical Replication](logical-replication.md)       | Slots, committed transactions as rows, unsent TOAST values, messages, acknowledging, a copy to start from |
| [Large Objects](large-objects.md)                   | Creating, reading, seeking, resizing and deleting data beyond what `bytea` can hold                       |
| [Performance](performance.md)                       | JMH benchmarks against `pgjdbc`, every figure reported with its confidence interval                       |

## Where to look

- Insert many rows at once: [`UNNEST`](bulk-writes.md#inserting), or [`COPY`](bulk-writes.md#when-to-reach-for-copy-instead)
- Pass a list to an `IN`: [`= ANY($1)`](bulk-writes.md#deleting-and-the-in-clause)
- Get a generated id back: [`RETURNING`](queries.md#statements-that-return-nothing)
- Read a result too large for memory: [`forEach*`](queries.md#streaming-large-results)
- Read a parent with its children in one query: [`ARRAY(SELECT …)`](composites-reflection.md#a-tables-row-with-its-children)
- Map an enum, a class or a type of your own: [registering it](type-system.md#registering-your-own-mappings)
- Store and read JSON: [`JsonElement`, or your own class](arrays-ranges-json.md#json-and-jsonb)
- Set `search_path` or a timeout on every connection of a pool: [startup parameters](initialization.md#startup-parameters)
- Stop a query that takes too long: [`cancelQuery()` and `statement_timeout`](queries.md#cancelling-a-query-in-flight)
- Try again after a deadlock: [the retry loop](exceptions.md#retrying-concurrency-failures)
- See every statement in the log: [`trace`](logging.md#trace-is-every-statement)
- Come from JDBC: [what each habit turns into](octavius-vs-jdbc.md#what-throws-and-what-to-use-instead)

## API Reference

For signatures, properties and enum values, see the generated KDoc, rebuilt on every push to `master`:

- [API Reference](https://octavius-framework.github.io/octavius-postgresql/): `driver`, `driver-spring-integration`
