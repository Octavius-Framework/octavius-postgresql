package io.github.octaviusframework.driver.execution

import io.github.octaviusframework.driver.exception.OctaviusException
import io.github.octaviusframework.driver.message.backend.ErrorOrNoticeMessage
import io.github.octaviusframework.driver.message.translator.ExceptionTranslator

/**
 * What went wrong in one exchange, held while the rest of the server's answer is read. [raise] then throws the one
 * that counts.
 */
internal class ExchangeFailure {
    /** What mapping a row or the caller's block threw, after which the rows left are only read past. */
    var thrown: Throwable? = null

    /** The error of a `BEGIN` sent ahead of the statement; the statement's own is then only its consequence. */
    var beginRefusal: ErrorOrNoticeMessage? = null

    /** The error the statement ended with. */
    var serverError: ErrorOrNoticeMessage? = null

    /** The first refusal of a result the method called does not take. */
    private var refusal: OctaviusException? = null

    /** Whether anything went wrong so far. */
    val occurred: Boolean
        get() = thrown != null || beginRefusal != null || serverError != null || refusal != null

    /** Holds [error], unless a refusal is held already. */
    fun refuse(error: OctaviusException) {
        if (refusal == null) refusal = error
    }

    /** Runs [read]. A connection lost in it is suppressed on what was [thrown] before. */
    inline fun <T> draining(read: () -> T): T = try {
        read()
    } catch (lost: OctaviusException) {
        val first = thrown ?: throw lost
        first.addSuppressed(lost)
        throw first
    }

    /**
     * Throws what the exchange failed with, if anything: [thrown] first, with the server's error suppressed on it, and
     * a refusal last.
     */
    fun raise() {
        val fromServer = (beginRefusal ?: serverError)?.let { ExceptionTranslator.translate(it) }
        thrown?.let { first ->
            if (fromServer != null) first.addSuppressed(fromServer)
            throw first
        }
        fromServer?.let { throw it }
        refusal?.let { throw it }
    }
}
