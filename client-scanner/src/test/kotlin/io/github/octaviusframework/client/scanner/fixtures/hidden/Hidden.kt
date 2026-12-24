package io.github.octaviusframework.client.scanner.fixtures.hidden

import io.github.octaviusframework.annotation.PgCompositeType
import io.github.octaviusframework.annotation.PgEnumType

@PgEnumType
private enum class ScanVerdict { Condemno, Absolvo }

@PgCompositeType
private data class ScanTrial(val accused: String, val verdict: ScanVerdict)

/** A value of the private classes above, for a test that cannot name them. */
fun aTrial(): Any = ScanTrial("Verres", ScanVerdict.Condemno)
