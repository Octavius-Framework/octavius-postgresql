# Type System and Mapping

*When Rome took a province its first act was not to impose a template but to write one: a survey of every community in
it, its status and its obligations, drawn up on arrival because nobody back in Rome could have known in advance what was
there. Octavius does the same on its first connection to a database: it reads the catalog rather than assuming it, which
is why a type you created yourself is never an unknown OID.*

Two steps lie between the wire and your class. A **codec** turns PostgreSQL's binary form of one type into a plain
value, an `Int`, a `String`, a `PgComposite`, and the type of the column picks it. A **converter** turns that value
into the class you ask for. A parameter takes the same steps the other way:

```
 read   bytes ──▶ codec ──▶ String, Int, PgComposite… ──▶ converter ──▶ Senator
 write  Senator ──▶ converter ──▶ PgComposite, String… ──▶ codec ──▶ bytes
```

A row is decoded whole when it arrives, and converted only when you call `row.get<T>()`. Most applications write
neither: they [register](#registering-your-own-mappings) their enums and data classes once, at startup.

Contents:
* [Where types come from](#where-types-come-from)
* [Basic codecs](#basic-codecs)
* [One default per Kotlin class](#one-default-per-kotlin-class)
* [Dates, numbers and intervals](#dates-numbers-and-intervals)
* [Base types the driver does not implement](#base-types-the-driver-does-not-implement)
* [Registering your own mappings](#registering-your-own-mappings)
* [How a converter gets chosen](#how-a-converter-gets-chosen)

## Where types come from

The first connection to a database reads its type catalog, in one query: every type there is, your own included, and the
row type of every table. Later connections use what it read. So a type you made in SQL needs nothing registered to be
read. Asked for as `Any`, it comes back like this:

| PostgreSQL type               | Read as `Any`                                                                                              |
|:------------------------------|:-----------------------------------------------------------------------------------------------------------|
| An enum                       | Its label, a `String`                                                                                      |
| A composite, or a table's row | A `Map<String, Any?>`, or any [data class you name](composites-reflection.md#composites-onto-data-classes) |
| `ROW(...)`                    | A [`Map` of its keys and values](composites-reflection.md#pgrecord-anonymous-row)                          |
| An array                      | A `List`                                                                                                   |
| A range or a multirange       | A `Range` or a `MultiRange`                                                                                |
| A domain                      | What the type under it gives                                                                               |

### Keeping the catalog fresh: `reloadTypes()`

A type created after the catalog was read is unknown until it is read again, and a column of one fails with
`TypeException(TYPE_NOT_FOUND)`:

```kotlin
session.createNativeQuery("CREATE TYPE legio_status AS ENUM ('ON_CAMPAIGN', 'IN_GARRISON')").execute()
session.reloadTypes()
```

* `CREATE TABLE` counts too, since a table has a row type.
  [`OctaviusMigrator`](../migrations/quickstart.md#a-migration-that-creates-a-type) reloads by itself at the end
  of a run.
* A reload reaches every session on the database and keeps everything registered. A query already running
  [finishes with the catalog it started with](concurrency.md#what-is-shared-beyond-the-connection).

### Scope: a session handle over global state

> **`session.typeManager` is one session's. What you register through it belongs to the database, in the whole JVM.**

An enum, a class, a converter or a codec registered through one session is there for every other one, open or not yet,
from any pool and under any user, and outlives the session it was registered through. So register once, at startup,
after the DDL that creates the types:

```kotlin
dataSource.getOctaviusSession().use { session ->
    session.typeManager.registerEnum<LegioStatus>()
    session.typeManager.registerAutoComposite<SenatorProfile>()
}
```

Not once per request: a converter registered again is added again, and every lookup has one more to ask. What one query
alone should see is [registered on that query](queries.md#per-query-converters).

A database here is its servers and its name, whatever the user or the rest of the URL says.
[Several servers](initialization.md#one-catalog-for-the-list) in one URL share a catalog. An application that connects
to thousands of databases as it runs, one per tenant, calls `GlobalCatalogStore.removeCatalog(url)` when it closes a
data source. Any other can leave it alone.

### The search path

A type named without a schema is the one PostgreSQL would take in this session, by its `search_path`. The name is looked
up when a parameter goes out, not when you register it. One that is not on the path is refused with
`TypeException(TYPE_NOT_FOUND)`, which names the schemas that have it. Name the schema, or put it on the path of every
session with a [startup parameter](initialization.md#startup-parameters):

```kotlin
session.typeManager.registerEnum<LegioStatus>(schema = "imperium")
"ON_CAMPAIGN".withPgType("legio_status", schema = "imperium")
```

In three places the driver and the server see different things:

* **Temporary types** belong to one session and are not in the catalog. The columns of a temporary table read as any
  others, but its whole row does not. Cast it to a permanent type of the same shape:
  `SELECT ROW(e.*)::imperium.edict FROM edicts e`.
* **After `SET ROLE`**, `$user` in the path still means the user who logged in. Set the path along with the role, in
  plain names.
* **A schema the role may not use** is skipped by the server and not by the driver.

## Basic codecs

| Kotlin                                                                    | Read from                                                                                                                        | A bare value goes out as |
|:--------------------------------------------------------------------------|:---------------------------------------------------------------------------------------------------------------------------------|:-------------------------|
| `String`                                                                  | `text`, `varchar`, `bpchar`, `name`, `"char"`, `json`, `jsonb`, `xml`, `inet`, `cidr`, `macaddr`, `macaddr8`, an untyped literal | `text`                   |
| `Int`                                                                     | `int4`, `oid`                                                                                                                    | `int4`                   |
| `Short`, `Long`                                                           | `int2`, `int8`                                                                                                                   | the same                 |
| `Float`, `Double`                                                         | `float4`, `float8`                                                                                                               | the same                 |
| `java.math.BigDecimal`                                                    | `numeric`                                                                                                                        | `numeric`                |
| `Boolean`                                                                 | `bool`                                                                                                                           | `bool`                   |
| `ByteArray`                                                               | `bytea`                                                                                                                          | `bytea`                  |
| `kotlin.uuid.Uuid`                                                        | `uuid`                                                                                                                           | `uuid`                   |
| `kotlin.time.Instant`                                                     | `timestamptz`                                                                                                                    | `timestamptz`            |
| `kotlinx.datetime.LocalDateTime`, `LocalDate`, `LocalTime`                | `timestamp`, `date`, `time`                                                                                                      | the same                 |
| [`PgInterval`](#intervals)                                                | `interval`                                                                                                                       | `interval`               |
| `PgBits`                                                                  | `bit`, `varbit`                                                                                                                  | `bit`                    |
| `PgPoint`, `PgLine`, `PgLseg`, `PgBox`, `PgPath`, `PgPolygon`, `PgCircle` | `point`, `line`, `lseg`, `box`, `path`, `polygon`, `circle`                                                                      | the same                 |
| `PgLsn`                                                                   | `pg_lsn`                                                                                                                         | `pg_lsn`                 |
| `Unit`                                                                    | `void`, what a function returning nothing gives                                                                                  |                          |

`json` and `jsonb` read as [`JsonElement`](arrays-ranges-json.md#json-and-jsonb) too, and as `String` they are the
document's text.

## One default per Kotlin class

Reading is never in doubt, since the column says what it is. Writing is: a `String` may be meant as `text`, `jsonb` or
`inet`, and a binary value has to be one type before it is sent. So the driver decides, and cannot leave it to the
server as `stringtype=unspecified` does in pgjdbc. It knows the type where:

* you named it, with [`withPgType`](#pgtyped);
* the value sits in something that has one already: an attribute of a composite, an element of a typed array;
* the class is registered, as an enum, a composite or with a converter that
  [names its type](#custom-converters).

Anywhere else a value goes out as the last column of the table says, and PostgreSQL converts it where it does so by
itself: `text` into a `varchar` column, `int4[]` into a `bigint[]` one. It does not turn `text` into `jsonb`, `inet` or
an enum, so a `String` bound for one fails with `StatementException(DATA_TYPE_ERROR)` until you say what it is:

```kotlin
session.createNamedQuery("INSERT INTO senators (dossier) VALUES (@dossier)")
    .executeUpdate("dossier" to jsonString.withPgType("jsonb"))
```

A `null` goes out with no type, and the server works it out from where it stands: the column it goes into, the value it
is compared with. Where nothing there says, the statement fails. An optional filter is the one to watch, since it works
until the filter is empty:

```sql
WHERE $1 IS NULL OR province = $1         -- a null fails: StatementException(AMBIGUOUS_OBJECT)
WHERE $1::text IS NULL OR province = $1   -- fine
```

The first `$1` is the one PostgreSQL goes by, and `IS NULL` says nothing about a type. A cast there does, and so does
`null.withPgType("text")`.

### PgTyped

`withPgType` names the type a value goes out as, by a `PgStandardType` or by the name of any type, a domain included:

```kotlin
emptyList<Int>().withPgType(PgStandardType.INT4_ARRAY)
listOf("ON_CAMPAIGN").withPgType("legio_status", schema = "imperium", isArray = true)
```

You need it for:

* a `String` that is not `text`, as above;
* [an empty list on its own](arrays-ranges-json.md#an-empty-collection-on-its-own-needs-its-type-stated), or one of
  nothing but nulls;
* a `null` the server cannot place, as above, or one passed to
  [an overloaded function](queries.md#functions-and-procedures);
* a range of [a custom type](arrays-ranges-json.md#ranges-and-multiranges) its element class does not settle.

**It is not a cast.** It says what you are sending, so the value has to be of a class that type takes: an `Int` named
`int8` is refused with `MappingException(NO_CONVERTER_FOUND)` before anything is sent. To have the server turn one type
into another, cast in the SQL: `$1::int8`.

## Dates, numbers and intervals

### Infinity and the end of the day

| PostgreSQL                                 | Kotlin                                                       |
|:-------------------------------------------|:-------------------------------------------------------------|
| `infinity`, `-infinity` in a `date`        | `LocalDate.DISTANT_FUTURE`, `LocalDate.DISTANT_PAST`         |
| `infinity`, `-infinity` in a `timestamp`   | `LocalDateTime.DISTANT_FUTURE`, `LocalDateTime.DISTANT_PAST` |
| `infinity`, `-infinity` in a `timestamptz` | `Instant.DISTANT_FUTURE`, `Instant.DISTANT_PAST`             |
| `infinity`, `-infinity` in an `interval`   | `PgInterval.Infinity`, `PgInterval.MinusInfinity`            |
| `24:00:00` in a `time`                     | `LocalTime.MAX`, one nanosecond before midnight              |

The constants on `LocalDate`, `LocalDateTime` and `LocalTime` come from `pg-model`, in
`io.github.octaviusframework.type.datetime`. They go both ways, and compare with `==`.

### `numeric`

`numeric` holds 131072 digits before the decimal point and 16383 after it, fewer than a `BigDecimal` can, and one past
either limit is refused with `CodecException(ENCODING)` before it is sent. The other way round, a `BigDecimal` has no
`NaN` and no infinity, so reading one throws `CodecException(DECODING)`.

Where such values are meant, use `float4` or `float8`, or register [a codec of your own](#custom-codecs) for `numeric`,
with a class that can hold them.

### `BigDecimal` in a Shared Class

A class in `commonMain` cannot name `java.math.BigDecimal`. `pg-model` has
`io.github.octaviusframework.type.BigDecimal` for it: on the JVM it is the same class under another name, and on JS the
decimal's text, since a `Number` there would round it. In JSON, a `jsonb` column or a `dynamic_dto`, it needs a
serializer, and so do the infinities above; see
[What JSON Does Not Carry](../client/dynamic-dto.md#what-json-does-not-carry).

### Intervals

An `interval` keeps months, days and time apart, since neither a month nor a day has one length. It reads as a
`PgInterval`, which is sealed, so the compiler asks what to do about the infinite ones:

```kotlin
when (val term = row.get<PgInterval>("term")) {
    is PgInterval.Finite     -> "${term.months} months, ${term.days} days"
    PgInterval.Infinity      -> "for life"
    PgInterval.MinusInfinity -> "expired before it began"
}
```

| From `PgInterval`         | Gives                                                        | And back                             |
|:--------------------------|:-------------------------------------------------------------|:-------------------------------------|
| `toDateTimePeriod()`      | A `DateTimePeriod`, with everything kept apart               | `period.toPgInterval()`              |
| `toDurationExact()`       | A `Duration`, or an exception where there are months or days | `duration.toPgIntervalExact()`       |
| `toDurationApproximate()` | A `Duration`, with months of 30 days and days of 24 hours    | `duration.toPgIntervalApproximate()` |

The infinite ones convert too, to `Duration.INFINITE` and `-Duration.INFINITE`, or to `DateTimePeriod.INFINITY` and
`DateTimePeriod.MINUS_INFINITY`, which come from `pg-model` like the dates above. A `Duration` can be infinite, and
counts on as such. A `DateTimePeriod` cannot: these two are markers, to compare with `==` and to send back, and adding
one to a date throws.

Days turn up more often than they seem to: `a - b` between two timestamps counts in them, so `toDurationExact()` fails
on any difference of a day or more. A `Duration` is not read or written by itself. An application that wants one
everywhere registers a [converter](#custom-converters) for `PgInterval::class`.

## Base types the driver does not implement

A type that is not in the [table](#basic-codecs), and not built in SQL from ones that are, has no codec. Of PostgreSQL's
own, the ones you may meet are `money`, `timetz`, `tsvector`, `tsquery`, `jsonpath`, `refcursor`, `xid` (a row's
`xmin`), `xid8`, `tid`, the snapshot types and the `reg*` ones (`regclass`, `regproc`…). Of extensions, it is every type
written in C: `citext`, `hstore`, `ltree`, PostGIS's `geometry`, pgvector's `vector`.

Reading or sending one throws `TypeException(MISSING_CODEC)`, inside an array or a composite as well. Two ways on:

* **Cast in SQL**: `SELECT tags::text` to read it, `$1::hstore` with a `String` to write it. Usually enough.
* **[Write a codec](#custom-codecs)** for its binary format.

A few extension types, `seg` and those of `isn` among them, have no binary format at all. The server itself refuses to
send one, with `StatementException(UNDEFINED_OBJECT)`, and only the cast works.

## Registering your own mappings

### Enums

```kotlin
enum class LegioStatus { OnCampaign, InGarrison, Disbanded }

session.typeManager.registerEnum<LegioStatus>()   // legio_status, 'ON_CAMPAIGN'
```

One call is enough for both directions. The type is taken to be the class name in `snake_case`, and its labels
`SNAKE_CASE_UPPER`, unless you say otherwise:

```kotlin
session.typeManager.registerEnum<LegioStatus>(
    "status", schema = "imperium", pgConvention = CaseConvention.SNAKE_CASE_LOWER   // 'on_campaign'
)
```

A label with no constant throws `MappingException(CONVERSION_ERROR)`, and is not passed over.

An enum goes under one type name and a type name with one enum; registering either a second time, in another way, is
refused with `InvalidOperationException(INVALID_ARGUMENT)`. Names are compared as written, so `rank` and
`provincia.rank` can be two enums. A value read as `Any` takes the one registered with its schema first, and then the
one registered without any.

### Composites

```kotlin
data class Address(val city: String, val street: String)

session.typeManager.registerAutoComposite<Address>()
```

Writing a class takes this, and reading it into the class you name does not.
[Composites and Reflective Mapping](composites-reflection.md) is the page about it.

### Custom converters

Write a converter where reflection is not the mapping you want: a column layout you inherited, a value class, JSON read
as a class of yours. This pair keeps a `@Serializable` class in a `jsonb` column:

```kotlin
@Serializable
data class Dossier(val status: String, val province: Int)

class DossierResultConverter : ResultConverter<String, Dossier> {
    override val supportedSourceClass = String::class   // what the codec gives for jsonb

    override fun canConvert(
        sourceClass: KClass<*>, expectedType: KType, sourceType: PgType, context: DeserializationContext
    ) = sourceType.name == "jsonb" && expectedType.classifier == Dossier::class

    override fun convert(
        source: String, expectedType: KType, sourceType: PgType, context: DeserializationContext
    ): Dossier = Json.decodeFromString(source)
}

class DossierParameterConverter : ParameterConverter<Dossier> {
    override val supportedClass = Dossier::class

    override fun convert(source: Dossier, expectedOid: Int, context: SerializationContext): Any =
        Json.encodeToString(source)

    // Without it the String would go out as text, which a jsonb column refuses
    override fun getDefaultTypeName(sourceClass: KClass<*>, context: SerializationContext) =
        QualifiedName("pg_catalog", "jsonb")
}

session.typeManager.registerResultConverter(DossierResultConverter())
session.typeManager.registerParameterConverter(DossierParameterConverter())
```

**`canConvert` has to check both types.** A converter is offered every value its codec's class has, `String` here, and
each half alone takes too much:

* **The PostgreSQL type alone** takes every `jsonb` in the database, whatever it was asked for as, so
  `row.get<JsonObject>()` anywhere fails with `MappingException(CONVERSION_ERROR)`.
* **The Kotlin type alone** takes a `text` column that happens to hold JSON, and nothing says so.

**A result converter never sees a domain.** A value of one, in a column, an array or a composite, comes with the type
under it, so a `canConvert` looking for the domain's name never matches. A parameter converter does see it: where the
value goes out as a domain, `expectedOid` is the domain's.

For a composite, [the pair](composites-reflection.md#writing-the-converters-by-hand) is a little different.

### Custom codecs

A codec is for the bytes themselves: a type the driver [does not implement](#base-types-the-driver-does-not-implement),
or one you want read into another class. PostgreSQL's numbers are big-endian, and `getIntBE`, `getDoubleBE` and the
rest, in `io.github.octaviusframework.driver.io`, read them:

```kotlin
data class Clipeus(val x: Double, val y: Double, val radius: Double)

class ClipeusCodec : TypeCodec<Clipeus> {
    override val pgTypeName = "circle"
    override val kotlinClass = Clipeus::class
    override val isDefaultForKotlinType = true   // a Clipeus parameter goes out as a circle

    override fun fromBinary(data: ByteArray, offset: Int, length: Int) =
        Clipeus(data.getDoubleBE(offset), data.getDoubleBE(offset + 8), data.getDoubleBE(offset + 16))

    override fun toBinary(value: Clipeus, writer: PgByteWriter) {
        writer.writeDouble(value.x)
        writer.writeDouble(value.y)
        writer.writeDouble(value.radius)
    }
}

session.typeManager.registerCodec(ClipeusCodec())
```

> [!WARNING]
> **The array holds the whole row, and the next row may be read into the same one.** Read `length` bytes from `offset`,
> and copy whatever you keep.

With no `pgSchema`, a codec takes every type of that name, also one created later, once the catalog is read again. With
one, the type has to exist when you register it.

#### A container from an extension

You almost certainly do not need this. It is for one case: an extension that brings a container of its own, a type whose
values hold values of other types, as a composite does. Arrays, composites, ranges and multiranges have their codecs
already, over your own types too, and a type whose bytes the codec can read by itself takes one registered as above.

The codec of such a container is registered by how it is made, and it is given a `CodecScope` to read and write the
values inside through:

```kotlin
class CistaCodec(private val scope: CodecScope) : TypeCodec<Cista> {
    override fun fromBinary(data: ByteArray, offset: Int, length: Int): Cista {
        // where the OID, the offset and the length of each value inside are known
        val value = scope.decode(oid, data, valueOffset, valueLength)
        // ...
    }

    override fun toBinary(value: Cista, writer: PgByteWriter) {
        // ...
        scope.encode(oid, inside, writer)
    }
    // ...
}

session.typeManager.registerCodec { scope -> CistaCodec(scope) }
```

* **The driver makes the codec again whenever its catalog changes**, so keep nothing in it that has to last. A query
  already running reads the values inside with the catalog it started with, like everything else in its rows.
* **A `NULL` inside has no bytes to decode**, so look for it, a length of `-1` in a composite, before you call
  `decode`.
* **`scope` works in `fromBinary` and `toBinary`.** While the codec is being made there are no codecs in it yet, and
  using it throws `InvalidOperationException(INVALID_ARGUMENT)`.
* **Let the class it reads into implement `PgContainer`**, with the OID of the type itself, and a value you read goes
  back as that type without `withPgType`. `scope.codecs.getOidForCodec(this)` is that OID for a codec with a
  `pgSchema`.

## How a converter gets chosen

The newest registration is asked first, and the first to say yes in `canConvert` gets the value. Those registered on the
query come before all the others. That is also the way to replace something built in: register your own after it. With a
codec it is the same, by type.

A result converter is asked only about values of its `supportedSourceClass`, or of any class below it if it is sealed.
One registered for `Any::class` is asked about every value that all the others declined, in every query, so name the
class you handle. In `canConvert`, compare the PostgreSQL type first: it is the cheaper half.
