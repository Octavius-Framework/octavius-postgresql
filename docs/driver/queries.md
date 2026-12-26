# Queries

*Rome's oldest civil procedure demanded exact words and prescribed gestures: a claimant who said "vines" where the
statute said "trees" lost his case on the spot, having been right about everything except the ritual. It was eventually
replaced by the formula: one written statement of what was claimed and what was to be decided. A query here is a
formula, not a ritual: say what you are asking and what shape you want it back in, and it is done in one call.*

A query is built from a session and executed in one call. There is no statement object to close and no `ResultSet` to
walk: you choose how the parameters go in and what shape comes back.

Contents:
* [Two ways to pass parameters](#two-ways-to-pass-parameters)
* [Choosing a fetch method](#choosing-a-fetch-method)
* [Reading a `Row`](#reading-a-row)
* [Nullability and the Strict variants](#nullability-and-the-strict-variants)
* [Streaming large results](#streaming-large-results)
* [Do not re-enter the session while rows are being read](#do-not-re-enter-the-session-while-rows-are-being-read)
* [Statements that return nothing](#statements-that-return-nothing)
* [Functions and procedures](#functions-and-procedures)
* [Cancelling a query in flight](#cancelling-a-query-in-flight)
* [Per-query converters](#per-query-converters)

## Two ways to pass parameters

### Positional: `createNativeQuery`

PostgreSQL's native placeholders, `$1`, `$2`, `$3`, passed as a `vararg`:

```kotlin
session.createNativeQuery("SELECT id, cognomen FROM senators WHERE province_id = $1 AND active = $2")
    .fetchRows(7, true)
```

### Named: `createNamedQuery`

Named placeholders take their values as `Pair`s or as a `Map`, so the order of the arguments stops mattering:

```kotlin
session.createNamedQuery("SELECT id, cognomen FROM senators WHERE province_id = @province AND active = @active")
    .fetchRows("province" to 7, "active" to true)

session.createNamedQuery("... WHERE province_id = @province")
    .fetchRows(mapOf("province" to 7))
```

A name repeated in the statement is one parameter: `WHERE created > @date OR updated > @date` sends `date` once.

An `@` inside a string literal, a quoted identifier, a comment or a `$$ … $$` body is left alone, and so are
PostgreSQL's `@`-operators:

```kotlin
// Both @-operators survive; only @filter and @q are parameters
session.createNamedQuery("SELECT * FROM t WHERE data @> @filter AND tsv @@ to_tsquery(@q)")
```

An `@` written straight against a name is a parameter, though. PostgreSQL reads `@x` as the absolute value of `x` and
`a <@b` as `a <@ b`; here both are parameters. Put a space after the `@` to keep the operator.

### Quoting a name that comes from outside

A placeholder is a value, so a table or column chosen at runtime has to be interpolated into the SQL text. Where the
name cannot be mapped onto one you wrote yourself, `quoteAsPgIdentifier()` quotes it:

```kotlin
import io.github.octaviusframework.driver.identifier.quoteAsPgIdentifier

val table = tenantTable.quoteAsPgIdentifier()   // legio X  ->  "legio X"
session.createNativeQuery("SELECT count(*) FROM $table").fetchFieldStrict<Long>()
```

It always quotes, which makes the name case-sensitive: `CREATE TABLE MixedCase` stores `mixedcase`, and quoting the
string `MixedCase` matches nothing. A NUL character throws `StatementException(SYNTAX_ERROR)`. The driver quotes
savepoint names and the channels of `notifications.listen` the same way.

## Choosing a fetch method

A `fetch*` method is for a statement that produces rows: a `SELECT`, or an `INSERT` / `UPDATE` / `DELETE` with
`RETURNING`. Any other is refused with `InvalidOperationException(RESULT_MISMATCH)` once it has run, so outside a
transaction what it changed stays; it belongs in [`executeUpdate()`](#statements-that-return-nothing). The families
differ only in what they hand back:

| You want                 | All rows            | One row                | Exactly one row             | Streamed          |
|:-------------------------|:--------------------|:-----------------------|:----------------------------|:------------------|
| **Raw columns** (`Row`)  | `fetchRows()`       | `fetchRow(): Row?`     | `fetchRowStrict(): Row`     | `forEachRow()`    |
| **Mapped to your class** | `fetchObjects<T>()` | `fetchObject<T>(): T?` | `fetchObjectStrict<T>(): T` | `forEachObject()` |
| **First column only**    | `fetchFields<T>()`  | `fetchField<T>(): T`   | `fetchFieldStrict<T>(): T`  | `forEachField()`  |

```kotlin
// Raw columns - pull what you need out of the Row
val row = session.createNativeQuery("SELECT id, cognomen FROM senators WHERE id = $1").fetchRowStrict(1)
val cognomen: String = row.get("cognomen")

// Mapped straight onto a Kotlin class
val senators: List<Senator> = session.createNativeQuery("SELECT * FROM senators").fetchObjects()

// A scalar - counting the legions
val total: Long = session.createNativeQuery("SELECT count(*) FROM legions").fetchFieldStrict()
```

How columns find their way onto constructor parameters is in
[Composites and Reflective Mapping](composites-reflection.md#rows-onto-data-classes).

## Reading a `Row`

A `Row` is decoded as it arrives, so it can be kept, passed to another thread and read in any order. `get` converts one
column, by name or by zero-based index, and `toObject` the whole row, as `fetchObject<T>()` would:

```kotlin
val cognomen: String           = row.get("cognomen")
val id: Int                    = row.get(0)
val senator: Senator           = row.toObject()
val columns: Map<String, Any?> = row.toObject()   // keyed by column name
```

For a result whose shape is not known in advance, `columnNames` and `hasColumn(name)` say what came, and `getRaw(index)`
gives a value as it was decoded, before any conversion: an `Int`, a `String`, a `PgComposite`, a `PgArray`.

> [!NOTE]
> **A duplicated column name resolves to the first one.** `SELECT s.id, p.id FROM senators s JOIN provinces p …`
> produces two columns called `id`, and `row.get<Int>("id")`, a data class and a `Map` all take the first without
> complaining. Alias the columns in the SQL (`p.id AS province_id`), or read them by index.

### What a column says about itself

`row.metadata` describes each column: the `name` it came back under, its `type` and `typeModifier`, and its `origin`,
the column of a relation it was read from:

```kotlin
val column = row.metadata.getColumn("name")   // SELECT s.cognomen AS name FROM senators s
column.name                  // "name"      - what the query called it
column.origin?.columnName    // "cognomen"  - what the table calls it
column.origin?.relationName  // "senators"
```

`origin` is `null` for an expression, a literal or a function. Its names are `null` for a relation the type catalog does
not describe: one in `pg_catalog` or `information_schema`, a temporary table, or one created since the catalog was read,
until [`reloadTypes()`](type-system.md#keeping-the-catalog-fresh-reloadtypes).

The list `fetchRows()` returns has the same `metadata`, so an empty result still says what its columns are:

```kotlin
val exiles = session.createNativeQuery("SELECT id, cognomen FROM senators WHERE exiled").fetchRows()
exiles.metadata.columnNames  // [id, cognomen], with or without an exile among them
```

> [!NOTE]
> **A domain column is described by the type underneath it.** PostgreSQL resolves a domain to its base type before
> describing a column, so a column over a domain of `numeric` arrives as `numeric`, and only `origin` still says which
> column it was.

## Nullability and the Strict variants

The `Strict` suffix governs **how many rows came back**; how you type `T` governs **whether a value was there at all**.
For the field family:

| Situation                                  | `fetchField<T>()`                                  | `fetchFieldStrict<T>()`                            |
|:-------------------------------------------|:---------------------------------------------------|:---------------------------------------------------|
| No rows, `T` nullable                      | `null`                                             | `InvalidOperationException(INCORRECT_RESULT_SIZE)` |
| No rows, `T` not nullable                  | `MappingException(REQUIRED_ATTRIBUTE_MISSING)`     | `InvalidOperationException(INCORRECT_RESULT_SIZE)` |
| More than one row                          | `InvalidOperationException(INCORRECT_RESULT_SIZE)` | `InvalidOperationException(INCORRECT_RESULT_SIZE)` |
| One row, value is `NULL`, `T` nullable     | `null`                                             | `null`                                             |
| One row, value is `NULL`, `T` not nullable | `MappingException(REQUIRED_ATTRIBUTE_MISSING)`     | `MappingException(REQUIRED_ATTRIBUTE_MISSING)`     |

So where the lookup may find nothing, say so in `T`, `fetchField<String?>()`: to a non-nullable `T` a row that never
matched and a `NULL` are the same missing value. `fetchFields<T>()`, `fetchFieldStrict<T>()` and `row.get<T>()` treat a
`NULL` the same way.

```kotlin
val cognomen: String  = session.createNativeQuery("SELECT cognomen FROM senators WHERE id = $1").fetchField(7)
val patron: String?   = session.createNativeQuery("SELECT patron FROM senators WHERE id = $1").fetchField<String?>(7)
```

`fetchObject<T>()` and `fetchRow()` return `null` when nothing matched, and `fetchObjectStrict` and `fetchRowStrict`
demand a row.

The one-row methods ask the server for at most two rows, so a query that matches a million by accident does not drag
them across the wire before failing.

## Streaming large results

`fetchRows()` and friends build the whole result in memory. For one that will not comfortably fit, the `forEach*`
methods pull rows in batches of `fetchSize` and hand them to your block one at a time, keeping none:

```kotlin
session.createNativeQuery("SELECT * FROM citizens WHERE province_id = $1")
    .forEachObject<Citizen>(7, fetchSize = 500) { citizen ->
        writeToExportFile(citizen)
    }
```

**`fetchSize = 0` asks for the whole result at once**, in one round trip rather than one per batch. That suits a loop
that reads every row anyway to fold the result: deduplicating it, merging adjacent rows, running a total.

> [!WARNING]
> **`statement_timeout` covers the entire loop, including time spent in your block**, since to the server it is one
> running statement. A loop that outlasts it ends in `ExecutionAbortedException`. If a slow block is unavoidable, raise
> the timeout, or collect the rows first and do the slow work afterwards.

Your block runs while the driver is still reading the result, so it must not
[touch that same session](#do-not-re-enter-the-session-while-rows-are-being-read).

**An exception from your block comes back as it was**, once the rest of the result has been read off the connection.
What fails in the meantime is suppressed on it. A coroutine cancelled inside the block ends cancelled rather than
failed, and an interrupted thread gets its `InterruptedException` back.

## Do not re-enter the session while rows are being read

Code of yours that runs while a result is being read, a `forEach*` block or a `ResultConverter` under any mapping fetch,
cannot query the same session. The driver refuses **before anything reaches the wire**, with
`InvalidOperationException(CONNECTION_BUSY)`; out of a converter that is the `cause` of a
`MappingException(CONVERSION_ERROR)`. The session works normally afterwards.

After `fetchRows()` the exchange is over, so calling `row.get<T>()` yourself and querying in between is fine. Code that
needs the database during the read needs a second session.

## Statements that return nothing

- **`executeUpdate()`** is for DML that changes rows. It goes through the Extended Query Protocol, which binds
  parameters, and returns the affected row count.
- **`execute()`** is for DDL, `SET` and administrative commands. It goes through the Simple Query Protocol, so it
  **cannot bind parameters**, and returns nothing.

```kotlin
val promoted = session.createNativeQuery("UPDATE senators SET rank = $1 WHERE province_id = $2")
    .executeUpdate("consul", 7)

session.createNativeQuery("CREATE INDEX idx_senators_province ON senators (province_id)").execute()
```

> [!IMPORTANT]
> An `INSERT` or `UPDATE` with a `RETURNING` clause returns rows, so it belongs to the `fetch*` family, not
> `executeUpdate()`. Getting a generated id back is `fetchFieldStrict<Long>()`:
>
> ```kotlin
> val newId: Long = session.createNativeQuery("INSERT INTO senators (cognomen) VALUES ($1) RETURNING id")
>     .fetchFieldStrict("Cato")
> ```

### `execute()` takes a whole script

The Simple Query Protocol takes several statements at once, so a script separated by `;` goes in a single round trip:

```kotlin
session.createNativeQuery("""
    CREATE TABLE castra (id serial PRIMARY KEY, nomen text NOT NULL);
    CREATE INDEX idx_castra_nomen ON castra (nomen);
    INSERT INTO castra (nomen) VALUES ('Vindobona')
""").execute()
```

PostgreSQL runs such a script in an implicit transaction, so a statement failing halfway takes the ones before it down
with it. Inside `transaction.required { }` it joins the transaction already open.

A statement that returns rows is refused with `InvalidOperationException(RESULT_MISMATCH)`.
`execute(ignoreRows = true)` drops the rows instead, which a script from `pg_dump` needs, with its
`SELECT pg_catalog.setval(...)` for every sequence. A `COPY` is refused either way: it runs through
[`session.copy`](copy.md#error-handling).

The Extended Query Protocol, which the `fetch*` family and `executeUpdate()` go through, takes one statement, so
`SELECT 1; SELECT 2` there is `StatementException(SYNTAX_ERROR)`.

## Functions and procedures

A function goes through `SELECT` and a procedure through `CALL`, read with an ordinary terminal. `OUT` and `INOUT`
parameters come back as the columns of the row the call returns, named after the parameters. `CALL` wants a value in
every argument position, so an `OUT` one takes a `NULL` in the SQL:

```kotlin
// CREATE FUNCTION province_census(uid int, OUT population int, OUT taxes numeric)
val census = session.createNativeQuery("SELECT * FROM province_census($1)").fetchRowStrict(3)
val taxes: BigDecimal = census.get("taxes")

// CREATE PROCEDURE count_legion(legion_id int, OUT strength int)
val strength = session.createNativeQuery("CALL count_legion($1, NULL)").fetchFieldStrict<Int>(7)
```

A procedure with no `OUT` parameter returns no row and runs through `executeUpdate()`. A function returning `void`
returns one row with one `void` column, read as `Unit`; a `LANGUAGE sql` one puts `NULL` there, so `fetchField<Unit?>()`
reads either.

PostgreSQL picks an overload by the types of the arguments, and a value goes out under the type its Kotlin class maps
to. A `Double` passed to a function taking `numeric` finds no function, `StatementException(UNDEFINED_OBJECT)`: pass a
`BigDecimal`. `withPgType("numeric")` does not convert the `Double` and throws `MappingException(NO_CONVERTER_FOUND)`.

A `null` has no class to go by, so it goes out with no type. Where the server then finds more than one function, it
refuses with `StatementException(AMBIGUOUS_OBJECT)`, or picks one you did not mean. `withPgType` names the overload:

```kotlin
// CREATE FUNCTION levy(legion_id int, amount int) RETURNS text, and the same with amount bigint
session.createNativeQuery("SELECT levy($1, $2)").fetchField<String>(7, null.withPgType("int8"))
```

## Cancelling a query in flight

`session.cancelQuery()`, called **from a different thread**, asks the server to abandon what that session is running:

```kotlin
val work = OctaviusDispatchers.VirtualExecutor.submit {
    session.createNativeQuery("SELECT count(*) FROM census_of_every_citizen").fetchFieldStrict<Long>()
}

// Elsewhere, once it has gone on long enough
session.cancelQuery()
```

The blocked call fails with `ExecutionAbortedException`, and the session goes on. The request travels over a short-lived
connection of its own, encrypted wherever the session is and bounded by
[`cancelSignalTimeout`](initialization.md#network-and-limits).

Two things it does not promise. **A cancel that fails is not reported**: a return means "asked", not "stopped". And **it
can hit the wrong statement**: the request names the session's backend, so if the statement you meant finished first and
another has started on that connection, the cancel takes that one. Cancel a statement you know is still running, and let
the thread that issued it see the outcome before the session runs anything else.

For a limit on every statement, set `statement_timeout` as a [startup parameter](initialization.md#startup-parameters).
It needs no second thread and cannot land on the wrong statement.

## Per-query converters

When one query needs a conversion of its own, such as a column parsed into a domain type, register the converter on that
query with `registerResultConverter`, or `registerParameterConverter` for the way in:

```kotlin
session.createNativeQuery("SELECT * FROM tabulae WHERE id = $1")
    .registerResultConverter(RomanNumeralConverter())
    .fetchObjectStrict<Tabula>(1)
```

It is asked before the session's converters, and no other query sees it.
[Type System](type-system.md#custom-converters) covers registering converters for the whole database instead.
