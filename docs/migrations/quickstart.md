# Quickstart

*Each evening a tribune handed out the tessera, a wooden tablet with the night's watchword on it, and it went
down the maniples and back up again. Short, fixed, and done before anything else the camp did after dark: until
it had come back round, the camp was not yet set for the night.*

> **Note:** `migrations` is a layer over the [driver](../driver/README.md). If you have not connected yet, start with
> the driver's [Quickstart](../driver/quickstart.md). Everything below assumes a working `DataSource`.

Contents:
- [Add it](#add-it)
- [Put a migration somewhere](#put-a-migration-somewhere)
- [Run it at startup](#run-it-at-startup)
- [Point it somewhere else](#point-it-somewhere-else)
- [Ask before doing](#ask-before-doing)
- [On a session you already hold](#on-a-session-you-already-hold)
- [Several histories in one database](#several-histories-in-one-database)
- [A migration that creates a type](#a-migration-that-creates-a-type)
- [In a Spring application](#in-a-spring-application)
- [From Gradle](#from-gradle)
- [Configuration reference](#configuration-reference)

## Add it

```kotlin
dependencies {
    implementation("io.github.octavius-framework:migrations:2.19.0")
}
```

It brings the driver with it, and not the client.

## Put a migration somewhere

By default that is `db/migration` on the classpath:

```
src/main/resources/db/migration/
├── V1__create_castra.sql
└── V2__add_nomen_index.sql
```

```sql
-- V1__create_castra.sql
CREATE TABLE castra (
    id    serial PRIMARY KEY,
    nomen text NOT NULL
);
```

## Run it at startup

```kotlin
val report = OctaviusMigrator(dataSource).migrate()
logger.info { "Octavius: $report" }
```

That is the whole entry point. It borrows one session, applies what is missing and gives the session back. The report
says what it applied, or `MigrationReport(nothing to do, 3ms)`. A run that cannot go on
[throws](exceptions.md#what-to-do-with-one).

The first run leaves one table of its own, [`public.octavius_migration_history`](history-and-validation.md#the-table),
and no types, functions or triggers.

## Point it somewhere else

```kotlin
val report = OctaviusMigrator(
    dataSource,
    MigratorConfig(
        sqlLocations = listOf("db/migration", "filesystem:./ops/sql"),
        codePackages = listOf("com.roma.migrations")
    )
).migrate()
```

A location is a path on the classpath, or a directory after `filesystem:`. Its subdirectories are searched too, and
anything that is not a `.sql` file is passed over.

**A relative `filesystem:` path starts at the working directory of the process.** A directory that is not there is
refused. A classpath path with nothing in it is not, so on a new database the only sign of a typo there is
[a warning in the log](logging.md#what-each-level-says).

`codePackages` is for [migrations written in Kotlin](writing-migrations.md#in-kotlin).

## Ask before doing

`info()` and `validate()` list every migration with
[its status](history-and-validation.md#what-each-migrations-situation-is-called). Neither applies or creates anything:

```kotlin
val migrator = OctaviusMigrator(dataSource, config)

migrator.info().forEach { logger.info { "$it" } }
// 1 create castra [APPLIED]
// 2 add nomen index [PENDING]

val pending = migrator.validate().filter { it.status == MigrationStatus.PENDING }
check(pending.isEmpty()) { "The database is behind this build: $pending" }
```

| When                                                    | `info()`                                                                 | `validate()`                      |
|:--------------------------------------------------------|:-------------------------------------------------------------------------|:----------------------------------|
| The history disagrees with the files                    | Says so in the status, such as `CHANGED`                                 | Throws, as `migrate()` would      |
| Another run is going on                                 | Answers at once; one still running outside a transaction is `INCOMPLETE` | Waits for it, up to `lockTimeout` |
| A migration cannot be used, such as one with no version | Throws                                                                   | Throws                            |

`info()` suits a health check or a `--dry-run` flag. `validate()` suits an application whose schema is migrated by a
pipeline: `SELECT` on the history table and `USAGE` on its schema are all the rights either of them needs.

`validate()` does not refuse a `PENDING` migration. An application that must not start on an older schema looks for one
itself, as above.

## On a session you already hold

```kotlin
dataSource.getOctaviusSession().use { session ->
    OctaviusMigrator.onSession(session, config).migrate()
}
```

**The session has to be in auto-commit.** The run opens a transaction for each migration, so a session already inside
one is refused.

## Several histories in one database

An application whose modules each migrate a schema of their own has a config for each, and runs them together:

```kotlin
val reports = OctaviusMigrator.migrateAll(
    dataSource,
    listOf("res_publica", "legiones").map { schema ->
        MigratorConfig(sqlLocations = listOf("db/migration/$schema"), historySchema = schema)
    }
)
```

They run in that order, each with its own history table and lock, and each has its report. It comes to the same as
`migrate()` for every config, but looks through the classpath once for all of them.

Every migration is found before the first one runs, so a file that cannot be used stops all the histories. A run that
fails ends it there, and the histories before it stay migrated.

## A migration that creates a type

The driver reads the types of a database once, when the first connection to it opens, and does not know one created
later until it [reads them again](../driver/type-system.md#keeping-the-catalog-fresh-reloadtypes). `migrate()` ends with
that, also where another instance had applied everything first. So the types your migrations create map from the next
query on, in every pool of the process.

A run in another process, [Gradle](#from-gradle) or a pipeline, does it for itself alone. An application that was
already up calls `reloadTypes()`.

If the application also [scans for annotated types](../client/scanner.md), migrate first:

```kotlin
OctaviusMigrator(dataSource).migrate()
db.registerAnnotatedTypes("com.roma.domain")
```

The other order works too, but a type the migrations are about to create is then reported as
[not in the database](../client/scanner.md#what-a-scan-reports), as a typo in its name would be.

## In a Spring application

One bean, and whatever needs the schema depends on it:

```kotlin
@Bean
fun migrations(dataSource: DataSource): MigrationReport =
    OctaviusMigrator(dataSource).migrate()
```

A bean that queries while it starts takes `MigrationReport` in its constructor, and Spring builds it after the
migrations. An `ApplicationRunner` or an `ApplicationReadyEvent` listener is too late to run them in: the beans are up
by then, and have queried the old schema.

## From Gradle

There is no plugin. A `JavaExec` task on the application's `runtimeClasspath` runs a `main` of the application's own,
which takes the same `MigratorConfig` as startup does. Do not write a second one into the build: the two can drift, and
a placeholder with another value is not noticed. `examples/console-app` does this in
[`Migrations.kt`](../../examples/console-app/src/main/kotlin/com/roma/census/Migrations.kt), with `dbMigrate`, `dbInfo`
and `dbValidate` in its [`build.gradle.kts`](../../examples/console-app/build.gradle.kts).

## Configuration reference

Every field of `MigratorConfig` has a default:

| Option            | Default                      | Meaning                                                                                                                           |
|:------------------|:-----------------------------|:----------------------------------------------------------------------------------------------------------------------------------|
| `sqlLocations`    | `["db/migration"]`           | [Where the `.sql` files are](#point-it-somewhere-else)                                                                            |
| `codePackages`    | empty                        | Packages holding [migrations written in Kotlin](writing-migrations.md#in-kotlin), subpackages included                            |
| `placeholders`    | empty                        | Values pasted into `.sql` before it runs; see [Placeholders](writing-migrations.md#placeholders)                                  |
| `classLoader`     | `null`                       | Where to look for classes and classpath files that the default loader does not see, as in a plugin host                           |
| `historySchema`   | `public`                     | The schema of [the history table](history-and-validation.md#the-table)                                                            |
| `historyTable`    | `octavius_migration_history` | Its name, to change only where two applications keep separate histories in one database                                           |
| `lockTimeout`     | 30 seconds                   | How long to wait for [another instance that is migrating](history-and-validation.md#two-instances-starting-together)              |
| `outOfOrder`      | `false`                      | Whether to apply a migration [below a version already applied](history-and-validation.md#target-and-outoforder)                   |
| `baselineVersion` | none                         | The version [a database that already exists](history-and-validation.md#adopting-a-database-that-already-exists) is taken to be at |
| `target`          | none                         | The [highest version](history-and-validation.md#target-and-outoforder) to apply                                                   |

`sqlLocations` or `codePackages` may be empty, but not both. A `baselineVersion` or a `target` that is not a version is
refused where the config is built.

## Next

- [Writing Migrations](writing-migrations.md): the naming rules, and what to do about `CREATE INDEX CONCURRENTLY`
- [History and Validation](history-and-validation.md): what stops a run, and how to adopt a database that already exists
- [Logging](logging.md): what a run says at each level
- [When a Run Stops](exceptions.md): what the migrator refuses, and what comes from the database instead
