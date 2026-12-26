# History and Validation

*The censor's roll was what the state acted on. A citizen declared himself, the declaration went on the roll,
and from then on the roll was the answer: a man whose declaration disagreed with it had that settled before
anything else about him proceeded. And when a city was taken into the census for the first time, it was written
down as it already stood; nobody rebuilt it to match an empty page.*

The migrator keeps one table of what has run. Before it applies anything, it compares that table with the migrations it
found, and stops where the two disagree.

Contents:
- [The table](#the-table)
- [Checksums](#checksums)
- [What each migration's situation is called](#what-each-migrations-situation-is-called)
- [When a migration fails](#when-a-migration-fails)
- [Adopting a database that already exists](#adopting-a-database-that-already-exists)
- [`target` and `outOfOrder`](#target-and-outoforder)
- [An older release on a newer database](#an-older-release-on-a-newer-database)
- [Two instances starting together](#two-instances-starting-together)

## The table

`public.octavius_migration_history`, unless `historySchema` and `historyTable` say otherwise. The schema is created
where it is missing.

| Column              | Holds                                                                         |
|:--------------------|:------------------------------------------------------------------------------|
| `id`                | The order they first ran in, which is not the same as version order           |
| `version`           | `NULL` for a repeatable migration                                             |
| `description`       | What the name said                                                            |
| `type`              | `SQL`, `CODE`, or `BASELINE`                                                  |
| `script`            | The file name, or the class's full name                                       |
| `checksum`          | What the file hashed to when it ran; `NULL` where there is nothing to compare |
| `state`             | `SUCCESS`, `FAILED`, or `RUNNING`                                             |
| `failed_statement`  | Which statement of a file stopped it, where it ran outside a transaction      |
| `execution_time_ms` | How long it took                                                              |
| `installed_by`      | The database user that ran it                                                 |
| `installed_on`      | When                                                                          |

A repeatable migration has one row, updated each time it runs.

**A versioned migration is known by its version, and a repeatable one by its file name.** So a file can move to another
location, and a versioned one can have its description reworded, without becoming a new migration.

## Checksums

A `.sql` migration is compared by a hash of its content. The line endings, a byte-order mark and whitespace at the very
end do not count, so a checkout on Windows and one on Linux match. **Everything else does**, reformatting included. The
file is hashed as it was written, before its [placeholders](writing-migrations.md#placeholders) are filled in.

A migration written in Kotlin is compared only where it
[declares a checksum](writing-migrations.md#the-checksum-a-class-does-not-have).

## What each migration's situation is called

| Status           | Means                                                                                            | `migrate()`                                                        |
|:-----------------|:-------------------------------------------------------------------------------------------------|:-------------------------------------------------------------------|
| `PENDING`        | Not applied yet, or a repeatable one that is due again                                           | applies it                                                         |
| `OUT_OF_ORDER`   | Not applied, and below a version that already is                                                 | refuses, or applies it with [`outOfOrder`](#target-and-outoforder) |
| `APPLIED`        | Applied, unchanged                                                                               | skips it                                                           |
| `CHANGED`        | A versioned one ran, and has changed since                                                       | refuses                                                            |
| `MISSING`        | A versioned one ran, and no file or class has it any more                                        | refuses                                                            |
| `RETIRED`        | A repeatable one ran, and its file has been deleted or renamed                                   | skips it                                                           |
| `NEWER`          | A [newer release](#an-older-release-on-a-newer-database) ran it                                  | skips it                                                           |
| `INCOMPLETE`     | It was [left half-applied](#a-migration-left-half-applied)                                       | refuses                                                            |
| `BELOW_BASELINE` | At or below the version this database was [adopted at](#adopting-a-database-that-already-exists) | skips it                                                           |
| `ABOVE_TARGET`   | Above [`target`](#target-and-outoforder)                                                         | skips it                                                           |

`migrate()` refuses before a single migration runs, so a run stopped here has changed nothing. `validate()` refuses the
same, and `info()` only [lists them](quickstart.md#ask-before-doing).

## When a migration fails

**In a transaction, the default**, its work goes with it and no row is written, so it is `PENDING` again. Fix the file
and run again; there is nothing to repair.

**Outside one**, the statements before the failure stay applied, and the row says `FAILED`.

### A migration left half-applied

The next run is refused with `MigrationException(HISTORY_INCOMPLETE)`, which names the migration, and for a file the
statement it stopped at. There are two ways on, and no setting that does it for you:

* **Undo it, and delete its row.** The next run starts the migration over, so nothing it made can be left. This is the
  one to take if the file had to be fixed.
* **Finish it, and set the row's `state` to `SUCCESS`.** The next run goes on to the migrations after it. Leave the file
  as it was, or it is refused as `CHANGED`.

A row still saying `RUNNING` is refused in the same way, and has the same two ways on. The process died or lost its
connection before it could write down how the migration ended, so it may even be whole.

## Adopting a database that already exists

`baselineVersion` says which version the database is already at. Everything up to that version is skipped:

```kotlin
MigratorConfig(baselineVersion = "7")
```

It is written once, while the history has no row in it, and ignored after that. So where a run without it failed on its
first migration, on a table that was already there, set it and run again.

> [!IMPORTANT]
> **An empty database has no history either.** With `baselineVersion` set, a new one is taken to be at version 7
> as well, and never gets migrations 1 to 7. Set it only where the database was there before the migrator.

## `target` and `outOfOrder`

* **`target = "12"`** leaves the migrations above version 12 for later, for a release that ships them ahead of the code
  that needs them.
* **`outOfOrder = true`** applies a migration whose version is below one already applied, such as one from a branch
  merged after a release. With it on, two databases can have run the same migrations in different orders.

## An older release on a newer database

A release that is rolled back, or the old half of a blue/green deployment restarting, finds migrations in the history
that it has no file for. Those above every version it has are `NEWER`, and the run goes past them with a warning in the
log. Whether the old code works on that schema is up to what those migrations did.

A gap below its newest version is still `MISSING`, and a newer migration left `FAILED` or `RUNNING` still stops the run.
An application in which no versioned migration is found has nothing to compare with, so there every version in the
history is `MISSING`.

## Two instances starting together

The run holds a PostgreSQL advisory lock for its whole length, and another instance **waits** for it, thirty seconds
unless `lockTimeout` says otherwise. The locks your migrations take are not part of that, and wait as long as the
session's own `lock_timeout` allows, which by default has no limit.

Running out of time is `ConcurrencyException(LOCK_NOT_AVAILABLE)`: the other run is a long one, or a session holds the
lock and does not finish. The exception prints the `SELECT pg_advisory_lock(…)` that was refused, and the second number
in it finds the holder:

```sql
SELECT pid FROM pg_locks WHERE locktype = 'advisory' AND objid = -1505473738 AND granted;
```

The number comes from the name of the history table, so two applications with a history each do not wait for each other.

## Next

- [When a Run Stops](exceptions.md): how a refusal and a failed statement look, and what to do with one
- [Logging](logging.md): what a run says at each level
