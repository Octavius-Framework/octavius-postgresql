# Composites and Reflective Mapping

*A Roman muster took the roll by name. The clerk called, the man answered, and where he happened to be standing in the
line changed nothing. What the clerk could not do was work out from the answers which legion he was standing in front
of: that had to be written at the head of the tablet before the first name was read. Reflective mapping here works the
same way: attributes and properties find each other by name, in any order, and the one thing the driver cannot infer is
which PostgreSQL type your class is meant to be.*

Contents:
* [Reading needs a class, writing needs a type](#reading-needs-a-class-writing-needs-a-type)
* [Rows onto data classes](#rows-onto-data-classes)
* [Composites onto data classes](#composites-onto-data-classes)
* [Writing a whole object as one parameter](#writing-a-whole-object-as-one-parameter)
* [What reflection reads, and what it ignores](#what-reflection-reads-and-what-it-ignores)
* [When a value is missing](#when-a-value-is-missing)
* [`PgRecord`: anonymous `ROW(...)`](#pgrecord-anonymous-row)
* [Reading them all as maps](#reading-them-all-as-maps)
* [Writing the converters by hand](#writing-the-converters-by-hand)
* [A class as named parameters: `toDataMap`](#a-class-as-named-parameters-todatamap)

## Reading needs a class, writing needs a type

A row, a composite and a [`ROW(...)` of keys and values](#pgrecord-anonymous-row) read into any data class you ask for,
with nothing registered: the class says what to build, and the names come from the other side. Writing is another
matter, since a class does not say which PostgreSQL type it is:

```kotlin
data class Address(val city: String, val street: String)

// Fine, with nothing registered
session.createNativeQuery("SELECT city, street FROM senators").fetchObjects<Address>()
session.createNativeQuery("SELECT residence FROM senators").fetchField<Address>()

// MappingException(NO_CONVERTER_FOUND), until Address is registered
session.createNativeQuery("UPDATE senators SET residence = $1").executeUpdate(Address("Roma", "Via Sacra"))
```

## Rows onto data classes

```kotlin
data class Senator(
    val id: Int,
    @PgName("cognomen_officiale") val cognomen: String,
    val provinceId: Int?          // province_id
)

val senators: List<Senator> = session
    .createNativeQuery("SELECT id, cognomen_officiale, province_id FROM senators")
    .fetchObjects()
```

A property takes the column of its name in `snake_case`, or the one `@PgName` gives it. The order of the columns does
not matter, and neither do columns the class has no property for.

## Composites onto data classes

The attributes of a composite find their properties in the same way, nested ones included. To write the class as well,
register it:

```kotlin
session.typeManager.registerAutoComposite<Address>()                                      // address
session.typeManager.registerAutoComposite<SenatorProfile>("profile", schema = "imperium")
```

The type is the class name in `snake_case` unless you name it, and has to exist by the time a query uses it. A
registration is [for the whole database](type-system.md#scope-a-session-handle-over-global-state), so make it once, at
startup.

**It changes one thing about reading.** Asked for as `Any`, which is how one inside a `Map<String, Any?>` comes too, a
composite is a map of its attributes until its type is registered, and then your class.

A class goes under one type name and a type name with one class; anything else is refused with
`InvalidOperationException(INVALID_ARGUMENT)`. Names are compared as written, so `address` and `provincia.address` can
be two classes. A composite read as `Any` takes the one registered with its schema first, and then the one registered
without any, so a single tenant's schema can have a class of its own.

### Registration is per class, not per graph

Every class a write reaches has to be registered, one that is only ever an attribute of another included:

```kotlin
data class Tribute(val amount: Int, val currency: String)
data class Assessment(val label: String, val payload: Tribute)

session.typeManager.registerAutoComposite<Assessment>()
// Reading an Assessment is fine.
// Writing one is MappingException(NO_CONVERTER_FOUND), path: payload
```

The `path` is the quickest way to the class you forgot.

### A table's row, with its children

A table's row is a composite of its columns, so `d` in `FROM dispatches d` reads into a class, and
`ARRAY(SELECT d …)` into a list of them:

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

A property the query has nothing for [takes its default](#when-a-value-is-missing), so one pair of classes reads both
ways. Where the children should have only some columns, or columns of several tables, build them with a
[`ROW(...)`](#pgrecord-anonymous-row).

## Writing a whole object as one parameter

A registered class is one value, so an object can go in as one parameter and come back through `RETURNING *`:

```kotlin
session.typeManager.registerAutoComposite<Senator>("senators")   // the table's own row type

val saved = session.createNamedQuery(
    "INSERT INTO senators (cognomen, tags) SELECT (@row).cognomen, (@row).tags RETURNING *"
).fetchObjectStrict<Senator>("row" to Senator(0, "Cicero", emptyList()))   // id = 1
```

Where you name the columns, [`toDataMap`](#a-class-as-named-parameters-todatamap) does the same with nothing registered.
What it cannot do is `SELECT (@row).*`, with no column named at all. The key goes in too then:

* **An identity column** takes `INSERT INTO senators OVERRIDING USER VALUE SELECT (@row).* RETURNING *`, which drops the
  object's key and generates one.
* **A `serial` column** ignores `OVERRIDING USER VALUE` without a word: the key is stored as it is, and the second row
  fails on it. Name the columns there.
* **`ON CONFLICT (id)`** needs the object's own key, so leave `OVERRIDING USER VALUE` out. With it, every call inserts a
  new row.

## What reflection reads, and what it ignores

* **Data classes only, and only their primary constructor.** A property declared in the body is neither read nor
  written. Anything but a data class takes [converters of its own](#writing-the-converters-by-hand), and so does reading
  a class whose primary constructor is private.
* **A column or an attribute with no property is ignored** on the way in, and a property with no attribute on the way
  out.
* **An attribute with no property is refused** on the way out, since a composite is sent whole. Where `NULL` is what you
  mean, a nullable property says so:

```kotlin
// CREATE TYPE address AS (city text, street text)
data class Address(val city: String, val province: String)
// MappingException(REQUIRED_ATTRIBUTE_MISSING), path: street

// With `val street: String? = null` as well, it is sent as ROW('Roma', NULL), and province is dropped
```

What reflection costs is in [Performance](performance.md#reflection-or-a-hand-written-converter).

## When a value is missing

A column can be absent from the result, or it can be there and hold `NULL`. These are two questions, and two things
about the property answer them:

> A default covers a column that is **absent**, and never replaces a value. `NULL` is a value, and it takes a
> **nullable** property.

| Property                            | Column or attribute absent   | There, and `NULL`            |
|:------------------------------------|:-----------------------------|:-----------------------------|
| `val province: String`              | `REQUIRED_ATTRIBUTE_MISSING` | `REQUIRED_ATTRIBUTE_MISSING` |
| `val province: String?`             | `REQUIRED_ATTRIBUTE_MISSING` | `null`                       |
| `val province: String? = null`      | `null`                       | `null`                       |
| `val province: String = "unknown"`  | `"unknown"`                  | `REQUIRED_ATTRIBUTE_MISSING` |
| `val province: String? = "unknown"` | `"unknown"`                  | `null`                       |

The `path` of the `MappingException` names the property, however deep it is.

## `PgRecord`: anonymous `ROW(...)`

A `ROW(...)` has no names, so the driver reads its fields as **keys and values in turn**, as `jsonb_build_object` takes
them. Each value keeps its PostgreSQL type, which JSON would not let it:

```kotlin
session.createNativeQuery("SELECT ROW('status', 'active', 'province', 7)")
    .fetchField<Map<String, Any?>>()        // {status=active, province=7}
```

It reads into a data class just as well, by its keys, with no type made for it in the database. That is how a parent
comes with its children in one query:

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

A value can be anything: an enum, an array, a composite, another `ROW(...)`. The keys are converted to the key type of
the map, so `ROW(1, 'a')` reads as a `Map<Int, String>`.

An odd number of fields, a `NULL` key and a key given twice are refused with `MappingException(CONVERSION_ERROR)`. For
the fields by position, ask for a `PgRecord`.

## Reading them all as maps

Where one report wants the shape and not your classes, `compositesAsMaps()` reads every composite of that query as a
map, nested ones included, whatever is registered:

```kotlin
import io.github.octaviusframework.driver.converter.result.composite.compositesAsMaps

session.createNativeQuery("SELECT * FROM censuses")
    .registerResultConverter(compositesAsMaps())
    .fetchObjects<Map<String, Any?>>()

// {id=1, assessment={label=census, payload={amount=40, currency=denarius}}}
```

A class you ask for by name is still that class. `compositesAsMaps("tribute")` does it for one type and leaves the
others alone, and a list of `QualifiedName`s for several.

## Writing the converters by hand

Write a pair where reflection is not the mapping you want, or is too slow on the path that moves the most rows:

```kotlin
class TributeResultConverter : ResultConverter<PgComposite, Tribute> {
    override val supportedSourceClass = PgComposite::class

    override fun canConvert(
        sourceClass: KClass<*>, expectedType: KType, sourceType: PgType, context: DeserializationContext
    ) = sourceType.name == "tribute" &&
        (expectedType.classifier == Tribute::class || expectedType.classifier == Any::class)

    override fun convert(
        source: PgComposite, expectedType: KType, sourceType: PgType, context: DeserializationContext
    ) = Tribute(source["amount"], source["currency"])
}

class TributeParameterConverter : ParameterConverter<Tribute> {
    override val supportedClass = Tribute::class

    override fun convert(source: Tribute, expectedOid: Int, context: SerializationContext): Any {
        // The OID is known where the value sits in a composite or a typed array
        val composite = if (expectedOid.isKnownOid) {
            context.types.containers.createComposite(expectedOid)
        } else {
            context.types.containers.createComposite("tribute")
        }
        composite["amount"] = source.amount
        composite["currency"] = source.currency
        return composite
    }
}

session.typeManager.registerResultConverter(TributeResultConverter())
session.typeManager.registerParameterConverter(TributeParameterConverter())
```

The pair stands in for `registerAutoComposite`, and nothing changes where the class is used: a `List<Tribute>` still
goes out as a `tribute[]`.

* **`canConvert` names both types.** Every composite in the database is a `PgComposite`, so without `"tribute"` the
  converter takes them all; see [Custom converters](type-system.md#custom-converters).
* **`Any::class` is there** for a `tribute` inside a `Map` or a `ROW(...)`, which would be a map without it.
* **An attribute comes as its codec left it**, an enum as a `String`, a nested composite as a `PgComposite`. Put it
  through `context.convert(source["payload"], typeOf<Tribute>(), source.getAttributeOid("payload"))`.
* **`getDefaultTypeName` is not needed**, since the composite says what it is. The exceptions are a `Range<Tribute>` and
  an empty `List<Tribute>`, whose type the driver looks up by the class: override it to return
  `QualifiedName("", "tribute")`, or name the type with `withPgType("tribute_range")` or
  `withPgType("tribute", isArray = true)`.

## A class as named parameters: `toDataMap`

`toDataMap` makes a map of an object, under the names reflection reads it by, so each property goes out as a parameter
of its own:

```kotlin
import io.github.octaviusframework.driver.util.reflection.toDataMap

val address = Address("Roma", "Via Sacra")
address.toDataMap()              // {city=Roma, street=Via Sacra}
address.toDataMap("street")      // {city=Roma}

session.createNamedQuery("UPDATE senators SET city = @city, street = @street WHERE id = @id")
    .executeUpdate(address.toDataMap() + ("id" to 7))
```

What you leave out is named as it is in the map, `"legio_status"` and not `"legioStatus"`. The class has to be a data
class, and needs no registration.

An empty list in the map knows the element class its property declares, so it needs no
[type stated](arrays-ranges-json.md#an-empty-collection-on-its-own-needs-its-type-stated). The exceptions are a
`List<Range<…>>` and a class with a [hand-written converter](#writing-the-converters-by-hand) that leaves
`getDefaultTypeName` out.
