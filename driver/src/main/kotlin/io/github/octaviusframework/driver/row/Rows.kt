package io.github.octaviusframework.driver.row

/** Every row of a result, in order. [metadata] describes its columns whether or not a row came back. */
class Rows internal constructor(
    val metadata: RowMetadata,
    private val rows: List<Row>
) : AbstractList<Row>(), RandomAccess {

    override val size: Int get() = rows.size

    override fun get(index: Int): Row = rows[index]
}
