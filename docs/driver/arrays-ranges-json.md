# Arrays, Ranges and JSON

*Three records gave the Roman archivist more trouble than the rest: the bundle of tablets that had to keep its order,
the boundary stone that had to declare whether the line itself belonged to the field, and the letter whose contents no
register could have anticipated. Arrays, ranges and JSON are those same three, and this page is about what each of them
looks like at the call site.*

How a value gets from a column to a class is in [Type System](type-system.md), and composites have
[a page of their own](composites-reflection.md).

Contents:
* [Arrays](#arrays)
* [Ranges and multiranges](#ranges-and-multiranges)
* [JSON and JSONB](#json-and-jsonb)

## Arrays

### Reading

Ask for a collection, and for nullable elements where the array may hold a `NULL`:

```kotlin
val row = session.createNativeQuery("SELECT ARRAY[1, NULL, 3] AS legions").fetchRowStrict()

val legions: List<Int?> = row.get("legions")   // [1, null, 3]
val wrong: List<Int> = row.get("legions")      // MappingException(REQUIRED_ATTRIBUTE_MISSING), path [1]
```

`List`, `Collection`, `Iterable` and `ArrayList` will do, and so will `Set`, `HashSet` and `LinkedHashSet`, which drop
the duplicates. `Array<T>` and the primitive arrays, `IntArray` and the rest, do too. A collection that has to be built
in a way of its own, a `LinkedList` or a `TreeSet`, does not.

An element can be whatever a column can: an enum you registered, or a data class with nothing registered at all.

### Multidimensional arrays

Nested collections are the dimensions, both ways:

```kotlin
val grid: List<List<Int>> = session.createNativeQuery("SELECT ARRAY[[1,2,3],[4,5,6]]").fetchField()

session.createNativeQuery("SELECT $1").fetchField<List<List<Int>>>(listOf(listOf(1, 2), listOf(3, 4)))
```

A `List<IntArray>` does for two dimensions as well. A `List<ByteArray>` does not: a `ByteArray` is one `bytea`, so the
list is a `bytea[]`.

Nothing is flattened. A `List<Int>` asked of two dimensions fails with `MappingException`, and so do inner lists of
different lengths on the way out, since PostgreSQL's arrays are rectangular.

### Writing

A collection goes out as an array of what its first non-null element goes out as: a `List<Int>` as `int4[]`, a
`List<String>` as `text[]`.

```kotlin
session.createNativeQuery("INSERT INTO provinces (id, legion_ids) VALUES ($1, $2)")
    .executeUpdate(7, listOf(9, 10, 13))
```

PostgreSQL widens it where the column is a `bigint[]`. Where it does not convert by itself, [cast in the
SQL](bulk-writes.md#when-a-cast-earns-its-place).

A list is also how you write an `IN` clause, as [`= ANY($1)`](bulk-writes.md#deleting-and-the-in-clause), and how you
insert [many rows in one statement](bulk-writes.md), with `UNNEST`.

### An empty collection on its own needs its type stated

With no element to go by, the driver goes by whatever declares one: the attribute of the
[composite it sits in](composites-reflection.md#writing-a-whole-object-as-one-parameter), the property
[`toDataMap`](composites-reflection.md#a-class-as-named-parameters-todatamap) read it from, the `T` of an `Array<T>`.
An `emptyList()` passed on its own has none of these, and neither has a list of nothing but nulls. Both are refused with
`TypeException(TYPE_NOT_FOUND)`, so say what the list is:

```kotlin
import io.github.octaviusframework.driver.type.PgStandardType
import io.github.octaviusframework.driver.type.withPgType

emptyList<Int>().withPgType(PgStandardType.INT4_ARRAY)
emptyList<LegioStatus>().withPgType("legio_status", isArray = true)
```

Or return early, where an empty list means there is nothing to do.

### `PgArray`

Where PostgreSQL's own shape matters, a lower bound other than 1 for one, `row.get<PgArray>("legions")` has the
`dimensions`. Its `elements` are one flat list, as the codec left them: an enum is still a `String`, a composite a
`PgComposite`.

## Ranges and multiranges

A range reads and writes as the driver's `Range<T>`, and a multirange as `MultiRange<T>`, from
`io.github.octaviusframework.driver.type.range`. Kotlin's `ClosedRange` has no exclusive bound, no infinite one and no
empty range.

```kotlin
val term: Range<Int> = session.createNativeQuery("SELECT '[10,20)'::int4range").fetchField()

term.lowerBound         // 10
term.isUpperInclusive   // false
term.isUpperInfinite    // false
term.isEmpty            // false
```

```kotlin
rangeOf(lowerBound = 5, upperBound = 15)                            // [5,15)
rangeOf(lowerBound = 5, upperBound = 15, isUpperInclusive = true)   // [5,15]
rangeOf(lowerBound = 5)                                             // [5,), no upper bound
Range.empty<Int>()

multiRangeOf(rangeOf(1, 5), rangeOf(lowerBound = 10))               // ranges, sorted and merged by the server
```

> [!IMPORTANT]
> **What you read back may not be what you wrote.** PostgreSQL keeps ranges of `int4`, `int8` and `date` in one form,
> with the lower bound in and the upper one out, so `[5,15]` comes back as `[5,16)` and `(10,)` as `[11,)`. They are the
> same numbers, but not equal as objects. Ranges of the other built-in types stay as written.

### Which range type it goes out as

The built-in one over the class of its bounds, `int4range` for an `Int`. A `CREATE TYPE ... AS RANGE` of your own is
found by itself only over a subtype that has none built in, such as `text` or a composite, and only if it is the one
such type. Two of them are refused with `TypeException(TYPE_NOT_FOUND)`, naming both. In any other case, name it:

```kotlin
// CREATE TYPE tenure_range AS RANGE (subtype = int4)
session.createNativeQuery("INSERT INTO magistracies (tenure) VALUES ($1)")
    .executeUpdate(rangeOf(5, 15).withPgType("tenure_range"))
```

A multirange is named by its own type, `tenure_multirange`. Reading needs none of this, since the column says what it
is.

## JSON and JSONB

Both read as [kotlinx.serialization](https://github.com/Kotlin/kotlinx.serialization) elements, which come with the
driver:

```kotlin
val data: JsonObject = session.createNativeQuery("SELECT data FROM dossiers WHERE id = $1").fetchField(1)
val status = data["status"]?.jsonPrimitive?.content
```

`JsonArray` and `JsonPrimitive` are there to ask for too, and `JsonElement` where the document may be any of them. Asked
for one kind and holding another, a column fails with `MappingException(CONVERSION_ERROR)`. A `String` has the text as
it stands. JSON in a `text` column needs `::jsonb` in the SQL to be read as an element.

An element goes out as `jsonb`, with nothing declared:

```kotlin
val dossier = buildJsonObject {
    put("status", "active")
    put("province", 7)
}

session.createNamedQuery("INSERT INTO dossiers (id, data) VALUES (@id, @data)")
    .executeUpdate("id" to 1, "data" to dossier)
```

PostgreSQL turns it into `json` for a column of that type, but `jsonb` has lost the order of the keys by then. Where it
matters, send `dossier.withPgType(PgStandardType.JSON)`.

> [!WARNING]
> **A `String` of JSON is not JSON to PostgreSQL.** It goes out as `text`, which a `jsonb` column refuses with
> `StatementException(DATA_TYPE_ERROR)`. Say what it is: `"""{"status":"active"}""".withPgType("jsonb")`.

### Your own DTOs

Where a `@Serializable` class is stored in a place or two, do it there:

```kotlin
session.createNativeQuery("INSERT INTO dossiers (id, data) VALUES ($1, $2)")
    .executeUpdate(1, Json.encodeToString(dossier).withPgType("jsonb"))

val loaded = Json.decodeFromString<Dossier>(row.get<String>("data"))
```

Where it is everywhere, [register a pair of converters](type-system.md#custom-converters) and pass the class itself.

Either way the `Json` is yours, and a `BigDecimal` or an infinite date needs a serializer it does not have by default:
mark the property `@Contextual` and build the `Json` with `octaviusSerializersModule`; see
[What JSON Does Not Carry](../client/dynamic-dto.md#what-json-does-not-carry).
