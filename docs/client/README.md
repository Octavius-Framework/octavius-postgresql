# Octavius Client Documentation

*A magistrate's authority was his own, and none of it belonged to the scriba at his elbow. What the clerk did
was the part that repeated: the standing phrases, the order they had to go in, the clauses struck out when they
did not apply. Nobody mistook him for the magistrate, and no case came out differently because he was there.*

The client adds no power over the database. Every clause you give a builder is SQL and is passed through
unread; the terminal methods are the driver's own, under the driver's names, meaning what they mean there. What
it does is the part that repeats, and the one thing the driver genuinely leaves open, which is *which session*
an operation runs on.

These pages assume the driver's. Where something is the driver's behaviour they point at it rather than saying
it again.

## Guides

| Document                                              | Description                                                                                      |
|-------------------------------------------------------|--------------------------------------------------------------------------------------------------|
| [Quickstart](quickstart.md)                           | From a pool to a row, and the one line that stops appearing in your signatures                   |
| [Queries](queries.md)                                 | The builders, clauses that disappear, `QueryFragment`, expressions, upserts, `toSql`, raw SQL    |
| [Transactions and Failures](transactions-failures.md) | Propagation, isolation, timeouts, `SessionProvider`, and when a failure is a value               |
| [Transaction Plans](plans.md)                         | Graphs, create-or-edit, fragments, plans inside a block, and what is checked before it runs      |
| [`dynamic_dto`](dynamic-dto.md)                       | One column holding unrelated shapes, where each row says which class it is                       |
| [Annotation Scanning](scanner.md)                     | `client-scanner`: finding annotated types and registering them, what it reports and logs         |
| [Performance](performance.md)                         | What the layer costs, how the stack lands beside Spring and JDBI, and composite or `dynamic_dto` |

## Logging

The client writes **no log lines of its own**, at any level. Everything that appears while a query built here
runs is the driver's, under the driver's logger names, meaning what it means there, so [the driver's Logging
page](../driver/logging.md) is the whole of it, and there is nothing on this side to turn up.

That is the claim at the top of this page, in the place it is easiest to doubt. A builder that logged the SQL
it assembled would be reporting a second time on a statement the driver already traces in the form the server
actually received. That is the form worth having, [`toSql()`](queries.md#a-query-is-a-value) being there for
the other question. A transaction block that logged its own propagation would be describing a `BEGIN` or a
`SAVEPOINT` that the driver names as it issues it.

The exception is the separate `client-scanner` artifact, which has something to say that happens nowhere else.
See [What a Scan Logs](scanner.md#what-a-scan-logs).

## API Reference

- [API Reference](https://octavius-framework.github.io/octavius-postgresql/): `client`, `client-scanner`
