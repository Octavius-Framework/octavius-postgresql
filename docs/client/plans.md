# Transaction Plans

*A Roman will was written to be carried out by somebody who was not in the room when it was written. The
clauses were read in order, and a later one leaned on an earlier one having taken effect: an heir had to accept
before the legacies charged on him meant anything. The testator did not execute it. He wrote down what was to
happen, and handed that over.*

A plan holds the statements of one operation before any of them runs: a record, the rows under it, the key that goes
from one to the others and does not exist yet. Then it runs them in one transaction. It does the job of an ORM's unit of
work, except that [you write the statements](../../DESIGN_PHILOSOPHY.md#the-orm-tax) and they run in your order.

When the code that decides what to write also runs it, a [`transaction { }`](transactions-failures.md) block is simpler,
and it can read first and decide based on what it read. A plan is for when deciding and running happen in different
places:

- **The code that builds it needs no client**, no session and no transaction. It only has to know the tables.
- **It is a value.** It can be [handed back and merged with another](#returning-a-fragment),
  [described](#reading-one-that-went-wrong) and [run again](#running-one-twice).
- **It is settled before it starts.** A malformed one is [refused before its first statement](#checked-before-it-runs).

In return, nothing is decided while it runs. A step can use what an earlier one produced, but whether it runs at all
is known from the start. A block and a plan also work together: the block reads and locks, and a plan
[run inside it](#inside-a-block) writes.

Contents:
- [Writing a Graph](#writing-a-graph)
- [Creating or Editing](#creating-or-editing)
- [Returning a Fragment](#returning-a-fragment)
- [Inside a Block](#inside-a-block)
- [Using What a Step Produced](#using-what-a-step-produced)
- [Checked Before It Runs](#checked-before-it-runs)
- [Reading One That Went Wrong](#reading-one-that-went-wrong)
- [Running One Twice](#running-one-twice)

## Writing a Graph

```kotlin
fun planEdict(draft: EdictDraft): Pair<TransactionPlan, StepHandle<Int>> = with(TransactionPlan()) {
    val edictId = insertInto("edicts").values(listOf("title", "tribute")).returning("id")
        .asStep().fetchFieldStrict<Int>("title" to draft.title, "tribute" to draft.tribute)

    if (draft.levy.isNotEmpty()) {
        rawQuery(
            """
            INSERT INTO edict_items (edict_id, province, amount)
            SELECT @edict_id, u.province, u.amount
            FROM UNNEST(@provinces, @amounts) AS u(province, amount)
            """
        ).asStep().executeUpdate(
            "edict_id" to edictId,
            "provinces" to draft.levy.map { it.province },
            "amounts" to draft.levy.map { it.amount }
        )
    }

    this to edictId
}

val (plan, edictId) = planEdict(draft)
val id = db.executeTransactionPlan(plan)[edictId]
```

With the plan as the receiver, `insertInto`, `select`, `update`, `deleteFrom` and `rawQuery` start its queries.
`asStep()` makes one a step, and the terminal after it adds the step to the plan and returns its handle. The step
keeps a copy of the query and of its parameters, so a builder changed afterwards, to make another step from it, leaves
the first as it was.
`edictId` stands for the id the edict will have, and any step that comes later binds it as it is.

**Two steps, however many items.** The rows go in as one statement, with
[an array per column](../driver/bulk-writes.md#inserting). Keep a loop for what cannot share a statement, such as
several parents whose children each need their own key. The `if` is there because
[an empty list has no element type to be sent with](../driver/bulk-writes.md#empty-batches-need-a-type), and a step
with nothing to do can simply be left out.

A step ends in a `fetch*` or in `executeUpdate`. There is no `forEach*`, since a plan keeps every result, and no
`execute()`, which takes no parameters. A plan's query runs only as a step: without `asStep()`, its terminals throw
`InvalidOperationException`.

## Creating or Editing

A save that may create a record or edit one has an id in one case and none yet in the other. A `TransactionValue` is
either: `toTransactionValue()` wraps an id that already exists, the insert's handle stands for the id it will return,
and the steps after it need not know which they got.

```kotlin
fun planSave(edict: Edict): TransactionPlan = TransactionPlan().apply {
    val row = mapOf("title" to edict.title, "tribute" to edict.tribute)

    val edictId: TransactionValue<Int> = when (val id = edict.id) {
        null -> insertInto("edicts").values(row).returning("id")
            .asStep().fetchFieldStrict<Int>(row)

        else -> {
            update("edicts").setValues(row).where("id = @id")
                .asStep().executeUpdate(row + ("id" to id))
            id.toTransactionValue()
        }
    }

    deleteFrom("edict_seals").where("edict_id = @edict_id").asStep().executeUpdate("edict_id" to edictId)
    if (edict.sealedBy != null) {
        insertInto("edict_seals").values(listOf("edict_id", "sealed_by"))
            .asStep().executeUpdate("edict_id" to edictId, "sealed_by" to edict.sealedBy)
    }
}
```

## Returning a Fragment

A function that knows some of the tables can hand back its part, and the caller puts the parts together. What a fragment
needs from another comes in as a `TransactionValue`:

```kotlin
fun planAudit(entityId: TransactionValue<Int>, summary: String): TransactionPlan =
    TransactionPlan().apply {
        insertInto("audit").values(listOf("entity_id", "summary"))
            .asStep().executeUpdate("entity_id" to entityId, "summary" to summary)
    }

val (edictPlan, edictId) = planEdict(draft)
edictPlan.addPlan(planAudit(edictId, "edict issued"))

val id = db.executeTransactionPlan(edictPlan)[edictId]
```

`addPlan` appends the other plan's steps after the ones already there, and handles of both go on working. The plan
merged in stays as it was, and can be run or merged elsewhere.

- **The fragment that produces a value goes ahead of the one that uses it.** The other way round is refused when the
  plan is run, before its first step runs.
- **The same plan cannot be merged in twice**, not even through two others that both hold it.

A helper can also take the plan as a parameter and add its steps inside `plan.apply { }`.

## Inside a Block

Run inside a block, a plan joins its transaction, so the block can lock what it read before the plan writes:

```kotlin
fun answer(petitionId: Int, draft: EdictDraft): Int = db.transaction {
    val status = select("status").from("petitions").where("id = @id").locking("FOR UPDATE")
        .fetchFieldStrict<String>("id" to petitionId)
    if (status != "OPEN") throw PetitionClosedException(petitionId)

    val (edictPlan, edictId) = planEdict(draft)
    val id = executeTransactionPlan(edictPlan)[edictId]

    rawQuery("UPDATE petitions SET status = 'ANSWERED', edict_id = @edict WHERE id = @id")
        .executeUpdate("edict" to id, "id" to petitionId)
    id
}
```

`executeTransactionPlan` takes a [propagation](transactions-failures.md#propagation), as `transaction` does:

| Propagation    | A plan run inside a block                                                                     |
|:---------------|:----------------------------------------------------------------------------------------------|
| `REQUIRED`     | Joins the block's transaction. The default.                                                   |
| `NESTED`       | Runs in a savepoint. Its failure rolls the plan back, and the block can catch it and go on.   |
| `REQUIRES_NEW` | Runs and commits on a session of its own, where the block's uncommitted rows are not visible. |

**A plan that joined the block's transaction has no transaction or savepoint of its own**, so do not catch its failure
inside the block. If the server refused a step, the transaction is lost, and the block's commit fails with
`COMMIT_OF_FAILED_TRANSACTION`. If a step failed without the server refusing it, in a `map` or in a strict fetch that
found no row, the steps before it remain in effect, and the block commits them. A block that has to outlive its plan
takes `NESTED`.

Isolation, read-only, the timeouts and a snapshot apply only to a transaction the plan opens itself; see
[Isolation, Read-Only, Timeouts and a Snapshot](transactions-failures.md#isolation-read-only-timeouts-and-a-snapshot).

## Using What a Step Produced

A handle stands for its step's whole result, as the terminal gives it; `map { }` takes a part of it once it is there:

```kotlin
"edict_id" to edict.map { it.get<Int>("id") }                             // a column of a fetchRowStrict
"names"    to items.map { rows -> rows.map { it.get<String>("name") } }   // of every row: an array
"summary"  to items.map { "granted to ${it.size} provinces" }
```

A result can be bound as it is wherever a parameter of its class could be: a field, a list of fields, the count of an
`executeUpdate`, a [registered](../driver/composites-reflection.md#composites-onto-data-classes) class. A `Row` and a
`Map` cannot, and that is what `map { }` is for. A `fetchRow` that found nothing binds as `NULL`.

What your function throws comes as a `MappingException` that says where in the plan it was. An `OctaviusException`, such
as a `row.get` of a column that is not there, is thrown as it is, with its place in the plan added to its `path`:

```
Details: Step 1 of the plan, parameter 'amount': map #2 over step 0.map(#1) threw
         NumberFormatException: For input string: "Gallia"
```

### A map as the parameters

`spread()` turns a map into parameters of its own, one for each key:

```kotlin
val original = select("title", "tribute", "province").from("edicts").where("id = @id")
    .asStep().fetchObjectStrict<Map<String, Any?>>("id" to id)

insertInto("edict_archive").values(listOf("title", "tribute", "province"))
    .asStep().executeUpdate("row" to original.spread())   // @title, @tribute, @province
```

The name `"row"` is there only because the pair needs one, and is not bound itself. Where an entry and another parameter
share a name, the one written later wins, as in `map + map`.

To leave an entry out or add one, do it in a `map { }` first. Nothing can follow `spread()`:

```kotlin
"row" to original.map { it - "tribute" + ("archived_by" to "Cicero") }.spread()
```

## Checked Before It Runs

Before its transaction opens, the whole plan is checked:

- **Every step's SQL is rendered**, so an `UPDATE` without its `WHERE` is refused with the number of its step, before
  any step has run.
- **Every handle has to name a step ahead of the one using it.** A handle from a plan that was never merged in refers
  to no step of this plan, and is refused.

## Reading One That Went Wrong

A failure names its step on the `PATH:` line, and `describe()` says which one that is:

```
MESSAGE: CONSTRAINT_VIOLATION_EXCEPTION:UNIQUE_CONSTRAINT_VIOLATION
Details: Key (title)=(De Tributis) already exists.
PATH: step 0
```

```
TransactionPlan, 2 steps

step 0
  INSERT INTO edicts (title, tribute)
  VALUES (@title, @tribute)
  RETURNING id
  @title   <- literal
  @tribute <- literal

step 1
  INSERT INTO edict_items (edict_id, province, amount)
  SELECT @edict_id, u.province, u.amount
  FROM UNNEST(@provinces, @amounts) AS u(province, amount)
  @edict_id  <- step 0
  @provinces <- literal
  @amounts   <- literal
```

The parameters' values are not in it, so it can go into a log. The values a failed step ran with are on the exception's
`queryContext`. The number is the step's place in the plan that ran, so a step merged into another plan has a different
number there.

## Running One Twice

Running a plan does not consume it, so a retry is a loop:

```kotlin
repeat(3) { attempt ->
    try {
        return db.executeTransactionPlan(plan)
    } catch (e: ConcurrencyException) {
        if (attempt == 2) throw e
    }
}
```

Put the loop around whatever opened the transaction: for a plan [inside a block](#inside-a-block), around the block
and not the plan; see [Retrying concurrency failures](../driver/exceptions.md#retrying-concurrency-failures).

## Next

- [Transactions and Failures](transactions-failures.md): the propagation and timeout arguments a plan takes
- [Bulk Writes](../driver/bulk-writes.md): many rows written as one statement
- [Queries](queries.md): the builders a plan's steps are written with
