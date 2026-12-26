# Spring Integration

*The legions were Roman, but half the army was not. Auxiliary cohorts marched in Roman order and took orders from Roman
officers while keeping their own weapons and their own way of fighting, useful precisely because they had not been made
into legionaries. This module is that arrangement: Octavius takes its orders from Spring's transaction manager but
fights with its own weapons (a failure stays the driver's own exception) and does not pretend to be the JDBC driver
it never was.*

`driver-spring-integration` gives Spring one template and one transaction manager. It does not turn Octavius into an
ordinary JDBC driver: `JdbcTemplate`, Spring Data and Hibernate need the JDBC surface Octavius does without, and none of
them work here. Read [What else in Spring works](#what-else-in-spring-works) before planning an application around it.

Contents:
* [Setup](#setup)
* [Auto-configuration](#auto-configuration)
* [Using `OctaviusTemplate`](#using-octaviustemplate)
* [Registering types at startup](#registering-types-at-startup)
* [Transaction management](#transaction-management)
* [Exceptions](#exceptions)
* [What else in Spring works](#what-else-in-spring-works)

## Setup

```kotlin
dependencies {
    // Brings the driver in transitively
    implementation("io.github.octavius-framework:driver-spring-integration:2.17.0")
}
```

```yaml
spring:
  datasource:
    url: jdbc:octavius://localhost:5432/curia?sslmode=require&socketTimeout=30&search_path=senatus
    username: consul
    password: senatus_populusque
    driver-class-name: io.github.octaviusframework.driver.jdbc.OctaviusDriver
    hikari:
      maximum-pool-size: 20
```

`driver-class-name` is required: Boot does not know the `jdbc:octavius:` prefix, and without it startup fails with
*"Failed to determine a suitable driver class"*.

Everything else the driver understands, from the [configuration reference](initialization.md#configuration-reference),
goes on the URL as a query parameter. A key it does not recognize, like `search_path` above, goes to PostgreSQL as a
[startup parameter](initialization.md#startup-parameters).

`spring.datasource.hikari.*` configures the pool as for any other driver. Leave `auto-commit` at its default: with it
off, a write made through `OctaviusTemplate` outside `@Transactional` is rolled back when the call ends, and
`@Transactional` [gains nothing](initialization.md#failures-closing-and-auto-commit).

## Auto-configuration

With Spring Boot the module contributes two beans:

| Bean                             | What it gives you                                                                   |
|:---------------------------------|:------------------------------------------------------------------------------------|
| `OctaviusTemplate`               | Runs a block on an `OctaviusSession`, the current transaction's where there is one. |
| `OctaviusJdbcTransactionManager` | The `PlatformTransactionManager` behind `@Transactional`, in place of Boot's.       |

Declaring an `OctaviusTemplate` of your own replaces the first, and declaring any `TransactionManager` replaces the
second, as it would replace Boot's. With several `DataSource` beans both are built on the `@Primary` one, and with none
primary the module contributes nothing, as Boot's own JDBC auto-configuration does.

### Without Spring Boot

Plain Spring has no auto-configuration, so declare the same two beans by hand:

```kotlin
@Configuration
@EnableTransactionManagement
class OctaviusConfig {

    @Bean
    fun dataSource(): DataSource = HikariDataSource(HikariConfig().apply {
        jdbcUrl = "jdbc:octavius://localhost:5432/curia"
        username = "consul"
        password = "senatus_populusque"
    })

    @Bean
    fun octaviusTemplate(dataSource: DataSource) = OctaviusTemplate(dataSource)

    @Bean
    fun transactionManager(dataSource: DataSource): PlatformTransactionManager =
        OctaviusJdbcTransactionManager(dataSource)
}
```

## Using `OctaviusTemplate`

`execute` runs its block with the session as the receiver and returns what the block returns:

```kotlin
import io.github.octaviusframework.driver.spring.OctaviusTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
class Censor(private val template: OctaviusTemplate) {

    @Transactional
    fun enrol(id: Int, cognomen: String) {
        template.execute {
            createNamedQuery("INSERT INTO senators (id, cognomen) VALUES (@id, @cognomen)")
                .executeUpdate("id" to id, "cognomen" to cognomen)
        }
    }

    @Transactional(readOnly = true)
    fun cognomenOf(id: Int): String? = template.execute {
        createNamedQuery("SELECT cognomen FROM senators WHERE id = @id")
            .fetchField<String?>("id" to id)
    }
}
```

### Connection lifetime

Inside a `@Transactional` transaction every `execute` works through the one session bound to that transaction. Outside
one, `execute` borrows a connection for the call and gives it back when the call ends.

When the transaction or the call ends, the session is cleaned up as
[whenever one goes back to a pool](initialization.md#what-survives-a-return-to-the-pool): `LISTEN` registrations are
dropped, and a transaction a hand-written `BEGIN` left open is rolled back. State you set by running the SQL yourself
stays on the connection.

A listener loop does not belong in a block, where it would hold Spring's connection for as long as it runs. Give it a
session of its own through [`getOctaviusSession`](initialization.md#getting-a-session).

## Registering types at startup

Enums, composites, codecs and converters registered through `typeManager` go into a catalog shared by every session on
that database in the JVM, from any pool. Registration is therefore a startup step, done once, and a `CommandLineRunner`
is a natural place for it:

```kotlin
@Bean
fun registerOctaviusTypes(template: OctaviusTemplate) = CommandLineRunner {
    template.execute {
        typeManager.registerEnum<LegioStatus>()
        typeManager.registerAutoComposite<SenatorProfile>()
    }
}
```

Registered on every request instead, a converter is added again each time, and the list grows without bound; see
[Scope: a session handle over global state](type-system.md#scope-a-session-handle-over-global-state).

If the application creates types at runtime, in a schema bootstrap say, call `reloadTypes()` in a block once the DDL has
run, so the catalog knows them before the first query needs them.
[`OctaviusMigrator`](../migrations/quickstart.md#a-migration-that-creates-a-type) ends every run with that itself.

## Transaction management

`@Transactional` runs through the auto-configured manager, and `template.execute` inside it runs on the transaction's
session. `Propagation.NESTED` runs the method under a savepoint of the running transaction.

A client built with `OctaviusClient.fromDataSource` takes no part in this: it borrows connections of its own, and what
it wrote stays committed when Spring's transaction rolls back. Built with `fromSessionProvider` over the template and
the transaction manager, it runs in Spring's transaction; see
[`SessionProvider`](../client/transactions-failures.md#sessionprovider).

### Timeouts

`@Transactional(timeout = …)`, a `TransactionTemplate`'s timeout and `spring.transaction.default-timeout` are enforced
by the server. The manager sends the timeout as a `SET LOCAL` when the transaction begins, which is one round trip more,
and it ends with the transaction. The `BEGIN` goes out ahead of it, not with the method's first statement, so the
server's clock starts when the method does.

PostgreSQL has no timeout that bounds a whole transaction and leaves the connection standing, so `timeoutScope` chooses
which setting the timeout goes out as:

|                                  | `STATEMENT` (the default)                                                                      | `TRANSACTION`                                                                                                                        |
|:---------------------------------|:-----------------------------------------------------------------------------------------------|:-------------------------------------------------------------------------------------------------------------------------------------|
| Sent when the transaction begins | `SET LOCAL statement_timeout`                                                                  | `SET LOCAL transaction_timeout`                                                                                                      |
| A statement that runs past it    | Cancelled: `ExecutionAbortedException`, and the connection stays                               | The server ends the session: `SessionTerminatedException(TRANSACTION_TIMEOUT)`, and the connection goes with it                      |
| The transaction as a whole       | Not bounded: each statement gets the whole timeout, so several can run longer than it together | Bounded by the server, time between statements included: at the deadline it ends the session, even while your code is busy elsewhere |

`STATEMENT` is the default because it never costs a connection. Neither is `JdbcTemplate`'s timeout, which gives each
statement only what is left of the transaction's time.

`TRANSACTION` replaces any `transaction_timeout` the database or role sets by default. A transaction that runs out
between statements fails at whatever touches it next, the commit included, with the same exception. Each one costs the
pool a connection, and timeouts come in crowds when a database is struggling: choose it where a lock held past its time
is worse than a reconnect.

A customizer switches it on the auto-configured manager:

```kotlin
@Bean
fun wholeTransactionTimeouts() = TransactionManagerCustomizer<OctaviusJdbcTransactionManager> {
    it.timeoutScope = TransactionTimeoutScope.TRANSACTION
}
```

Only a transaction the manager begins gets a timeout. A method that joins a running transaction, or takes a savepoint
under `NESTED`, keeps the terms already in force, and a transaction without a timeout sends nothing.

### Read-only and isolation

`@Transactional(readOnly = true)` and `@Transactional(isolation = …)` apply to the transaction's session, and the manager
puts back what it changed when the transaction ends. Read-only is enforced by PostgreSQL, so a write inside such a
transaction fails with `TransactionStateException(READ_ONLY_TRANSACTION)`.

### `session.transaction` inside a block

A block cannot end Spring's transaction: its receiver, `OctaviusSessionOperations`, has no `commit()`, `rollback()` or
`autoCommit`. It has `transaction`, whose `required { }` joins the surrounding transaction and `nested { }` takes a
savepoint in it. That is for code with no `@Transactional` to rely on.

### Large objects need a transaction

A [large object](large-objects.md) is valid only inside the transaction that opened it, so in a Spring application the
method needs `@Transactional`, not only a template block:

```kotlin
@Transactional
fun storeScroll(bytes: ByteArray): Int = template.execute {
    val oid = largeObjects.create()
    largeObjects.open(oid, LargeObjectMode.WRITE).use { it.write(bytes) }
    oid
}
```

Without it each statement commits on its own, the descriptor is gone by the first write, and the write fails with
`StatementException(UNDEFINED_OBJECT)`.

## Exceptions

Failures leave `execute` and the transaction manager as the driver's own `OctaviusException`s, with their reason,
SQLSTATE and query context. What your own code throws inside a block leaves unchanged.

A connection that could not be obtained is an [`InitializationException`](exceptions.md#4-initializationexception),
`CONNECTION_UNAVAILABLE` where the pool had none free, or a `NetworkException` where it was lost during its login.
Spring's own `JdbcTransactionManager` throws `CannotCreateTransactionException` there.

So a handler names the driver's type:

```kotlin
@ExceptionHandler(ConstraintViolationException::class)
fun handle(ex: ConstraintViolationException): ResponseEntity<*> {
    if (ex.reason == ConstraintViolationExceptionReason.UNIQUE_CONSTRAINT_VIOLATION) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf("constraint" to ex.constraint))
    }

    return ResponseEntity.internalServerError().body(mapOf("error" to "Unexpected database error."))
}
```

None of these is a `DataAccessException`, so a handler for one, or for a subclass such as `DuplicateKeyException`, does
not see them. `@Transactional` still rolls back on them, as on every `RuntimeException`.

`spring.sql.init` runs its scripts itself, so a failing `schema.sql` or `data.sql` arrives as Spring's
`ScriptStatementFailedException`, which names the statement. `findOctaviusCause()` gets the driver's exception out of
it.

The full hierarchy and the reasons worth branching on are in [Error Handling](exceptions.md#exception-reference).

### When the connection dies mid-transaction

A connection can go in the middle of a transaction: the driver aborts one whose stream broke or that was left in a
`COPY`, `session.abort()` does it on request, and the server ends one at a `transaction_timeout`, on
`pg_terminate_backend()` or at a shutdown. What the caller hears depends on what comes next:

| What comes next             | What happens                                                                                                                                                                                                    |
|:----------------------------|:----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| The commit                  | Throws `SessionTerminatedException`, with the server's reason, where the server ended the session, and `NetworkException(CONNECTION_CLOSED)` where the connection had already left, or left during the `COMMIT` |
| The rollback                | Stays quiet, so the exception that caused it is what the caller gets. The server discarded the transaction with the connection                                                                                  |
| A `NESTED` method returns   | Throws `NetworkException(CONNECTION_CLOSED)`: what the method did went with the connection                                                                                                                      |
| A `NESTED` method throws    | Its own exception leaves it                                                                                                                                                                                     |
| A `NESTED` method is called | Throws `NetworkException(CONNECTION_CLOSED)` before the method runs                                                                                                                                             |

A commit that throws, for any reason, counts as a rollback, whatever `spring.transaction.rollback-on-commit-failure`
says: a `TransactionSynchronization` hears of the transaction as rolled back, and an
`@TransactionalEventListener(phase = AFTER_ROLLBACK)` runs.

They hear the same where the connection went while the `COMMIT` waited for its answer, though the server may have
committed: nothing on this side of the connection can tell. A `socketTimeout` shorter than a commit held up by
synchronous replication does that.

## What else in Spring works

Boot creates `JdbcTemplate` and `JdbcClient` beans as well, since `driver-spring-integration` depends on
`spring-boot-starter-jdbc`. They bind parameters through `PreparedStatement` and read rows through `ResultSet`, and
[Octavius has neither](octavius-vs-jdbc.md#what-throws-and-what-to-use-instead): a call that needs one throws
`InvalidOperationException(FEATURE_NOT_SUPPORTED)`, which is no `SQLException`, so Spring does not translate it.

| Feature                                                    | Works | Notes                                                                                                           |
|:-----------------------------------------------------------|:------|:----------------------------------------------------------------------------------------------------------------|
| `OctaviusTemplate`, `@Transactional`, `Propagation.NESTED` | Yes   | The supported path.                                                                                             |
| `OctaviusClient`                                           | Yes   | Through a [`SessionProvider`](../client/transactions-failures.md#sessionprovider).                              |
| HikariCP and `spring.datasource.hikari.*`                  | Yes   | Validation runs through `isValid()` while `connection-test-query` is unset.                                     |
| `spring.sql.init` (`schema.sql` and `data.sql`)            | Yes   | Through a plain `Statement`, which drops the rows of a `SELECT` in a script.                                    |
| Actuator's `db` health indicator                           | Yes   | Checked with `isValid()`, and `DOWN` with `connection-test-query` set: Boot runs that through `executeQuery()`. |
| `JdbcTemplate`, `NamedParameterJdbcTemplate`, `JdbcClient` | No    | Need `PreparedStatement` and `ResultSet`.                                                                       |
| Spring Data JDBC, Spring Data JPA, Hibernate               | No    | The same, plus `DatabaseMetaData`.                                                                              |
| Flyway, Liquibase                                          | No    | Both identify the database through `DatabaseMetaData`.                                                          |

Schema migrations need neither Flyway nor Liquibase: [`migrations`](../migrations/README.md) runs on the driver. A tool
that needs full JDBC all the same gets a `DataSource` of its own on `pgjdbc`, with the Octavius one marked `@Primary`,
which is the one the [auto-configuration](#auto-configuration) builds on.
