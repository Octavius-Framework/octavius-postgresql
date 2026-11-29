# Performance

*The aediles kept the official weights in the temple and checked the market's scales against them. A pan that sat a
grain low was not yet fraud — the scales themselves were not that fine, and everyone in the market knew it. Every figure
below is reported with its tolerance for the same reason, and where two drivers sit closer together than that tolerance,
this page says so instead of declaring a winner.*

JMH benchmarks comparing Octavius against the official PostgreSQL JDBC driver (`pgjdbc`). Every figure carries JMH's ±
confidence interval, and **a difference smaller than the intervals it sits between is not a result**; several rows here
are ties for that reason.

> [!NOTE]
> **Environment.** One developer laptop, JDK 25.0.2, Kotlin 2.4.20 with `kotlin-reflect`, JMH 1.37, `pgjdbc` 42.7.14,
> PostgreSQL 18.4 over a local connection; 3 warmup and 5 measurement iterations in each of three forks. This page and
> [the client's](../client/performance.md) come from one run of the whole suite. Absolute figures will not reproduce on
> your hardware, and each benchmark fixes one row shape: wider rows, longer strings and nested structures move every
> figure, the ratios included.

## What is measured

| Benchmark                  | Mode         | Work per operation                                                                                             |
|:---------------------------|:-------------|:---------------------------------------------------------------------------------------------------------------|
| `SimpleTypeBenchmark`      | Throughput   | Read 10 000 rows of `int4`, `text`, `boolean`, `float8` as raw values, each row as it arrives.                 |
| `SimpleDataBenchmark`      | Throughput   | The same 10 000 rows, mapped onto objects.                                                                     |
| `ArrayTypeBenchmark`       | Throughput   | Read 10 000 rows, each with an `int4[]` and a `text[]`, each row as it arrives.                                |
| `InsertBenchmark`          | Average time | Insert 10 000 rows inside one transaction, by several strategies.                                              |
| `CompositeInsertBenchmark` | Average time | Insert 10 000 `(int, text)` rows as an array of composites, reflectively and through a hand-written converter. |
| `PointLookupBenchmark`     | Average time | One row by primary key, three ways: Octavius, and pgjdbc with server-side prepare on and off.                  |

Run them with `./gradlew :benchmarks:jmh`, or one class with `-Pjmh="InsertBenchmark"`.

## Reading

Operations per millisecond, higher is better; allocation per operation from JMH's `gc` profiler.

| Benchmark              | Octavius      | pgjdbc        | Verdict                     | Allocated, Octavius / pgjdbc |
|:-----------------------|:--------------|:--------------|:----------------------------|:-----------------------------|
| Mapped to objects      | 0.218 ± 0.010 | 0.219 ± 0.006 | Tie — the intervals overlap | 2.57 / 2.33 MB               |
| Raw values, no mapping | 0.228 ± 0.007 | 0.219 ± 0.004 | Tie — the intervals overlap | 2.08 / 2.33 MB               |
| Arrays                 | 0.114 ± 0.007 | 0.101 ± 0.004 | Octavius ~13% ahead         | 11.44 / 8.52 MB              |

The two drivers spread the same work differently, so these are each driver's own way of reading rather than one
operation timed twice. By default `pgjdbc` keeps the whole result as the bytes the server sent and decodes a column when
`getInt` or `getArray` asks for it. Octavius decodes each row as it arrives; the raw values and the arrays are read with
`forEachRow`, which keeps no row past its block, and the objects with `fetchObjects`, which keeps the objects.

Mapping onto objects, the path most applications live on, is a tie, and so are raw values. Arrays are ahead, at 1.3×
`pgjdbc`'s allocation, the price of every element going through the conversion machinery that also maps composites,
ranges and nested arrays, which is what makes a `List<Tribute>` of composites work.

What costs on a large result is walking it twice. Read with `fetchRows` and walked afterwards, the same raw values and
arrays come out behind `pgjdbc`, though they allocate barely more than read row by row. The collector is not what they
pay for: with a young generation too large to be collected during the run, the gap stays as it is. It is the second
pass, back over rows decoded well before it. Where a result is large and only walked once, read it with a `forEach*`
terminal.

## What not preparing costs

Octavius never promotes a statement to a named server-side one, which is
[a trade rather than an omission](octavius-vs-jdbc.md#nothing-is-prepared-server-side). Microseconds per primary-key
lookup, lower is better:

| Path                                                     | Time       |
|:---------------------------------------------------------|:-----------|
| pgjdbc, server-prepared (`prepareThreshold=5`)           | 23.4 ± 0.8 |
| pgjdbc, re-parsed every execution (`prepareThreshold=0`) | 38.7 ± 1.7 |
| Octavius                                                 | 40.6 ± 3.8 |

The two pgjdbc rows differ by one connection property, so their **15.4 µs** (×1.66) is what a server-side prepared
statement is worth with everything else held still. Octavius lands on the unprepared row, inside its interval.

This is the high case. A primary-key lookup on a warm table is about the cheapest statement PostgreSQL runs, so parsing
and planning take a share of it they rarely reach elsewhere. The saving is a fixed cost per statement: under 1% of a
query doing 2 ms of work, under 3% with the database one network hop away. Planning that is expensive in itself, many
joins or a heavily partitioned table, moves it up.

## Writing

Milliseconds per 10 000 rows in one transaction, lower is better.

| Strategy                | Octavius     | pgjdbc       | Allocated, Octavius / pgjdbc |
|:------------------------|:-------------|:-------------|:-----------------------------|
| Single inserts          | 294.4 ± 17.2 | 232.9 ± 13.2 | 4.59 / 2.54 MB               |
| `UNNEST` bulk insert    | 7.63 ± 0.59  | 5.84 ± 0.19  | 0.93 / 0.80 MB               |
| JDBC batching           | n/a          | 24.10 ± 0.37 | — / 2.94 MB                  |
| JDBC batching + rewrite | n/a          | 13.81 ± 0.48 | — / 2.48 MB                  |

**Strategy dominates the driver.** `UNNEST` is about 40× faster than inserting row at a time, in either driver.
Octavius's `UNNEST` is **1.8× faster** than pgjdbc's `reWriteBatchedInserts=true` and **3.2× faster** than plain JDBC
batching. Against pgjdbc's own `UNNEST` it is ~31% behind, and row at a time ~26% behind with 1.8× the allocation.

`reWriteBatchedInserts` rewrites only `INSERT`; bulk `UPDATE` and `DELETE` fall back to ordinary batching, while
`UNNEST` applies to all three. Beyond this scale, use [`COPY`](copy.md).

## Reflection or a hand-written converter

Both directions can go through reflection, `registerAutoComposite` and the reflective row mapper, or through a
`ResultConverter` / `ParameterConverter` you write. The rows here are narrow: an `int` and a short `text` written, those
two with a `boolean` and a `float8` read.

Writing 10 000 rows through `UNNEST`, milliseconds per operation:

| Building the parameter                           | Time        | Allocated |
|:-------------------------------------------------|:------------|:----------|
| Two parallel scalar arrays (no composite at all) | 7.55 ± 0.61 | 0.93 MB   |
| One `composite[]`, hand-written converter        | 8.83 ± 0.32 | 2.05 MB   |
| One `composite[]`, `registerAutoComposite`       | 8.87 ± 0.33 | 2.05 MB   |

Reading the same 10 000 rows onto a data class, operations per millisecond:

| Mapping the row        | Throughput    | Allocated |
|:-----------------------|:--------------|:----------|
| Hand-written converter | 0.218 ± 0.010 | 2.57 MB   |
| Reflective row mapper  | 0.202 ± 0.008 | 3.77 MB   |

A composite costs ~17% against two parallel scalar arrays, and 2.2× the allocation; if a composite is the shape your
data has, use it.

Reflection's allocation is the figure to rely on: 1.5× the hand-written converter's reading, the same writing, and the
reflective read's 3.77 MB repeats to within 130 bytes across forks. Its time depends on the class: on these rows it is
a tie in both directions, reading nominally 7% behind, and on
[the client's five-field composites](../client/performance.md#a-composite-or-a-dynamic_dto) it is clearly behind. Write
the converter by hand on the paths that move the most rows, and measure it there.

## Summary

* **Reading ties with `pgjdbc`**, onto objects and as raw values, and is ~13% ahead on arrays, row by row.
* **Walking a large result twice costs**: where once is enough, read it with a `forEach*` terminal, not `fetchRows`.
* **Not preparing costs ~15 µs a statement** in its high case, under 1% of a statement doing 2 ms of work.
* **`UNNEST` is 3.2× faster than JDBC batching** and 1.8× faster than pgjdbc's rewrite, which does not cover `UPDATE`
  and `DELETE`.
* **Reflection always costs allocation, and time as well on a wider class.** Replace it on the hottest path only.
