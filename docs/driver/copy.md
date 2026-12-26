# COPY Protocol

*An aqueduct is not a queue of buckets. Once the channel is open the water simply runs, and nobody stands at each mile
to receive it and hand it on. `COPY` opens that kind of channel over the connection you already have: the parsing,
planning and binding that a statement pays for every single row stop happening, and the two ends just move bytes until
one of them closes the sluice.*

`session.copy` runs PostgreSQL's `COPY` over the session's own connection: rows go in or come out as one stream of
bytes, with no statement and no round trip per row. For choosing between it and `UNNEST`, see
[Bulk Writes](bulk-writes.md#when-to-reach-for-copy-instead).

| Call                         | Returns                         | For                                                |
|:-----------------------------|:--------------------------------|:---------------------------------------------------|
| `copyIn(sql, inputStream)`   | The number of rows written      | Data that is already a stream: a file, a socket    |
| `copyIn(sql)`                | A `CopyIn` to write chunks to   | Rows made in code                                  |
| `copyOut(sql, outputStream)` | The number of **bytes** written | An export that goes somewhere as it is             |
| `copyOut(sql)`               | A `CopyOut` to read chunks from | An export to process as it arrives                 |

> [!WARNING]
> **The SQL is sent as it is.** `COPY` binds no parameters, so a table or column name from outside your code needs
> [quoting](queries.md#quoting-a-name-that-comes-from-outside). Pass a single statement: another one chained to it with
> `;` runs as well, and its row count can come back in place of the copy's.

> [!IMPORTANT]
> **Until the copy ends, the session does nothing else.** A query, a `commit()` or a second `COPY` is refused with
> `InvalidOperationException(CONNECTION_BUSY)`, and the copy goes on. A session closed with a copy still open takes its
> connection with it, and a pool has to open another, so finish or cancel every copy. `use` on the handle does that.

Contents:
* [COPY IN (Import)](#copy-in-import)
* [COPY OUT (Export)](#copy-out-export)
* [Data formats](#data-formats)
* [Cancelling](#cancelling)
* [Transactions](#transactions)
* [Error handling](#error-handling)

## COPY IN (Import)

```kotlin
val rows = FileInputStream("senators.csv").use { file ->
    session.copy.copyIn("COPY senators (id, cognomen) FROM STDIN WITH (FORMAT csv, HEADER)", file)
}
```

The file is sent in chunks as it is read, so its size does not matter to memory. Closing the stream is yours to do.

Rows made in code are written to the handle:

```kotlin
val rows = session.copy.copyIn("COPY senators (id, cognomen) FROM STDIN").use { copyIn ->
    for (batch in senators.chunked(1_000)) {
        copyIn.writeToCopy(batch.joinToString("") { "${it.id}\t${it.cognomen}\n" }.toByteArray())
    }
    copyIn.endCopy()
}
```

* **Write many rows at a time.** Every `writeToCopy` is sent on its own, so tens of kilobytes a call is a good size. A
  chunk may end in the middle of a row.
* **Only `endCopy()` keeps the rows.** A block that throws, or returns without calling it, cancels the copy.

## COPY OUT (Export)

```kotlin
val bytes = FileOutputStream("senators_export.csv").use { file ->
    session.copy.copyOut("COPY (SELECT id, cognomen FROM senators WHERE active) TO STDOUT WITH (FORMAT csv)", file)
}
```

Each chunk is written as it arrives, and the stream is neither flushed nor closed for you.

```kotlin
session.copy.copyOut("COPY senators TO STDOUT WITH (FORMAT csv)").use { copyOut ->
    while (true) {
        val chunk = copyOut.readFromCopy() ?: break   // null: the export is over
        process(chunk)
    }
}
```

A chunk is a piece of the stream and not a row, so split the lines yourself where you need rows.

## Data formats

The driver passes the bytes through. What they mean is up to the `WITH (...)` of your SQL, and
[PostgreSQL's page on `COPY`](https://www.postgresql.org/docs/current/sql-copy.html) describes the formats. Nothing is
escaped for you: a tab, a newline or a backslash in a cognomen above would need the escaping the `text` format asks for.

Nothing takes your objects, either. They go in through [`UNNEST`](bulk-writes.md), which keeps `RETURNING` and
`ON CONFLICT` as well. PostgreSQL does not tell the client what types the columns of a `COPY` have, so the driver could
not encode a value for one. Writing the `binary` format by hand, encode each field as its column's type: an `Int` of
four bytes does not fit a `bigint` column.

## Cancelling

`cancelCopy()`, and `close()` on a copy that has not finished, abandon the transfer and throw nothing.

* **A COPY IN** keeps none of its rows. To PostgreSQL the copy failed, so a transaction it ran in has failed too and
  needs a rollback.
* **A COPY OUT** is read to its end and dropped, which takes as long as the server needs to send the rest.
  Calling `session.cancelQuery()` first, on the same thread, has the server stop, at the price of the transaction, if
  it runs in one.

## Transactions

With auto-commit on, a copy commits on its own. In a transaction it is a part of it, so a table can be emptied and
loaded again as one step:

```kotlin
session.transaction.required {
    createNativeQuery("TRUNCATE TABLE senators").execute()

    FileInputStream("census.csv").use { file ->
        copy.copyIn("COPY senators (id, cognomen) FROM STDIN WITH (FORMAT csv, HEADER)", file)
    }
}
```

Either way one bad row takes the whole copy with it, unless the SQL says `ON_ERROR ignore`, which skips the rows whose
values do not parse. Leave out `LOG_VERBOSITY verbose` where many rows may be bad: the server sends a notice for each,
the driver reads them only between chunks, and once they fill the network buffers the two wait for each other.
`session.abort()` from another thread ends that.

## Error handling

A copy fails with [the driver's usual exceptions](exceptions.md), and the session goes on working. A row the server
rejects is reported by a later `writeToCopy` or by `endCopy()`, not by the call that sent it. `where` on a
`DataException` says which row it was: `COPY senators, line 2, column id: "abc"`.

`InvalidOperationException(UNEXPECTED_RESULT)` says that the SQL and the call do not go together:

* **`copyIn` or `copyOut` got something else:** a `SELECT`, a copy in the other direction, or one from a file on the
  server, `COPY … FROM '/path'`.
* **A `COPY` got to `execute()`, `executeUpdate()`, a `fetch*` or a `forEach*`.** Those run everything but `COPY`.

By then the statement has run, its rows dropped. Only a `COPY … FROM STDIN` has not: the driver fails it before any row
goes, and a transaction it ran in fails with it.
