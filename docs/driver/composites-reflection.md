# Composites and Reflective Mapping

*A Roman muster took the roll by name. The clerk called, the man answered, and where he happened to be standing in the
line changed nothing. What the clerk could not do was work out from the answers which legion he was standing in front
of — that had to be written at the head of the tablet before the first name was read. Reflective mapping here works the
same way: attributes and properties find each other by name, in any order, and the one thing the driver cannot infer is
which PostgreSQL type your class is meant to be.*

The machinery behind it — which converter is chosen, what the registry does — is in [Type System](type-system.md).

Contents:
* [Reading needs a class, writing needs a type](#reading-needs-a-class-writing-needs-a-type)
* [Rows onto data classes](#rows-onto-data-classes)
* [Composites onto data classes](#composites-onto-data-classes)
* [Writing a whole object as one parameter](#writing-a-whole-object-as-one-parameter)
* [What reflection reads, and what it ignores](#what-reflection-reads-and-what-it-ignores)
* [When a value is missing](#when-a-value-is-missing)
* [Reading them all as maps](#reading-them-all-as-maps)
* [Writing the converters by hand](#writing-the-converters-by-hand)
* [The raw forms: `PgComposite` and `PgRecord`](#the-raw-forms-pgcomposite-and-pgrecord)
* [A class as named parameters: `toDataMap`](#a-class-as-named-parameters-todatamap)
* [Practical rules and gotchas](#practical-rules-and-gotchas)

## Reading needs a class, writing needs a type

Three converters read reflectively, and none of them needs anything registered. The class asked for says what to build,
and the source supplies the names:

| Source                          | Converter                      | Names from     | Reached by                      |
|:--------------------------------|:-------------------------------|:---------------|:--------------------------------|
| a whole result `Row`            | `ReflectionRowConverter`       | the columns    | `fetchObjects<T>()` and its kin |
| a `PgComposite` in one value    | `ReflectionCompositeConverter` | the attributes | `row.get<T>(...)` on that value |
| a `PgRecord` of keys and values | `ReflectionRecordConverter`    | the keys       | `row.get<T>(...)` on that value |

What a class does not say is which PostgreSQL type it is. `registerAutoComposite` carries that, and two directions
need it: writing the class, where the parameter has to go out declared as some type, and reading a composite as
`Any`, where nothing on this side names a class:

```kotlin
data class Address(val city: String, val street: String)

// Fine, with nothing registered
session.createNativeQuery("SELECT city, street FROM senators").fetchObjects<Address>()
session.createNativeQuery("SELECT residence FROM senators").fetchRowStrict().get<Address>("residence")

// MappingException(NO_CONVERTER_FOUND), until Address is registered
session.createNativeQuery("UPDATE senators SET residence = $1").executeUpdate(Address("Roma", "Via Sacra"))
```

## Rows onto data classes

Ask for the class and the row is built from the column names:

```kotlin
data class Senator(
    val id: Int,
    val cognomen: String,
    val provinceId: Int?          // -> province_id
)

val senators: List<Senator> = session
    .createNativeQuery("SELECT id, cognomen, province_id FROM senators")
    .fetchObjects()
```

Property names are converted `camelCase` → `snake_case` to find their column, `@PgName` overrides an individual one, and
column order is irrelevant. Nothing has to be registered, and the class needs no annotation, interface or superclass.

## Composites onto data classes

```kotlin
data class Address(val city: String, val street: String)

data class SenatorProfile(
    val fullName: String,                     // -> full_name
    @PgName("cognomen_officiale")
    val cognomen: String,                     // -> cognomen_officiale
    val residence: Address?                   // nested composite, mapped recursively
)

session.typeManager.registerAutoComposite<Address>()
session.typeManager.registerAutoComposite<SenatorProfile>("senator_profile", schema = "imperium")
```

The type name defaults to the class name in `snake_case`, and `schema` pins it. Reading the composite into a class
asked for by name needs none of this: registration is what turns the class back into the composite on the way out,
and what the composite becomes when it is read as `Any`. Nothing is resolved against the catalog at registration
time, so the order of `registerAutoComposite` and `reloadTypes()` does not matter; the type only has to exist by the
time a query uses it. Registration is global for the database, so do it once at startup — see
[Scope](type-system.md#scope-a-session-handle-over-global-state).

A type name is registered for one class and a class under one type name. A second class under a taken name, or a
registered class under another name, is refused with `InvalidOperationException(INVALID_ARGUMENT)`; the same class under
the same name again changes nothing.

Names are compared as written, so `address` and `provincia.address` are two, and each can have a class of its own. Read
as `Any`, a composite becomes the class registered under its schema-qualified name, and failing that the one registered
under the bare name — so one schema, a tenant's say, can map its type onto a class of its own while every other falls
back to the shared one.

### What you can ask a composite column for

Registration changes one row of what a composite value can become:

| `row.get<...>("residence")` | Registered     | Not registered |
|:----------------------------|:---------------|:---------------|
| `Address`                   | `Address`      | `Address`      |
| `Map<String, Any?>`         | the attributes | the attributes |
| `PgComposite`               | the raw value  | the raw value  |
| `Any`                       | `Address`      | `PgComposite`  |

The `Any` row is how a composite nested inside a `Map<String, Any?>`, a `ROW(...)` read as a map among them, comes out
as your own type rather than a container. A hand-written converter can cover every row of this table too — see
[Claim `Any` as well as the class](#claim-any-as-well-as-the-class).

The `Map` row is keyed by attribute name, so its key type is `String`, or `Any`. Any other key type, `Map<Int, Any?>`
say, fails with `MappingException(CONVERSION_ERROR)`. Only a [`ROW(...)`](#pgrecord--anonymous-row) converts its keys.

The table is what one column answers. To move the whole column — and everything under it — to the `Map` row for one
query, without touching what the class is registered as anywhere else, see
[Reading them all as maps](#reading-them-all-as-maps).

### A table's row, with its children

A table's row type is a composite of its columns, so `d` in `FROM dispatches d` reads into a class like any other
composite, and `ARRAY(SELECT d …)` into a list of them, with nothing registered:

```kotlin
data class Dispatch(val id: Int, val campaignId: Int, val content: String, val campaign: Campaign? = null)
data class Campaign(val id: Int, val name: String, val dispatches: List<Dispatch> = emptyList())

// Each campaign with its dispatches
session.createNativeQuery(
    """
    SELECT c.*, ARRAY(SELECT d FROM dispatches d WHERE d.campaign_id = c.id ORDER BY d.id) AS dispatches
    FROM campaigns c
    """
).fetchObjects<Campaign>()

// Each dispatch with its campaign
session.createNativeQuery("SELECT d.*, c AS campaign FROM dispatches d JOIN campaigns c ON c.id = d.campaign_id")
    .fetchObjects<Dispatch>()
```

A property the query has no column or attribute for takes its default, so one pair of classes reads both ways: the
dispatches inside a campaign have no `campaign`, and a campaign beside a dispatch has no `dispatches` — see
[When a value is missing](#when-a-value-is-missing). Where the children should carry only some columns, or columns
from several tables, a [`ROW(...)` of keys and values](#pgrecord--anonymous-row) names them instead.

### Registration is per class, not per graph

Every data class a write reaches needs its own registration, including ones that only ever appear as an attribute of
another:

```kotlin
data class Tribute(val amount: Int, val currency: String)
data class Assessment(val label: String, val payload: Tribute)

session.typeManager.registerAutoComposite<Assessment>()
// Tribute NOT registered

// Reading:  fine, Tribute being the class of the payload property
// Writing:  MappingException(NO_CONVERTER_FOUND), path = payload
```

The `path` names the offending attribute — the fastest way to find the class you forgot. Passed on its own or in a
list, the class has no attribute to name; it fails with the same `NO_CONVERTER_FOUND`, and the details name the class.

## Writing a whole object as one parameter

A registered data class *is* a composite value, so it can go into an `INSERT` as a single parameter, be expanded
server-side with `(...).*`, and come back through `RETURNING *` as the same class with the generated key filled in:

```kotlin
data class Senator(val id: Int, val cognomen: String, val tags: List<String>)

session.typeManager.registerAutoComposite<Senator>("senators")   // the table's own row type

val saved: Senator = session.createNamedQuery(
    "INSERT INTO senators OVERRIDING USER VALUE SELECT (@row).* RETURNING *"
).fetchObjectStrict("row" to Senator(0, "Cicero", listOf("consul")))
// Senator(id = 1, cognomen = Cicero, tags = [consul])
```

One round trip, one parameter, no column-by-column plumbing, and the object handed back is the row that was written.

`OVERRIDING USER VALUE` is what makes the key column ignore whatever the object carried and take its sequence value
instead. The `0` above is a placeholder and nothing more — `9999` is discarded just the same. Coming back, `RETURNING *`
is read by the ordinary reflective row mapper, which needs no registration of its own; the registration is what the
*parameter* side uses.

### Nested values take their OID from the catalog

Tidiness is the obvious half. The half worth the section is that an **empty collection inside the object needs no
`withPgType`**:

```kotlin
// Column by column: MappingException(CONVERSION_ERROR), caused by TypeException(TYPE_NOT_FOUND)
session.createNamedQuery("INSERT INTO senators (cognomen, tags) VALUES (@c, @t)")
    .executeUpdate("c" to "Brutus", "t" to emptyList<String>())

// As a whole object: fine, and the array reads back as []
session.createNamedQuery("INSERT INTO senators OVERRIDING USER VALUE SELECT (@row).* RETURNING *")
    .fetchObjectStrict<Senator>("row" to Senator(0, "Brutus", emptyList()))
```

A bare `emptyList()` has to have its element type guessed from a first element that is not there, which is why it
fails — see
[An empty collection on its own needs its type stated](arrays-ranges-json.md#an-empty-collection-on-its-own-needs-its-type-stated).
Inside a composite there is nothing to guess: the attribute's OID comes from the enclosing type's catalog definition, so
the inference never runs. That holds for every nested value, and it is
[the by-OID branch](type-system.md#one-default-per-kotlin-class) of parameter serialization doing the work.

### The key column decides which form you can use

`SELECT (@row).*` sends every attribute, key included, so the key has to be neutralized server-side — which is what
`OVERRIDING USER VALUE` does, and it works for identity columns **only**. Against a `serial` key it is silently a no-op:
the placeholder is stored as written, the first call succeeds and reports `id = 0`, and the second fails with
`ConstraintViolationException(UNIQUE_CONSTRAINT_VIOLATION)` naming `(id)=(0)` — one row later than its cause.

Naming the fields leaves the key out of the statement instead, which works whatever kind of key it is:

```kotlin
session.createNamedQuery(
    "INSERT INTO senators (cognomen, tags) SELECT (@row).cognomen, (@row).tags RETURNING *"
).fetchObjectStrict<Senator>("row" to Senator(0, "Sulla", listOf("dictator")))
// Senator(id = 2, cognomen = Sulla, tags = [dictator])
```

`VALUES` does the same with `DEFAULT` standing in for the key and no column list —
`INSERT INTO senators VALUES (DEFAULT, (@row).cognomen, (@row).tags) RETURNING *`. `DEFAULT` is the uniform answer for a
key: it works for `serial` and for both flavours of `GENERATED … AS IDENTITY`, and it is the only value a
`GENERATED ALWAYS AS (…) STORED` column accepts, so a computed column written as `DEFAULT` is calculated normally
instead of rejecting the statement.

Both cost a field list in the SQL and give up nothing else. The object still travels as **one** composite parameter, so a
nested empty collection still takes its OID from the catalog, and `RETURNING *` still hands the whole entity back.

What does not work is combining the two. `VALUES (DEFAULT, (@row).*)` against a key-carrying composite is
`StatementException(SYNTAX_ERROR)` — *"INSERT has more expressions than target columns"* — because `.*` already expanded
the key. So: `.*` with no field list is what `OVERRIDING USER VALUE` exists for, and everything else names its fields.

### Upsert, and what it costs

`ON CONFLICT` turns the same statement into save-or-update, and returns the row either way:

```kotlin
session.createNamedQuery(
    """
    INSERT INTO senators SELECT (@row).*
    ON CONFLICT (id) DO UPDATE SET cognomen = EXCLUDED.cognomen, tags = EXCLUDED.tags
    RETURNING *
    """
).fetchObjectStrict<Senator>("row" to existing)
```

Note what is missing from it: `OVERRIDING USER VALUE`. The two do not compose. With it in place the key is replaced
before the conflict is ever evaluated, so every call inserts a new row and the update branch never runs — and it does
that silently rather than complaining. One statement can generate a key or conflict on one you supplied, not both; an
entity that may be either new or existing needs those two paths kept apart.

### Without the key in the class

Where the object is an *insert shape* rather than an entity — no key at all — nothing has to be overridden:

```kotlin
data class NewSenator(val cognomen: String, val tags: List<String>)

session.createNamedQuery("INSERT INTO senators (cognomen, tags) SELECT (@row).* RETURNING id")
    .fetchField<Int>("row" to NewSenator("Cato", listOf("censor")))
```

This is the one shape where `.*` and `DEFAULT` do combine, since there is no key in the composite to collide with the
placeholder: `INSERT INTO senators VALUES (DEFAULT, (@row).*)` drops the column list as well. Reach for `DEFAULT` per
column anywhere the table's own default should win over what the object holds.

The trade is a second type to keep in step with the table — though that type *is* the insert contract, which is an
argument for it as much as against.

> [!NOTE]
> **The `VALUES` form is positional; the column-list form is not.** `VALUES (DEFAULT, (@row).*)` assumes the key is the
> first column and that the composite's fields line up with the ones after it. Adding a column is survivable —
> PostgreSQL appends, and a `VALUES` list shorter than the table gives the remaining columns their defaults — but
> reordering or dropping one shifts the mapping with nothing to warn you. `INSERT INTO senators (cognomen, tags)
> SELECT (@row).*` names what it writes and is unaffected by any of that, including a later `ADD COLUMN … NOT NULL
> DEFAULT`, which simply takes its default. Prefer it unless you have a reason not to.

## What reflection reads, and what it ignores

Every reflective mapper uses the same metadata, computed once per class and cached for the lifetime of the JVM:

* **The primary constructor is the whole contract.** Only its parameters are read. A property declared in the class body
  is invisible in both directions — it is never populated from the database and never written to it. A private
  class and a private constructor property are read and written like public ones. A private primary constructor is
  never called: such a class is written, but reading one raises `MappingException(CONVERSION_ERROR)` naming it, and
  building it is left to a converter of its own, through its factory.
* **A data class is required.** Reflective mapping reads every primary constructor parameter back as a property, which
  is exactly what a data class guarantees. `registerAutoComposite` rejects anything else with
  `InvalidOperationException(INVALID_ARGUMENT)` at registration time rather than at query time, `toDataMap` rejects it
  the same way, and the reflective converters only answer for data classes. Any other shape wants a converter pair of
  its own.
* **Names are matched, positions are not.** Column and attribute order never matters.
* **Extra columns and attributes are ignored.** A `SELECT *` that returns more than your class declares is fine.
* **Extra properties are dropped on the way out, missing ones are refused.** Writing iterates the *type's* attributes,
  so a property with no matching attribute is not sent. An attribute with no matching property raises
  `MappingException(REQUIRED_ATTRIBUTE_MISSING)` naming it: a composite goes out whole, and a type has no default to
  fill the gap with. Where `NULL` is what should go out, a nullable property says so:

```kotlin
// against CREATE TYPE address AS (city text, street text)
data class Address(val city: String, val province: String)
// MappingException(REQUIRED_ATTRIBUTE_MISSING), path: street

// declared with `val street: String? = null` as well, it is sent as ROW('Roma', NULL):
// "province" is dropped, "street" is the null it holds
```

Reflection costs something. [Performance](performance.md#reflection-or-a-hand-written-converter) has the measured
figures against a hand-written converter, and [Writing the converters by hand](#writing-the-converters-by-hand) is what
to do about it.

## When a value is missing

Two things can leave a property with nothing to hold, and they are not the same thing: the column or attribute is **not
there at all**, or it is there and holds **SQL `NULL`**. One rule separates them:

> Only a default value covers an *absent* column or attribute, and it never replaces a value: `NULL` is a value.

Which gives the whole matrix:

| Property                            | Column/attribute absent      | Present, value is `NULL`     |
|:------------------------------------|:-----------------------------|:-----------------------------|
| `val province: String`              | `REQUIRED_ATTRIBUTE_MISSING` | `REQUIRED_ATTRIBUTE_MISSING` |
| `val province: String?`             | `REQUIRED_ATTRIBUTE_MISSING` | `null`                       |
| `val province: String? = null`      | `null`                       | `null`                       |
| `val province: String = "unknown"`  | `"unknown"`                  | `REQUIRED_ATTRIBUTE_MISSING` |
| `val province: String? = "unknown"` | `"unknown"`                  | `null`                       |

The bottom two cells on the right are the point of the rule. A `SELECT` that returned the column and found `NULL` has
told you something, and a default is not allowed to overwrite it — so a non-nullable property is a mapping failure, and
a nullable one is `null` even though a default exists. Nullability is what says "`NULL` is acceptable here"; a default
is what says "this column may not be in the result set at all". They answer different questions, and a property can
legitimately carry both.

The second row is the same rule from the other side. A nullable property with no default takes a `NULL` but still
needs its column, since nothing it declares says the column may be missing; `= null` is what says so.

The exception carries the property in its `path`, so a failure five levels down in a nested composite names the field
rather than the root — read [`MappingException.path`](exceptions.md) before reading the message.

## Reading them all as maps

Registration is what a composite **is** to every session pointing at that database, so it is not where one report
saying *"give me the shape, not my classes"* can be answered. `compositesAsMaps()`, from
`io.github.octaviusframework.driver.converter.result.composite`, is: a converter registered on a query, applying to
that query and discarded with it.

```kotlin
session.createNativeQuery("SELECT * FROM censuses")
    .registerResultConverter(compositesAsMaps())
    .fetchObjects<Map<String, Any?>>()

// {id=1, assessment={label=census, payload={amount=40, currency=denarius}}}
```

It collapses the **whole subtree**, and gets that from the value type rather than by walking one: attributes are
converted as `Any?`, a nested composite asked for as `Any?` reaches the same converter again, and an array of
composites hands its elements down the same way. A `ROW(...)`
[already answers to a map](#the-raw-forms-pgcomposite-and-pgrecord) on its own.

A composite registered nowhere collapses along with the rest, which is what stops one turning up as a raw
`PgComposite` three levels down — the one row of [the table above](#what-you-can-ask-a-composite-column-for) that
asking for a `Map<String, Any?>` does not reach on its own.

**Naming a class still gets the class.** Only `Any` and `Map` are claimed — *no preference* and *a dictionary* — so an
explicit ask in the same query is untouched:

```kotlin
val row = session.createNativeQuery("SELECT assessment FROM censuses")
    .registerResultConverter(compositesAsMaps())
    .fetchRowStrict()

row.get<Map<String, Any?>>("assessment")   // {label=census, payload={amount=40, …}}
row.get<Assessment>("assessment")          // Assessment(label=census, payload=Tribute(…))
```

What changes is what a composite is *by default*, not what naming a class means. Which is also why a data class is
unaffected below its own surface: `Assessment` declares `payload: Tribute`, and a declared property type is an
explicit ask like any other.

The one-type form names the composite, and every other one goes on mapping as it did:

```kotlin
val row = session.createNativeQuery("SELECT assessment, tribute FROM censuses")
    .registerResultConverter(compositesAsMaps("tribute"))     // "tribute", "public" to pin the schema
    .fetchRowStrict()

row.get<Any>("assessment")   // Assessment — not the named type, so reflection still has it
row.get<Any>("tribute")      // a Map
```

Left without a schema the name matches wherever the value came from, which is the right reading when the type is
reached through the search path rather than written out.

For several types, name them all in one converter rather than registering one apiece:

```kotlin
.registerResultConverter(compositesAsMaps(listOf(QualifiedName("", "tribute"), QualifiedName("", "levy"))))
```

Every converter on a query is asked about every composite it decodes, and that one is a single converter however
many names it holds.

## Writing the converters by hand

Reach for a hand-written pair when reflection is not the mapping you want: a legacy column layout, a value class, a
shape assembled from several attributes — or a hot path where the reflective cost shows up in a profile.

```kotlin
data class Tribute(val amount: Int, val currency: String)

class TributeResultConverter : ResultConverter<PgComposite, Tribute> {
    override val supportedSourceClass = PgComposite::class

    override fun canConvert(
        sourceClass: KClass<*>, expectedType: KType, sourceType: PgType, context: DeserializationContext
    ): Boolean = expectedType.classifier == Tribute::class &&
                 sourceType is PgType.Composite && sourceType.name == "tribute"

    override fun convert(
        source: PgComposite, expectedType: KType, sourceType: PgType, context: DeserializationContext
    ): Tribute = Tribute(source.get("amount"), source.get("currency"))
}

class TributeParameterConverter : ParameterConverter<Tribute> {
    override val supportedClass = Tribute::class

    override fun convert(source: Tribute, expectedOid: Int, context: SerializationContext): Any {
        // Known when the value is nested in a composite or array, or was wrapped in PgTyped
        val composite = if (expectedOid.isKnownOid) {
            context.types.containers.createComposite(expectedOid)
        } else {
            context.types.containers.createComposite("tribute")
        }
        composite["amount"] = source.amount
        composite["currency"] = source.currency
        return composite
    }

    // Not consulted for the composite itself - see below
    override fun getDefaultTypeName(sourceClass: KClass<*>, context: SerializationContext) =
        QualifiedName("", "tribute")
}

session.typeManager.registerResultConverter(TributeResultConverter())
session.typeManager.registerParameterConverter(TributeParameterConverter())
```

`ContainerFactory` (`types.containers` in a converter, `typeManager.containers` on a session) is the clean way to build one: `createComposite` by name or by OID.

That pair replaces `registerAutoComposite` — the class needs no registration and nothing else changes at the call site.
A `List<Tribute>` becomes a `tribute[]`, a `Tribute` nested inside another composite is converted through the same chain
in both directions, and the parameter needs no `withPgType` and no `::cast` in the SQL, because a `PgComposite` carries
its own OID and is therefore self-describing.

### Claim `Any` as well as the class

One thing the converter above does not do is answer for `row.get<Any>`, and that row of
[the table](#what-you-can-ask-a-composite-column-for) is worth keeping: it is what resolves a composite sitting inside a
`Map` or a `ROW(...)`. Reflection gets it from the type-name lookup `registerAutoComposite` fills; a hand-written
converter gets it by saying so:

```kotlin
override fun canConvert(
    sourceClass: KClass<*>, expectedType: KType, sourceType: PgType, context: DeserializationContext
): Boolean {
    if (sourceType !is PgType.Composite || sourceType.name != "tribute") return false
    val requested = expectedType.classifier
    return requested == Tribute::class || requested == Any::class
}
```

The source half stays exactly as narrow as it was, so the `Any` clause only ever fires for `tribute` values:

```kotlin
row.get<Any>("payload")                          // Tribute
row.get<Map<String, Any?>>("assessment")         // {label=census, payload=Tribute(...)}
row.get<Any>("some_other_composite")             // still PgComposite - untouched
```

Order matters in that predicate. Testing `sourceType` first and returning early is what keeps the `Any::class` clause
from turning into the source-only leak [described below](#canconvert-has-to-narrow-on-both-axes) — a converter that
answered `Any` for *every* composite would displace the reflective one database-wide.

### `canConvert` has to narrow on both axes

A result converter is indexed by the class the codec produced — `PgComposite` for *every* composite in the database, not
just yours — so the `sourceType.name == "tribute"` and `expectedType.classifier == Tribute::class` halves above are both
load-bearing. [Custom converters](type-system.md#custom-converters) shows what each half alone does.

### `getDefaultTypeName` is not for the composite

The comment in the example above is deliberate. `getDefaultTypeName` exists so a converter whose output is a plain
scalar can declare what PostgreSQL type it should go out as — that is how a registered enum reaches its type without a
cast. **It is skipped entirely when a converter returns a `PgContainer`**, and a composite converter always returns one.
Drop the override and the converter still works everywhere a composite goes: as a top-level parameter, nested in another
composite, or as an element of an array.

There is exactly one place it is still consulted for a composite, and it is not obvious: resolving the range type for a
`Range<T>` over your class.

```kotlin
// CREATE TYPE tribute_range AS RANGE (subtype = tribute)
val assessed = rangeOf(lowerBound = Tribute(1, "denarii"), upperBound = Tribute(9, "denarii"))

session.createNativeQuery("SELECT $1 AS r").fetchRowStrict(assessed)
```

Without the override that throws `MappingException(CONVERSION_ERROR)` caused by `TypeException(TYPE_NOT_FOUND)`, whose
details name `Tribute` as a class with no PostgreSQL type for range bounds. The range converter has a `Range<Tribute>`,
needs the OID of `tribute` to find `tribute_range`, and asks the parameter converter for that class what type name it
declares. With the override, or with `registerAutoComposite` (which supplies its own), the same call succeeds. Pinning
the parameter works too, if you would rather not carry the override:

```kotlin
assessed.withPgType("tribute_range")
```

## The raw forms: `PgComposite` and `PgRecord`

Both are what the **codec** layer produces, one step below the converters: their fields hold exactly what the codec for
each attribute's OID decoded, and nothing there has been through a converter. A nested composite is another
`PgComposite`, an array is a `PgArray`, an enum is its label as a `String`. An attribute of a base type is already the
Kotlin value you want — the `Int` and the `String` the [hand-written converter](#writing-the-converters-by-hand) reads
straight off — and anything the converter layer would have mapped stays raw until something maps it: `context.convert`
with the attribute's OID, which is the call `ReflectionCompositeConverter` makes for every attribute.

That context is a converter's own argument. Outside one, read a raw form for what it says about **shape** —
`attributeNames`, `getAttributeOid`, a `PgRecord`'s positional `fields` — and read the values through `row.get<T>(...)`,
which has already run the whole chain, nested attributes included.

### `PgComposite`

Every composite decodes to a `PgComposite` before any converter sees it, and you can ask for that directly:

```kotlin
val raw: PgComposite = row.get("residence")

raw.attributeNames              // List<String>, in catalog order
raw.containerOid                // the OID of the composite type
raw.get<String>("city")         // one attribute, type-checked by name
raw.get<String>(0)              // or by index
raw.getAttributeOid("city")     // the OID of that attribute's type
raw["city"] = "Ostia"           // mutable - this is how a converter builds one
```

`get` is checked: asking an attribute for the wrong class throws `MappingException(CONVERSION_ERROR)` — *"Expected Int,
got String"* — rather than a `ClassCastException` further down. The setters are what make `ContainerFactory` plus
`PgComposite` a usable pair for hand-written parameter converters.

A table's row type is a composite like any other, so `SELECT t FROM senators t` hands back a `PgComposite` whose
attributes are the table's columns.

### `PgRecord` — anonymous `ROW(...)`

An anonymous record carries no attribute names on the wire. What it is for is the shape it *does* have: an **ad-hoc
keyed structure**, assembled in SQL, with the fields taken as alternating key/value pairs — read as a `Map`, or as a
data class whose properties the keys name.

```kotlin
session.createNativeQuery("SELECT ROW('status', 'active', 'province', 7) AS r")
    .fetchRowStrict().get<Map<String, Any?>>("r")        // {status=active, province=7}
```

Both halves of a pair go through the converter chain, against the type arguments of the `Map` asked for, so
`Map<Int, String>` reads a record keyed by `int4` and `Map<Tribute, Int>` one keyed by a registered composite. Asked for
as `Any`, or as a `Map` with nothing said about its arguments, each half is what the chain makes of it with nothing
narrower named — a registered composite still arriving as its class.

Values go through the same chain, so anything the driver can convert belongs on the right-hand side — a registered
composite, an enum, an array, or another `ROW(...)`:

```sql
SELECT ROW(
    'tags',    ARRAY['a','b'],
    'payload', ROW(10, 'denarii')::tribute,
    'inner',   ROW('depth', 2)
) AS r
-- {tags=[a, b], payload=Tribute(amount=10, currency=denarii), inner={depth=2}}
```

That is the shape to reach for when a query needs to return something keyed that no declared type covers.

Asked for a data class instead, the keys are the names, matched as a row's columns are: `snake_case` or `@PgName`, a
key with no property ignored, a property with no key taking its default. Each value is converted against its
property's type, so nothing has to be registered at any depth, and a parent comes back with its children from one
query:

```kotlin
data class LandGrant(val province: String, val iugera: Int, val grantedOn: LocalDate)
data class Veteran(val cognomen: String, val grants: List<LandGrant>)

session.createNativeQuery(
    """
    SELECT v.cognomen,
           ARRAY(SELECT ROW('province', g.province, 'iugera', g.iugera, 'granted_on', g.granted_on)
                 FROM grants g WHERE g.veteran_id = v.id) AS grants
    FROM veterans v
    """
).fetchObjects<Veteran>()
```

`granted_on` is a `date` the whole way and arrives as a `LocalDate`, with no type declared for the child anywhere.

Three shapes are refused with `MappingException(CONVERSION_ERROR)` rather than guessed at, whichever way the record is
read, each of them one that would otherwise drop a field: an odd number of fields — *"Record fields must be in
key-value pairs"* — a `NULL` key, and a key equal to one already read. A key that converts to none of what was asked for
fails where it is met instead, `NO_CONVERTER_FOUND` at the field's position. That is how an `int4` key arrives under
`Map<String, Any?>`, and under a data class, whose keys are read as `String`.

The raw container is there when you want the positional view instead:

```kotlin
val record: PgRecord = row.get("r")
record.fields        // Array<Any?>, positional
record.fieldOids     // IntArray, the OID of each field
```

Uncast literals are fine on both sides. PostgreSQL types a bare `'active'` as `unknown`, which the driver loads from
the catalog like any other base type and decodes to `String`, so no `::text` is needed to make a `ROW(...)` convertible.

## A class as named parameters: `toDataMap`

`toDataMap` turns an object into a map under the names reflection reads it by, so its properties can go out as the
named parameters of a query, each one separately. It lives in `io.github.octaviusframework.driver.util.reflection`:

```kotlin
import io.github.octaviusframework.driver.util.reflection.toDataMap

val address = Address("Roma", "Via Sacra")
address.toDataMap()              // {city=Roma, street=Via Sacra}
address.toDataMap("street")      // {city=Roma} - excluded keys

session.createNamedQuery("UPDATE senators SET city = @city, street = @street WHERE id = @id")
    .executeUpdate(address.toDataMap() + ("id" to 7))
```

The map holds the properties of the primary constructor, in its order, a `null` kept under its key. A property declared
in the class body is left out, as everywhere [reflection reads a class](#what-reflection-reads-and-what-it-ignores).
Keys are the mapped names, the `snake_case` form or `@PgName`, and `excludeKeys` names keys, not properties: a
`legioStatus` is left out by `toDataMap("legio_status")`, while `toDataMap("legioStatus")` leaves out nothing.

A list or a set goes in as a read-only view equal to it that keeps the element class its property declares. An empty
one, or one of nothing but nulls, goes out as an array of that class's type, nested lists included, as an `Array` of
the same declared type would, where on its own it would
[need its type stated](arrays-ranges-json.md#an-empty-collection-on-its-own-needs-its-type-stated). Where the element
class settles no type on its own, an empty list still needs `withPgType`: a type parameter names no class, and in a
`List<Range<Int>>` the class is `Range`, whose range type follows from the `Int` the class does not carry.

It takes a data class, and anything else raises `InvalidOperationException(INVALID_ARGUMENT)`. The class needs no
registration, since its values go out one by one rather than as a composite.

## Practical rules and gotchas

* **Reading into a class needs no registration; writing one does.** A row, a composite and a `ROW(...)` of keys and
  values all map onto the data class asked for. `registerAutoComposite` is what a class needs to be written, and what
  a composite read as `Any` becomes.
* **Register every class the write reaches.** Registration is per class; a nested data class needs its own call, and
  the `path` on the failure names it.
* **One type name, one class.** A second class under a taken name, or a registered class under another name, is
  refused with `InvalidOperationException(INVALID_ARGUMENT)`.
* **Data classes only, and only their primary constructor.** `registerAutoComposite` rejects anything else outright;
  properties declared in the class body are invisible in both directions.
* **Only a default covers an absent column, and never a value.** `NULL` is a value, so nullability — not a default —
  is what makes `NULL` acceptable, and a nullable property that may also be absent needs `= null`. A property may
  carry both.
* **Passing a whole object as one composite parameter dodges the empty-collection problem.** A nested `emptyList()`
  takes its element OID from the attribute definition, so it needs no `withPgType`.
* **`OVERRIDING USER VALUE` only affects identity columns.** It is the price of `(@row).*` with a key-carrying class,
  and against a `serial` key it is silently a no-op whose collision surfaces a row later. Naming the fields instead —
  or `DEFAULT` in a `VALUES` list — works with any kind of key and keeps the single-parameter benefits.
* **A generated key and `ON CONFLICT` do not compose.** `OVERRIDING USER VALUE` replaces the key before the conflict is
  evaluated, so the update branch never runs and nothing says so.
* **A hand-written converter needs `canConvert` narrowed on both axes** — the Kotlin type asked for *and* the source
  PostgreSQL type.
* **A hand-written converter has to claim `Any::class` too** if you want `row.get<Any>` — and therefore composites
  nested inside a `Map` or a `ROW(...)` — to resolve to your class. Narrow on `sourceType` first.
* **`getDefaultTypeName` is skipped for container-returning converters.** Override it only for the `Range<T>` case, or
  pin the range with `withPgType`.
* **`ROW(...)` is a keyed structure, not a row.** No names on the wire: its fields are alternating key/value pairs,
  read as a `Map` or into a data class by its keys.
