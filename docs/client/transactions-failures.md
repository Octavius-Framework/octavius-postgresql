# Transactions and Failures

*Before any public act a magistrate took the auspices. An unfavourable sign meant the business could not go forward, but
it stopped nothing by itself. Somebody had to declare it. Business pushed through after a bad sign was `vitio`: flawed,
and annullable later, while looking for all the world like a thing that had been done.*

This page is about which transaction a query runs in, and about whether its failure is thrown or returned as a value.
The two meet in one trap: a transaction rolls back on a throw, and **a failure turned into a value is no longer a
throw**.

> Savepoints, manual control and transaction state are the driver's, and unchanged here. See
> [Transactions](../driver/transactions.md) there.

Contents:
- [Which Session Am I On](#which-session-am-i-on)
- [Querying From Inside a Result](#querying-from-inside-a-result)
- [Propagation](#propagation)
- [Isolation, Read-Only, Timeouts and a Snapshot](#isolation-read-only-timeouts-and-a-snapshot)
- [Thrown or Returned](#thrown-or-returned)
- [Where the Boundary Goes](#where-the-boundary-goes)
- [The Combination That Misleads](#the-combination-that-misleads)
- [`SessionProvider`](#sessionprovider)

## Which Session Am I On

```kotlin
fun findSenators(provinceId: Int): List<Senator> =
    db.select("id", "cognomen", "province_id").from("senate").where("province_id = @p")
        .fetchObjects("p" to provinceId)
```

Called on its own, that borrows a session for the call and gives it back. Called from inside `db.transaction { }` on the
same thread, it runs on the transaction's session, and commits and rolls back with it. The function does not have to
know which.

**The binding is per thread.** Work handed to another thread, such as a coroutine on another dispatcher, gets a session
and a transaction of its own; see [Concurrency](../driver/concurrency.md#what-can-cross-a-thread-boundary).

### One Session per Thread, Not One per Level

A client call made from inside another runs on the same session, in a transaction or not, so nesting holds one
connection however deep it goes:

```kotlin
db.execute {
    db.select("id").from("senate").fetchFields<Int>()   // runs on the session this block already holds
}
```

The exception is `REQUIRES_NEW`, which takes a second one; see [Propagation](#propagation).

> [!NOTE]
> That is what `fromDataSource` gives you. A [`SessionProvider`](#sessionprovider) over a framework shares what the
> framework binds, which for Spring means inside `@Transactional`.

## Querying From Inside a Result

A `forEach*` block and a `ResultConverter` run while the result is still being read, and a query from there is refused
with `InvalidOperationException(CONNECTION_BUSY)`,
[as the driver refuses it](../driver/queries.md#do-not-re-enter-the-session-while-rows-are-being-read):

```kotlin
db.select("label").from("census").forEachRow(fetchSize = 500) { row ->
    db.select("count(*)").from("census").fetchFieldStrict<Long>()   // ← refused
}
```

Nothing has been sent by then, and the connection goes on working. There are three ways out:

* **Collect first, query after.** `fetchRows()` into a list, where the result is one you can hold.
* **Keep the block to the row**, which it writes to a file or adds to a total.
* **Take a second connection**, deliberately, out of the `DataSource`:

```kotlin
dataSource.getOctaviusSession().use { second -> … }
```

## Propagation

```kotlin
db.transaction(propagation = TransactionPropagation.REQUIRES_NEW) { … }
```

| Mode                    | Inside an existing transaction                                                                                                              |
|:------------------------|:--------------------------------------------------------------------------------------------------------------------------------------------|
| `REQUIRED`, the default | Joins it. The outermost block commits, and a failure that leaves the inner one, or that the server reports, takes it all down.              |
| `REQUIRES_NEW`          | Suspends it and runs on a session of its own. Neither can roll the other back, or see the other's uncommitted rows.                         |
| `NESTED`                | Runs inside a savepoint. A failure rolls back to it and leaves the surrounding transaction usable, which can still discard this work later. |

`REQUIRES_NEW` is for work that has to survive the failure of what is around it, such as an audit record.

**`REQUIRES_NEW` holds two connections at once.** A pool with none left makes the inner transaction wait for one that
only the outer could release, until the pool's `connectionTimeout` ends it with
[`InitializationException(CONNECTION_UNAVAILABLE)`](../driver/exceptions.md#4-initializationexception). Size the pool
for it: work that goes `D` levels of `REQUIRES_NEW` deep holds `D + 1` connections.

## Isolation, Read-Only, Timeouts and a Snapshot

```kotlin
db.transaction(
    isolation = TransactionIsolationLevel.SERIALIZABLE,
    readOnly = true,
    statementTimeout = 5.seconds,
    transactionTimeout = 30.seconds
) { … }
```

These terms go out with the block's first statement, at no round trip of their own, and end with the transaction. How
each timeout fails, and what a `snapshot` takes, is in the driver's
[Terms for one transaction](../driver/transactions.md#terms-for-one-transaction).

**They apply only where this call starts a transaction.** Inside a running one, under `REQUIRED` or `NESTED`, they are
ignored, with a warning in the log. `REQUIRES_NEW` always starts one. A `db.execute { }` does not, so a
`db.transaction { }` inside it starts its own, and there the terms apply.

## Thrown or Returned

Queries throw, as the driver does. `dbResult { }` returns the failure as a value instead, unless it means that the
calling code is wrong. Those it still throws, by the exception's class and never by its `reason`:

| Still thrown                                                                | Because                                                                                                                                                  |
|:----------------------------------------------------------------------------|:---------------------------------------------------------------------------------------------------------------------------------------------------------|
| `StatementException`, `MappingException`, `TypeException`, `CodecException` | The SQL is wrong, or a value does not fit the class or the type it is mapped to                                                                          |
| `InvalidOperationException`                                                 | The call is wrong. That includes a `fetch*Strict` that found no row, since `Strict` claims there is one                                                  |
| `RoutineAssertionException`                                                 | The same claim made in PL/pgSQL, by `INTO STRICT` or `ASSERT`, did not hold                                                                              |
| `TransactionStateException`                                                 | The transaction does not take the statement, most often because [an earlier failure became a value](#the-combination-that-misleads) and the work went on |
| `InitializationException`                                                   | There was no session to run anything on                                                                                                                  |

Everything else comes back as a `Failure`: a violated constraint, a deadlock, a routine's `RAISE EXCEPTION`, a statement
that ran out of time, a lost connection, and any class the driver gains later.

Where a missing row is expected, say so in the type: `fetchRow()` and `fetchField<String?>()` return `null`.

## Where the Boundary Goes

`dbResult` goes around one query, a stretch of code or a whole transaction, on the same terms:

```kotlin
// One query
val senators: DataResult<List<Senator>> =
    dbResult { db.select("id", "cognomen").from("senate").fetchObjects<Senator>() }

// A stretch of code
val report: DataResult<Report> = dbResult { buildReport() }

// A transaction
val outcome: DataResult<Int> = dbResult { db.transaction { … } }
```

A `Failure` carries the driver's own `OctaviusException`. `DataResult` has `map`, `onSuccess`, `onFailure`, `getOrNull`,
`getOrThrow` and `getOrElse`.

## The Combination That Misleads

```kotlin
// Wrong
db.transaction {
    val result = dbResult { insertInto("edicts")… }   // the failure is caught here
    // …and the block ends normally, so the transaction goes on to its commit
}
```

The transaction sees no throw, so it goes on to commit. What happens then depends on where the failure came from:

* **The server reported it.** The transaction is doomed, and the commit throws
  `InvalidOperationException(COMMIT_OF_FAILED_TRANSACTION)`. Nothing is saved, but you hear of it only at the end of the
  block, and what you get is the refused commit instead of the failure.
* **The server never saw it**, as with a `Failure` your own code made. The transaction commits.

Put the boundary around the transaction. The failure is then a throw inside it, which rolls it back, and the value is
the failure itself:

```kotlin
val outcome = dbResult {
    db.transaction {
        insertInto("edicts").values(listOf("title")).returning("id")
            .fetchFieldStrict<Int>("title" to title)
    }
}
```

## `SessionProvider`

The client finds its sessions through one interface:

```kotlin
interface SessionProvider : AutoCloseable {
    fun <T> execute(action: OctaviusSessionOperations.() -> T): T
    fun <T> transaction(definition: TransactionDefinition, block: () -> T): T
}
```

`fromDataSource` gives you the `DefaultSessionProvider`, which binds the session to the thread. Where a framework owns
the transactions, implement this against it and pass it to `OctaviusClient.fromSessionProvider`, or the two will each
open one. For Spring, over the driver's [`OctaviusTemplate` and transaction manager](../driver/spring-integration.md):

```kotlin
class SpringSessionProvider(
    private val template: OctaviusTemplate,
    private val transactionManager: PlatformTransactionManager
) : SessionProvider {

    override fun <T> execute(action: OctaviusSessionOperations.() -> T): T = template.execute(action)

    override fun <T> transaction(definition: TransactionDefinition, block: () -> T): T {
        val spring = DefaultTransactionDefinition().apply {
            propagationBehavior = when (definition.propagation) {
                TransactionPropagation.REQUIRED -> SpringDefinition.PROPAGATION_REQUIRED
                TransactionPropagation.REQUIRES_NEW -> SpringDefinition.PROPAGATION_REQUIRES_NEW
                TransactionPropagation.NESTED -> SpringDefinition.PROPAGATION_NESTED
            }
            definition.isolation?.let { isolationLevel = it.jdbcValue }
            isReadOnly = definition.readOnly
        }
        val terms = listOfNotNull(
            definition.snapshot?.let { "SET TRANSACTION SNAPSHOT '${it.replace("'", "''")}'" },
            definition.statementTimeout?.let { "SET LOCAL statement_timeout = ${it.inWholeMilliseconds}" },
            definition.transactionTimeout?.let {
                "SET LOCAL transaction_timeout = 0; SET LOCAL transaction_timeout = ${it.inWholeMilliseconds}"
            }
        )

        return TransactionTemplate(transactionManager, spring).execute { status ->
            if (status.isNewTransaction && terms.isNotEmpty()) {
                template.execute { createNativeQuery(terms.joinToString("; ")).execute() }
            }
            block()
        }
    }
}
```

* **The timeouts and the snapshot are sent by hand**, since a Spring definition has one timeout and no snapshot. They go
  in one statement, and only where `isNewTransaction` says that this call began the transaction: in a joined one a
  `SET LOCAL` would stand over the rest of the outer transaction.
* **`transaction_timeout` goes out as `0` first.** PostgreSQL starts a transaction's clock with the value it finds, from
  the database, the role or Spring's own timeout, and a later value leaves that clock running. `0` stops it.
* **Failures need nothing.** The template and the transaction manager hand on the driver's own exceptions, so `dbResult`
  and plans behave as they do without Spring.

## Next

- [Transaction Plans](plans.md): when the sequence itself has to be data
- [Queries](queries.md): the builders these transactions wrap
