# Performance

*A scriba was paid, and the sum stands in the accounts beside what the case itself cost: the couriers, the
witnesses' journeys, the days the court sat. Nobody proposed doing without him on that evidence. These figures
are the same accounting: what the client adds, set beside what the statement it carried was going to cost
anyway.*

JMH benchmarks for the client layer, on three questions [the driver's page](../driver/performance.md) does not answer:
what the client costs over the driver, what this stack costs against Spring's `NamedParameterJdbcTemplate` and JDBI,
and whether a column should hold a composite or a [`dynamic_dto`](dynamic-dto.md). The figures come from the same run
as the driver's, in the environment its note describes, and **a difference smaller than the ± intervals it sits between
is not a result.**

## What is measured

| Benchmark                             | Mode         | Work per operation                                                                 |
|:--------------------------------------|:-------------|:-----------------------------------------------------------------------------------|
| `ClientOverheadBenchmark`             | Average time | One row by primary key, and 10 000 rows, through five paths from driver to client. |
| `StackComparisonBenchmark`            | Average time | The same two reads through the Octavius client, Spring and JDBI.                   |
| `CompositeVsDynamicDtoBenchmark`      | Average time | 10 000 rows read whole, and filtered on, through four encodings in two shapes.     |
| `CompositeVsDynamicDtoWriteBenchmark` | Average time | The same 10 000 rows written through those four encodings.                         |

Run them with `./gradlew :benchmarks:jmh`, or one class with `-Pjmh="ClientOverheadBenchmark"`.

## What the client costs

Five paths, each adding one thing to the one above. The second has no client either and borrows a session per call, so
it is the control for the pool borrow. Microseconds per primary-key lookup, and bytes allocated:

| Path                              | Time         | Allocated | What it adds                       |
|:----------------------------------|:-------------|:----------|:-----------------------------------|
| Driver, session and query held    | 39.14 ± 1.33 | 1 511 B   | the floor                          |
| Driver, session borrowed per call | 40.79 ± 1.96 | 1 835 B   | +324 B for the pool borrow         |
| Client, `rawQuery`                | 40.83 ± 4.25 | 1 893 B   | +58 B for finding the session      |
| Client, builder held              | 44.12 ± 3.71 | 2 237 B   | +344 B for rendering the SQL again |
| Client, builder built per call    | 44.70 ± 5.10 | 2 496 B   | +259 B for the builder itself      |

**On the clock there is nothing to see.** The ladder spans 5.6 µs on a 40 µs statement, and every interval overlaps
every other. This is the cheapest statement PostgreSQL runs, where a fixed per-call cost would show most, so the
client's own cost is bounded at those few microseconds.

**On allocation the ladder is clean.** Of the 661 B the client adds, 603 are the builder: rendering its SQL again, and
constructing it. Finding the session is 58 B, and the pool borrow underneath is 324 B. The cost is *assembling a query
per call*, which is what [`toSql()`](queries.md#a-query-is-a-value) warns about.

On 10 000 rows, 4.80 to 4.91 ms, the ladder runs backwards: the client's paths come out about 2% ahead of the
driver's, the reverse of what they add, and the whole client layer allocates 1 513 B of 2.25 MB: 0.07%.

## Against other stacks

Spring and JDBI run on `pgjdbc`, the Octavius client only on the Octavius driver, so **these are three stacks, not three
libraries**. The drivers alone are compared on [the driver's page](../driver/performance.md), in the same run. All three
map their own SQL onto a data class by reflection.

Microseconds per primary-key lookup:

| Stack                                      | Time         | Allocated |
|:-------------------------------------------|:-------------|:----------|
| Spring, `pgjdbc` defaults                  | 25.72 ± 3.32 | 2 506 B   |
| JDBI, `pgjdbc` defaults                    | 35.83 ± 4.60 | 11 847 B  |
| Spring, `pgjdbc` with `prepareThreshold=0` | 41.02 ± 4.76 | 2 875 B   |
| Octavius client                            | 42.51 ± 7.56 | 2 060 B   |

**The gap to Spring is server-side prepared statements.** The two Spring rows differ by one connection property, a
factor of 1.6, and Octavius lands on the unprepared one, inside its interval.
[The driver's page](../driver/performance.md#what-not-preparing-costs) measures the feature between the drivers alone,
and says why this is its high case.

**JDBI is the one library comparison**, on the same `pgjdbc` and pool as Spring: 10.1 µs slower and **4.7× the
allocation**. It is called through `withHandle` per operation, its idiom for short work; a long-lived `Handle` or an
`SqlObject` would be a different measurement.

Microseconds for 10 000 rows mapped onto a data class:

| Stack           | Time        | Allocated |
|:----------------|:------------|:----------|
| Octavius client | 4 453 ± 103 | 3.83 MB   |
| JDBI            | 6 970 ± 164 | 11.48 MB  |
| Spring          | 8 061 ± 205 | 10.35 MB  |

Octavius is **1.57×** ahead of JDBI and **1.81×** ahead of Spring, every interval clear, at under 40% of either's
allocation. This margin belongs to the layer: it is the statement and data class that
[`SimpleDataBenchmark`](../driver/performance.md#reading) uses, where the two drivers tie in the same run.

## A composite or a `dynamic_dto`

`dynamic_dto` is itself a composite, `(type_name text, data_payload jsonb)`, so this compares typed attributes with a
discriminator and a JSON document. In the `nested` shape three of the five fields sit in a structure of their own, in
`flat` all five sit side by side. The plain `jsonb` row carries the same document with no envelope; it is written for
this page, to separate the price of the format from the price of the flexibility.

Milliseconds per 10 000 rows, lower is better, the fastest in each column in bold:

| Encoding                           | Write (nested)   | Write (flat)     | Read (nested)   | Read (flat)     | Filter (nested) | Filter (flat)   |
|:-----------------------------------|:-----------------|:-----------------|:----------------|:----------------|:----------------|:----------------|
| Composite, hand-written converter  | **12.54 ± 0.56** | **10.29 ± 0.37** | **4.33 ± 0.17** | **3.34 ± 0.08** | n/a             | n/a             |
| Composite, `registerAutoComposite` | 16.15 ± 0.45     | 14.13 ± 0.97     | 5.16 ± 0.16     | 3.79 ± 0.23     | **0.86 ± 0.01** | **0.71 ± 0.02** |
| Plain `jsonb`                      | 32.30 ± 4.42     | 30.64 ± 4.08     | 5.29 ± 0.10     | 4.76 ± 0.16     | 1.41 ± 0.01     | 1.25 ± 0.02     |
| `dynamic_dto`                      | 39.24 ± 3.01     | 37.03 ± 3.52     | 7.02 ± 0.27     | 6.57 ± 0.16     | 1.59 ± 0.02     | 1.42 ± 0.02     |

The filter columns scan all 10 000 rows, with no index, for the 4% that match, so they time the server reaching into
the structure rather than decoding a result.

**A composite is ahead of `dynamic_dto` in every column**: with a hand-written converter by at least 3.1× writing and
1.6× reading, and by 1.8× filtering through reflection. On the nested shape the envelope adds about 33% to plain
`jsonb`'s client-side cost, and 0.18 ms to its filter.

Reflection allocates 1.67× the hand-written converter's garbage reading nested and 1.51× flat, and the same writing.
Its time depends on the class, and this pair is the widest it gets: the hand-written converter reads the nested
structure in one pass, where `registerAutoComposite` goes back through the converter chain at every attribute.

## Summary

* **The client's own cost is 58 B a call**; the rest is assembling a query (603 B) over the pool borrow (324 B). On
  the clock it does not resolve.
* **Against Spring, the whole primary-key gap is server-side prepare**, a factor of 1.6.
* **On 10 000 mapped rows this stack is 1.57× ahead of JDBI and 1.81× ahead of Spring**, where the drivers tie.
* **Use a composite where the shape is fixed**: against `dynamic_dto`, at least 3.1× on writes, 1.6× on reads and 1.8×
  on filters.
