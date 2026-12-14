# Logging

*A magistrate's office kept two kinds of writing and never confused them. The tabulae were cut and set up where
anyone could read them in a hundred years; the commentarii were the day-book, filled in as the work went on and
useful mostly to whoever was in the room. The history table is the first of those. Nothing on this page is:
these lines are written for somebody watching a deployment, and are worth what that person reads out of them.*

`migrations` logs through [SLF4J](https://www.slf4j.org/), like the driver, and is set up in your logging config. If it
is silent at every level, there is usually [no backend](../driver/logging.md#you-supply-the-backend).

| Logger                                                                | What it carries                                                            |
|:----------------------------------------------------------------------|:---------------------------------------------------------------------------|
| `io.github.octaviusframework.migrations.OctaviusMigrator`             | The run: each migration as it starts, and what it came to                  |
| `io.github.octaviusframework.migrations.discovery.MigrationDiscovery` | What was found, and where                                                  |
| `io.github.octaviusframework.migrations.history.MigrationLock`        | The wait for the migration lock, and a lock or `lock_timeout` not put back |
| `io.github.octaviusframework.migrations.execution.MigrationRunner`    | A history row that could not be closed off                                 |

## What each level says

**`info` is the run itself**, a few lines at every start:

```
Found 3 migrations in db/migration
Applying 1 create castra (classpath:db/migration/V1__create_castra.sql)
Applying 2 add nomen index (classpath:db/migration/V2__add_nomen_index.sql)
Applying R rebuild views (classpath:db/migration/R__rebuild_views.sql)
Octavius applied 3 migrations in 412ms
```

`Applying` is written before the migration runs, so a run that dies names the one it died in. With nothing to do, it is
`Database is up to date; nothing to apply`. After a run that applied anything, the driver adds
[a line of its own](../driver/logging.md#info-is-the-catalog) about reading the types again.

**`debug` adds two lines:** every migration found, by name and place, and the wait for the lock, written before it
starts:

```
Waiting for the migration lock (1445965678, -1505473738), up to 30s
```

**`warn` and `error` are what the migrator could not put right and went on from:**

| What happened                                             | Level   |
|:----------------------------------------------------------|:--------|
| Nothing was found to run                                  | `warn`  |
| The database has run migrations from a newer release      | `warn`  |
| The lock or `lock_timeout` could not be put back          | `warn`  |
| A history row could not be closed off and stays `RUNNING` | `error` |

* **Nothing found** is most often a typo in a location. On a new database this line is the only sign of it, so leave
  this module at `WARN` and not at `OFF`.
* **A row left at `RUNNING`** is a migration that failed outside a transaction and then could not be marked as failed,
  most often because its connection had gone. The next run is refused over it; see
  [A migration left half-applied](history-and-validation.md#a-migration-left-half-applied).

What stops a run is not logged. It is thrown, as [an `OctaviusException`](exceptions.md), and if you swallow that,
nothing says the run failed.

## A check on a schedule

[`info()` and `validate()`](quickstart.md#ask-before-doing) look for the migrations as well, so each call writes the
`Found` line. Behind a health check that is a line per poll, which you can turn off on its own:

```xml
<logger name="io.github.octaviusframework.migrations.discovery.MigrationDiscovery" level="WARN"/>
```

## Following a run into the driver's log

The migrator does not log SQL. The driver does, at `trace`, which is how to see which statement is slow, or which one a
run is stuck on:

```xml
<logger name="io.github.octaviusframework.driver.execution.QueryExecutor" level="TRACE"/>
```

A run keeps to one session, so all its driver lines carry the same `[PID: …]`, and those after an `Applying` line belong
to that migration. A file is one statement there, unless it runs
[outside a transaction](writing-migrations.md#the-migration-that-cannot-run-in-a-transaction). A `>` line with no `<`
after it has not come back yet. If it is this one, another instance is still migrating:

```
[PID: 41288] >
SELECT pg_advisory_lock(1445965678, -1505473738)
```

> [!IMPORTANT]
> **Placeholders are filled in by then.** They are part of the SQL and not parameters, so
> [`logParameterValues`](../driver/initialization.md#network-and-limits) does not keep them out of the log. It is also
> the only record of what a file became, since the history has
> [the file as it was written](writing-migrations.md#placeholders).

## Next

- [History and Validation](history-and-validation.md): the table these lines are about, and what stops a run
- [When a Run Stops](exceptions.md): what the migrator throws instead of logging it
- [The driver's Logging](../driver/logging.md): the statements, the timings, and the backend id under all of it
