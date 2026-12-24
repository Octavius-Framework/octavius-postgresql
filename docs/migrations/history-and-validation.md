# History and Validation

*The censor's roll was what the state acted on. A citizen declared himself, the declaration went on the roll,
and from then on the roll was the answer: a man whose declaration disagreed with it had that settled before
anything else about him proceeded. And when a city was taken into the census for the first time, it was written
down as it already stood; nobody rebuilt it to match an empty page.*

The migrator keeps one table. What it holds is the answer to "has this run", and everything that stops a run is
a disagreement between that table and the migrations on disk.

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

`public.octavius_migration_history` by default; `MigratorConfig` takes `historySchema` and `historyTable`. The
schema is created if it is not there.

| Column              | Holds                                                                         |
|:--------------------|:------------------------------------------------------------------------------|
| `id`                | Order of application, which is not the same as version order                  |
| `version`           | `NULL` for a repeatable migration                                             |
| `description`       | What the name said                                                            |
| `type`              | `SQL`, `CODE`, or `BASELINE`                                                  |
| `script`            | The file name, or the class's full name                                       |
| `checksum`          | What the file hashed to when it ran; `NULL` where there is nothing to compare |
| `state`             | `SUCCESS`, `FAILED`, or `RUNNING`                                             |
| `failed_statement`  | Which statement stopped it, on a migration that ran outside a transaction     |
| `execution_time_ms` | How long it took                                                              |
| `installed_by`      | The database user that ran it                                                 |
| `installed_on`      | When                                                                          |

Every column is plain `text`, `bigint` or `timestamptz`: no enum types are created, so the table is safe to
read and query with nothing but the values above.

**`script` is the file name, not the path it was found at**, so moving a migration between two configured
locations does not make it a new one. Where it came from is in the log and in `MigrationInfo.origin`.

## Checksums

A `.sql` migration is hashed over its content. A byte-order mark, the line endings, and whitespace at the very
end of the file are normalised away first, so the same file checked out on Windows and on Linux hashes the
same. **Everything else counts, whitespace inside the file included**: reformatting a migration that has
already run is a change to it, and the run will say so.

A migration written in Kotlin records no checksum unless it
[declares one](writing-migrations.md#the-checksum-a-class-does-not-have); validation skips what it has no
checksum for, and compares a declared one as it does a file's.

**Placeholders do not enter into it.** A `.sql` file is hashed as it was written, before `${name}` is filled
in, so a value that differs between two deployments is not a change to the migration, and the same file runs
in both without either database refusing the other's. See
[Placeholders](writing-migrations.md#placeholders).

## What each migration's situation is called

`info()` gives one of these per migration, and never throws:

| Status           | Means                                                             | `migrate()` |
|:-----------------|:------------------------------------------------------------------|:------------|
| `PENDING`        | Not applied yet                                                   | applies it  |
| `OUT_OF_ORDER`   | Not applied, and below a version that already is                  | refuses¹    |
| `APPLIED`        | Applied, unchanged                                                | skips it    |
| `CHANGED`        | Applied, and the file has changed since                           | refuses     |
| `MISSING`        | A versioned one ran, and no file or class has it any more         | refuses     |
| `RETIRED`        | A repeatable one ran, and its file has been deleted or renamed    | skips it    |
| `NEWER`          | A newer release ran it: above every version this application has  | skips it    |
| `INCOMPLETE`     | A previous run died part-way through it                           | refuses     |
| `BELOW_BASELINE` | At or below the version this database was adopted at              | skips it    |
| `ABOVE_TARGET`   | Above `target`                                                    | skips it    |

¹ unless `outOfOrder` is set, in which case it applies it.

**Everything that refuses does so before a single migration runs**, so a run that stops on validation has left
the database untouched.

`validate()` refuses on the same rows and stops there, applying nothing; see
[Ask before doing](quickstart.md#ask-before-doing).

## When a migration fails

**In a transaction (the default).** The migration's work and the row recording it are in one transaction, so a
failure takes both. The database is exactly as it was, no row is written, and the migration is `PENDING` again.
Fix the file and run again; there is nothing to repair.

**Outside one.** A failure leaves the statements before it applied, the row `FAILED`, and `failed_statement`
saying which one stopped it.

### A migration left half-applied

The next run refuses, and says where it stopped:

```
MIGRATION_EXCEPTION:HISTORY_INCOMPLETE
Details: 4 add index concurrently is recorded as FAILED at statement 2. That migration ran outside a
transaction, so part of it is applied and part is not. Look at what it did, then either undo it by hand
and delete its row from the history table, and the next run starts it over, or finish it by hand and set
that row's state to 'SUCCESS', and the next run goes on past it.
```

There are two ways on, and no setting that does it for you:

* **Undo it, and delete its row.** The next run starts the migration over, so nothing it made can be left. This is the
  one to take if the file had to be fixed.
* **Finish it, and set the row's `state` to `SUCCESS`.** The next run goes on to the migrations after it. Leave the file
  as it was, or it is refused as `CHANGED`.

Finishing it and deleting the row does not work: the migration runs again, into what is already there.

A row still saying `RUNNING` is refused in the same way, and has the same two ways on. How that migration ended was never
written down, because the process died or lost its connection, so it has no `failed_statement`, and may even be whole.

## Adopting a database that already exists

`baselineVersion` records that this database is already at that version, and everything at or below it is
skipped rather than run:

```kotlin
MigratorConfig(
    sqlLocations = listOf("db/migration"),
    baselineVersion = "7"
)
```

It is written **once**, the first time this migrator meets a database with no history table. A database that
already has one is left alone, so the setting is safe to leave in configuration afterwards.

## `target` and `outOfOrder`

**`target`** stops the run before a higher version, for a release that ships its migrations ahead of the code
needing them:

```kotlin
MigratorConfig(sqlLocations = listOf("db/migration"), target = "12")
```

**`outOfOrder`** applies a migration whose version is below one already applied, such as a branch merged after a
release. Off by default: with it on, two databases can end up having run the same migrations in different
orders.

## An older release on a newer database

A release rolled back after its successor migrated, or the old half of a blue/green deployment restarting, finds
the successor's migrations in the history with no file for them. Those above every version it has are `NEWER`,
and the run goes past them with a warning in the log: the schema is newer already, and refusing would not make it
older.

Whether the old code works on that schema is up to how those migrations were written. One that adds a nullable
column or a table goes unnoticed; one that drops what the old code reads breaks it at its first query rather than
at the migrator.

A versioned row missing from below the newest version the application has is still `MISSING` and refused, and a
newer migration left `FAILED` or `RUNNING` still stops the run as `INCOMPLETE`. An application that finds no
versioned migration at all has nothing to measure the history against, so every versioned row it does not have is `MISSING`.

## Two instances starting together

The run holds a PostgreSQL advisory lock for its whole length, and **waits** for it rather than failing: the
instance that lost the race starts a moment later. `lockTimeout` (thirty seconds by default) bounds the wait. It bounds
that wait alone: the migrations wait for the locks they take as long as the session's own `lock_timeout` says, which is
no limit unless the connection or the migration sets one.

Running out of it is `ConcurrencyException(LOCK_NOT_AVAILABLE)`: the other run is a long one, or a session is holding
the lock and not finishing. The exception prints the `SELECT pg_advisory_lock(…)` that was refused, and the second
number in it finds the holder:

```sql
SELECT pid FROM pg_locks WHERE locktype = 'advisory' AND objid = -1505473738 AND granted;
```

The lock key comes from the history table's name, so two applications keeping separate histories in one
database do not wait for each other.
