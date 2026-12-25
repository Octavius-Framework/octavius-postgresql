# Writing Migrations

*A citizen carried three names, and they were not decoration. The last of them said which family he belonged
to, and a freedman took his patron's, so that where he had come from travelled with him whether or not anyone
asked. The name was the record.*

A migration's name is its identity: its version, its description, and whether it runs once or whenever it changes.

Contents:
- [The naming rule](#the-naming-rule)
- [In SQL](#in-sql)
- [The migration that cannot run in a transaction](#the-migration-that-cannot-run-in-a-transaction)
- [In Kotlin](#in-kotlin)
- [Repeatable migrations](#repeatable-migrations)
- [Placeholders](#placeholders)

## The naming rule

```
V<version>__<description>.sql        a versioned migration, run once
R__<description>.sql                 a repeatable migration, run again whenever it changes
```

| Kind             | File                    | Class               | Version    |
|:-----------------|:------------------------|:--------------------|:-----------|
| versioned        | `V2__add_indexes.sql`   | `V2__Add_indexes`   | `2`        |
| version in parts | `V2.1__add_indexes.sql` | `V2_1__Add_indexes` | `2.1`      |
| timestamp        | `V20260827__seed.sql`   | `V20260827__Seed`   | `20260827` |
| repeatable       | `R__rebuild_views.sql`  | `R__Rebuild_views`  | none       |

`V` and `R` are capital, and two underscores end the version. None of this can be configured.

**In a version, `.` and `_` mean the same thing**, since a class name cannot hold a `.`. Versions are compared as
numbers, part by part, so `1.9` comes before `1.10`. **Missing parts are zero**: `1`, `1.0` and `1.0.0` are one version,
and two migrations with one version are refused.

## In SQL

A `.sql` file may hold several statements. They run in one transaction, so it is applied whole or not at all:

```sql
CREATE TABLE castra (id serial PRIMARY KEY, nomen text NOT NULL);
CREATE INDEX idx_castra_nomen ON castra (nomen);
INSERT INTO castra (nomen) VALUES ('Vindobona');
```

A statement that returns rows is allowed, as in a script from `pg_dump`, and its rows are dropped.

**A migration may not control its own transaction.** A `BEGIN`, a `COMMIT` or a `ROLLBACK` in the file, under any of
their names, is refused before anything runs. The run's own transaction is what makes the file all or nothing, and a
`COMMIT` in the middle would end it there. The `BEGIN` and `END` of a function body are something else, and are fine.

## The migration that cannot run in a transaction

PostgreSQL refuses `CREATE INDEX CONCURRENTLY`, `VACUUM`, `ALTER SYSTEM` and `CREATE DATABASE` inside a transaction. A
file whose header asks for it runs statement by statement instead:

```sql
-- octavius:no-transaction
CREATE INDEX CONCURRENTLY idx_castra_nomen ON castra (nomen);
```

The directive goes above the first line that is neither blank nor a comment. An `octavius:` directive further down, or
one with any other name, is refused rather than ignored.

> [!IMPORTANT]
> A failure halfway leaves the statements before it applied, and **the next run refuses to go on** until somebody has
> looked; see [A migration left half-applied](history-and-validation.md#a-migration-left-half-applied). Use it only for
> the statements that need it.

## In Kotlin

Implement `OctaviusMigration`, and let the class name say which migration it is:

```kotlin
class V3__Backfill_provinces : OctaviusMigration {
    override fun migrate(session: OctaviusSessionOperations) {
        session.createNativeQuery("UPDATE provinces SET tribute = 0 WHERE tribute IS NULL").executeUpdate()
    }
}
```

A transaction is already open there. For a statement that cannot run in one, override `transactional` with `false`; a
failure halfway then costs [the same as in a file](#the-migration-that-cannot-run-in-a-transaction).

The class is built with a constructor that takes no arguments, just before it runs, and is not a bean. One without such
a constructor is refused by the scan, and so is an `object`.

### The checksum a class does not have

A file that is edited after it ran is refused. A class has no content to compare, so an edit to it passes unnoticed,
unless it declares a number that you change with it:

```kotlin
override val checksum: Long get() = 3
```

The number is recorded when the migration runs. One added to a class that has already run is compared with nothing.

A **repeatable** migration in Kotlin runs again when its number changes, and on every run where it has none.

## Repeatable migrations

`R__` has no version and runs again whenever its content changes, which suits a definition rather than a change: a view,
a function, a grant.

```sql
-- R__rebuild_views.sql
CREATE OR REPLACE VIEW castra_nomina AS SELECT nomen FROM castra;
```

They run **after** every versioned migration, in the order of their descriptions, so a number sets the order where one
matters: `R__01_base_views` before `R__02_derived_views`.

Deleting the file does not stop the run, and does not drop the view either: that takes a versioned migration. A renamed
file runs again, as a new migration.

## Placeholders

`${name}` in a `.sql` file becomes what `MigratorConfig.placeholders` maps `name` to:

```kotlin
MigratorConfig(placeholders = mapOf("schema" to "roma", "app_role" to "legio"))
```

```sql
-- V5__grant.sql
GRANT USAGE ON SCHEMA ${schema} TO ${app_role};
```

**It is pasted in as it is, with nothing quoted or escaped.** So it can name a schema or a role, which a parameter
cannot, and so it must never carry anything a user typed.

* **With the map empty, nothing is looked for**, and a file that holds a `${` of its own is left alone.
* **With one entry, every `${name}` in every file needs a value**, or the run is refused before anything is applied. For
  the text itself, write `\${name}`.
* **The [checksum](history-and-validation.md#checksums) is that of the file as written.** Another value is not a change
  to the migration: a versioned one is not refused over it, and a repeatable one does not run again. The history does
  not say which value a file ran with.

A migration written in Kotlin has no placeholders, and reads a value the way the rest of your application does.

## Next

- [History and Validation](history-and-validation.md): what is recorded about a migration, and what stops a run
- [When a Run Stops](exceptions.md): what the migrator refuses, and what comes from the database instead
