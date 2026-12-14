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

The client logs nothing of its own. What you see while one of its queries runs comes from
[the driver](../driver/logging.md), and only [`client-scanner`](scanner.md#what-a-scan-logs) has something to add.

## API Reference

- [API Reference](https://octavius-framework.github.io/octavius-postgresql/): `client`, `client-scanner`
