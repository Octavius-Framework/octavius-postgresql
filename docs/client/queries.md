# Queries

*The praetor's edict published the formulae in advance: a fixed core naming the claim, and beside it the clauses a case
might or might not need: an exceptio if the defendant had a defence, a replicatio if the claimant had an answer to it.
The parties did not compose the words. They settled which clauses applied, and the formula was assembled from that.*

The builders here do the assembling. What goes in each clause is SQL, and it is passed through unread.

> The terminal methods (`fetchRows`, `fetchObjects<T>`, `fetchField<T>`, `forEach*`, `executeUpdate`) are the driver's,
> with the driver's names and meanings. They are described in [Queries](../driver/queries.md) there.

Contents:
- [Every Clause Is SQL](#every-clause-is-sql)
- [Clauses That Disappear](#clauses-that-disappear)
- [`QueryFragment`](#queryfragment)
- [A Value, or an Expression](#a-value-or-an-expression)
- [Upserts](#upserts)
- [A Query Is a Value](#a-query-is-a-value)
- [Raw SQL](#raw-sql)
- [Per-Query Converters](#per-query-converters)

## Every Clause Is SQL

```kotlin
val senators = db.select("id", "cognomen", "count(*) OVER () AS total")
    .from("senate s JOIN provinces p ON p.id = s.province_id")
    .where("p.name = @province AND s.rank <> 'RETIRED'")
    .groupBy("s.id, s.cognomen")
    .having("count(*) > 1")
    .orderBy("s.cognomen DESC NULLS LAST")
    .fetchObjects<Senator>("province" to "Gallia")
```

Nothing there is parsed: `from` takes the join and `select` the window function, since both are SQL. The builder adds
the keywords in their order, pairs each column of a write with its `@name`, and leaves out a clause that has nothing to
say. `with(name, query)` and `recursive()` add a CTE to any of them.

### A name that comes from outside

A value goes into an `@name` placeholder and is never part of the statement. Everything else is SQL text, **names**
included: a table, a column, a sort order, the keys of `values(map)` and `setValues(map)`. So a name that arrived in a
request has to be mapped onto ones you wrote:

```kotlin
// The sort key is a name, so it is SQL. Map the ones you allow onto the ones you wrote.
val ordering = when (sortParam) {
    "name" -> "s.cognomen"
    "rank" -> "s.rank_order"
    else   -> "s.id"
}

db.select("*").from("senate").orderBy("$ordering ${if (descending) "DESC" else "ASC"}")
```

Where that cannot be done, as with a table per tenant, `quoteAsPgIdentifier()` quotes the name. It makes it
case-sensitive; see
[Quoting a name that comes from outside](../driver/queries.md#quoting-a-name-that-comes-from-outside):

```kotlin
import io.github.octaviusframework.driver.identifier.quoteAsPgIdentifier

db.select("*").from(tenantTable.quoteAsPgIdentifier()).fetchRows()
```

A quoted column cannot name its own parameter, so `value` and `setValue` refuse one. Name the parameter yourself there,
as in `setExpression(column.quoteAsPgIdentifier(), "@value")`.

### The four builders

| Builder                | Clauses                                                                                                                        | Refused without                 |
|:-----------------------|:-------------------------------------------------------------------------------------------------------------------------------|:--------------------------------|
| `db.select(…)`         | `from`, `fromSubquery`, `where`, `groupBy`, `having`, `window`, `orderBy`, `limit`, `offset`, `page`, `locking`                |                                 |
| `db.insertInto(table)` | `value`, `values`, `valueExpression`, `valueExpressions`, `columns` with `fromSelect`, `overriding`, `onConflict`, `returning` | A column, or `fromSelect`       |
| `db.update(table)`     | `setValue`, `setValues`, `setExpression`, `setExpressions`, `from`, `where`, `returning`                                       | Something to set, and a `where` |
| `db.deleteFrom(table)` | `using`, `where`, `returning`                                                                                                  | A `where`                       |

**An `UPDATE` or a `DELETE` needs a `WHERE`**, so a filter that came out `null` cannot empty a table by accident. The
refusal is an `InvalidOperationException` when the statement renders, which is when a terminal runs or
[a plan is validated](plans.md#checked-before-it-runs). Where emptying it is meant, write it out:

```kotlin
db.rawQuery("DELETE FROM staging_census").executeUpdate()
```

`fromSelect` takes the rows of an `INSERT` from a query, [another builder's `toSql()`](#a-query-is-a-value) included,
and `columns(…)` names their target columns. It does not go together with `values`.

### An object as the row

`values(map)` and `setValues(map)` take the map's keys as the columns, with `@key` beside each, and the same map then
supplies the values. [`toDataMap`](../driver/composites-reflection.md#a-class-as-named-parameters-todatamap) makes that
map from a data class, under the names reflection reads it by, leaving out the keys it is given:

```kotlin
data class Edict(val id: Int? = null, val provinceId: Int, val text: String)

val row = edict.toDataMap("id")                     // {province_id=3, text=…}

val stored = db.insertInto("edicts").values(row).returning("*").fetchObjectStrict<Edict>(row)

db.update("edicts").setValues(row).where("id = @id").executeUpdate(row + ("id" to stored.id))
```

`RETURNING *` reads back into the same class, with the generated `id`. The keys are column names, so the map comes from
a class and never from a request.

## Clauses That Disappear

```kotlin
db.select("id", "cognomen")
    .from("senate")
    .where(filter)          // null or blank: no WHERE at all
    .orderBy(sortColumn)    // null: no ORDER BY
    .limit(pageSize)        // null: no LIMIT
    .fetchObjects<Senator>(params)
```

So a filter assembled at runtime can go straight in, `null` included.

`page(page, size)` is `limit` and `offset` in one, counted from zero, and takes no `null`.
[`toCountQuery()`](#a-query-is-a-value) gives the total to show beside it.

`locking(clause)` is written whole, `FOR` included, since each table of a join can have a lock of its own:

```kotlin
db.select("l.id", "l.strength", "p.levy")
    .from("legions l JOIN provinces p ON p.id = l.province_id")
    .where("p.name = @province")
    .locking("FOR UPDATE OF l FOR SHARE OF p")
    .fetchObjects<Levy>("province" to "Gallia")
```

The legions are about to be changed, so no other transaction may lock or change them. The province is only read: others
may lock it the same way, but not change it. The locks last as long as the transaction, so they are of use only inside
[`db.transaction { }`](transactions-failures.md#propagation).

## `QueryFragment`

A condition and the parameters it names, kept together:

```kotlin
val filters = listOfNotNull(
    request.province?.let { "p.name = @province" withParam ("province" to it) },
    request.minRank?.let { "s.rank >= @rank" withParam ("rank" to it) },
    request.cognomen?.let { "s.cognomen ILIKE @cognomen" withParam ("cognomen" to "%$it%") }
)

val where = filters.join(" AND ")

val senators = db.select("id", "cognomen").from("senate s JOIN provinces p ON p.id = s.province_id")
    .where(where.sql)
    .fetchObjects<Senator>(where.params)
```

`withParam` takes one parameter and `withParams` a map. When `join` puts them together:

- **Empty fragments are dropped.** Where none is left, the result is empty, and `where` leaves itself out.
- **Each fragment is parenthesised**, so `"a = 1 OR b = 2"` joined to `"c = 3"` keeps its meaning. Turn it off with
  `addParenthesis = false` only where every fragment is a single term.
- **Two fragments that give one parameter different values are refused.**

A hand-written query supplies no keyword, so there `join(" AND ", prefix = "WHERE ")` adds it, where anything is left to
join.

## A Value, or an Expression

`value("tribe")` and `setValue("tribe")` pair a column with its `@tribe` placeholder. `valueExpression` and
`setExpression` put SQL there instead, for what is computed where the row is:

```kotlin
db.insertInto("edicts")
    .values(listOf("province_id", "text"))
    .valueExpression("issued_at", "now()")
    .valueExpression("seq", "nextval('edict_seq')")
    .returning("id")
    .fetchFieldStrict<Int>("province_id" to 3, "text" to body)
```

In an `UPDATE` the expression can read the column it is assigning:

```kotlin
db.update("legion_supplies")
    .setExpression("quantity", "quantity - @taken")
    .setValue("last_drawn_at")
    .where("id = @id")
    .executeUpdate("taken" to 1, "last_drawn_at" to now, "id" to supplyId)
```

The subtraction happens in the database, so two of these running at once both count. An expression is SQL text, so a
value from outside goes into a placeholder there too, as `@taken` does.

## Upserts

```kotlin
db.insertInto("census")
    .values(listOf("citizen_id", "tribe", "assessed_at"))
    .onConflict {
        onColumns("citizen_id")
        doUpdate("tribe = excluded.tribe, assessed_at = excluded.assessed_at")
    }
    .executeUpdate("citizen_id" to id, "tribe" to tribe, "assessed_at" to assessedAt)
```

| In the block                        | What it says                                                                                           |
|:------------------------------------|:-------------------------------------------------------------------------------------------------------|
| `onColumns("citizen_id")`           | Conflict on the unique index over those columns; with `where = "revoked_at IS NULL"`, on a partial one |
| `onConstraint("census_citizen_uq")` | Conflict on a named constraint                                                                         |
| `doNothing()`                       | Leave the existing row alone                                                                           |
| `doUpdate(…)`                       | Update it: the `SET` body as it stands, column-to-expression pairs, or a map of them                   |
| `doSelect()`                        | Leave it alone and return it; [PostgreSQL 19](#the-row-that-was-already-there)                         |

An action is required, and refused without one when the query renders. The target can be left out where PostgreSQL
allows it.

`excluded` is the row that could not be inserted, and a `whereCondition` can compare it with the one in the table. Here
a message that arrives late does not overwrite a later one:

```kotlin
.onConflict {
    onColumns("citizen_id")
    doUpdate(
        "tribe = excluded.tribe, assessed_at = excluded.assessed_at",
        whereCondition = "census.assessed_at < excluded.assessed_at"
    )
}
```

`returning("old.tribe AS previous_tribe", "(old.citizen_id IS NULL) AS inserted")` tells what a `doUpdate` overwrote,
and whether it inserted the row instead.

For many rows at once, use one `UNNEST` statement; see [Bulk Writes](../driver/bulk-writes.md#upserts).

### The row that was already there

**A `doNothing` that conflicts returns no row**, so `returning("id")` does not give you the id of the row that is there:
`fetchFieldStrict<Int>()` throws `InvalidOperationException(INCORRECT_RESULT_SIZE)`, and `fetchField<Int?>()` returns
`null`.

`doSelect()` returns the row either way, whether this statement inserted it or it was there before:

```kotlin
val tribeId = db.insertInto("tribes")
    .value("name")
    .onConflict {
        onColumns("name")
        doSelect()
    }
    .returning("id")
    .fetchFieldStrict<Int>("name" to "Cornelia")
```

It needs `returning`, and PostgreSQL 19: 18 refuses the statement with `StatementException(SYNTAX_ERROR)`.
`doSelect(locking = "FOR UPDATE")` also locks the row, for a transaction that goes on to change it.

On PostgreSQL 18, `doUpdate("name = excluded.name")` gives the same id. It is a real write, though: every conflict
rewrites a row that did not change.

With `doUpdate` and `doSelect` alike, a row that a `whereCondition` excludes is missing from the result.

## A Query Is a Value

Nothing is sent until a terminal is called, so a query can be passed around, rendered and copied.

**`toSql()`** renders what it would send. A query carries no parameters, so its `@name` placeholders survive being
embedded, and whoever runs the outer statement binds them:

```kotlin
val recent = db.select("id", "province_id").from("edicts").where("issued_at > @since")

val counts = db.rawQuery(
    """
    WITH recent AS (${recent.toSql()})
    SELECT province_id, count(*) FROM recent GROUP BY province_id
    """
).fetchRows("since" to cutoff)
```

**`copy()`** gives an independent builder with the same clauses and converters, for variants off a shared base:

```kotlin
val base = db.select("id", "cognomen").from("senate")

val active   = base.copy().where("rank <> 'RETIRED'")
val retired  = base.copy().where("rank = 'RETIRED'")
```

**`toCountQuery()`** counts the rows a `select` matches, whatever page it is set to:

```kotlin
val listed = db.select("id", "cognomen").from("senate").where(filter.sql).orderBy("cognomen")

val total    = listed.toCountQuery().fetchFieldStrict<Long>(filter.params)
val senators = listed.page(page, 20).fetchObjects<Senator>(filter.params)
```

It counts the query as a whole, so a grouped one counts its groups. `ORDER BY`, the paging and the locking clause are
left out, and a `LIMIT` that is part of the meaning, a top ten, goes with them. The count is a query of its own from the
moment it is made, so changing `listed` afterwards does not reach it.

The total and the page are two statements, so they can disagree by what was committed in between.
`count(*) OVER () AS total` in the select list takes both from one statement, but a page past the last one then has no
row to carry the total.

## Raw SQL

`db.rawQuery(sql)` has the same terminals, `toSql()` and `copy()`, and can be a plan step. Use it where you would rather
write the statement whole, and for what the four builders do not cover, such as a `CALL`:

```kotlin
// CREATE PROCEDURE province_census(uid int, OUT population int)
val population = db.rawQuery("CALL province_census(@uid, NULL)").fetchFieldStrict<Int>("uid" to 7)
```

`OUT` parameters come back as columns, and take a `NULL` in the call; see
[Functions and procedures](../driver/queries.md#functions-and-procedures).

It alone has `execute()`, for DDL and scripts:

```kotlin
db.rawQuery(
    """
    CREATE TABLE IF NOT EXISTS census (id SERIAL PRIMARY KEY, name TEXT);
    CREATE INDEX IF NOT EXISTS census_name ON census (name)
    """
).execute()
```

`execute()` goes through the Simple Query Protocol, which takes several statements at once and binds nothing: an `@name`
left in the SQL arrives as text. An `INSERT`, `UPDATE` or `DELETE` belongs in `executeUpdate()`. A statement that
returns rows is refused, unless `execute(ignoreRows = true)` says to drop them; see
[the driver's page](../driver/queries.md#execute-takes-a-whole-script).

## Per-Query Converters

`registerResultConverter` and `registerParameterConverter` give one query a converter of its own, asked ahead of the
ones registered for the whole database:

```kotlin
val envelopes = db.select("payload").from("dispatches")
    .registerResultConverter(SealedEnvelopeConverter)
    .where("legion_id = @id")
    .fetchObjects<Envelope>("id" to 7)
```

They can sit anywhere in the chain, and among several the one registered last is asked first. Two are written for you:

- reading `dynamic_dto` payloads under a different `Json`; see
  [Another `Json`, for one query](dynamic-dto.md#for-one-query);
- reading composites as maps, `compositesAsMaps()`; see
  [Reading Them All as Maps](../driver/composites-reflection.md#reading-them-all-as-maps).

## Next

- [Transactions and Failures](transactions-failures.md): what happens around a query that goes wrong
- [Transaction Plans](plans.md): when the sequence of queries is itself data
