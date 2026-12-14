# When a Run Is Refused

*An augur who saw an unfavourable sign said so out loud and the day's business stopped where it stood, before
the vote, not halfway through it. What he announced was the sign itself and where he had seen it. Whether the
proposal was a good one he had no opinion about, that being somebody else's to hold.*

Whatever the migrator refuses, it refuses with a `MigrationException`. Its `reason` is for a log line or a metric to go
by, and its `details` name the file, the class or the version at fault. It is an
[`OctaviusException`](../driver/exceptions.md#the-base-class), and prints like any other.

Where the migrator has nothing to add, as with a connection that dies in the middle of a run, the driver's own exception
comes through instead.

## Seven reasons, in the order a run can hit them

| Stage                       | Reason                | What it means                                                                                                                  |
|:----------------------------|:----------------------|:-------------------------------------------------------------------------------------------------------------------------------|
| Before anything: the config | `CONFIGURATION`       | Nowhere to look, a `filesystem:` path that is not one, a version that is not one, a session already in a transaction           |
| Finding the migrations      | `INVALID_MIGRATION`   | One migration cannot be used: its name, its own `COMMIT`, an unknown directive, an unfilled placeholder, a missing constructor |
| Finding the migrations      | `DUPLICATE_MIGRATION` | Two claim one identity: the same version, or the same script found twice                                                       |
| Taking the lock             | `LOCK_NOT_ACQUIRED`   | The wait ran out: another migrator is still going                                                                              |
| Reading the history         | `VALIDATION_FAILED`   | Disk and history disagree: one changed, a versioned one is gone, one arrived below what is applied                             |
| Reading the history         | `HISTORY_INCOMPLETE`  | A previous run died inside a migration that had no transaction                                                                 |
| Applying                    | `MIGRATION_FAILED`    | A migration ran and failed                                                                                                     |

Only with the last one has any migration run, and a run stopped by the first three has not touched the database at all.
What to do about `VALIDATION_FAILED` and `HISTORY_INCOMPLETE` is in
[History and Validation](history-and-validation.md#what-each-migrations-situation-is-called).

`validate()` can raise any of them but `MIGRATION_FAILED`.

## A migration that failed

`MIGRATION_FAILED` is two exceptions. The `MigrationException` says which migration it was, and its `cause` what the
database said, with the SQLSTATE and the place in the SQL. So
[log the exception, not its message](../driver/exceptions.md#message-format-and-logging):

```text
MESSAGE: MIGRATION_EXCEPTION:MIGRATION_FAILED
Details: 7 add tribute column (classpath:db/migration/V7__add_tribute_column.sql) failed.
…
Caused by:
MESSAGE: STATEMENT_EXCEPTION:UNDEFINED_OBJECT
SQLSTATE: 42703
```

One that ran [outside a transaction](writing-migrations.md#the-migration-that-cannot-run-in-a-transaction) has left some
of its work behind, and says where it stopped:

```text
Details: 4 add index concurrently (classpath:db/migration/V4__add_index_concurrently.sql) failed and was not
in a transaction, so the statements before this one are applied and stay applied. Statement 2 of 5, starting
at line 11.
```

## What to do with one

At startup, let it through. The schema is not the one the application was written for, and there is nothing it can do
about that.

Only `LOCK_NOT_ACQUIRED` is worth a retry: another instance is still at it, and will be done. A longer
[`lockTimeout`](quickstart.md#configuration-reference) is the same wait with less code.

## Next

- [History and Validation](history-and-validation.md): what `VALIDATION_FAILED` and `HISTORY_INCOMPLETE` are about
- [Logging](logging.md): what a run says on its way to one of these
