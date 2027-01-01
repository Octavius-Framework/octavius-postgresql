# Error Handling and Exceptions

*A magistrate who rejected a petition did not simply wave the petitioner away. The refusal went into the record with its
grounds attached, the petitioner left knowing exactly which part of his claim had failed, and the court moved on to the
next case without adjourning. Octavius treats a rejected statement the same way: the exception carries what the server
actually said, down to the field it objected to, and a refusal does not close the session it was raised on.*

Every failure the driver reports is an `OctaviusException`. The class says what kind of failure it is, and where a class
covers several, its `reason` says which. After most of them the session goes on working. Two mean that the connection is
gone: a [`NetworkException`](#5-networkexception), when it broke or was closed, and a
[`SessionTerminatedException`](#8-sessionterminatedexception), when the server ended the session.

Contents:
* [The base class](#the-base-class)
* [What a failure leaves behind](#what-a-failure-leaves-behind)
* [Message format and logging](#message-format-and-logging)
* [Query context](#query-context)
* [SQLSTATE routing](#sqlstate-routing)
* [Exception reference](#exception-reference)
* [Catching at the right altitude](#catching-at-the-right-altitude)
* [Crossing into JDBC and Spring](#crossing-into-jdbc-and-spring)
* [A timeout is two different failures](#a-timeout-is-two-different-failures)

## The base class

| Member                 | Type                  | What it holds                                                                                                |
|:-----------------------|:----------------------|:-------------------------------------------------------------------------------------------------------------|
| `message`              | `String`              | The machine-readable identifier, `EXCEPTION_NAME[:REASON_ENUM]`, never prose.                                |
| `sqlState`             | `String?`             | The server's five-character SQLSTATE. Of the driver's own failures only a `NetworkException` has one.        |
| `serverErrorMessage`   | `ServerErrorMessage?` | The complete parsed `ErrorResponse` from PostgreSQL. `null` when the error originated in the driver.         |
| `queryContext`         | `QueryContext?`       | The SQL *your application* ran, its parameters, and the statement sent; see [Query context](#query-context). |
| `path`                 | `MutableList<String>` | Where the failure happened, innermost first; see [below](#path-where-it-happened).                           |
| `cause`                | `Throwable?`          | The underlying exception, where one exists (an `IOException` under a `NetworkException`, for example).       |
| `getDetailedMessage()` | `String?`             | The human-readable explanation.                                                                              |

### `path`: where it happened

Each layer a failure passes through on its way out adds its place to `path`, on an exception of any class, and leaves
the exception as it is. It is printed outermost first, a plan's step before the column inside it:

```text
PATH: consul -> province -> founded
PATH: step 3 -> parameter 'amount' -> map #1 -> founded
```

| Layer                                      | What it adds                                                                                                                                                                 |
|:-------------------------------------------|:-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| A conversion                               | The column or the `$n`, then each property down to the one that failed; `[0]` for a position in an array, a record or a multirange, `lower` and `upper` for a range's bounds |
| A [transaction plan](../client/plans.md)   | The step, and where the value came from another step, the parameter it was for                                                                                               |
| A [migration](../migrations/exceptions.md) | The migration, and the statement in it where it ran outside a transaction                                                                                                    |

## What a failure leaves behind

**A rejected statement leaves the session usable.** The driver reads the server's answer to its end before it throws, so
the next statement runs as after a success. A transaction the statement ran in is
[aborted](transactions.md#transaction-state).

### A `FATAL`: the server ending the session

A `FATAL`, or a `PANIC`, in an open session is `SessionTerminatedException`, with the reason the server gave, and the
connection is closed with it. One that arrived while the connection sat idle (`idle_session_timeout`,
`idle_in_transaction_session_timeout`, a `transaction_timeout` between statements, `pg_terminate_backend()`) is thrown
by the next statement, which is then not sent. At login every refusal is a `FATAL`, and there it is
[`InitializationException`](#4-initializationexception).

> [!NOTE]
> **The reason can be lost, and then it is a `NetworkException`.** A Windows client discards unread data when a reset
> arrives, so a `FATAL` that lands while a write is under way can be gone. A stock PostgreSQL server on Windows sends
> that reset as a backend exits, so there it can be gone without any write. Code that gives up a session on
> `SessionTerminatedException` should give it up on `NetworkException` too.

### Errors thrown during row mapping

Your code can fail while the driver is still reading the result. What you catch then depends on where it was thrown:

| Thrown in             | You catch                                                              |
|:----------------------|:-----------------------------------------------------------------------|
| A converter           | `MappingException(CONVERSION_ERROR)`, with the original as its `cause` |
| A codec               | `CodecException`, with the original as its `cause`                     |
| Your `forEach*` block | The original                                                           |

Three things are never wrapped: an `Error`, a `TypeException`, and a `MappingException` that a converter threw.

The driver reads the rest of the result before it throws, so the session stays usable. If that fails as well, you still
get the first failure, with the second one suppressed on it.

## Message format and logging

`message` is an identifier and not a sentence, `EXCEPTION_NAME[:REASON]`, so a log can be filtered on it:

```text
CONSTRAINT_VIOLATION_EXCEPTION:UNIQUE_CONSTRAINT_VIOLATION
CODEC_EXCEPTION:DECODING
PERMISSION_DENIED_EXCEPTION
```

The rest is in `toString()`: the SQLSTATE, the explanation, the `path` and the query context. Loggers call it (Logback
since 1.5.22) when you pass the exception as a throwable, so **log the exception, not `e.message`**:

```kotlin
logger.error(e) { "Failed to enrol senator" }   // full block
logger.error { e.message }                      // just "CONSTRAINT_VIOLATION_EXCEPTION:..."
```

The full block of a unique violation:

```text
--------------------------------------------------------------------------------
MESSAGE: CONSTRAINT_VIOLATION_EXCEPTION:UNIQUE_CONSTRAINT_VIOLATION
SQLSTATE: 23505
EXCEPTION DETAILS:
Reason: A duplicate value was provided for a unique column or index (PostgreSQL 23505).
Database Message: duplicate key value violates unique constraint "senators_cognomen_key"
Details: Key (cognomen)=(Scipio) already exists.
Schema: roma
Table: senators
Constraint: senators_cognomen_key
--------------------------------------------------------------------------------
SQL:
INSERT INTO senators (cognomen) VALUES (@cognomen)
--------------------------------------------------------------------------------
PARAMETERS:
$1 @cognomen = Scipio
--------------------------------------------------------------------------------
```

Where the server or the parameter parser reports a `position`, `StatementException` prints the line with a caret under
the character:

```text
Details: syntax error at or near "FRO"
Error at position 10:
SELECT * FRO senators
         ^
```

For a named query the line is the `$n` form that was sent, the one PostgreSQL counted in.

## Query context

`queryContext` holds the SQL as you wrote it (`sql`), the statement actually sent (`dbSql`, the `$n` form of a named
query) and the `parameters`, each with its `value`, its `name` and the `position` of its `$n`. An exception thrown
outside a query, by `commit()` or while connecting, has none, so treat it as nullable.

**It carries the parameter values, whatever
[`logParameterValues`](logging.md#parameter-values-are-a-property-not-a-level) says**: that property governs the
driver's own log lines. Where an entry you write must not hold them, replace the context before the logger renders it:

```kotlin
catch(e: OctaviusException) {
    e.queryContext = e.queryContext?.copy(parameters = emptyList())
    logger.error(e) { "Census update failed" }
}
```

To hide one value, filter it out of `parameters`; the others keep their positions.

## SQLSTATE routing

Which class an `ERROR` from the server becomes:

| SQLSTATE                                     | Becomes                                                               |
|:---------------------------------------------|:----------------------------------------------------------------------|
| `08P01`, over a `$n` given no value          | `StatementException(UNDEFINED_OBJECT)`                                |
| `08P01` (any other)                          | `DataException(INVALID_FORMAT)`                                       |
| `08*` (everything else)                      | `DatabaseSystemException`                                             |
| `22*`                                        | `DataException`, reason per code, see [2](#2-dataexception)           |
| `21*`, `0A*`, `3D*`, `3F*`                   | `StatementException(INVALID_DEFINITION)`                              |
| `23*`                                        | `ConstraintViolationException`, reason per code                       |
| `25*`, `3B*`                                 | `TransactionStateException`, reason per code                          |
| `40002`                                      | `ConstraintViolationException(UNKNOWN)`                               |
| `40001`, `40P01`                             | `ConcurrencyException`, reason per code                               |
| `42501`                                      | `PermissionDeniedException`                                           |
| `42*` (everything else)                      | `StatementException`, reason per code, see [3](#3-statementexception) |
| `54*`                                        | `StatementException(SYNTAX_ERROR)`                                    |
| `55P03`                                      | `ConcurrencyException(LOCK_NOT_AVAILABLE)`                            |
| `55*` (everything else)                      | `DatabaseSystemException`                                             |
| `57014`                                      | `ExecutionAbortedException`                                           |
| `57*` (everything else), `53*`, `58*`, `XX*` | `DatabaseSystemException`                                             |
| `P0002`, `P0003`, `P0004`                    | `RoutineAssertionException`, reason per code                          |
| `P0*` (everything else)                      | `RoutineRaiseException`                                               |
| anything else                                | `UncategorizedDatabaseException`                                      |

A `FATAL` or `PANIC` in an open session never reaches the table: whatever its code, it is
[`SessionTerminatedException`](#a-fatal-the-server-ending-the-session). A `FATAL 40001`, a standby ending a session over
a recovery conflict, is not a serialization failure to retry on a session that no longer exists.

## Exception reference

### 1. `ConstraintViolationException`

Unique, foreign-key, check and exclusion violations name the `schema`, `table` and `constraint`; a not-null violation
names the `schema`, `table` and `column`, and no `constraint`. `details` holds the offending key, or for not-null and
check the whole row. Match on `constraint` rather than parsing `dbMessage`.

| Reason (`ConstraintViolationExceptionReason`) | SQLSTATE         | Note                                                                            |
|:----------------------------------------------|:-----------------|:--------------------------------------------------------------------------------|
| `UNIQUE_CONSTRAINT_VIOLATION`                 | `23505`          |                                                                                 |
| `FOREIGN_KEY_VIOLATION`                       | `23503`, `23001` | `23001`: a referenced row deleted or its key changed                            |
| `NOT_NULL_VIOLATION`                          | `23502`          |                                                                                 |
| `CHECK_CONSTRAINT_VIOLATION`                  | `23514`          |                                                                                 |
| `EXCLUSION_CONSTRAINT_VIOLATION`              | `23P01`          |                                                                                 |
| `UNKNOWN`                                     | `23000`, `40002` | Only from a trigger, a procedure or an extension; core PostgreSQL sends neither |

### 2. `DataException`

The SQL is fine and a value is not, usually a parameter the server could not take.

| Reason (`DataExceptionReason`) | SQLSTATE                                             | Note                                                                                                       |
|:-------------------------------|:-----------------------------------------------------|:-----------------------------------------------------------------------------------------------------------|
| `DATA_TRUNCATION`              | `22001`, `22008`, `22015`                            |                                                                                                            |
| `NUMERIC_OUT_OF_RANGE`         | `22003`, `22022`                                     |                                                                                                            |
| `DIVISION_BY_ZERO`             | `22012`                                              |                                                                                                            |
| `INVALID_FORMAT`               | `22007`, `22P02`, `22P03`, `22018`, `08P01`          | `22P03`, `08P01`: a binary value of too many or too few bytes, from a codec of your own or a binary `COPY` |
| `ARRAY_SUBSCRIPT_ERROR`        | `2202E`                                              |                                                                                                            |
| `NULL_VALUE_NOT_ALLOWED`       | `22004`, `22002`                                     | Not a `NOT NULL` column, which is a constraint violation                                                   |
| `JSON_ERROR`                   | `2203*`                                              |                                                                                                            |
| `XML_ERROR`                    | `2200L`, `2200M`, `2200N`, `2200S`, `2200T`          |                                                                                                            |
| `ESCAPE_CHARACTER_ERROR`       | `22019`, `2200D`, `22025`, `22P06`, `2200C`, `2200B` |                                                                                                            |
| `REGEX_ERROR`                  | `2201B`                                              |                                                                                                            |
| `UNKNOWN`                      | any other `22*`                                      |                                                                                                            |

### 3. `StatementException`

The SQL is wrong, or names something that is not there. `position` is the character PostgreSQL points at, which it does
for most errors in a query and for few in DDL. A call that asked for something the statement cannot give, such as a
`@name` missing from the map, is `InvalidOperationException` instead.

| Reason (`StatementExceptionReason`) | SQLSTATE                                                                        | Note                                                                                                        |
|:------------------------------------|:--------------------------------------------------------------------------------|:------------------------------------------------------------------------------------------------------------|
| `SYNTAX_ERROR`                      | `42601`, `42602`, `42622`, `42939`, `42000`, `54*`                              | `54*`: a program limit exceeded. No SQLSTATE: a NUL character in the SQL, refused before it is sent         |
| `UNCLOSED_TOKEN`                    | none                                                                            | From the driver's own `@name` scan: a quote, dollar-quoted body or comment left open; `details` names which |
| `UNDEFINED_OBJECT`                  | `42703`, `42883`, `42P01`, `42P02`, `42704`, `08P01`                            | `08P01`: a `$n` given no value, with no `position`                                                          |
| `DUPLICATE_OBJECT`                  | `42701`, `42723`, `42P03`, `42P04`, `42P05`, `42P06`, `42P07`, `42712`, `42710` |                                                                                                             |
| `AMBIGUOUS_OBJECT`                  | `42702`, `42725`, `42P08`, `42P09`                                              |                                                                                                             |
| `DATA_TYPE_ERROR`                   | `42804`, `42P18`, `42846`, `42P21`, `42P22`                                     |                                                                                                             |
| `INVALID_DEFINITION`                | `21*`, `0A*`, `3D*`, `3F*`, any other `42*`                                     |                                                                                                             |

### 4. `InitializationException`

No session at all: the driver could not connect or log in, the server refused the login, or a `DataSource` would not
hand one over. A connection lost during the login is a [`NetworkException`](#5-networkexception), and so is a login that
a server at a single address does not finish within `loginTimeout`. One dropped in the middle of the TLS handshake is
`SSL_ERROR`.

| Reason (`InitializationExceptionReason`) | When                                                                                                                                                                                                                                 |
|:-----------------------------------------|:-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `SERVER_REJECTED_CREDENTIALS`            | The server refused the user, the password or the OAuth token, SQLSTATE class `28`                                                                                                                                                    |
| `TOKEN_PROVIDER_FAILED`                  | The OAuth token provider could not be loaded, threw (the `cause`), or returned no bearer token; nothing was sent                                                                                                                     |
| `UNSUPPORTED_MECHANISM`                  | No mechanism the driver implements, or channel binding was unavailable                                                                                                                                                               |
| `WITHHELD_CREDENTIALS`                   | The driver would not send what the server asked for: an MD5 password, a SCRAM proof over more iterations than `scramMaxIterations`, or a cleartext password or an OAuth token outside TLS or with none configured                    |
| `PROTOCOL_VIOLATION`                     | An unexpected message during login, a `NegotiateProtocolVersion` outside 3.0-3.2 among them                                                                                                                                          |
| `MISSING_PROTOCOL_PARAMETER`             | The login lacked something it needs: the authentication challenge, a `server_version` or `search_path` a pooler did not pass on, or the `in_hot_standby` that `target_session_attrs` decides by                                      |
| `SSL_ERROR`                              | TLS negotiation failed, or the server does not support it                                                                                                                                                                            |
| `UNSUPPORTED_SERVER_VERSION`             | PostgreSQL older than 18, by the `server_version` it reports                                                                                                                                                                         |
| `CONNECTION_ERROR`                       | Anything else: a server that could not be reached or refused for another reason (`53300`, `3D000`, `57P03`; the code is in `sqlState`), a `DataSource` that could not open one, or no usable server in a list (`details` names each) |
| `CONNECTION_UNAVAILABLE`                 | The data source had none to give, such as a pool that timed out waiting for a free one; nothing reached the server                                                                                                                   |

> [!NOTE]
> **A pool timeout is `CONNECTION_UNAVAILABLE`, not `CONNECTION_ERROR`.** It is the application asking for more
> connections at once than the pool has. `details` carries the pool's census, `(total=1, active=1, idle=0, waiting=0)`,
> which says whether the pool is too small for what the application does.
> [Nesting is one way to make it too small](../client/transactions-failures.md#propagation).

### 5. `NetworkException`

The connection is finished: every later statement on it fails, and a pool evicts it. Where it broke, those get
`CONNECTION_ERROR` with how it broke in `details`. The SQLSTATE is the driver's own, for a pool to read.

| Reason (`NetworkExceptionReason`) | SQLSTATE | Note                                                                              |
|:----------------------------------|:---------|:----------------------------------------------------------------------------------|
| `CONNECTION_ERROR`                | `08006`  | The connection broke, at this call or an earlier one; `details` says how          |
| `CONNECTION_TIMEOUT`              | `08006`  | A read or the login timed out                                                     |
| `CONNECTION_CLOSED`               | `08003`  | Closed on this side, by `close()`, an abort or a pool; the call sent no statement |

### 6. `ConcurrencyException`

The one category worth retrying as a matter of course, around the frame that opened the transaction; see
[Retrying concurrency failures](#retrying-concurrency-failures).

| Reason (`ConcurrencyExceptionReason`) | SQLSTATE | Note                                      |
|:--------------------------------------|:---------|:------------------------------------------|
| `LOCK_NOT_AVAILABLE`                  | `55P03`  | `NOWAIT`, or `lock_timeout`               |
| `DEADLOCK_DETECTED`                   | `40P01`  |                                           |
| `SERIALIZATION_FAILURE`               | `40001`  | Under `REPEATABLE READ` or `SERIALIZABLE` |

### 7. `ExecutionAbortedException`

The server stopped the statement, over a `statement_timeout` or a `session.cancelQuery()`, and the session goes on. A
transaction is doomed as after any other error. There is no reason enum, and `sqlState` is `57014`.

### 8. `SessionTerminatedException`

Any [`FATAL` or `PANIC`](#a-fatal-the-server-ending-the-session) once the session is open. What the transaction had not
committed is gone, and every later statement on the session gets a `NetworkException(CONNECTION_ERROR)` naming the
server's reason. A retry starts on a new session, around the frame that borrows it.

| Reason (`SessionTerminatedExceptionReason`) | SQLSTATE          | Note                                                            |
|:--------------------------------------------|:------------------|:----------------------------------------------------------------|
| `TRANSACTION_TIMEOUT`                       | `25P04`, `25P03`  | `transaction_timeout`, or `idle_in_transaction_session_timeout` |
| `IDLE_SESSION_TIMEOUT`                      | `57P05`           | `idle_session_timeout`                                          |
| `ADMINISTRATOR_COMMAND`                     | `57P01`           | `pg_terminate_backend()`, or the server shutting down           |
| `UNKNOWN`                                   | any other `FATAL` | A recovery conflict on a standby, among others                  |

### 9. `TransactionStateException`

The statement is fine and the transaction it arrived in is not. `IN_FAILED_TRANSACTION` is a consequence, and the
failure worth reading is the earlier one; see [Transaction state](transactions.md#transaction-state).

| Reason (`TransactionStateExceptionReason`) | SQLSTATE                  | Note                                                                                                       |
|:-------------------------------------------|:--------------------------|:-----------------------------------------------------------------------------------------------------------|
| `IN_FAILED_TRANSACTION`                    | `25P02`                   | An earlier error doomed the transaction                                                                    |
| `READ_ONLY_TRANSACTION`                    | `25006`                   |                                                                                                            |
| `MISPLACED_STATEMENT`                      | `25P01`, `25001`, `3B001` | Needs a transaction block, refuses one or comes too late in it, or names a savepoint the transaction lacks |
| `UNKNOWN`                                  | other `25*` and `3B*`     | Two-phase commit among them; `25P03` and `25P04` end the session, see [8](#8-sessionterminatedexception)   |

### 10. `RoutineRaiseException`

`RAISE EXCEPTION` in PL/pgSQL (`P0001`), and any other `P0*` that is not an assertion. There is no reason enum.

> [!TIP]
> `RAISE EXCEPTION … USING ERRCODE = '23505'` goes through the table like any other error, and reaches your application
> as a `ConstraintViolationException`, not as this.

### 11. `RoutineAssertionException`

A claim the routine made that the data falsified, which is a defect in the database code, as a `fetch*Strict` finding no
row is one in Kotlin.

| Reason (`RoutineAssertionExceptionReason`) | SQLSTATE         | Note                                                |
|:-------------------------------------------|:-----------------|:----------------------------------------------------|
| `INCORRECT_RESULT_SIZE`                    | `P0002`, `P0003` | `SELECT INTO STRICT` found no row, or more than one |
| `ASSERT_FAILURE`                           | `P0004`          | An `ASSERT` did not hold                            |

### 12. `PermissionDeniedException`

`42501`, with no reason enum. The refused object is named only in `dbMessage`
(`permission denied for table senators`), and where the server explains the refusal, `dbDetail` and `hint` carry it.

### 13. `InvalidOperationException`

Thrown by the driver itself, so it has no `sqlState` and no `serverErrorMessage`.

| Reason (`InvalidOperationExceptionReason`) | When                                                                                                                                                                                                                                                                           |
|:-------------------------------------------|:-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `AUTO_COMMIT_VIOLATION`                    | `commit()`, `rollback()` or a savepoint while auto-commit is on                                                                                                                                                                                                                |
| `COMMIT_OF_FAILED_TRANSACTION`             | `commit()`, or auto-commit switched back on, in a transaction an earlier error aborted; nothing is sent, see [Transaction state](transactions.md#transaction-state)                                                                                                            |
| `RESOURCE_CLOSED`                          | The session, statement, Large Object or `COPY` handle is closed; `details` names it, and the answer is a new one                                                                                                                                                               |
| `INVALID_ARGUMENT`                         | An argument the call does not accept; `details` names the value                                                                                                                                                                                                                |
| `MISSING_NAMED_PARAMETER`                  | A `@name` in the SQL with no value in the map                                                                                                                                                                                                                                  |
| `UNWRAP_ERROR`                             | `unwrap()` to an interface this object does not implement                                                                                                                                                                                                                      |
| `FEATURE_NOT_SUPPORTED`                    | A JDBC feature the driver deliberately does not implement                                                                                                                                                                                                                      |
| `RESULT_MISMATCH`                          | `execute()` or `executeUpdate()` received rows, so use a `fetch*`, or `execute(ignoreRows = true)`; a `fetch*` or `forEach*` ran a statement that returns none, so use `executeUpdate()`; also a `COPY` that did not start, or one run by a terminal instead of `session.copy` |
| `INCORRECT_RESULT_SIZE`                    | A `fetch*Strict` found no row, or a single-row fetch found two                                                                                                                                                                                                                 |
| `CONNECTION_BUSY`                          | The connection is still carrying an exchange: an open `COPY`, or a statement still being read, usually from a `forEach` block or a converter. See [COPY](copy.md) and [Queries](queries.md)                                                                                    |
| `TRANSACTION_OPEN`                         | A listener loop started, or the session's isolation level or read-only mode set, inside a transaction. See [Listen / Notify](listen-notify.md#listener-loop) and [Transactions](transactions.md#isolation-levels-and-read-only-mode)                                           |

### 14. `TypeException`

| Reason (`TypeExceptionReason`) | When                                                                                                             |
|:-------------------------------|:-----------------------------------------------------------------------------------------------------------------|
| `TYPE_NOT_FOUND`               | The type is not in the catalog: often a `CREATE TYPE` after it was loaded, which `session.reloadTypes()` fixes   |
| `NOT_A_CONTAINER`              | The OID is not the array, composite, record, range or multirange the call needs                                  |
| `MISSING_CODEC`                | The driver has no codec for that OID; see [Type System](type-system.md#base-types-the-driver-does-not-implement) |

### 15. `CodecException`

What a codec threw is the `cause`, and `action` says whether it was `ENCODING` or `DECODING`. `value` is what it was
given, on `DECODING` at most the first 100 bytes. A value whose type has no codec is `TypeException(MISSING_CODEC)`
instead.

### 16. `MappingException`

Thrown wherever a value is converted, on either side of the wire; its [`path`](#path-where-it-happened) says which one.

| Reason (`MappingExceptionReason`) | When                                                                                                            |
|:----------------------------------|:----------------------------------------------------------------------------------------------------------------|
| `COLUMN_NOT_FOUND`                | No column, composite attribute, record field or array element by that name or at that position                  |
| `REQUIRED_ATTRIBUTE_MISSING`      | `NULL`, or nothing, for a non-nullable property, array element or map value; an attribute a written class lacks |
| `NO_CONVERTER_FOUND`              | No converter for that source and target, or for a parameter of a class no codec encodes                         |
| `CONVERSION_ERROR`                | A conversion failed, or a converter returned a type other than the one asked for                                |

### 17. `DatabaseSystemException`

The engine in trouble rather than the query wrong: out of memory, disk full, a configuration limit, an internal error,
or another server it could not reach through `dblink`, `postgres_fdw` or a subscription. There is no reason enum;
`sqlState` says which.

### 18. `UncategorizedDatabaseException`

A SQLSTATE no row of the routing table claims.

## Catching at the right altitude

Catch the class where it alone decides what to do, and branch on `reason` where the distinction matters:

```kotlin
try {
    session.createNamedQuery("INSERT INTO senators (cognomen, province_id) VALUES (@cognomen, @province)")
        .executeUpdate("cognomen" to cognomen, "province" to provinceId)
} catch (e: ConstraintViolationException) {
    when (e.reason) {
        ConstraintViolationExceptionReason.UNIQUE_CONSTRAINT_VIOLATION -> throw SenatorAlreadyEnrolled(e.constraint, e)
        ConstraintViolationExceptionReason.FOREIGN_KEY_VIOLATION       -> throw UnknownProvince(provinceId, e)
        else                                                           -> throw e
    }
}
```

### Retrying concurrency failures

A `ConcurrencyException` says that the timing was unlucky and not that the statement was wrong. It dooms the
transaction, so a retry has to run the whole of it again:

```kotlin
fun <T> withRetry(attempts: Int = 3, block: () -> T): T {
    repeat(attempts - 1) {
        try {
            return block()
        } catch (e: ConcurrencyException) {
            Thread.sleep(50L shl it) // back off: 50ms, 100ms, ...
        }
    }
    return block()
}

val consul = withRetry {
    session.transaction.required {
        createNamedQuery("UPDATE aerarium SET balance = balance - @amount WHERE province_id = @id")
            .executeUpdate("amount" to 100, "id" to 1)
        createNamedQuery("SELECT name FROM consuls WHERE id = @id").fetchFieldStrict<String>("id" to 1)
    }
}
```

The retry goes where the transaction begins. Around a `required { }` that only *joined* one, each attempt runs into the
same doomed transaction.

## Crossing into JDBC and Spring

What a failure comes out as depends on which door you came in through:

| Entry point                                                                             | What it throws                                                                                                                                   |
|:----------------------------------------------------------------------------------------|:-------------------------------------------------------------------------------------------------------------------------------------------------|
| `OctaviusSession`, and Spring's `OctaviusTemplate` and `OctaviusJdbcTransactionManager` | An `OctaviusException`, as this page describes; for Spring see [Exceptions](spring-integration.md#exceptions) there                              |
| A raw `java.sql.Connection` (`dataSource.connection`)                                   | A [`SQLException`](#the-sqlexception-of-a-raw-connection), with the driver's exception behind it                                                 |
| `HikariDataSource(config)`, building the pool itself                                    | Hikari's `PoolInitializationException`, with the driver's as its cause; see [Initialization](initialization.md#failures-closing-and-auto-commit) |

A JDBC method the driver does not implement throws `InvalidOperationException(FEATURE_NOT_SUPPORTED)`, which is no
`SQLException`. There is nothing to catch there: the call has to go, and
[What throws, and what to use instead](octavius-vs-jdbc.md#what-throws-and-what-to-use-instead) says what replaces it.

### The `SQLException` of a raw connection

The JDBC surface throws `SQLException`, since a pool reads the SQLSTATE off it to decide what to evict. It carries the
`message` and the SQLSTATE and nothing else, and the driver's exception behind it is `e.findOctaviusCause()`.

For a `SessionTerminatedException` it keeps the server's SQLSTATE, which a pool may not read as a lost connection, and
chains a next exception with `08006`, on which HikariCP evicts the connection at once.

A session never throws one: `commit()`, `autoCommit` and the rest, which go through the JDBC connection, throw the
driver's exception.

## A timeout is two different failures

`statement_timeout` cancels a statement: `ExecutionAbortedException`, and the session goes on. `transaction_timeout`,
`idle_in_transaction_session_timeout` and `idle_session_timeout` end the session: `SessionTerminatedException`, and the
connection is gone. Code that retries a timed-out statement on the session it holds is right for the first and wrong for
the rest.
