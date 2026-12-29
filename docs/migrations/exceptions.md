# When a Run Stops

*An augur who saw an unfavourable sign said so out loud and the day's business stopped where it stood, before
the vote, not halfway through it. What he announced was the sign itself and where he had seen it. Whether the
proposal was a good one he had no opinion about, that being somebody else's to hold.*

A run stops for one of two reasons, and the class says which:

* **The migrator refused to run, or a migration written in Kotlin threw something of its own.** That is a
  `MigrationException`, and somebody has to put something right first.
* **The database or the connection reported a failure.** That is the driver's own exception, of the class
  [it would be in any query](../driver/exceptions.md), and one from inside a migration has that migration on its `path`.

Both are an [`OctaviusException`](../driver/exceptions.md#the-base-class), and print like any other.

## What the migrator refuses

The `reason` is for a log line or a metric to go by, and `details` names the file, the class or the version at fault. In
the order a run can hit them:

| Stage                       | Reason                | What it means                                                                                                                                     |
|:----------------------------|:----------------------|:--------------------------------------------------------------------------------------------------------------------------------------------------|
| Before anything: the config | `CONFIGURATION`       | Nowhere to look, a `filesystem:` path that is not one, a version that is not one, a session already in a transaction                              |
| Finding the migrations      | `INVALID_MIGRATION`   | One migration cannot be used: its name, its own `COMMIT`, an unclosed quote, an unknown directive, an unfilled placeholder, a missing constructor |
| Finding the migrations      | `DUPLICATE_MIGRATION` | Two claim one identity: the same version, or the same script found twice                                                                          |
| Reading the history         | `VALIDATION_FAILED`   | Disk and history disagree: one changed, a versioned one is gone, one arrived below what is applied                                                |
| Reading the history         | `HISTORY_INCOMPLETE`  | A previous run died inside a migration that had no transaction                                                                                    |
| Applying                    | `MIGRATION_FAILED`    | A migration written in Kotlin threw something that is not an `OctaviusException`, from its constructor included; it is the `cause`                |

Only with the last one has any migration run, and a run stopped by the first three has not touched the database at all.
What to do about `VALIDATION_FAILED` and `HISTORY_INCOMPLETE` is in
[History and Validation](history-and-validation.md#what-each-migrations-situation-is-called).

`validate()` can throw any of them but `MIGRATION_FAILED`.

## A migration the database refused

The exception is the one the statement failed with, with the SQLSTATE and the place in the SQL, and `path` says which
migration it was:

```text
MESSAGE: STATEMENT_EXCEPTION:UNDEFINED_OBJECT
SQLSTATE: 42704
EXCEPTION DETAILS:
Reason: The referenced object is undefined.
Details: type "denarius" does not exist
Error at position 39:
ALTER TABLE castra ADD COLUMN tribute denarius;
                                      ^
PATH: migration 7 add tribute column (classpath:db/migration/V7__add_tribute_column.sql)
```

One that ran [outside a transaction](writing-migrations.md#the-migration-that-cannot-run-in-a-transaction) has left some
of its work behind. Its path says so, and which statement it stopped at; the ones before that are applied and stay
applied:

```text
PATH: migration 4 add index concurrently (classpath:db/migration/V4__add_index_concurrently.sql), outside a transaction -> statement 2 of 5, line 11
```

## What to do with one

At startup, let it through. The schema is not the one the application was written for, and there is nothing it can do
about that.

A `ConcurrencyException` can be [retried](../driver/exceptions.md#retrying-concurrency-failures) here as anywhere, with
the loop around `migrate()`. The next run skips what is already applied, and refuses a migration the last one left
half-applied.

## Next

- [History and Validation](history-and-validation.md): what `VALIDATION_FAILED` and `HISTORY_INCOMPLETE` are about
- [Logging](logging.md): what a run says on its way to one of these
