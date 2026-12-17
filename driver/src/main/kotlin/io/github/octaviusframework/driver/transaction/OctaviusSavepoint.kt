package io.github.octaviusframework.driver.transaction

import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.identifier.quoteAsPgIdentifier
import java.sql.Savepoint

/** A savepoint of the current transaction. */
interface OctaviusSavepoint {
    /** The name it was set with, or the one the driver generated. Not quoted. */
    val name: String
}

/**
 * The [OctaviusSavepoint] that is also a JDBC [Savepoint]. A PostgreSQL savepoint has a name and no number, so
 * [getSavepointName] answers for every one and [getSavepointId] for none.
 */
internal class OctaviusSavepointImpl(override val name: String) : OctaviusSavepoint, Savepoint {

    /** [name] as SQL. */
    val pgName: String = name.quoteAsPgIdentifier()

    override fun getSavepointName(): String = name

    override fun getSavepointId(): Int =
        throw InvalidOperationException(InvalidOperationExceptionReason.FEATURE_NOT_SUPPORTED)
}
