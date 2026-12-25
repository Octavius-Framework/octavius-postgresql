# Transactions

*A commander in the field could agree terms with an enemy, but the agreement bound Rome only once the Senate ratified
it. After the Caudine Forks the Senate refused, and the terms simply ceased to exist: the war resumed as though nothing
had ever been agreed. A transaction is that arrangement: the work is real while it runs, and it counts only if the
commit is granted.*

A fresh session is in auto-commit mode: every statement is a transaction of its own, committed the moment it succeeds.
Grouping statements takes a block that commits and rolls back for you, or `autoCommit = false` and boundaries of your
own. Use the blocks unless the decision to commit is made far away from the code that runs the queries.

Contents:
* [Block API](#block-api)
* [Terms for one transaction](#terms-for-one-transaction)
* [Transaction state](#transaction-state)
* [Manual control](#manual-control)
* [Savepoints](#savepoints)
* [Isolation levels and read-only mode](#isolation-levels-and-read-only-mode)

## Block API

`session.transaction` has two blocks. Both commit when the block returns, roll back on any `Throwable`, put auto-commit
back as it was, and return what the block returned:

```kotlin
val newSenatorId: Long = session.transaction.required {
    createNativeQuery("INSERT INTO senate_logs (event) VALUES ($1)").executeUpdate("New senator inducted")
    createNativeQuery("INSERT INTO senators (name) VALUES ($1) RETURNING id").fetchFieldStrict<Long>("Cato")
}
```

They differ where a transaction is already open:

* **`required { }`** runs inside it, with no boundary of its own. An exception rolls back the whole outer transaction.
* **`nested { }`** takes a savepoint, so its failure can be absorbed without losing the work around it.

```kotlin
session.transaction.required {
    createNativeQuery("INSERT INTO curia_journal (msg) VALUES ('session opened')").executeUpdate()

    try {
        session.transaction.nested {
            createNativeQuery("INSERT INTO auspicia (reading) VALUES ('unfavorable')").executeUpdate()
        }
    } catch (e: Exception) {
        println("The omens were bad, but the journal entry still stands!")
    }
}
```

The `try` is needed: `nested` rolls back to its savepoint and then **rethrows**, and without the `catch` the exception
would go on and take the outer transaction down with it.

Inside both blocks the receiver is `OctaviusSessionOperations`, which has no `commit()`, `rollback()` or `autoCommit`,
so nothing inside can commit half of the block.

## Terms for one transaction

`required` and `nested` take the terms the transaction is to run under:

```kotlin
import kotlin.time.Duration.Companion.seconds

session.transaction.required(
    isolation = TransactionIsolationLevel.SERIALIZABLE,
    readOnly = true,
    statementTimeout = 5.seconds,
    transactionTimeout = 30.seconds
) {
    createNativeQuery("SELECT count(*) FROM senators").fetchFieldStrict<Long>()
}
```

They go out with the block's first statement, at no round trip of their own, and end with the transaction, so nothing
stays on the connection for a pool's next borrower. A term the server refuses fails that first statement, and the block
rolls back.

**The two timeouts do not fail the same way.** A statement that outlives `statementTimeout` is cancelled with
`ExecutionAbortedException`, and the session goes on. When `transactionTimeout` runs out the server ends the session,
even while your code is busy elsewhere: `SessionTerminatedException(TRANSACTION_TIMEOUT)`, and the connection is gone.
It replaces any `transaction_timeout` set for the database, the role or the session, shorter or longer.

**`snapshot` has the transaction read the database as another one saw it.** It takes the name a transaction exported
with `pg_export_snapshot()`, works while that transaction is open, and needs `isolation` `REPEATABLE_READ` or
`SERIALIZABLE`.

**Where a transaction is already running, all of them are ignored, with a warning in the log.** That goes for `required`
that joins one and for `nested` on its savepoint. Isolation cannot change once a transaction has begun, and a timeout
would stand over the rest of the outer one. A block whose terms have to hold needs a transaction of its own.

## Transaction state

`session.transactionState` is `IDLE`, `IN_TRANSACTION` or `FAILED`, as the server last reported it. The one exception is
a transaction that has run no statement yet. Its `BEGIN` waits to go out with the first one, so the server has not heard
of it, and the session answers `IN_TRANSACTION` all the same.

Once a statement inside a transaction errors, PostgreSQL refuses everything that follows until the transaction is
unwound, so the second failure you see is not a new bug:

```kotlin
session.autoCommit = false
session.createNativeQuery("INSERT INTO senators (id) VALUES (1)").executeUpdate()
runCatching { session.createNativeQuery("INSERT INTO senators (id) VALUES (1)").executeUpdate() } // duplicate key

session.transactionState                                  // FAILED
session.createNativeQuery("SELECT 1").fetchFieldStrict<Int>()
// throws TransactionStateException(IN_FAILED_TRANSACTION) - the transaction is aborted
session.commit()
// throws InvalidOperationException(COMMIT_OF_FAILED_TRANSACTION) - nothing sent, still FAILED

session.rollback()
session.transactionState                                  // IN_TRANSACTION again, and usable
```

There are two ways out: `rollback()`, which discards the whole transaction, or a `nested { }` around the risky part,
whose savepoint clears the failure and keeps everything before it.

**`commit()` is not a way out.** PostgreSQL answers a `COMMIT` in an aborted transaction with a `ROLLBACK` and no error,
so the work would be gone and nobody told. The driver refuses instead, and so does switching `autoCommit` back on, which
commits. A `required { }` that caught a failure and carried on meets the same refusal at its end, and rolls back.

## Manual control

```kotlin
session.autoCommit = false      // nothing sent yet
try {
    session.createNativeQuery("UPDATE aerarium SET balance = balance - 100 WHERE province_id = $1").executeUpdate(1) // BEGIN goes first
    session.createNativeQuery("UPDATE aerarium SET balance = balance + 100 WHERE province_id = $1").executeUpdate(2)
    session.commit()            // COMMIT; the next statement would begin another transaction
} catch (e: Exception) {
    session.rollback()          // ROLLBACK, likewise
    throw e
} finally {
    session.autoCommit = true   // nothing is open by now, so nothing is sent
}
```

**The `BEGIN` goes out with the first statement**, at no round trip of its own, so the server's `now()` and its timeouts
count from that statement, though the [state](#transaction-state) is `IN_TRANSACTION` before it. A transaction that ran
no statement never reaches the server.

**`commit()` and `rollback()` end the transaction, and the next statement begins another.** With auto-commit on, both
throw `InvalidOperationException(AUTO_COMMIT_VIOLATION)`.

> [!WARNING]
> **Setting `autoCommit = true` commits whatever is open; it does not discard it.** To abandon the work, call
> `rollback()` first. Where the server refuses that `COMMIT`, the transaction is rolled back and auto-commit stays off.

## Savepoints

`setSavepoint()`, `rollback(savepoint)` and `releaseSavepoint(savepoint)` are what `nested { }` is made of, for a
transaction under manual control. `setSavepoint(name)` takes any string, since the driver quotes it. `savepoint.name`
comes back unquoted, so SQL of your own that refers to it takes
[`savepoint.name.quoteAsPgIdentifier()`](queries.md#quoting-a-name-that-comes-from-outside).

A savepoint the server no longer has, released or set after one that was rolled back to, is refused with
`TransactionStateException(MISPLACED_STATEMENT)`, which leaves the transaction [aborted](#transaction-state).

## Isolation levels and read-only mode

For one transaction, use [its terms](#terms-for-one-transaction). For every later transaction of the session, set the
session's own:

```kotlin
import io.github.octaviusframework.driver.session.TransactionIsolationLevel

session.transactionIsolationLevel = TransactionIsolationLevel.SERIALIZABLE
session.readOnly = true
```

These two describe the session and not the transaction: inside a block run as `SERIALIZABLE`,
`session.transactionIsolationLevel` still answers `READ_COMMITTED`. Once a transaction has run a statement, setting
either throws `InvalidOperationException(TRANSACTION_OPEN)`.

HikariCP puts both back when the connection returns to it. The same change made by SQL of your own escapes it and
reaches the next borrower; see [What survives a return to the
pool](initialization.md#what-survives-a-return-to-the-pool).

A `SERIALIZABLE` transaction can fail at its commit though every statement succeeded. That is a `ConcurrencyException`,
and [worth retrying](exceptions.md#retrying-concurrency-failures).
