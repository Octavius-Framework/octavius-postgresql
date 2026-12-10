# Octavius - Pg Model

[![Maven Central](https://img.shields.io/maven-central/v/io.github.octavius-framework/pg-model)](https://central.sonatype.com/artifact/io.github.octavius-framework/pg-model)

Multiplatform (JVM and JS): the annotations Octavius reads off your classes, a `BigDecimal` that `commonMain` can name,
and the serializers that keep it and PostgreSQL's dates intact through JSON. Part of
[Octavius for PostgreSQL](../README.md), released with it on the same version, and brought in by every other artifact.

- [Type System](../docs/driver/type-system.md#bigdecimal-in-a-shared-class): `BigDecimal` and the infinity constants
- [`dynamic_dto`](../docs/client/dynamic-dto.md#what-json-does-not-carry): what JSON loses, and the serializers
- [Annotation Scanning](../docs/client/scanner.md#the-annotations): what each annotation registers
- [API reference](https://octavius-framework.github.io/octavius-postgresql/)

## License

Licensed under the [Apache License, Version 2.0](../LICENSE).
