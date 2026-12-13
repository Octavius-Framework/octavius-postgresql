# Annotation Scanning

*A boundary was walked, not consulted. The surveyor and the neighbours went the line together and put a hand on
each terminus in turn, and where a stone was gone, that went in the record as a stone that was gone. Nobody
concluded that the field had no edge there.*

`client-scanner` finds the annotated classes in the packages you name and registers them, so thirty types take one call
at startup instead of thirty:

```kotlin
val db = OctaviusClient.fromDataSource(dataSource)
db.dynamicTypes.install()

val found = db.registerAnnotatedTypes("com.roma.domain", "com.roma.dto")
```

```kotlin
dependencies {
    implementation("io.github.octavius-framework:client-scanner:2.16.1")
}
```

It does what `typeManager.registerEnum`, `registerAutoComposite` and `dynamicTypes.register` do by hand. It is a module
of its own because it brings [ClassGraph](https://github.com/classgraph/classgraph), which walks the classpath, and
whoever registers by hand does not need that.

## The Annotations

| Annotation             | Goes on      | Registers as                                    |
|:-----------------------|:-------------|:------------------------------------------------|
| `@PgEnumType`          | an enum      | a PostgreSQL `ENUM` type                        |
| `@PgCompositeType`     | a data class | a PostgreSQL `COMPOSITE` type                   |
| `@DynamicallyMappable` | any class    | a [`dynamic_dto`](dynamic-dto.md) discriminator |

They are in `pg-model`, which is multiplatform, so a class in `commonMain` can carry them.

The first two take the type name from the class where you give none, `ScanRank` as `scan_rank`. `@DynamicallyMappable`
always states its name, because [the name is stored in the data](dynamic-dto.md#registering-a-class).

An enum that was scanned goes by its database labels inside a `dynamic_dto` payload too, where the property is
`@Contextual`; see [What JSON Does Not Carry](dynamic-dto.md#what-json-does-not-carry).

## What a Scan Reports

`registerAnnotatedTypes` returns a `ScanReport` with what it registered: `enums`, `composites` and `dynamicTypes`.

It also has `unresolved`, the enums and composites whose type is not in the database. They are registered all the same,
since the migration that creates the type may be about to run, and they work once it has and the
[catalog is read again](../driver/type-system.md#keeping-the-catalog-fresh-reloadtypes). The other reason is a typo,
which nothing else will tell you until a query fails. If your migrations run first, check for it:

```kotlin
val found = db.registerAnnotatedTypes("com.roma.domain")
check(found.unresolved.isEmpty()) { "Octavius: no type in the database for ${found.unresolved}" }
```

## What a Scan Logs

Under `io.github.octaviusframework.client.scanner.TypeScanner`, the only logger the client has:

| Level   | When                             | What it says                                            |
|:--------|:---------------------------------|:--------------------------------------------------------|
| `info`  | The scan registered something    | How many of each kind, and from which packages          |
| `debug` | The same                         | Every class, with the name it was registered under      |
| `warn`  | The scan found nothing           | To check the package names, since a typo raises nothing |
| `warn`  | Something went into `unresolved` | Which names the database has no type for                |

```
Registered ScanReport(3 enums, 7 composites, 2 dynamic types) from com.roma.domain, com.roma.dto
```

## What It Does Not Scan

Converters. [The newest one registered wins](../driver/type-system.md#how-a-converter-gets-chosen), so their order
matters, and a classpath has none: it could differ from one build to the next. Register them by hand, in one place.

## Next

- [`dynamic_dto`](dynamic-dto.md): what `@DynamicallyMappable` registers into
- [Type System](../driver/type-system.md#registering-your-own-mappings): the calls this is a shortcut for
